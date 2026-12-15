package webapp

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/skip2/go-qrcode"
	"golang.org/x/time/rate"
)

const deviceCookieName = "__Host-openiptv_device"
const maximumDeviceLogins = 256
const deviceLoginLifetime = 30 * time.Minute

type deviceLogin struct {
	mu                             sync.Mutex
	created                        time.Time
	csrf, returnTo, phase, message string
	expires, nextPoll              time.Time
	interval                       time.Duration
	auth                           deviceAuthorization
	session                        Session
	setupURL                       string
	consumed                       bool
}

type deviceLoginStore struct {
	mu      sync.Mutex
	entries map[string]*deviceLogin
	starts  *rate.Limiter
}

func (s *deviceLoginStore) create(returnTo string) (string, *deviceLogin, error) {
	id, err := randomToken(32)
	if err != nil {
		return "", nil, err
	}
	csrf, err := randomToken(24)
	if err != nil {
		return "", nil, err
	}
	now := time.Now()
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.entries == nil {
		s.entries = make(map[string]*deviceLogin)
	}
	if s.starts == nil {
		s.starts = rate.NewLimiter(rate.Every(2*time.Second), 10)
	}
	if !s.starts.Allow() {
		return "", nil, errors.New("device login rate exceeded")
	}
	for key, entry := range s.entries {
		if !entry.created.Add(deviceLoginLifetime).After(now) {
			delete(s.entries, key)
		}
	}
	if len(s.entries) >= maximumDeviceLogins {
		return "", nil, errors.New("device login capacity reached")
	}
	entry := &deviceLogin{created: now, csrf: csrf, returnTo: returnTo, phase: "starting",
		expires: now.Add(10 * time.Minute), interval: 5 * time.Second}
	s.entries[id] = entry
	return id, entry, nil
}

func (s *Server) deviceEntry(r *http.Request) (string, *deviceLogin) {
	cookie, err := r.Cookie(deviceCookieName)
	if err != nil {
		return "", nil
	}
	var id string
	if s.oidc.codec.open(cookie.Value, "device-login:v1", &id) != nil || len(id) != 43 {
		return "", nil
	}
	s.deviceLogins.mu.Lock()
	defer s.deviceLogins.mu.Unlock()
	entry := s.deviceLogins.entries[id]
	if entry != nil && !entry.created.Add(deviceLoginLifetime).After(time.Now()) {
		delete(s.deviceLogins.entries, id)
		return "", nil
	}
	return id, entry
}

func (s *Server) forgetDevice(id string) {
	s.deviceLogins.mu.Lock()
	delete(s.deviceLogins.entries, id)
	s.deviceLogins.mu.Unlock()
}

func clearDeviceCookie(w http.ResponseWriter, secure bool) {
	http.SetCookie(w, &http.Cookie{Name: deviceCookieName, Path: "/", MaxAge: -1,
		HttpOnly: true, Secure: secure, SameSite: http.SameSiteLaxMode})
}

// Only a browser-bound cookie can poll or receive the resulting session. The QR
// contains Keycloak's short-lived user approval URL, never this capability.
type DeviceSignInView struct {
	Phase           string `json:"phase"`
	Title           string `json:"title"`
	Message         string `json:"message"`
	UserCode        string `json:"userCode,omitempty"`
	VerificationURI string `json:"verificationURI,omitempty"`
	QR              string `json:"qr,omitempty"`
	ExpiresAt       int64  `json:"expiresAt"`
	RetryAfter      int64  `json:"retryAfter"`
	Redirect        string `json:"redirect,omitempty"`
	CSRF            string `json:"-"`
	ReturnTo        string `json:"-"`
}

func (d *deviceLogin) view() DeviceSignInView {
	phase := d.phase
	if d.consumed || !d.expires.After(time.Now()) {
		phase = "expired"
	}
	v := DeviceSignInView{Phase: phase, CSRF: d.csrf, ReturnTo: d.returnTo,
		ExpiresAt: d.expires.Unix(), RetryAfter: max(1, int64(time.Until(d.nextPoll).Seconds())+1)}
	switch phase {
	case "starting":
		v.Title, v.Message = "Getting your sign-in code", "Keep this screen open."
	case "pending":
		v.Title, v.Message = "Scan to sign in", "Use your phone camera, sign in, and approve the code shown here. This screen will continue automatically."
		v.UserCode, v.VerificationURI, v.QR = d.auth.UserCode, d.auth.VerificationURI, "/auth/device/qr?step=signin"
	case "provider":
		v.Title, v.Message = "Finish setup on your phone", "You're signed in. Continue to provider setup on your phone and add your IPTV service. This screen will open your library when it's ready."
		if d.setupURL != "" {
			v.QR, v.VerificationURI = "/auth/device/qr?step=provider", d.setupURL
		}
	case "denied":
		v.Title, v.Message = "Sign-in was declined", "Get a new code when you're ready to try again."
	case "failed":
		v.Title, v.Message = "Sign-in couldn't be completed", "Get a new code or use browser sign-in."
	default:
		v.Phase, v.Title, v.Message = "expired", "This code has expired", "Get a new code to continue on your phone."
	}
	if d.message != "" && (phase == "pending" || phase == "provider" || phase == "starting") {
		v.Message = d.message
	}
	return v
}

func (s *Server) deviceSignIn(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if s.config.Demo || s.config.CatalogPreview {
		s.redirect(w, r, "/")
		return
	}
	session, err := s.currentSession(r)
	if err != nil {
		http.Error(w, "Sign-in is temporarily unavailable.", http.StatusServiceUnavailable)
		return
	}
	returnTo := r.URL.Query().Get("return_to")
	if !safeReturnTo(returnTo) || strings.HasPrefix(returnTo, "/auth/") {
		returnTo = "/"
	}
	if session != nil {
		if id, existing := s.deviceEntry(r); existing != nil {
			s.forgetDevice(id)
		}
		http.SetCookie(w, &http.Cookie{Name: deviceCookieName, Value: "", Path: "/", MaxAge: -1,
			HttpOnly: true, Secure: s.config.CookieSecure, SameSite: http.SameSiteLaxMode})
		s.redirect(w, r, returnTo)
		return
	}
	_, entry := s.deviceEntry(r)
	if entry == nil {
		id, created, err := s.deviceLogins.create(returnTo)
		if err != nil {
			http.Error(w, "Sign-in is busy. Try again shortly.", http.StatusServiceUnavailable)
			return
		}
		sealed, err := s.oidc.codec.seal(id, "device-login:v1")
		if err != nil {
			s.forgetDevice(id)
			http.Error(w, "Sign-in could not start.", http.StatusServiceUnavailable)
			return
		}
		http.SetCookie(w, &http.Cookie{Name: deviceCookieName, Value: sealed, Path: "/", MaxAge: int(deviceLoginLifetime.Seconds()),
			HttpOnly: true, Secure: s.config.CookieSecure, SameSite: http.SameSiteLaxMode})
		entry = created
	}
	entry.mu.Lock()
	view := entry.view()
	entry.mu.Unlock()
	data := s.pageData(r, nil, "", "Sign in with your phone", "Scan the code to connect this screen to OpenIPTV.")
	data.Device = &view
	s.render(w, r, "device", data)
}

func (s *Server) deviceMutation(w http.ResponseWriter, r *http.Request) (string, *deviceLogin, bool) {
	w.Header().Set("Cache-Control", "no-store")
	r.Body = http.MaxBytesReader(w, r.Body, 4096)
	if r.ParseForm() != nil || !samePublicOrigin(r.Header.Get("Origin"), s.config.PublicURL) {
		http.Error(w, "Invalid sign-in request.", http.StatusForbidden)
		return "", nil, false
	}
	id, entry := s.deviceEntry(r)
	if entry == nil {
		http.Error(w, "This sign-in has expired.", http.StatusGone)
		return "", nil, false
	}
	token := r.PostForm.Get("csrf")
	if subtle.ConstantTimeCompare([]byte(token), []byte(entry.csrf)) != 1 {
		http.Error(w, "Reload the sign-in page.", http.StatusForbidden)
		return "", nil, false
	}
	return id, entry, true
}

func (s *Server) devicePoll(w http.ResponseWriter, r *http.Request) {
	id, entry, ok := s.deviceMutation(w, r)
	if !ok {
		return
	}
	entry.mu.Lock()
	defer entry.mu.Unlock()
	if !entry.consumed && entry.expires.After(time.Now()) && !entry.nextPoll.After(time.Now()) {
		entry.message = ""
		switch entry.phase {
		case "starting":
			auth, err := s.oidc.startDevice(r.Context())
			if err != nil {
				// Starting once per attempt bounds unauthenticated upstream work.
				entry.phase = "failed"
			} else {
				entry.auth, entry.phase = auth, "pending"
				entry.interval = time.Duration(auth.Interval) * time.Second
				entry.expires = time.Now().Add(time.Duration(auth.ExpiresIn) * time.Second)
			}
		case "pending":
			session, err := s.oidc.pollDevice(r.Context(), entry.auth)
			if err != nil {
				entry.phase, entry.interval = devicePollFailure(err, entry.interval)
				var failure *deviceEndpointError
				if entry.phase == "pending" && (!errors.As(err, &failure) || failure.code != "authorization_pending") {
					entry.message = "Still waiting for approval. We'll check again shortly."
				}
			} else {
				entry.session, entry.phase = session, "provider"
				entry.auth = deviceAuthorization{}
				entry.interval = 5 * time.Second
				entry.expires = minTime(time.Now().Add(20*time.Minute), entry.created.Add(deviceLoginLifetime))
			}
		}
		if entry.phase == "provider" {
			if entry.session.TokenExpiresAt.Before(time.Now().Add(45 * time.Second)) {
				refreshed, err := s.oidc.Refresh(r.Context(), entry.session)
				if err != nil {
					var failure *deviceEndpointError
					if errors.As(err, &failure) && failure.status < 500 && failure.status != 429 {
						entry.phase = "failed"
					}
					entry.message = "Reconnecting to your account. Keep this screen open."
					entry.nextPoll = time.Now().Add(entry.interval)
					s.devicePollResponse(w, r, entry.view())
					return
				}
				entry.session = refreshed
			}
			bootstrap, err := s.api.Bootstrap(r.Context(), entry.session.AccessToken)
			if err != nil {
				entry.message = "We couldn't check provider setup. Keep this screen open; we'll try again."
			} else if len(bootstrap.Providers) == 0 {
				if validSetupURL(bootstrap.ProviderSetupURL) {
					entry.setupURL = bootstrap.ProviderSetupURL
				}
			} else if entry.expires.After(time.Now()) {
				if err := s.sessions.Create(r.Context(), entry.session); err != nil {
					entry.message = "Your account is ready. Reconnecting to this screen…"
				} else {
					setSessionCookie(w, entry.session.ID, entry.session.ExpiresAt, s.config.CookieSecure, s.config.SessionKey)
					clearDeviceCookie(w, s.config.CookieSecure)
					entry.consumed = true
					entry.session = Session{}
					s.forgetDevice(id)
					s.devicePollResponse(w, r, DeviceSignInView{Phase: "ready", Redirect: entry.returnTo})
					return
				}
			}
		}
		entry.nextPoll = time.Now().Add(entry.interval)
	}
	s.devicePollResponse(w, r, entry.view())
}

func (s *Server) devicePollResponse(w http.ResponseWriter, r *http.Request, view DeviceSignInView) {
	if strings.Contains(r.Header.Get("Accept"), "application/json") {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(view)
	} else if view.Redirect != "" {
		s.redirect(w, r, view.Redirect)
	} else {
		s.redirect(w, r, "/auth/device")
	}
}

func (s *Server) deviceRestart(w http.ResponseWriter, r *http.Request) { s.endDevice(w, r, true) }
func (s *Server) deviceCancel(w http.ResponseWriter, r *http.Request)  { s.endDevice(w, r, false) }
func (s *Server) endDevice(w http.ResponseWriter, r *http.Request, restart bool) {
	id, entry, ok := s.deviceMutation(w, r)
	if !ok {
		return
	}
	entry.mu.Lock()
	entry.consumed = true
	entry.session, entry.auth = Session{}, deviceAuthorization{}
	returnTo := entry.returnTo
	entry.mu.Unlock()
	s.forgetDevice(id)
	clearDeviceCookie(w, s.config.CookieSecure)
	destination := "/"
	if restart {
		destination = "/auth/device?return_to=" + url.QueryEscape(returnTo)
	} else if isSamsungTV(r.UserAgent()) {
		destination = "/?sign_in=manual"
	}
	s.redirect(w, r, destination)
}

func (s *Server) deviceQR(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	_, entry := s.deviceEntry(r)
	if entry == nil {
		http.NotFound(w, r)
		return
	}
	entry.mu.Lock()
	defer entry.mu.Unlock()
	if entry.consumed || !entry.expires.After(time.Now()) {
		http.NotFound(w, r)
		return
	}
	value := ""
	if entry.phase == "pending" {
		value = entry.auth.VerificationComplete
	}
	if entry.phase == "provider" {
		value = entry.setupURL
	}
	if value == "" {
		http.NotFound(w, r)
		return
	}
	png, err := qrcode.Encode(value, qrcode.Medium, 384)
	if err != nil {
		http.Error(w, "QR unavailable. Use the address and code.", http.StatusServiceUnavailable)
		return
	}
	w.Header().Set("Content-Type", "image/png")
	_, _ = w.Write(png)
}

func validSetupURL(raw string) bool {
	u, err := url.Parse(raw)
	return err == nil && u.Scheme == "https" && u.Host != "" && u.User == nil && u.Fragment == "" && len(raw) <= 2048
}
func isSamsungTV(ua string) bool {
	ua = strings.ToLower(ua)
	return strings.Contains(ua, "smart-tv") || strings.Contains(ua, "smarttv") || strings.Contains(ua, "tizen")
}
func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}
