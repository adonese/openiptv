package main

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestCatalogVerifierRecoversFromSigningKeyOutageWithoutChangingToken(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	var unavailable atomic.Bool
	unavailable.Store(true)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if unavailable.Load() {
			<-r.Context().Done()
			return
		}
		writeTestJWKS(t, w, "active", &key.PublicKey)
	}))
	defer server.Close()
	now := time.Now().UTC()
	v := newKeycloakCatalogVerifier(AccountAuthConfig{Issuer: "https://identity.example", JWKSURL: server.URL,
		AllowedAZP: []string{"openiptv-tv"}, JWKSCacheTTL: time.Minute})
	v.client.Timeout = 30 * time.Millisecond
	v.now = func() time.Time { return now }
	token := signCatalogTestToken(t, key, "active", map[string]any{
		"iss": v.cfg.Issuer, "sub": "account", "aud": catalogAPIAudience,
		"azp": "openiptv-tv", "exp": now.Add(48 * time.Hour).Unix(),
	})
	for _, phase := range []struct {
		name string
		age  time.Duration
	}{{"cold cache", 2 * time.Minute}, {"hard-expired cache", catalogJWKSMaxCacheAge}} {
		t.Run(phase.name, func(t *testing.T) {
			unavailable.Store(true)
			now = now.Add(phase.age)
			for attempt := 0; attempt < 2; attempt++ {
				if _, err := v.Verify(context.Background(), token); !errors.Is(err, errCatalogVerificationUnavailable) {
					t.Fatalf("outage/cooldown attempt %d: %v", attempt, err)
				}
			}
			unavailable.Store(false)
			now = now.Add(catalogJWKSRefreshCooldown)
			if claims, err := v.Verify(context.Background(), token); err != nil || claims.Subject != "account" {
				t.Fatalf("same token did not recover: claims=%+v err=%v", claims, err)
			}
		})
	}
	if _, err := v.Verify(context.Background(), "malformed-token"); err == nil || errors.Is(err, errCatalogVerificationUnavailable) {
		t.Fatalf("invalid token classified as outage: %v", err)
	}
}

type failingCatalogVerifier struct{ err error }

func (v failingCatalogVerifier) Verify(context.Context, string) (catalogAccessClaims, error) {
	return catalogAccessClaims{}, v.err
}

func TestEveryCatalogAuthBoundaryDistinguishesOutageFromInvalidCredentials(t *testing.T) {
	for _, failure := range []struct {
		name   string
		err    error
		status int
	}{
		{"key service unavailable", errCatalogVerificationUnavailable, 503},
		{"key refresh cooling down", errCatalogJWKSRefreshCoolingDown, 503},
		{"invalid credentials", errors.New("invalid signature"), 401},
	} {
		t.Run(failure.name, func(t *testing.T) {
			s := &Service{accountVerifier: failingCatalogVerifier{failure.err}}
			next := http.HandlerFunc(func(http.ResponseWriter, *http.Request) { t.Fatal("unauthorized handler ran") })
			managed := &ManagedCatalogs{root: s, rootHandler: next}
			for name, handler := range map[string]http.Handler{
				"account": s.accountAuth(next), "telemetry": s.streamObservationAuth(next), "managed": managed.Handler(),
			} {
				t.Run(name, func(t *testing.T) {
					r := httptest.NewRequest(http.MethodGet, "/v1/me/hidden-channels", nil)
					r.Header.Set("Authorization", "Bearer private-test-token")
					w := httptest.NewRecorder()
					handler.ServeHTTP(w, r)
					if w.Code != failure.status {
						t.Fatalf("status=%d body=%s", w.Code, w.Body.String())
					}
					if failure.status == 503 {
						if w.Header().Get("WWW-Authenticate") != "" || w.Header().Get("Retry-After") != "5" {
							t.Fatalf("outage must be retryable without invalidating credentials: %v", w.Header())
						}
					}
					assertPrivateNoStore(t, w)
				})
			}
		})
	}
}
