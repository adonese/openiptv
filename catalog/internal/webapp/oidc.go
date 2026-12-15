package webapp

import (
	"context"
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

type loginState struct {
	State     string `json:"state"`
	Nonce     string `json:"nonce"`
	Verifier  string `json:"verifier"`
	ReturnTo  string `json:"return_to"`
	ExpiresAt int64  `json:"expires_at"`
}

type tokenResponse struct {
	AccessToken  string `json:"access_token"`
	RefreshToken string `json:"refresh_token"`
	IDToken      string `json:"id_token"`
	ExpiresIn    int64  `json:"expires_in"`
}

type oidcClaims struct {
	Issuer          string      `json:"iss"`
	Subject         string      `json:"sub"`
	Audience        audience    `json:"aud"`
	AuthorizedParty string      `json:"azp"`
	ExpiresAt       json.Number `json:"exp"`
	NotBefore       json.Number `json:"nbf"`
	Nonce           string      `json:"nonce"`
	Name            string      `json:"name"`
	Email           string      `json:"email"`
}

type audience []string

func (a *audience) UnmarshalJSON(data []byte) error {
	var one string
	if json.Unmarshal(data, &one) == nil {
		if one == "" {
			return errors.New("empty audience")
		}
		*a = []string{one}
		return nil
	}
	var many []string
	if err := json.Unmarshal(data, &many); err != nil || len(many) == 0 {
		return errors.New("invalid audience")
	}
	*a = many
	return nil
}

type OIDCClient struct {
	config   Config
	http     *http.Client
	codec    *opaqueCodec
	verifier *jwtVerifier
}

func NewOIDCClient(config Config) (*OIDCClient, error) {
	codec, err := newOpaqueCodec(config.SessionKey)
	if err != nil {
		return nil, err
	}
	httpClient := &http.Client{Timeout: 8 * time.Second, Transport: &http.Transport{
		ForceAttemptHTTP2: true, MaxIdleConns: 16, MaxIdleConnsPerHost: 8,
		IdleConnTimeout: 90 * time.Second, TLSHandshakeTimeout: 4 * time.Second,
		ResponseHeaderTimeout: 5 * time.Second,
	}}
	httpClient.CheckRedirect = func(_ *http.Request, _ []*http.Request) error { return http.ErrUseLastResponse }
	return &OIDCClient{
		config: config, http: httpClient, codec: codec,
		verifier: &jwtVerifier{
			issuer: config.OIDCIssuer, audience: config.OIDCClientID,
			jwksURL: config.OIDCJWKSURL, http: httpClient, now: time.Now,
			keys: make(map[string]*rsa.PublicKey), cacheTTL: 10 * time.Minute,
		},
	}, nil
}

func (o *OIDCClient) Start(w http.ResponseWriter, returnTo string) (string, error) {
	if !safeReturnTo(returnTo) {
		returnTo = "/"
	}
	state, err := randomToken(24)
	if err != nil {
		return "", err
	}
	nonce, err := randomToken(24)
	if err != nil {
		return "", err
	}
	verifier, err := randomToken(48)
	if err != nil {
		return "", err
	}
	value := loginState{State: state, Nonce: nonce, Verifier: verifier, ReturnTo: returnTo, ExpiresAt: time.Now().Add(10 * time.Minute).Unix()}
	sealed, err := o.codec.seal(value, "oidc-login:v1")
	if err != nil {
		return "", err
	}
	http.SetCookie(w, &http.Cookie{
		Name: loginCookieName, Value: sealed, Path: "/", MaxAge: 600,
		HttpOnly: true, Secure: o.config.CookieSecure, SameSite: http.SameSiteLaxMode,
	})
	challenge := sha256.Sum256([]byte(verifier))
	query := url.Values{
		"client_id": {o.config.OIDCClientID}, "response_type": {"code"},
		"scope": {"openid profile email offline_access"}, "redirect_uri": {o.config.OIDCRedirectURL},
		"state": {state}, "nonce": {nonce}, "code_challenge_method": {"S256"},
		"code_challenge": {base64.RawURLEncoding.EncodeToString(challenge[:])},
	}
	return o.config.OIDCAuthorizeURL + "?" + query.Encode(), nil
}

func (o *OIDCClient) Callback(ctx context.Context, r *http.Request) (Session, string, error) {
	cookie, err := r.Cookie(loginCookieName)
	if err != nil {
		return Session{}, "", errors.New("login state cookie is missing")
	}
	var state loginState
	if err := o.codec.open(cookie.Value, "oidc-login:v1", &state); err != nil || state.ExpiresAt <= time.Now().Unix() {
		return Session{}, "", errors.New("login state is invalid or expired")
	}
	if subtle.ConstantTimeCompare([]byte(state.State), []byte(r.URL.Query().Get("state"))) != 1 {
		return Session{}, "", errors.New("login state mismatch")
	}
	code := strings.TrimSpace(r.URL.Query().Get("code"))
	if code == "" || len(code) > 8<<10 {
		return Session{}, "", errors.New("authorization code is missing")
	}
	tokens, err := o.exchange(ctx, url.Values{
		"grant_type": {"authorization_code"}, "code": {code},
		"redirect_uri": {o.config.OIDCRedirectURL}, "code_verifier": {state.Verifier},
	})
	if err != nil {
		return Session{}, "", err
	}
	claims, err := o.verifier.Verify(ctx, tokens.IDToken, state.Nonce)
	if err != nil {
		return Session{}, "", fmt.Errorf("verify ID token: %w", err)
	}
	session, err := o.sessionFromTokens(tokens, claims)
	return session, state.ReturnTo, err
}

func (o *OIDCClient) sessionFromTokens(tokens tokenResponse, claims oidcClaims) (Session, error) {
	if tokens.ExpiresIn <= 0 || tokens.ExpiresIn > 86400 || len(tokens.RefreshToken) > 32<<10 {
		return Session{}, errors.New("invalid token lifetime or refresh token")
	}
	id, err := randomToken(32)
	if err != nil {
		return Session{}, err
	}
	csrf, err := randomToken(24)
	if err != nil {
		return Session{}, err
	}
	if claims.Name == "" {
		claims.Name = "OpenIPTV viewer"
	}
	expires := time.Now().Add(o.config.SessionLifetime)
	return Session{
		ID: id, Subject: claims.Subject, Name: claims.Name, Email: claims.Email,
		AccessToken: tokens.AccessToken, RefreshToken: tokens.RefreshToken,
		TokenExpiresAt: time.Now().Add(time.Duration(tokens.ExpiresIn) * time.Second),
		CSRF:           csrf, ExpiresAt: expires,
	}, nil
}

func (o *OIDCClient) Refresh(ctx context.Context, session Session) (Session, error) {
	if session.RefreshToken == "" {
		return Session{}, errors.New("session has no refresh token")
	}
	tokens, err := o.exchange(ctx, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {session.RefreshToken}})
	if err != nil {
		return Session{}, err
	}
	session.AccessToken = tokens.AccessToken
	if tokens.ExpiresIn <= 0 {
		tokens.ExpiresIn = 60
	}
	session.TokenExpiresAt = time.Now().Add(time.Duration(tokens.ExpiresIn) * time.Second)
	if tokens.RefreshToken != "" {
		session.RefreshToken = tokens.RefreshToken
	}
	return session, nil
}

func (o *OIDCClient) exchange(ctx context.Context, values url.Values) (tokenResponse, error) {
	values.Set("client_id", o.config.OIDCClientID)
	values.Set("client_secret", o.config.OIDCClientSecret)
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, o.config.OIDCTokenURL, strings.NewReader(values.Encode()))
	if err != nil {
		return tokenResponse{}, err
	}
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("Accept", "application/json")
	response, err := o.http.Do(request)
	if err != nil {
		return tokenResponse{}, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		var failure struct {
			Code string `json:"error"`
		}
		_ = json.NewDecoder(io.LimitReader(response.Body, 64<<10)).Decode(&failure)
		return tokenResponse{}, &deviceEndpointError{status: response.StatusCode, code: failure.Code}
	}
	var tokens tokenResponse
	decoder := json.NewDecoder(io.LimitReader(response.Body, 256<<10))
	if err := decoder.Decode(&tokens); err != nil {
		return tokenResponse{}, errors.New("invalid OIDC token response")
	}
	if tokens.AccessToken == "" || len(tokens.AccessToken) > 32<<10 {
		return tokenResponse{}, errors.New("OIDC token response has no usable access token")
	}
	return tokens, nil
}

func clearLoginCookie(w http.ResponseWriter, secure bool) {
	http.SetCookie(w, &http.Cookie{Name: loginCookieName, Path: "/", MaxAge: -1, HttpOnly: true, Secure: secure, SameSite: http.SameSiteLaxMode})
}

func safeReturnTo(value string) bool {
	if !strings.HasPrefix(value, "/") || strings.HasPrefix(value, "//") || strings.ContainsAny(value, "\\\r\n\x00") {
		return false
	}
	parsed, err := url.Parse(value)
	return err == nil && parsed.Scheme == "" && parsed.Host == "" && parsed.User == nil && !parsed.IsAbs()
}

type jwtVerifier struct {
	issuer, audience, jwksURL string
	http                      *http.Client
	now                       func() time.Time
	cacheTTL                  time.Duration
	mu                        sync.RWMutex
	refreshMu                 sync.Mutex
	keys                      map[string]*rsa.PublicKey
	fetchedAt                 time.Time
	lastForcedRefresh         time.Time
}

func (v *jwtVerifier) Verify(ctx context.Context, raw, nonce string) (oidcClaims, error) {
	var claims oidcClaims
	if raw == "" || len(raw) > 32<<10 {
		return claims, errors.New("missing or oversized JWT")
	}
	parts := strings.Split(raw, ".")
	if len(parts) != 3 {
		return claims, errors.New("malformed JWT")
	}
	var header struct {
		Algorithm string `json:"alg"`
		KeyID     string `json:"kid"`
	}
	if err := decodeJWTPart(parts[0], &header); err != nil || header.Algorithm != "RS256" || header.KeyID == "" || len(header.KeyID) > 256 {
		return claims, errors.New("unsupported JWT header")
	}
	key, err := v.key(ctx, header.KeyID)
	if err != nil {
		return claims, err
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return claims, errors.New("malformed JWT signature")
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if err := rsa.VerifyPKCS1v15(key, crypto.SHA256, digest[:], signature); err != nil {
		return claims, errors.New("JWT signature verification failed")
	}
	if err := decodeJWTPart(parts[1], &claims); err != nil {
		return claims, errors.New("malformed JWT claims")
	}
	now := v.now()
	expires, err := numberDate(claims.ExpiresAt)
	if err != nil || !now.Before(expires.Add(time.Minute)) {
		return claims, errors.New("JWT is expired")
	}
	if claims.NotBefore != "" {
		notBefore, err := numberDate(claims.NotBefore)
		if err != nil || now.Add(time.Minute).Before(notBefore) {
			return claims, errors.New("JWT is not active")
		}
	}
	if claims.Issuer != v.issuer || claims.Subject == "" || len(claims.Subject) > 512 || !containsString(claims.Audience, v.audience) {
		return claims, errors.New("JWT identity claims mismatch")
	}
	if claims.AuthorizedParty != "" && claims.AuthorizedParty != v.audience {
		return claims, errors.New("JWT authorized party mismatch")
	}
	if len(claims.Audience) > 1 && claims.AuthorizedParty == "" {
		return claims, errors.New("JWT authorized party mismatch")
	}
	if nonce == "" || subtle.ConstantTimeCompare([]byte(claims.Nonce), []byte(nonce)) != 1 {
		return claims, errors.New("JWT nonce mismatch")
	}
	return claims, nil
}

func (v *jwtVerifier) key(ctx context.Context, keyID string) (*rsa.PublicKey, error) {
	v.mu.RLock()
	key := v.keys[keyID]
	now := v.now()
	fresh := !v.fetchedAt.After(now) && now.Sub(v.fetchedAt) < v.cacheTTL
	v.mu.RUnlock()
	if key != nil && fresh {
		return key, nil
	}
	if err := v.refresh(ctx, key == nil && fresh); err != nil {
		return nil, err
	}
	v.mu.RLock()
	key = v.keys[keyID]
	v.mu.RUnlock()
	if key == nil {
		return nil, errors.New("JWT signing key not found")
	}
	return key, nil
}

func (v *jwtVerifier) refresh(ctx context.Context, force bool) error {
	v.refreshMu.Lock()
	defer v.refreshMu.Unlock()
	v.mu.RLock()
	now := v.now()
	fresh := !v.fetchedAt.After(now) && now.Sub(v.fetchedAt) < v.cacheTTL
	forcedTooRecently := force && !v.lastForcedRefresh.IsZero() && now.Sub(v.lastForcedRefresh) < 30*time.Second
	v.mu.RUnlock()
	if (!force && fresh) || forcedTooRecently {
		return nil
	}
	if force {
		v.mu.Lock()
		v.lastForcedRefresh = now
		v.mu.Unlock()
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, v.jwksURL, nil)
	if err != nil {
		return err
	}
	response, err := v.http.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("JWKS endpoint returned %d", response.StatusCode)
	}
	var set struct {
		Keys []struct {
			Kty string `json:"kty"`
			Kid string `json:"kid"`
			Use string `json:"use"`
			Alg string `json:"alg"`
			N   string `json:"n"`
			E   string `json:"e"`
		} `json:"keys"`
	}
	decoder := json.NewDecoder(io.LimitReader(response.Body, 1<<20))
	if err := decoder.Decode(&set); err != nil {
		return errors.New("invalid JWKS response")
	}
	keys := make(map[string]*rsa.PublicKey)
	for _, item := range set.Keys {
		if item.Kty != "RSA" || item.Kid == "" || (item.Use != "" && item.Use != "sig") || (item.Alg != "" && item.Alg != "RS256") {
			continue
		}
		n, err := base64.RawURLEncoding.DecodeString(item.N)
		if err != nil || len(n) < 256 {
			continue
		}
		eBytes, err := base64.RawURLEncoding.DecodeString(item.E)
		if err != nil || len(eBytes) == 0 || len(eBytes) > 4 {
			continue
		}
		e := 0
		for _, value := range eBytes {
			e = e<<8 | int(value)
		}
		if e < 3 || e%2 == 0 {
			continue
		}
		keys[item.Kid] = &rsa.PublicKey{N: new(big.Int).SetBytes(n), E: e}
	}
	if len(keys) == 0 {
		return errors.New("JWKS has no usable signing keys")
	}
	v.mu.Lock()
	v.keys, v.fetchedAt = keys, v.now()
	v.mu.Unlock()
	return nil
}

func decodeJWTPart(raw string, destination any) error {
	decoded, err := base64.RawURLEncoding.DecodeString(raw)
	if err != nil {
		return err
	}
	decoder := json.NewDecoder(strings.NewReader(string(decoded)))
	decoder.UseNumber()
	return decoder.Decode(destination)
}

func numberDate(value json.Number) (time.Time, error) {
	seconds, err := strconv.ParseInt(string(value), 10, 64)
	if err != nil || seconds <= 0 {
		return time.Time{}, errors.New("invalid numeric date")
	}
	return time.Unix(seconds, 0), nil
}

func containsString(values []string, wanted string) bool {
	for _, value := range values {
		if value == wanted {
			return true
		}
	}
	return false
}
