package oidc

import (
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestVerifierAcceptsOnlyConfiguredIssuerAudienceAndAZP(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	kid := "test-key"
	jwksServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []any{map[string]any{
			"kty": "RSA", "kid": kid, "alg": "RS256", "use": "sig",
			"n": base64.RawURLEncoding.EncodeToString(key.PublicKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.PublicKey.E)).Bytes()),
		}}})
	}))
	defer jwksServer.Close()
	verifier := NewVerifier(VerifierConfig{Issuer: "https://issuer.example/realms/openiptv", JWKSURL: jwksServer.URL, RequiredAudience: "openiptv-account-api", AllowedAuthorizedParties: []string{"openiptv-tv"}, HTTPClient: jwksServer.Client()})
	base := map[string]any{"iss": "https://issuer.example/realms/openiptv", "sub": "user-1", "aud": []string{"openiptv-account-api"}, "azp": "openiptv-tv", "exp": time.Now().Add(time.Hour).Unix(), "iat": time.Now().Unix()}
	raw := signJWT(t, key, kid, base)
	claims, err := verifier.Verify(context.Background(), raw)
	if err != nil {
		t.Fatal(err)
	}
	if claims.Subject != "user-1" {
		t.Fatalf("subject=%q", claims.Subject)
	}
	bad := cloneClaims(base)
	bad["aud"] = []string{"other"}
	if _, err = verifier.Verify(context.Background(), signJWT(t, key, kid, bad)); err == nil {
		t.Fatal("wrong audience was accepted")
	}
	bad = cloneClaims(base)
	bad["azp"] = "untrusted-client"
	if _, err = verifier.Verify(context.Background(), signJWT(t, key, kid, bad)); err == nil {
		t.Fatal("wrong azp was accepted")
	}
	bad = cloneClaims(base)
	bad["iss"] = "https://evil.example"
	if _, err = verifier.Verify(context.Background(), signJWT(t, key, kid, bad)); err == nil {
		t.Fatal("wrong issuer was accepted")
	}
}

func TestVerifierBoundsAndGlobalJWKSRefreshThrottle(t *testing.T) {
	keyOne, err := rsa.GenerateKey(rand.Reader, minimumRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	keyTwo, err := rsa.GenerateKey(rand.Reader, minimumRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	var fetches atomic.Int32
	jwksServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		fetches.Add(1)
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []any{map[string]any{
			"kty": "RSA", "kid": "key-one", "alg": "RS256", "use": "sig",
			"n": base64.RawURLEncoding.EncodeToString(keyOne.PublicKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(keyOne.PublicKey.E)).Bytes()),
		}}})
	}))
	defer jwksServer.Close()

	baseTime := time.Date(2026, time.August, 18, 12, 0, 0, 0, time.UTC)
	var nowNanos atomic.Int64
	nowNanos.Store(baseTime.UnixNano())
	verifier := NewVerifier(VerifierConfig{
		Issuer: "https://issuer.example/realms/openiptv", JWKSURL: jwksServer.URL,
		RequiredAudience: "openiptv-account-api", AllowedAuthorizedParties: []string{"openiptv-tv"},
		HTTPClient: jwksServer.Client(), CacheTTL: time.Hour,
	})
	verifier.now = func() time.Time { return time.Unix(0, nowNanos.Load()).UTC() }
	claims := map[string]any{
		"iss": verifier.cfg.Issuer, "sub": "user-1", "aud": []string{"openiptv-account-api"},
		"azp": "openiptv-tv", "exp": baseTime.Add(time.Hour).Unix(),
	}
	if _, err = verifier.Verify(context.Background(), signJWT(t, keyOne, "key-one", claims)); err != nil {
		t.Fatalf("initial token rejected: %v", err)
	}
	if fetches.Load() != 1 {
		t.Fatalf("initial JWKS fetches=%d", fetches.Load())
	}

	concurrentReject := func(label string, tokens []string) {
		t.Helper()
		var wait sync.WaitGroup
		errorsSeen := make(chan error, len(tokens))
		for _, raw := range tokens {
			wait.Add(1)
			go func(raw string) {
				defer wait.Done()
				_, verifyErr := verifier.Verify(context.Background(), raw)
				errorsSeen <- verifyErr
			}(raw)
		}
		wait.Wait()
		close(errorsSeen)
		for verifyErr := range errorsSeen {
			if verifyErr == nil {
				t.Fatalf("%s token unexpectedly passed", label)
			}
		}
	}

	unknown := make([]string, 50)
	for index := range unknown {
		unknown[index] = signJWT(t, keyTwo, fmt.Sprintf("unknown-%d", index), claims)
	}
	concurrentReject("fresh-cache unknown kid", unknown)
	if fetches.Load() != 1 {
		t.Fatalf("unknown kids inside cooldown fetched JWKS %d times", fetches.Load())
	}
	nowNanos.Store(baseTime.Add(jwksRefreshCooldown + time.Millisecond).UnixNano())
	concurrentReject("unknown kid", unknown)
	if fetches.Load() != 2 {
		t.Fatalf("concurrent distinct unknown kids fetched JWKS %d times, want 2", fetches.Load())
	}

	badSignature := signJWT(t, keyTwo, "key-one", claims)
	badSignatures := make([]string, 50)
	for index := range badSignatures {
		badSignatures[index] = badSignature
	}
	concurrentReject("bad signature in cooldown", badSignatures)
	if fetches.Load() != 2 {
		t.Fatalf("bad signatures inside cooldown fetched JWKS %d times", fetches.Load())
	}
	nowNanos.Store(baseTime.Add(2*jwksRefreshCooldown + 2*time.Millisecond).UnixNano())
	concurrentReject("bad signature", badSignatures)
	if fetches.Load() != 3 {
		t.Fatalf("concurrent bad signatures fetched JWKS %d times, want 3", fetches.Load())
	}

	beforeBounds := fetches.Load()
	if _, err = verifier.Verify(context.Background(), strings.Repeat("x", maximumAccessTokenBytes+1)); err == nil {
		t.Fatal("oversized JWT unexpectedly passed")
	}
	oversizedKID := signJWT(t, keyOne, strings.Repeat("k", maximumKeyIDBytes+1), claims)
	if _, err = verifier.Verify(context.Background(), oversizedKID); err == nil {
		t.Fatal("oversized kid unexpectedly passed")
	}
	if fetches.Load() != beforeBounds {
		t.Fatalf("bounds failures caused JWKS fetches: before=%d after=%d", beforeBounds, fetches.Load())
	}
}

func TestVerifierThrottlesFailedColdAndStaleJWKSRefreshes(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, minimumRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	var fetches atomic.Int32
	var healthy atomic.Bool
	jwksServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		fetches.Add(1)
		if !healthy.Load() {
			http.Error(w, "temporarily unavailable", http.StatusServiceUnavailable)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []any{map[string]any{
			"kty": "RSA", "kid": "active", "alg": "RS256", "use": "sig",
			"n": base64.RawURLEncoding.EncodeToString(key.PublicKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.PublicKey.E)).Bytes()),
		}}})
	}))
	defer jwksServer.Close()

	baseTime := time.Date(2026, time.August, 18, 12, 0, 0, 0, time.UTC)
	var nowNanos atomic.Int64
	nowNanos.Store(baseTime.UnixNano())
	verifier := NewVerifier(VerifierConfig{
		Issuer: "https://issuer.example/realms/openiptv", JWKSURL: jwksServer.URL,
		RequiredAudience: "openiptv-account-api", AllowedAuthorizedParties: []string{"openiptv-tv"},
		HTTPClient: jwksServer.Client(), CacheTTL: time.Minute,
	})
	verifier.now = func() time.Time { return time.Unix(0, nowNanos.Load()).UTC() }
	token := signJWT(t, key, "active", map[string]any{
		"iss": verifier.cfg.Issuer, "sub": "account-A", "aud": "openiptv-account-api",
		"azp": "openiptv-tv", "exp": baseTime.Add(24 * time.Hour).Unix(),
	})

	verifyConcurrently := func(wantSuccess bool) {
		t.Helper()
		var wait sync.WaitGroup
		errorsSeen := make(chan error, 32)
		for index := 0; index < cap(errorsSeen); index++ {
			wait.Add(1)
			go func() {
				defer wait.Done()
				_, verifyErr := verifier.Verify(context.Background(), token)
				errorsSeen <- verifyErr
			}()
		}
		wait.Wait()
		close(errorsSeen)
		for verifyErr := range errorsSeen {
			if wantSuccess && verifyErr != nil {
				t.Fatalf("concurrent verification failed: %v", verifyErr)
			}
			if !wantSuccess && verifyErr == nil {
				t.Fatal("verification unexpectedly succeeded")
			}
		}
	}

	verifyConcurrently(false)
	for attempt := 0; attempt < 5; attempt++ {
		if _, err = verifier.Verify(context.Background(), token); err == nil {
			t.Fatal("cold-cache verification unexpectedly succeeded")
		}
	}
	if got := fetches.Load(); got != 1 {
		t.Fatalf("cold-cache 503 requests=%d, want 1 per cooldown", got)
	}
	nowNanos.Store(baseTime.Add(jwksRefreshCooldown + time.Millisecond).UnixNano())
	if _, err = verifier.Verify(context.Background(), token); err == nil {
		t.Fatal("cold-cache retry unexpectedly succeeded while JWKS remained unavailable")
	}
	if got := fetches.Load(); got != 2 {
		t.Fatalf("cold-cache next-cooldown requests=%d, want 2", got)
	}

	healthy.Store(true)
	nowNanos.Store(baseTime.Add(2*jwksRefreshCooldown + 2*time.Millisecond).UnixNano())
	if _, err = verifier.Verify(context.Background(), token); err != nil {
		t.Fatalf("healthy cold-cache recovery failed: %v", err)
	}
	if got := fetches.Load(); got != 3 {
		t.Fatalf("healthy recovery requests=%d, want 3", got)
	}
	verifier.mu.RLock()
	lastGoodKey := verifier.keys["active"]
	lastGoodFetch := verifier.fetchedAt
	verifier.mu.RUnlock()

	healthy.Store(false)
	nowNanos.Store(lastGoodFetch.Add(verifier.cfg.CacheTTL + time.Millisecond).UnixNano())
	verifyConcurrently(false)
	for attempt := 0; attempt < 5; attempt++ {
		if _, err = verifier.Verify(context.Background(), token); err == nil {
			t.Fatal("stale-cache verification unexpectedly succeeded")
		}
	}
	if got := fetches.Load(); got != 4 {
		t.Fatalf("stale-cache 503 requests=%d, want 4", got)
	}
	verifier.mu.RLock()
	preservedKey := verifier.keys["active"]
	preservedFetch := verifier.fetchedAt
	verifier.mu.RUnlock()
	if preservedKey != lastGoodKey || !preservedFetch.Equal(lastGoodFetch) {
		t.Fatal("failed stale refresh replaced the last-good JWKS generation")
	}
}

func signJWT(t *testing.T, key *rsa.PrivateKey, kid string, claims map[string]any) string {
	t.Helper()
	h, _ := json.Marshal(map[string]any{"alg": "RS256", "typ": "JWT", "kid": kid})
	p, _ := json.Marshal(claims)
	unsigned := base64.RawURLEncoding.EncodeToString(h) + "." + base64.RawURLEncoding.EncodeToString(p)
	sum := sha256.Sum256([]byte(unsigned))
	sig, err := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, sum[:])
	if err != nil {
		t.Fatal(err)
	}
	return unsigned + "." + base64.RawURLEncoding.EncodeToString(sig)
}
func cloneClaims(in map[string]any) map[string]any {
	out := make(map[string]any, len(in))
	for k, v := range in {
		out[k] = v
	}
	return out
}
