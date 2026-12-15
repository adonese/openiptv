package httpapi

import (
	"context"
	"encoding/base64"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"openiptv.local/account-service/internal/oidc"
)

func TestAuthenticationKeyOutageReturnsRetryable503(t *testing.T) {
	keys := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { <-r.Context().Done() }))
	defer keys.Close()
	v := oidc.NewVerifier(oidc.VerifierConfig{Issuer: "https://identity.example", JWKSURL: keys.URL,
		HTTPClient: &http.Client{Timeout: 30 * time.Millisecond}})
	s := &Server{d: Dependencies{APIVerifier: v, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}}
	handler := s.apiAuth(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { t.Fatal("unauthorized handler ran") }))
	encode := base64.RawURLEncoding.EncodeToString
	token := encode([]byte(`{"alg":"RS256","kid":"active"}`)) + "." + encode([]byte(`{}`)) + ".c2ln"
	for attempt := 0; attempt < 2; attempt++ {
		r := httptest.NewRequest(http.MethodGet, "/v1/bootstrap", nil).WithContext(context.Background())
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		if w.Code != 503 || w.Header().Get("Retry-After") != "5" || w.Header().Get("WWW-Authenticate") != "" {
			t.Fatalf("attempt=%d status=%d headers=%v body=%s", attempt, w.Code, w.Header(), w.Body.String())
		}
	}
	r := httptest.NewRequest(http.MethodGet, "/v1/bootstrap", nil)
	r.Header.Set("Authorization", "Bearer malformed-token")
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, r)
	if w.Code != 401 {
		t.Fatalf("invalid token status=%d", w.Code)
	}
}
