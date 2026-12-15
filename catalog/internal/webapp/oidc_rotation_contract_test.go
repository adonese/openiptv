package webapp

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestJWTVerifierRefreshesFreshCacheOnceForUnknownKID(t *testing.T) {
	privateKey, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("generate RSA key: %v", err)
	}
	const rotatedKID = "rotated-key"
	var requests atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests.Add(1)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{
			"kty": "RSA",
			"kid": rotatedKID,
			"use": "sig",
			"alg": "RS256",
			"n":   base64.RawURLEncoding.EncodeToString(privateKey.PublicKey.N.Bytes()),
			"e":   base64.RawURLEncoding.EncodeToString(big.NewInt(int64(privateKey.PublicKey.E)).Bytes()),
		}}})
	}))
	t.Cleanup(server.Close)

	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	verifier := &jwtVerifier{
		issuer: "https://identity.example/realms/openiptv", audience: "openiptv-web",
		jwksURL: server.URL, http: server.Client(), now: func() time.Time { return now },
		cacheTTL: time.Hour, keys: map[string]*rsa.PublicKey{"old-key": &privateKey.PublicKey},
		fetchedAt: now.Add(-time.Minute),
	}

	const callers = 12
	errors := make(chan error, callers)
	var wait sync.WaitGroup
	for range callers {
		wait.Add(1)
		go func() {
			defer wait.Done()
			key, keyErr := verifier.key(context.Background(), rotatedKID)
			if keyErr == nil && (key.E != privateKey.PublicKey.E || key.N.Cmp(privateKey.PublicKey.N) != 0) {
				t.Errorf("key() returned an unexpected key")
			}
			errors <- keyErr
		}()
	}
	wait.Wait()
	close(errors)
	for keyErr := range errors {
		if keyErr != nil {
			t.Fatalf("rotated key lookup failed: %v", keyErr)
		}
	}
	if got := requests.Load(); got != 1 {
		t.Fatalf("JWKS requests = %d, want one forced refresh", got)
	}

	if _, err := verifier.key(context.Background(), "still-unknown"); err == nil {
		t.Fatal("unknown kid unexpectedly resolved")
	}
	if got := requests.Load(); got != 1 {
		t.Fatalf("JWKS requests inside cooldown = %d, want 1", got)
	}

	now = now.Add(31 * time.Second)
	if _, err := verifier.key(context.Background(), "still-unknown"); err == nil {
		t.Fatal("unknown kid unexpectedly resolved after cooldown")
	}
	if got := requests.Load(); got != 2 {
		t.Fatalf("JWKS requests after cooldown = %d, want 2", got)
	}
}
