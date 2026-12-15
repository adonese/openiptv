package webapp

import (
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"strings"
	"sync"
	"testing"
	"time"
)

type deviceFixture struct {
	mu        sync.Mutex
	issuer    *httptest.Server
	server    *Server
	key       *rsa.PrivateKey
	codes     map[string]url.Values
	approved  map[string]bool
	denied    map[string]bool
	providers bool
	polls     int
}

func newDeviceFixture(t *testing.T) *deviceFixture {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	f := &deviceFixture{key: key, codes: map[string]url.Values{}, approved: map[string]bool{}, denied: map[string]bool{}}
	f.issuer = httptest.NewServer(http.HandlerFunc(f.handle))
	t.Cleanup(f.issuer.Close)
	f.server = newDemoTestServer(t)
	f.server.config.Demo = false
	f.server.config.CookieSecure = true
	f.server.config.PublicURL = "https://watch.example.test"
	f.server.oidc.config.OIDCIssuer = f.issuer.URL + "/realms/openiptv"
	f.server.oidc.config.OIDCClientID = "openiptv-web"
	f.server.oidc.config.OIDCClientSecret = "synthetic-client-secret"
	f.server.oidc.config.OIDCTokenURL = f.issuer.URL + "/token"
	f.server.oidc.verifier.issuer = f.issuer.URL + "/realms/openiptv"
	f.server.oidc.verifier.audience = "openiptv-web"
	f.server.oidc.verifier.keys = map[string]*rsa.PublicKey{"device-test": &key.PublicKey}
	f.server.oidc.verifier.fetchedAt = time.Now()
	f.server.api.accountBase = f.issuer.URL
	f.server.api.catalogBase = f.issuer.URL
	return f
}

func (f *deviceFixture) token(nonce string) string {
	header, _ := json.Marshal(map[string]string{"alg": "RS256", "kid": "device-test"})
	claims, _ := json.Marshal(map[string]any{"iss": f.issuer.URL + "/realms/openiptv", "aud": "openiptv-web", "azp": "openiptv-web",
		"sub": "synthetic-viewer", "name": "QR Test Viewer", "nonce": nonce, "exp": time.Now().Add(time.Hour).Unix()})
	input := base64.RawURLEncoding.EncodeToString(header) + "." + base64.RawURLEncoding.EncodeToString(claims)
	digest := sha256.Sum256([]byte(input))
	signature, _ := rsa.SignPKCS1v15(rand.Reader, f.key, crypto.SHA256, digest[:])
	return input + "." + base64.RawURLEncoding.EncodeToString(signature)
}

func (f *deviceFixture) handle(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	_ = r.ParseForm()
	w.Header().Set("Content-Type", "application/json")
	switch r.URL.Path {
	case "/realms/openiptv/protocol/openid-connect/auth/device":
		code := fmt.Sprintf("TEST-%04d", len(f.codes)+1)
		f.codes[code] = r.PostForm
		_ = json.NewEncoder(w).Encode(map[string]any{"device_code": "private-" + code, "user_code": code,
			"verification_uri":          f.issuer.URL + "/realms/openiptv/device",
			"verification_uri_complete": f.issuer.URL + "/realms/openiptv/device?user_code=" + code, "expires_in": 600, "interval": 1})
	case "/token":
		f.polls++
		code := strings.TrimPrefix(r.Form.Get("device_code"), "private-")
		request := f.codes[code]
		challenge := sha256.Sum256([]byte(r.PostForm.Get("code_verifier")))
		failure := "authorization_pending"
		if f.denied[code] {
			failure = "access_denied"
		}
		if request == nil || r.PostForm.Get("client_secret") != "synthetic-client-secret" ||
			r.PostForm.Get("grant_type") != deviceGrantType || base64.RawURLEncoding.EncodeToString(challenge[:]) != request.Get("code_challenge") {
			failure = "invalid_grant"
		}
		if failure == "authorization_pending" && f.approved[code] {
			_ = json.NewEncoder(w).Encode(tokenResponse{AccessToken: "private-access-token", RefreshToken: "private-refresh-token", IDToken: f.token(request.Get("nonce")), ExpiresIn: 3600})
		} else {
			w.WriteHeader(400)
			_ = json.NewEncoder(w).Encode(map[string]string{"error": failure})
		}
	case "/v1/bootstrap":
		if r.Header.Get("Authorization") != "Bearer private-access-token" {
			http.Error(w, "bad token", 401)
			return
		}
		providers := []Provider{}
		if f.providers {
			providers = append(providers, Provider{ID: "synthetic-provider"})
		}
		_ = json.NewEncoder(w).Encode(BootstrapResponse{Providers: providers, ProviderSetupURL: "https://catalog.example.invalid/account/portal/providers?source=device"})
	case "/realms/openiptv/device":
		w.Header().Set("Content-Type", "text/html")
		code := r.Form.Get("user_code")
		if f.codes[code] == nil {
			http.Error(w, "expired", 400)
			return
		}
		_, _ = fmt.Fprintf(w, `<h1>Confirm this screen</h1><p>%s</p><form method="post" action="/approve"><input type="hidden" name="code" value="%s"><button>Approve</button></form><form method="post" action="/deny"><input type="hidden" name="code" value="%s"><button>Deny</button></form>`, code, code, code)
	case "/approve", "/deny":
		code := r.PostForm.Get("code")
		if f.codes[code] == nil {
			http.Error(w, "expired", 400)
			return
		}
		if r.URL.Path == "/deny" {
			f.denied[code] = true
		} else {
			f.approved[code] = true
		}
		location := "/realms/openiptv/device/status"
		if r.URL.Path == "/deny" {
			location += "?error=access_denied"
		}
		http.Redirect(w, r, location, 303)
	case "/realms/openiptv/device/status":
		w.Header().Set("Content-Type", "text/html")
		_, _ = io.WriteString(w, `<div id="kc-info-message">Device Login Successful</div><script>window.OPENIPTV_ACCOUNT_PUBLIC_URL="https://catalog.example.invalid/account";</script><script src="/device-setup.js"></script>`)
	case "/device-setup.js":
		body, err := os.ReadFile("../../deploy/identity/keycloak/themes/openiptv/login/resources/js/device-setup-v1.js")
		if err != nil {
			http.Error(w, "script missing", 500)
			return
		}
		w.Header().Set("Content-Type", "text/javascript")
		_, _ = w.Write(body)
	case "/setup":
		w.Header().Set("Content-Type", "text/html")
		_, _ = io.WriteString(w, `<h1>Add your IPTV provider</h1><form method="post" action="/save"><button>Save provider</button></form>`)
	case "/save":
		f.providers = true
		w.Header().Set("Content-Type", "text/html")
		_, _ = io.WriteString(w, `<h1>Saved. Your TV will continue automatically.</h1>`)
	default:
		http.NotFound(w, r)
	}
}

func (f *deviceFixture) open(t *testing.T) (*http.Cookie, *deviceLogin) {
	t.Helper()
	r := httptest.NewRequest("GET", "https://watch.example.test/auth/device?return_to=%2Flive%3Fq%3Dnews", nil)
	w := httptest.NewRecorder()
	f.server.Handler().ServeHTTP(w, r)
	if w.Code != 200 {
		t.Fatalf("open status %d", w.Code)
	}
	for _, cookie := range w.Result().Cookies() {
		if cookie.Name != deviceCookieName {
			continue
		}
		if !cookie.HttpOnly || !cookie.Secure || cookie.SameSite != http.SameSiteLaxMode || cookie.Path != "/" {
			t.Fatal("insecure device cookie")
		}
		r.AddCookie(cookie)
		_, entry := f.server.deviceEntry(r)
		if entry == nil {
			t.Fatal("missing device attempt")
		}
		return cookie, entry
	}
	t.Fatal("missing device cookie")
	return nil, nil
}

func (f *deviceFixture) poll(t *testing.T, cookie *http.Cookie, entry *deviceLogin, advance bool) (*httptest.ResponseRecorder, DeviceSignInView) {
	t.Helper()
	if advance {
		entry.mu.Lock()
		entry.nextPoll = time.Time{}
		entry.mu.Unlock()
	}
	r := httptest.NewRequest("POST", "https://watch.example.test/auth/device/poll", strings.NewReader(url.Values{"csrf": {entry.csrf}}.Encode()))
	r.Header.Set("Origin", "https://watch.example.test")
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	r.Header.Set("Accept", "application/json")
	r.AddCookie(cookie)
	w := httptest.NewRecorder()
	f.server.Handler().ServeHTTP(w, r)
	var view DeviceSignInView
	if w.Code == 200 {
		if err := json.Unmarshal(w.Body.Bytes(), &view); err != nil {
			t.Fatal(err)
		}
		for _, secret := range []string{"private-", "synthetic-client-secret", entry.auth.verifier, entry.auth.nonce} {
			if secret != "" && strings.Contains(w.Body.String(), secret) {
				t.Fatal("private authorization state leaked")
			}
		}
	}
	return w, view
}

func TestDeviceJourneyWaitsForProviderAndConsumesOnce(t *testing.T) {
	f := newDeviceFixture(t)
	cookie, entry := f.open(t)
	_, view := f.poll(t, cookie, entry, false)
	if view.Phase != "pending" || view.UserCode == "" {
		t.Fatal("missing QR approval stage")
	}
	f.mu.Lock()
	f.approved[view.UserCode] = true
	request := f.codes[view.UserCode]
	if request.Get("nonce") == "" || request.Get("code_challenge_method") != "S256" {
		t.Fatal("missing nonce/PKCE")
	}
	f.mu.Unlock()
	_, view = f.poll(t, cookie, entry, false)
	if view.Phase != "pending" || f.polls != 0 {
		t.Fatal("polled before Keycloak's interval")
	}
	w, view := f.poll(t, cookie, entry, true)
	if view.Phase != "provider" || view.QR == "" || len(w.Result().Cookies()) != 0 {
		t.Fatal("must wait for provider before signing in this browser")
	}
	f.mu.Lock()
	f.providers = true
	f.mu.Unlock()
	w, view = f.poll(t, cookie, entry, true)
	if view.Phase != "ready" || view.Redirect != "/live?q=news" {
		t.Fatalf("unexpected completion: %+v", view)
	}
	sessionRequest := httptest.NewRequest("GET", "https://watch.example.test/", nil)
	for _, cookie := range w.Result().Cookies() {
		if cookie.MaxAge != -1 {
			sessionRequest.AddCookie(cookie)
		}
	}
	session, err := f.server.currentSession(sessionRequest)
	if err != nil || session == nil || session.Subject != "synthetic-viewer" {
		t.Fatal("browser did not receive verified session")
	}
	w, _ = f.poll(t, cookie, entry, true)
	if w.Code != http.StatusGone {
		t.Fatal("device capability replayed")
	}
	if entry.session.AccessToken != "" || entry.auth.DeviceCode != "" {
		t.Fatal("consumed attempt retains tokens")
	}
}

func TestDeviceCookieAndCSRFIsolation(t *testing.T) {
	f := newDeviceFixture(t)
	cookie, entry := f.open(t)
	for _, tc := range []struct {
		cookie       *http.Cookie
		csrf, origin string
		status       int
	}{
		{nil, entry.csrf, f.server.config.PublicURL, 410},
		{cookie, "wrong", f.server.config.PublicURL, 403},
		{cookie, entry.csrf, "https://untrusted.example", 403},
		{cookie, entry.csrf, "", 403},
	} {
		r := httptest.NewRequest("POST", "/auth/device/poll", strings.NewReader(url.Values{"csrf": {tc.csrf}}.Encode()))
		r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		r.Header.Set("Origin", tc.origin)
		if tc.cookie != nil {
			r.AddCookie(tc.cookie)
		}
		w := httptest.NewRecorder()
		f.server.Handler().ServeHTTP(w, r)
		if w.Code != tc.status {
			t.Fatalf("status %d, want %d", w.Code, tc.status)
		}
	}
	other, _ := f.open(t)
	r := httptest.NewRequest("GET", "/auth/device/qr", nil)
	r.AddCookie(other)
	w := httptest.NewRecorder()
	f.server.Handler().ServeHTTP(w, r)
	if w.Code != 404 {
		t.Fatal("another browser can read QR before its own authorization")
	}
}

func TestDeviceDenialExpiryAndPollingPolicy(t *testing.T) {
	for _, phase := range []string{"denied", "expired"} {
		t.Run(phase, func(t *testing.T) {
			f := newDeviceFixture(t)
			cookie, entry := f.open(t)
			_, view := f.poll(t, cookie, entry, false)
			if phase == "denied" {
				f.mu.Lock()
				f.denied[view.UserCode] = true
				f.mu.Unlock()
			} else {
				entry.expires = time.Now().Add(-time.Second)
			}
			w, view := f.poll(t, cookie, entry, true)
			if view.Phase != phase || view.QR != "" || len(w.Result().Cookies()) != 0 {
				t.Fatal("terminal attempt still usable")
			}
		})
	}
	for _, tc := range []struct {
		code   string
		status int
		want   string
		delay  time.Duration
	}{
		{"authorization_pending", 400, "pending", 5 * time.Second}, {"slow_down", 400, "pending", 10 * time.Second},
		{"access_denied", 400, "denied", 5 * time.Second}, {"expired_token", 400, "expired", 5 * time.Second},
		{"invalid_grant", 400, "failed", 5 * time.Second}, {"server_error", 503, "pending", 10 * time.Second},
	} {
		phase, delay := devicePollFailure(&deviceEndpointError{status: tc.status, code: tc.code}, 5*time.Second)
		if phase != tc.want || delay != tc.delay {
			t.Fatalf("policy %s = %s/%s", tc.code, phase, delay)
		}
	}
}

func TestDeviceRejectsWrongNonceAndVerificationOrigin(t *testing.T) {
	f := newDeviceFixture(t)
	auth, err := f.server.oidc.startDevice(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	f.mu.Lock()
	f.approved[auth.UserCode] = true
	f.mu.Unlock()
	auth.nonce = "wrong-nonce"
	if _, err := f.server.oidc.pollDevice(context.Background(), auth); err == nil {
		t.Fatal("accepted another authorization's nonce")
	}
	issuer := "https://identity.example/realms/openiptv"
	for _, raw := range []string{"https://evil.example/realms/openiptv/device", "https://secret@identity.example/realms/openiptv/device", issuer + "/device#secret", issuer + "/other", issuer + "/device/../other"} {
		if validDeviceVerification(raw, issuer) {
			t.Errorf("accepted %s", raw)
		}
	}
}

func TestSamsungLoginRoutesToQRAndKeepsBrowserAlternative(t *testing.T) {
	f := newDeviceFixture(t)
	home := httptest.NewRequest("GET", "/", nil)
	home.Header.Set("User-Agent", "SMART-TV Tizen 9.0")
	homeResponse := httptest.NewRecorder()
	f.server.Handler().ServeHTTP(homeResponse, home)
	if homeResponse.Header().Get("Location") != "/auth/device" {
		t.Fatal("signed-out TV does not open QR automatically")
	}

	for _, method := range []string{"", "&method=browser"} {
		r := httptest.NewRequest("GET", "/auth/login?return_to=%2Fmovies"+method, nil)
		r.Header.Set("User-Agent", "Mozilla/5.0 (SMART-TV; Tizen 9.0)")
		w := httptest.NewRecorder()
		f.server.Handler().ServeHTTP(w, r)
		if got := strings.HasPrefix(w.Header().Get("Location"), "/auth/device?"); got != (method == "") {
			t.Fatal("incorrect Samsung entry point")
		}
	}
}

func TestDeviceBrowserJourney(t *testing.T) {
	if os.Getenv("OPENIPTV_BROWSER_TEST") != "1" {
		t.Skip("set OPENIPTV_BROWSER_TEST=1 with Playwright, pngjs and jsqr installed")
	}
	f := newDeviceFixture(t)
	web := httptest.NewUnstartedServer(f.server.Handler())
	f.server.config.PublicURL = "http://" + web.Listener.Addr().String()
	web.Start()
	defer web.Close()
	// Chromium permits Secure cookies on localhost loopback URLs.
	cmd := exec.Command("node", "--test", "tests/device.test.cjs")
	cmd.Env = append(os.Environ(), "OPENIPTV_DEVICE_TEST_URL="+web.URL, "OPENIPTV_DEVICE_ISSUER="+f.issuer.URL)
	out, err := cmd.CombinedOutput()
	t.Log(string(out))
	if err != nil {
		t.Fatal(err)
	}
}

func TestDeviceConcurrentPollsRespectServerInterval(t *testing.T) {
	f := newDeviceFixture(t)
	cookie, entry := f.open(t)
	_, view := f.poll(t, cookie, entry, false)
	if view.Phase != "pending" {
		t.Fatal("not waiting")
	}
	entry.nextPoll = time.Time{}
	var wait sync.WaitGroup
	for range 8 {
		wait.Add(1)
		go func() { defer wait.Done(); f.poll(t, cookie, entry, false) }()
	}
	wait.Wait()
	f.mu.Lock()
	polls := f.polls
	f.mu.Unlock()
	if polls != 1 {
		t.Fatalf("%d upstream polls for simultaneous browser requests", polls)
	}
}

func TestDeviceAttemptsAreBoundedAndExpire(t *testing.T) {
	var store deviceLoginStore
	for range 10 {
		if _, _, err := store.create("/"); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, err := store.create("/"); err == nil {
		t.Fatal("unbounded unauthenticated starts")
	}
	for _, entry := range store.entries {
		entry.created = time.Now().Add(-deviceLoginLifetime - time.Second)
	}
	store.starts = nil
	if _, _, err := store.create("/"); err != nil {
		t.Fatal(err)
	}
	if len(store.entries) != 1 {
		t.Fatal("expired attempts retained")
	}
}

func TestSamsungCancelReturnsHomeWithoutStartingAnotherCode(t *testing.T) {
	f := newDeviceFixture(t)
	cookie, entry := f.open(t)
	r := httptest.NewRequest("POST", "/auth/device/cancel", strings.NewReader(url.Values{"csrf": {entry.csrf}}.Encode()))
	r.Header.Set("User-Agent", "SMART-TV Tizen 9.0")
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	r.Header.Set("Origin", f.server.config.PublicURL)
	r.AddCookie(cookie)
	w := httptest.NewRecorder()
	f.server.Handler().ServeHTTP(w, r)
	if w.Header().Get("Location") != "/?sign_in=manual" {
		t.Fatal("cancel did not stop automatic sign-in")
	}
	home := httptest.NewRequest("GET", w.Header().Get("Location"), nil)
	home.Header.Set("User-Agent", "SMART-TV Tizen 9.0")
	response := httptest.NewRecorder()
	f.server.Handler().ServeHTTP(response, home)
	if response.Code != 200 || !strings.Contains(response.Body.String(), "One library. Every screen.") {
		t.Fatal("cancel looped back into QR")
	}
}
