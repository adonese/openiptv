package httpapi

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"openiptv.local/account-service/internal/config"
	"openiptv.local/account-service/internal/cryptobox"
	"openiptv.local/account-service/internal/model"
	"openiptv.local/account-service/internal/oidc"
	"openiptv.local/account-service/internal/service"
	"openiptv.local/account-service/internal/store"
)

type Dependencies struct {
	Config         config.Config
	Store          store.Store
	Accounts       *service.Service
	APIVerifier    *oidc.Verifier
	PortalVerifier *oidc.Verifier
	CookieCodec    *cryptobox.OpaqueCodec
	Logger         *slog.Logger
}
type Server struct {
	d         Dependencies
	mux       *http.ServeMux
	templates *template.Template
	limiter   *fixedWindowLimiter
	basePath  string
}
type contextKey string

const principalKey contextKey = "principal"
const sessionCookie = "openiptv_portal_session"
const loginCookie = "openiptv_portal_login"

type portalSession struct {
	Subject   string `json:"sub"`
	Email     string `json:"email,omitempty"`
	Name      string `json:"name,omitempty"`
	CSRF      string `json:"csrf"`
	ExpiresAt int64  `json:"exp"`
}
type loginState struct {
	State     string `json:"state"`
	Nonce     string `json:"nonce"`
	Verifier  string `json:"verifier"`
	ReturnTo  string `json:"return_to"`
	ExpiresAt int64  `json:"exp"`
	LinkIDP   string `json:"link_idp,omitempty"`
}
type providerInput struct {
	DisplayName   string               `json:"display_name"`
	Kind          string               `json:"kind"`
	Configuration model.ProviderSecret `json:"configuration"`
}

func New(d Dependencies) (http.Handler, error) {
	publicURL, err := url.Parse(d.Config.PublicBaseURL)
	if err != nil {
		return nil, fmt.Errorf("parse public base URL: %w", err)
	}
	basePath := strings.TrimRight(publicURL.Path, "/")
	if basePath == "/" {
		basePath = ""
	}
	appPath := func(path string) string { return basePath + path }
	t, err := template.New("").Funcs(template.FuncMap{
		"appPath":       appPath,
		"endpointLabel": endpointLabel,
	}).ParseFS(templateFiles, "templates/*.html")
	if err != nil {
		return nil, err
	}
	s := &Server{d: d, mux: http.NewServeMux(), templates: t, limiter: newFixedWindowLimiter(120, time.Minute), basePath: basePath}
	s.routes()
	handler := s.security(s.requestID(s.recoverer(s.mux)))
	if basePath == "" {
		return handler, nil
	}
	outer := http.NewServeMux()
	outer.Handle(basePath+"/", http.StripPrefix(basePath, handler))
	outer.HandleFunc("GET "+basePath, func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, s.publicPath("/portal"), http.StatusPermanentRedirect)
	})
	return outer, nil
}

func endpointLabel(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" {
		return "Configured endpoint"
	}
	// Provider URLs, especially M3U URLs, can encode credentials in path or
	// query parameters. The authenticated list needs only a recognizable origin;
	// the full endpoint remains available on the explicit edit form.
	return parsed.Scheme + "://" + parsed.Host
}

func (s *Server) publicPath(path string) string { return s.basePath + path }
func (s *Server) routes() {
	s.mux.HandleFunc("GET /activate", s.portalActivate)
	s.mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, 200, map[string]any{"status": "ok"}) })
	s.mux.HandleFunc("GET /readyz", s.ready)
	s.mux.Handle("/v1/", s.apiAuth(http.HandlerFunc(s.api)))
	s.mux.HandleFunc("GET /portal", s.portalRoot)
	s.mux.HandleFunc("GET /portal/login", s.portalLogin)
	s.mux.HandleFunc("GET /portal/callback", s.portalCallback)
	s.mux.HandleFunc("POST /portal/logout", s.portalLogout)
	s.mux.Handle("/portal/providers", s.portalAuth(http.HandlerFunc(s.portalProviders)))
	s.mux.Handle("/portal/providers/", s.portalAuth(http.HandlerFunc(s.portalProviderItem)))
	s.mux.Handle("/portal/link/google", s.portalAuth(http.HandlerFunc(s.portalGoogle)))
}
func (s *Server) ready(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
	defer cancel()
	if err := s.d.Store.Ping(ctx); err != nil {
		writeProblem(w, 503, "not_ready", "database is unavailable")
		return
	}
	writeJSON(w, 200, map[string]any{"status": "ready"})
}
func (s *Server) api(w http.ResponseWriter, r *http.Request) {
	p := principal(r.Context())
	_ = s.d.Accounts.TouchUser(r.Context(), p)
	if !s.limiter.Allow(p.Subject) {
		writeProblem(w, 429, "rate_limited", "too many requests")
		return
	}
	path := strings.TrimPrefix(r.URL.Path, "/v1/")
	switch {
	case path == "bootstrap" && r.Method == http.MethodGet:
		s.apiBootstrap(w, r, p)
	case path == "providers" && r.Method == http.MethodGet:
		s.apiList(w, r, p)
	case path == "providers" && r.Method == http.MethodPost:
		s.apiCreate(w, r, p)
	case strings.HasPrefix(path, "providers/"):
		s.apiItem(w, r, p, strings.TrimPrefix(path, "providers/"))
	default:
		writeProblem(w, 404, "not_found", "resource not found")
	}
}
func (s *Server) apiBootstrap(w http.ResponseWriter, r *http.Request, p model.Principal) {
	providers, err := s.d.Accounts.List(r.Context(), p.Subject)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	writeJSON(w, 200, map[string]any{"sync_version": 1, "account": p, "providers": providers, "provider_setup_url": s.d.Config.PublicBaseURL + "/portal/providers?source=tv"})
}
func (s *Server) apiList(w http.ResponseWriter, r *http.Request, p model.Principal) {
	providers, err := s.d.Accounts.List(r.Context(), p.Subject)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	writeJSON(w, 200, map[string]any{"providers": providers})
}
func (s *Server) apiCreate(w http.ResponseWriter, r *http.Request, p model.Principal) {
	keys := r.Header.Values("Idempotency-Key")
	if len(keys) != 1 {
		writeProblem(w, http.StatusBadRequest, "invalid_idempotency_key", "one canonical UUID v4 Idempotency-Key header is required")
		return
	}
	var in providerInput
	if !decodeJSON(w, r, &in) {
		return
	}
	got, replay, err := s.d.Accounts.CreateIdempotent(r.Context(), p.Subject, keys[0], in.DisplayName, in.Kind, in.Configuration)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	w.Header().Set("Location", s.publicPath("/v1/providers/"+got.ID))
	setETag(w, got.Revision)
	status := http.StatusCreated
	if replay {
		status = http.StatusOK
	}
	writeJSON(w, status, got)
}
func (s *Server) apiItem(w http.ResponseWriter, r *http.Request, p model.Principal, id string) {
	if id == "" || strings.Contains(id, "/") {
		writeProblem(w, 404, "not_found", "resource not found")
		return
	}
	switch r.Method {
	case http.MethodGet:
		got, err := s.d.Accounts.Get(r.Context(), p.Subject, id)
		if err != nil {
			s.fail(w, r, err)
			return
		}
		setETag(w, got.Revision)
		writeJSON(w, 200, got)
	case http.MethodPut:
		expected, ok := ifMatch(w, r)
		if !ok {
			return
		}
		var in providerInput
		if !decodeJSON(w, r, &in) {
			return
		}
		got, err := s.d.Accounts.Update(r.Context(), p.Subject, id, in.DisplayName, in.Kind, in.Configuration, expected, false)
		if err != nil {
			s.fail(w, r, err)
			return
		}
		setETag(w, got.Revision)
		writeJSON(w, 200, got)
	case http.MethodDelete:
		expected, ok := ifMatch(w, r)
		if !ok {
			return
		}
		if err := s.d.Accounts.Delete(r.Context(), p.Subject, id, expected); err != nil {
			s.fail(w, r, err)
			return
		}
		w.WriteHeader(204)
	default:
		w.Header().Set("Allow", "GET, PUT, DELETE")
		writeProblem(w, 405, "method_not_allowed", "method not allowed")
	}
}
func (s *Server) apiAuth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, ok := strictBearerHeader(r)
		if !ok {
			w.Header().Set("WWW-Authenticate", `Bearer realm="openiptv"`)
			writeProblem(w, 401, "unauthorized", "a bearer token is required")
			return
		}
		claims, err := s.d.APIVerifier.Verify(r.Context(), raw)
		if err != nil {
			if errors.Is(err, oidc.ErrVerificationUnavailable) {
				s.d.Logger.Warn("account verification unavailable", "error", err, "request_id", requestID(r.Context()))
				w.Header().Set("Retry-After", "5")
				writeProblem(w, 503, "temporarily_unavailable", "Account verification is temporarily unavailable. Try again shortly.")
				return
			}
			s.d.Logger.Warn("token rejected", "error", err, "request_id", requestID(r.Context()))
			w.Header().Set("WWW-Authenticate", `Bearer error="invalid_token"`)
			writeProblem(w, 401, "unauthorized", "token is invalid or expired")
			return
		}
		p := model.Principal{Subject: claims.Subject, Email: claims.Email, Name: claims.Name, AuthorizedParty: claims.AuthorizedParty}
		next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), principalKey, p)))
	})
}

func strictBearerHeader(r *http.Request) (string, bool) {
	values := r.Header.Values("Authorization")
	if len(values) != 1 || strings.Contains(values[0], ",") {
		return "", false
	}
	scheme, credential, found := strings.Cut(strings.TrimSpace(values[0]), " ")
	if !found || !strings.EqualFold(scheme, "Bearer") || credential == "" ||
		strings.TrimSpace(credential) != credential || strings.ContainsAny(credential, " \t\r\n") {
		return "", false
	}
	return credential, true
}
func principal(ctx context.Context) model.Principal {
	p, _ := ctx.Value(principalKey).(model.Principal)
	return p
}
func (s *Server) fail(w http.ResponseWriter, r *http.Request, err error) {
	switch {
	case errors.Is(err, store.ErrNotFound):
		writeProblem(w, 404, "not_found", "provider not found")
	case errors.Is(err, store.ErrConflict):
		writeProblem(w, 409, "revision_conflict", "the provider changed; refresh and retry")
	case errors.Is(err, store.ErrIdempotencyConflict), errors.Is(err, store.ErrIdempotencyResultUnavailable):
		writeProblem(w, 409, "idempotency_conflict", "the Idempotency-Key cannot be reused for this request")
	case errors.Is(err, service.ErrInvalidIdempotencyKey):
		writeProblem(w, 400, "invalid_idempotency_key", err.Error())
	case errors.Is(err, service.ErrInvalid):
		writeProblem(w, 422, "invalid_provider", err.Error())
	case errors.Is(err, service.ErrQuota):
		writeProblem(w, 409, "provider_quota", err.Error())
	default:
		s.d.Logger.Error("request failed", "error", err, "request_id", requestID(r.Context()))
		writeProblem(w, 500, "internal_error", "request could not be completed")
	}
}

func (s *Server) portalActivate(w http.ResponseWriter, r *http.Request) {
	raw := r.URL.Query().Get("verification_uri_complete")
	verification, err := url.Parse(raw)
	issuer, issuerErr := url.Parse(s.d.Config.OIDCIssuer)
	if err != nil || issuerErr != nil || verification.Scheme != issuer.Scheme || verification.Host != issuer.Host || !strings.HasPrefix(verification.Path, issuer.Path+"/") {
		writeProblem(w, http.StatusBadRequest, "invalid_activation", "the TV activation link is invalid or expired")
		return
	}
	s.render(w, "activate.html", map[string]any{
		"VerificationURL": verification.String(),
		"ProviderURL":     s.d.Config.PublicBaseURL + "/portal/providers?source=device",
	})
}

func (s *Server) portalRoot(w http.ResponseWriter, r *http.Request) {
	http.Redirect(w, r, s.publicPath("/portal/providers"), http.StatusSeeOther)
}
func (s *Server) portalLogin(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	state := randomURL(24)
	nonce := randomURL(24)
	verifier := randomURL(48)
	returnTo := safeReturn(r.URL.Query().Get("return_to"))
	ls := loginState{State: state, Nonce: nonce, Verifier: verifier, ReturnTo: returnTo, ExpiresAt: time.Now().Add(10 * time.Minute).Unix()}
	if r.URL.Query().Get("link_idp") == "google" {
		ls.LinkIDP = "google"
	}
	encoded, err := s.d.CookieCodec.Encode("portal-login-v1", ls)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	http.SetCookie(w, &http.Cookie{Name: loginCookie, Value: encoded, Path: s.publicPath("/portal"), MaxAge: 600, HttpOnly: true, Secure: s.d.Config.CookieSecure, SameSite: http.SameSiteLaxMode})
	challenge := sha256.Sum256([]byte(verifier))
	q := url.Values{"client_id": {s.d.Config.PortalClientID}, "redirect_uri": {s.d.Config.PortalRedirectURL}, "response_type": {"code"}, "scope": {"openid profile email"}, "state": {state}, "nonce": {nonce}, "code_challenge": {base64.RawURLEncoding.EncodeToString(challenge[:])}, "code_challenge_method": {"S256"}}
	if ls.LinkIDP == "google" {
		q.Set("kc_action", "idp_link:google")
	}
	http.Redirect(w, r, s.d.Config.OIDCAuthorizationURL+"?"+q.Encode(), http.StatusFound)
}
func (s *Server) portalCallback(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	c, err := r.Cookie(loginCookie)
	if err != nil {
		writeProblem(w, 400, "invalid_login", "login session is missing")
		return
	}
	var ls loginState
	if err = s.d.CookieCodec.Decode("portal-login-v1", c.Value, &ls); err != nil || time.Now().Unix() > ls.ExpiresAt || subtle.ConstantTimeCompare([]byte(ls.State), []byte(r.URL.Query().Get("state"))) != 1 {
		writeProblem(w, 400, "invalid_login", "login session is invalid or expired")
		return
	}
	code := r.URL.Query().Get("code")
	if code == "" {
		writeProblem(w, 400, "login_failed", "identity provider did not return an authorization code")
		return
	}
	tokens, err := s.exchangeCode(r.Context(), code, ls.Verifier)
	if err != nil {
		s.d.Logger.Warn("portal token exchange failed", "error", err)
		if errors.Is(err, errAuthorizationCodeRejected) {
			// A rejected authorization code is not an upstream outage. End the
			// pending attempt; only an explicit user action starts another login.
			http.SetCookie(w, &http.Cookie{Name: loginCookie, Value: "", Path: s.publicPath("/portal"), MaxAge: -1, HttpOnly: true, Secure: s.d.Config.CookieSecure, SameSite: http.SameSiteLaxMode})
			retryURL := s.publicPath("/portal/login") + "?return_to=" + url.QueryEscape(safeReturn(ls.ReturnTo))
			if ls.LinkIDP == "google" {
				retryURL += "&link_idp=google"
			}
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			w.WriteHeader(http.StatusBadRequest)
			s.render(w, "login_retry.html", map[string]string{"RetryURL": retryURL})
			return
		}
		writeProblem(w, 502, "login_failed", "identity provider login could not be completed")
		return
	}
	claims, err := s.d.PortalVerifier.Verify(r.Context(), tokens.IDToken)
	if err != nil || subtle.ConstantTimeCompare([]byte(claims.Nonce), []byte(ls.Nonce)) != 1 {
		writeProblem(w, 401, "login_failed", "identity response could not be verified")
		return
	}
	maxExpiry := time.Now().Add(time.Duration(s.d.Config.PortalSessionHours) * time.Hour)
	session := portalSession{Subject: claims.Subject, Email: claims.Email, Name: claims.Name, CSRF: randomURL(24), ExpiresAt: maxExpiry.Unix()}
	value, err := s.d.CookieCodec.Encode("portal-session-v1", session)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	http.SetCookie(w, &http.Cookie{Name: sessionCookie, Value: value, Path: s.publicPath("/portal"), MaxAge: s.d.Config.PortalSessionHours * 3600, HttpOnly: true, Secure: s.d.Config.CookieSecure, SameSite: http.SameSiteLaxMode})
	http.SetCookie(w, &http.Cookie{Name: loginCookie, Value: "", Path: s.publicPath("/portal"), MaxAge: -1, HttpOnly: true, Secure: s.d.Config.CookieSecure, SameSite: http.SameSiteLaxMode})
	_ = s.d.Accounts.TouchUser(r.Context(), model.Principal{Subject: claims.Subject, Email: claims.Email, Name: claims.Name})
	http.Redirect(w, r, s.publicPath(ls.ReturnTo), http.StatusSeeOther)
}

type tokenResponse struct {
	IDToken          string `json:"id_token"`
	Error            string `json:"error"`
	ErrorDescription string `json:"error_description"`
}

var errAuthorizationCodeRejected = errors.New("identity provider rejected the authorization code")

func (s *Server) exchangeCode(ctx context.Context, code, verifier string) (tokenResponse, error) {
	form := url.Values{"grant_type": {"authorization_code"}, "code": {code}, "client_id": {s.d.Config.PortalClientID}, "client_secret": {s.d.Config.PortalClientSecret}, "redirect_uri": {s.d.Config.PortalRedirectURL}, "code_verifier": {verifier}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.d.Config.OIDCTokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return tokenResponse{}, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return tokenResponse{}, err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return tokenResponse{}, err
	}
	var tr tokenResponse
	if err = json.Unmarshal(body, &tr); err != nil {
		return tr, err
	}
	if resp.StatusCode == http.StatusBadRequest && tr.Error == "invalid_grant" {
		return tr, errAuthorizationCodeRejected
	}
	if resp.StatusCode/100 != 2 || tr.IDToken == "" {
		return tr, fmt.Errorf("token endpoint status=%d error=%s", resp.StatusCode, tr.Error)
	}
	return tr, nil
}
func (s *Server) portalAuth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sess, ok := s.readSession(r)
		if !ok {
			http.Redirect(w, r, s.publicPath("/portal/login")+"?return_to="+url.QueryEscape(r.URL.RequestURI()), http.StatusSeeOther)
			return
		}
		p := model.Principal{Subject: sess.Subject, Email: sess.Email, Name: sess.Name}
		ctx := context.WithValue(r.Context(), principalKey, p)
		ctx = context.WithValue(ctx, contextKey("portal_session"), sess)
		next.ServeHTTP(w, r.WithContext(ctx))
	})
}
func (s *Server) readSession(r *http.Request) (portalSession, bool) {
	c, err := r.Cookie(sessionCookie)
	if err != nil {
		return portalSession{}, false
	}
	var sess portalSession
	if s.d.CookieCodec.Decode("portal-session-v1", c.Value, &sess) != nil || sess.Subject == "" || time.Now().Unix() > sess.ExpiresAt {
		return portalSession{}, false
	}
	return sess, true
}
func (s *Server) portalLogout(w http.ResponseWriter, r *http.Request) {
	sess, ok := s.readSession(r)
	if ok && !validCSRF(r, sess) {
		writeProblem(w, 403, "csrf", "request verification failed")
		return
	}
	http.SetCookie(w, &http.Cookie{Name: sessionCookie, Value: "", Path: s.publicPath("/portal"), MaxAge: -1, HttpOnly: true, Secure: s.d.Config.CookieSecure, SameSite: http.SameSiteLaxMode})
	http.Redirect(w, r, s.publicPath("/portal/login"), http.StatusSeeOther)
}
func (s *Server) portalProviders(w http.ResponseWriter, r *http.Request) {
	p := principal(r.Context())
	sess := r.Context().Value(contextKey("portal_session")).(portalSession)
	switch r.Method {
	case http.MethodGet:
		providers, err := s.d.Accounts.List(r.Context(), p.Subject)
		if err != nil {
			s.fail(w, r, err)
			return
		}
		s.render(w, "providers.html", map[string]any{"Providers": providers, "Session": sess, "Saved": r.URL.Query().Get("saved") != ""})
	case http.MethodPost:
		if !validCSRF(r, sess) {
			writeProblem(w, 403, "csrf", "request verification failed")
			return
		}
		if err := r.ParseForm(); err != nil {
			writeProblem(w, 400, "invalid_form", "form is invalid")
			return
		}
		secret := model.ProviderSecret{Endpoint: r.FormValue("endpoint"), Username: r.FormValue("username"), Password: r.FormValue("password")}
		_, err := s.d.Accounts.Create(r.Context(), p.Subject, r.FormValue("display_name"), r.FormValue("kind"), secret)
		if err != nil {
			s.render(w, "provider_form.html", map[string]any{"Session": sess, "Error": publicError(err), "Form": r.Form, "Title": "Add IPTV provider"})
			return
		}
		http.Redirect(w, r, s.publicPath("/portal/providers")+"?saved=1", http.StatusSeeOther)
	default:
		w.WriteHeader(405)
	}
}
func (s *Server) portalProviderItem(w http.ResponseWriter, r *http.Request) {
	tail := strings.TrimPrefix(r.URL.Path, "/portal/providers/")
	parts := strings.Split(strings.Trim(tail, "/"), "/")
	p := principal(r.Context())
	sess := r.Context().Value(contextKey("portal_session")).(portalSession)
	if len(parts) == 1 && parts[0] == "new" && r.Method == http.MethodGet {
		s.render(w, "provider_form.html", map[string]any{"Session": sess, "Title": "Add IPTV provider"})
		return
	}
	if len(parts) != 2 {
		http.NotFound(w, r)
		return
	}
	id, action := parts[0], parts[1]
	got, err := s.d.Accounts.Get(r.Context(), p.Subject, id)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	switch {
	case action == "edit" && r.Method == http.MethodGet:
		got.Secret.Password = ""
		s.render(w, "provider_form.html", map[string]any{"Session": sess, "Title": "Edit IPTV provider", "Provider": got})
	case action == "edit" && r.Method == http.MethodPost:
		if !validCSRF(r, sess) {
			writeProblem(w, 403, "csrf", "request verification failed")
			return
		}
		_ = r.ParseForm()
		rev, _ := strconv.ParseInt(r.FormValue("revision"), 10, 64)
		secret := model.ProviderSecret{Endpoint: r.FormValue("endpoint"), Username: r.FormValue("username"), Password: r.FormValue("password")}
		_, err := s.d.Accounts.Update(r.Context(), p.Subject, id, r.FormValue("display_name"), r.FormValue("kind"), secret, rev, true)
		if err != nil {
			s.render(w, "provider_form.html", map[string]any{"Session": sess, "Error": publicError(err), "Provider": got, "Title": "Edit IPTV provider"})
			return
		}
		http.Redirect(w, r, s.publicPath("/portal/providers")+"?saved=1", http.StatusSeeOther)
	case action == "delete" && r.Method == http.MethodPost:
		if !validCSRF(r, sess) {
			writeProblem(w, 403, "csrf", "request verification failed")
			return
		}
		_ = r.ParseForm()
		rev, _ := strconv.ParseInt(r.FormValue("revision"), 10, 64)
		if err = s.d.Accounts.Delete(r.Context(), p.Subject, id, rev); err != nil {
			s.fail(w, r, err)
			return
		}
		http.Redirect(w, r, s.publicPath("/portal/providers"), http.StatusSeeOther)
	default:
		w.WriteHeader(405)
	}
}
func (s *Server) portalGoogle(w http.ResponseWriter, r *http.Request) {
	http.Redirect(w, r, s.publicPath("/portal/login")+"?link_idp=google&return_to="+url.QueryEscape("/portal/providers"), http.StatusSeeOther)
}
func (s *Server) render(w http.ResponseWriter, name string, data any) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	if err := s.templates.ExecuteTemplate(w, name, data); err != nil {
		s.d.Logger.Error("template rendering failed", "error", err)
	}
}
func validCSRF(r *http.Request, s portalSession) bool {
	_ = r.ParseForm()
	return subtle.ConstantTimeCompare([]byte(r.FormValue("csrf")), []byte(s.CSRF)) == 1
}
func publicError(err error) string {
	switch {
	case errors.Is(err, service.ErrInvalid), errors.Is(err, service.ErrQuota), errors.Is(err, store.ErrConflict):
		return err.Error()
	default:
		return "The change could not be saved."
	}
}
func safeReturn(v string) string {
	if strings.HasPrefix(v, "/portal/") && !strings.HasPrefix(v, "//") {
		return v
	}
	return "/portal/providers"
}
func randomURL(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}
func setETag(w http.ResponseWriter, rev int64) { w.Header().Set("ETag", fmt.Sprintf(`"%d"`, rev)) }
func ifMatch(w http.ResponseWriter, r *http.Request) (int64, bool) {
	raw := strings.TrimSpace(strings.TrimPrefix(r.Header.Get("If-Match"), "W/"))
	raw = strings.Trim(raw, "\"")
	if raw == "" {
		writeProblem(w, 428, "precondition_required", "If-Match revision is required")
		return 0, false
	}
	n, err := strconv.ParseInt(raw, 10, 64)
	if err != nil || n < 1 {
		writeProblem(w, 400, "invalid_precondition", "If-Match must contain a provider revision")
		return 0, false
	}
	return n, true
}
func decodeJSON(w http.ResponseWriter, r *http.Request, dst any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		writeProblem(w, 400, "invalid_json", "request body is invalid")
		return false
	}
	if dec.Decode(&struct{}{}) != io.EOF {
		writeProblem(w, 400, "invalid_json", "request body must contain one JSON object")
		return false
	}
	return true
}
func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
func writeProblem(w http.ResponseWriter, status int, code, detail string) {
	writeJSON(w, status, map[string]any{"type": "about:blank", "title": http.StatusText(status), "status": status, "code": code, "detail": detail})
}
func (s *Server) security(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; form-action 'self'")
		if strings.HasPrefix(r.URL.Path, "/v1/") {
			allowed := s.cors(w, r)
			if r.Method == http.MethodOptions {
				if r.Header.Get("Origin") != "" && !allowed {
					writeProblem(w, http.StatusForbidden, "cors", "origin is not allowed")
					return
				}
				w.WriteHeader(http.StatusNoContent)
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}
func (s *Server) cors(w http.ResponseWriter, r *http.Request) bool {
	origin := r.Header.Get("Origin")
	for _, allowed := range s.d.Config.AllowedOrigins {
		if origin == allowed {
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Set("Vary", "Origin")
			w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type, Idempotency-Key, If-Match")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
			return true
		}
	}
	return false
}
func (s *Server) recoverer(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if v := recover(); v != nil {
				s.d.Logger.Error("panic recovered", "panic", v, "request_id", requestID(r.Context()))
				writeProblem(w, 500, "internal_error", "request could not be completed")
			}
		}()
		next.ServeHTTP(w, r)
	})
}
func (s *Server) requestID(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		id := r.Header.Get("X-Request-ID")
		if len(id) < 8 || len(id) > 128 {
			id = randomURL(12)
		}
		w.Header().Set("X-Request-ID", id)
		next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), contextKey("request_id"), id)))
	})
}
func requestID(ctx context.Context) string {
	v, _ := ctx.Value(contextKey("request_id")).(string)
	return v
}

func (s *Server) audit(r *http.Request, event, subject, providerID string, revision int64) {
	sum := sha256.Sum256([]byte(subject))
	s.d.Logger.Info("account audit",
		"event", event,
		"subject_ref", hex.EncodeToString(sum[:6]),
		"provider_id", providerID,
		"revision", revision,
		"request_id", requestID(r.Context()),
	)
}

type fixedWindowLimiter struct {
	mu      sync.Mutex
	limit   int
	window  time.Duration
	entries map[string]windowEntry
}
type windowEntry struct {
	start time.Time
	n     int
}

func newFixedWindowLimiter(limit int, window time.Duration) *fixedWindowLimiter {
	return &fixedWindowLimiter{limit: limit, window: window, entries: map[string]windowEntry{}}
}
func (l *fixedWindowLimiter) Allow(key string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	e := l.entries[key]
	if e.start.IsZero() || now.Sub(e.start) >= l.window {
		e = windowEntry{start: now}
	}
	e.n++
	l.entries[key] = e
	return e.n <= l.limit
}
func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err == nil {
		return host
	}
	return r.RemoteAddr
}

var _ = clientIP
