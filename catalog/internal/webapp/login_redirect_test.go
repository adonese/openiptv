package webapp

import (
	"html"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func TestBoostedLoginUsesTopLevelHXRedirect(t *testing.T) {
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.oidc.config.OIDCAuthorizeURL = "https://identity.example.test/realms/openiptv/protocol/openid-connect/auth"
	server.oidc.config.OIDCClientID = "openiptv-web"
	server.oidc.config.OIDCRedirectURL = "https://watch.example.test/auth/callback"
	server.oidc.config.CookieSecure = true

	request := httptest.NewRequest(http.MethodGet, "https://watch.example.test/auth/login?return_to=%2Fmovies", nil)
	request.Header.Set("HX-Request", "true")
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)

	if response.Code != http.StatusNoContent {
		t.Fatalf("boosted login status = %d, body=%q", response.Code, response.Body.String())
	}
	destination := response.Header().Get("HX-Redirect")
	parsed, err := url.Parse(destination)
	if err != nil || parsed.Scheme != "https" || parsed.Host != "identity.example.test" {
		t.Fatalf("HX-Redirect = %q, parse error=%v", destination, err)
	}
	if response.Header().Get("Location") != "" {
		t.Fatalf("boosted login emitted an HTTP Location redirect: %q", response.Header().Get("Location"))
	}
	if parsed.Query().Get("client_id") != "openiptv-web" || parsed.Query().Get("redirect_uri") != "https://watch.example.test/auth/callback" {
		t.Fatalf("OIDC redirect query is incomplete: %q", destination)
	}
	setCookie := response.Header().Get("Set-Cookie")
	if !strings.Contains(setCookie, loginCookieName+"=") || !strings.Contains(setCookie, "; Secure") || !strings.Contains(setCookie, "; HttpOnly") {
		t.Fatalf("login state cookie missing security attributes: %q", setCookie)
	}
}

func TestNoJSSignInPreservesTheWholeProtectedReturnURL(t *testing.T) {
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = false
	request := httptest.NewRequest(http.MethodGet, "http://web.test/movies?q=a%26b&sort=name_asc&cursor=opaque.next", nil)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("sign-in page status = %d, body=%s", response.Code, response.Body.String())
	}
	body := html.UnescapeString(response.Body.String())
	start := strings.Index(body, `href="/auth/login?`)
	if start < 0 {
		t.Fatalf("sign-in href missing: %s", body)
	}
	start += len(`href="`)
	end := strings.IndexByte(body[start:], '"')
	if end < 0 {
		t.Fatalf("sign-in href is unterminated: %s", body[start:])
	}
	loginURL, err := url.Parse(body[start : start+end])
	if err != nil {
		t.Fatal(err)
	}
	want := "/movies?q=a%26b&sort=name_asc&cursor=opaque.next"
	if got := loginURL.Query().Get("return_to"); got != want {
		t.Fatalf("return_to = %q, want %q (href=%q)", got, want, loginURL.String())
	}
	if len(loginURL.Query()) != 1 {
		t.Fatalf("protected query leaked into top-level login params: %#v", loginURL.Query())
	}
}

func TestPlainLoginKeepsHTTPRedirectFallback(t *testing.T) {
	server := newDemoTestServer(t)
	request := httptest.NewRequest(http.MethodGet, "http://web.test/auth/login", nil)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusSeeOther || response.Header().Get("Location") != "/" || response.Header().Get("HX-Redirect") != "" {
		t.Fatalf("plain login response = %d Location=%q HX-Redirect=%q", response.Code, response.Header().Get("Location"), response.Header().Get("HX-Redirect"))
	}
}
