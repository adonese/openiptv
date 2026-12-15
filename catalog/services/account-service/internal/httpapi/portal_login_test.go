package httpapi

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"html"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"openiptv.local/account-service/internal/config"
	"openiptv.local/account-service/internal/cryptobox"
)

func TestPortalRejectedAuthorizationCodeRequiresExplicitRestart(t *testing.T) {
	var exchangeVerifiers []string
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if err := r.ParseForm(); err != nil {
			t.Error(err)
		}
		if r.Form.Get("grant_type") != "authorization_code" || r.Form.Get("client_id") != "account-portal" || r.Form.Get("redirect_uri") != "https://account.example/account/portal/callback" {
			t.Error("token exchange parameters changed")
		}
		exchangeVerifiers = append(exchangeVerifiers, r.Form.Get("code_verifier"))
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"error":"invalid_grant","error_description":"private IdP detail must not reach browser"}`))
	}))
	defer endpoint.Close()
	handler, codec := portalLoginTestHandler(t, endpoint.URL)
	initial, cookie := beginPortalLogin(t, handler, codec, "/account/portal/login?link_idp=google&return_to=%2Fportal%2Fproviders%3Fsource%3Ddevice")
	response := portalCallbackTestRequest(handler, initial, cookie)
	if response.Code != http.StatusBadRequest || response.Header().Get("Cache-Control") != "no-store" || response.Header().Get("Location") != "" || !strings.Contains(response.Header().Get("Content-Type"), "text/html") {
		t.Fatalf("rejected code status=%d body=%s", response.Code, response.Body.String())
	}
	assertPortalLoginCleared(t, response)
	if len(exchangeVerifiers) != 1 || exchangeVerifiers[0] != initial.Verifier {
		t.Fatal("rejected authorization was retried without a user action")
	}
	body := response.Body.String()
	if !strings.Contains(body, "Sign-in could not complete") || !strings.Contains(body, "Restart sign-in") || strings.Contains(body, "private IdP") || strings.Contains(body, "expired") || strings.Contains(body, "approval is complete") || strings.Contains(body, "http-equiv") || strings.Contains(body, "<script") {
		t.Fatal("retry page must report the failure accurately without automatic navigation or a success assumption")
	}
	_, afterLink, found := strings.Cut(body, `href="`)
	link, _, closed := strings.Cut(afterLink, `"`)
	if !found || !closed {
		t.Fatal("manual restart link missing")
	}
	location, err := url.Parse(html.UnescapeString(link))
	if err != nil || location.Path != "/account/portal/login" || location.Query().Get("retry") != "" || location.Query().Get("return_to") != initial.ReturnTo || location.Query().Get("link_idp") != "google" {
		t.Fatalf("restart link=%q err=%v", link, err)
	}
	// Simulate the user choosing Restart sign-in. Merely rendering the page
	// above must neither mint another login cookie nor make another exchange.
	retry, retryCookie := beginPortalLogin(t, handler, codec, location.String())
	if retry.State == initial.State || retry.Nonce == initial.Nonce || retry.Verifier == initial.Verifier || retry.ReturnTo != initial.ReturnTo || retry.LinkIDP != "google" {
		t.Fatal("explicit restart did not replace state, nonce, and PKCE verifier while retaining the destination")
	}
	response = portalCallbackTestRequest(handler, retry, retryCookie)
	if response.Code != http.StatusBadRequest || response.Header().Get("Location") != "" || !strings.Contains(response.Header().Get("Content-Type"), "text/html") {
		t.Fatalf("repeated rejection must require another user action: status=%d location=%q", response.Code, response.Header().Get("Location"))
	}
	if !strings.Contains(response.Body.String(), "Restart sign-in") || strings.Contains(response.Body.String(), "private IdP") || strings.Contains(response.Body.String(), "retry=1") {
		t.Fatal("retry screen lacks a safe manual recovery path")
	}
	assertPortalLoginCleared(t, response)
	if len(exchangeVerifiers) != 2 || exchangeVerifiers[0] != initial.Verifier || exchangeVerifiers[1] != retry.Verifier {
		t.Fatal("explicit restart reused the rejected exchange or lost PKCE")
	}
}

func TestPortalCodeFailureDoesNotRetryOtherTokenFailuresOrInvalidState(t *testing.T) {
	for _, test := range []struct {
		name       string
		status     int
		body       string
		stateValid bool
		wantStatus int
	}{
		{"client configuration", 401, `{"error":"invalid_client"}`, true, 502},
		{"identity outage", 503, `{"error":"temporarily_unavailable"}`, true, 502},
		{"invalid JSON", 502, `<html>upstream unavailable</html>`, true, 502},
		{"unexpected success body", 200, `{"error":"invalid_grant"}`, true, 502},
		{"invalid browser state", 400, `{"error":"invalid_grant"}`, false, 400},
	} {
		t.Run(test.name, func(t *testing.T) {
			calls := 0
			endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls++
				w.WriteHeader(test.status)
				_, _ = w.Write([]byte(test.body))
			}))
			defer endpoint.Close()
			handler, codec := portalLoginTestHandler(t, endpoint.URL)
			state, cookie := beginPortalLogin(t, handler, codec, "/account/portal/login?return_to=https%3A%2F%2Fevil.example")
			if state.ReturnTo != "/portal/providers" {
				t.Fatal("untrusted return destination escaped validation")
			}
			if !test.stateValid {
				state.State = "different-browser-state"
			}
			response := portalCallbackTestRequest(handler, state, cookie)
			if response.Code != test.wantStatus || response.Header().Get("Location") != "" {
				t.Fatalf("status=%d location=%q", response.Code, response.Header().Get("Location"))
			}
			if test.stateValid && calls != 1 || !test.stateValid && calls != 0 {
				t.Fatalf("unexpected token exchange calls=%d", calls)
			}
		})
	}
}

func portalLoginTestHandler(t *testing.T, tokenURL string) (http.Handler, *cryptobox.OpaqueCodec) {
	t.Helper()
	codec, err := cryptobox.NewOpaqueCodec(bytes.Repeat([]byte{1}, 32))
	if err != nil {
		t.Fatal(err)
	}
	handler, err := New(Dependencies{
		Config: config.Config{
			PublicBaseURL: "https://account.example/account", CookieSecure: true,
			OIDCAuthorizationURL: "https://identity.example/authorize", OIDCTokenURL: tokenURL,
			PortalClientID: "account-portal", PortalClientSecret: "private-test-secret",
			PortalRedirectURL: "https://account.example/account/portal/callback",
		}, CookieCodec: codec, Logger: slog.New(slog.NewTextHandler(io.Discard, nil)),
	})
	if err != nil {
		t.Fatal(err)
	}
	return handler, codec
}

func beginPortalLogin(t *testing.T, handler http.Handler, codec *cryptobox.OpaqueCodec, path string) (loginState, *http.Cookie) {
	t.Helper()
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, path, nil))
	if response.Code != http.StatusFound || response.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("start login status=%d", response.Code)
	}
	var cookie *http.Cookie
	for _, candidate := range response.Result().Cookies() {
		if candidate.Name == loginCookie {
			cookie = candidate
		}
	}
	if cookie == nil || cookie.Path != "/account/portal" || !cookie.Secure || !cookie.HttpOnly {
		t.Fatal("login cookie missing or incorrectly scoped")
	}
	var state loginState
	if err := codec.Decode("portal-login-v1", cookie.Value, &state); err != nil {
		t.Fatal(err)
	}
	location, err := url.Parse(response.Header().Get("Location"))
	challenge := sha256.Sum256([]byte(state.Verifier))
	if err != nil || location.Query().Get("state") != state.State || location.Query().Get("nonce") != state.Nonce || location.Query().Get("code_challenge") != base64.RawURLEncoding.EncodeToString(challenge[:]) || location.Query().Get("code_challenge_method") != "S256" {
		t.Fatal("authorization redirect lost login binding or PKCE")
	}
	if state.LinkIDP == "google" && location.Query().Get("kc_action") != "idp_link:google" {
		t.Fatal("login recovery lost the requested identity linking action")
	}
	return state, cookie
}

func portalCallbackTestRequest(handler http.Handler, state loginState, cookie *http.Cookie) *httptest.ResponseRecorder {
	request := httptest.NewRequest(http.MethodGet, fmt.Sprintf("/account/portal/callback?state=%s&code=rejected-test-code", url.QueryEscape(state.State)), nil)
	request.AddCookie(cookie)
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	return response
}

func assertPortalLoginCleared(t *testing.T, response *httptest.ResponseRecorder) {
	t.Helper()
	cleared := false
	for _, cookie := range response.Result().Cookies() {
		if cookie.Name == sessionCookie {
			t.Fatal("rejected code minted a portal session")
		}
		if cookie.Name == loginCookie && cookie.MaxAge < 0 && cookie.Path == "/account/portal" {
			cleared = true
		} else if cookie.Name == loginCookie {
			t.Fatal("rejected code minted a new pending login without user action")
		}
	}
	if !cleared {
		t.Fatal("rejected login cookie was not cleared")
	}
}
