package httpapi

import (
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"openiptv.local/account-service/internal/config"
)

func TestActivationLandingAllowsOnlyConfiguredIssuer(t *testing.T) {
	h, err := New(Dependencies{Config: config.Config{
		OIDCIssuer:    "https://auth.example/realms/openiptv",
		PublicBaseURL: "https://account.example",
	}, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	if err != nil {
		t.Fatal(err)
	}

	verification := "https://auth.example/realms/openiptv/device?user_code=ABCD-EFGH"
	req := httptest.NewRequest(http.MethodGet, "/activate?verification_uri_complete="+url.QueryEscape(verification), nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "Sign in and connect TV") || !strings.Contains(rec.Body.String(), "https://account.example/portal/providers") {
		t.Fatalf("unexpected activation page: %s", rec.Body.String())
	}

	req = httptest.NewRequest(http.MethodGet, "/activate?verification_uri_complete="+url.QueryEscape("https://evil.example/device?user_code=ABCD"), nil)
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("untrusted activation status=%d", rec.Code)
	}
}

func TestConfiguredBasePathScopesRoutesLinksAndCookies(t *testing.T) {
	h, err := New(Dependencies{Config: config.Config{
		OIDCIssuer:    "https://auth.example/realms/openiptv",
		PublicBaseURL: "https://account.example/account",
	}, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	if err != nil {
		t.Fatal(err)
	}

	verification := "https://auth.example/realms/openiptv/device?user_code=ABCD-EFGH"
	req := httptest.NewRequest(http.MethodGet, "/account/activate?verification_uri_complete="+url.QueryEscape(verification), nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "https://account.example/account/portal/providers") {
		t.Fatalf("base-path provider link is missing: %s", rec.Body.String())
	}

	req = httptest.NewRequest(http.MethodGet, "/activate?verification_uri_complete="+url.QueryEscape(verification), nil)
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusNotFound {
		t.Fatalf("unprefixed route status=%d", rec.Code)
	}

	req = httptest.NewRequest(http.MethodGet, "/account/portal", nil)
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusSeeOther || rec.Header().Get("Location") != "/account/portal/providers" {
		t.Fatalf("portal redirect status=%d location=%q", rec.Code, rec.Header().Get("Location"))
	}
}

func TestCORSPreflightDoesNotRequireBearerToken(t *testing.T) {
	h, err := New(Dependencies{Config: config.Config{
		PublicBaseURL:  "https://account.example",
		AllowedOrigins: []string{"https://app.example"},
	}, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	if err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest(http.MethodOptions, "/v1/providers", nil)
	req.Header.Set("Origin", "https://app.example")
	req.Header.Set("Access-Control-Request-Method", http.MethodPost)
	req.Header.Set("Access-Control-Request-Headers", "authorization, content-type, idempotency-key")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
	}
	if rec.Header().Get("Access-Control-Allow-Origin") != "https://app.example" {
		t.Fatalf("allow origin = %q", rec.Header().Get("Access-Control-Allow-Origin"))
	}
	if !strings.Contains(rec.Header().Get("Access-Control-Allow-Headers"), "Idempotency-Key") {
		t.Fatalf("allow headers = %q", rec.Header().Get("Access-Control-Allow-Headers"))
	}
}
