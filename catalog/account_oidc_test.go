package main

import (
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestCatalogVerifierJWTClaimMatrix(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, minimumCatalogRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		writeTestJWKS(t, w, "active", &key.PublicKey)
	}))
	defer server.Close()

	now := time.Date(2026, time.August, 18, 12, 0, 0, 0, time.UTC)
	verifier := newKeycloakCatalogVerifier(AccountAuthConfig{
		Issuer:       "https://identity.example.test/realms/openiptv",
		JWKSURL:      server.URL,
		APIAudience:  catalogAPIAudience,
		AllowedAZP:   []string{"openiptv-tv", "openiptv-mobile"},
		ClockSkew:    30 * time.Second,
		JWKSCacheTTL: time.Hour,
	})
	verifier.now = func() time.Time { return now }

	base := map[string]any{
		"iss": verifier.cfg.Issuer,
		"sub": "account-A",
		"aud": catalogAPIAudience,
		"azp": "openiptv-tv",
		"exp": now.Add(5 * time.Minute).Unix(),
	}
	validWithoutNBF := signCatalogTestToken(t, key, "active", base)
	claims, err := verifier.Verify(context.Background(), validWithoutNBF)
	if err != nil || claims.Subject != "account-A" {
		t.Fatalf("valid token without nbf claims=%+v err=%v", claims, err)
	}
	withAccountAudience := cloneCatalogClaims(base)
	withAccountAudience["aud"] = []string{"openiptv-account-api", catalogAPIAudience}
	if _, err = verifier.Verify(context.Background(), signCatalogTestToken(t, key, "active", withAccountAudience)); err != nil {
		t.Fatalf("valid multi-audience token rejected: %v", err)
	}

	tests := []struct {
		name   string
		mutate func(map[string]any)
	}{
		{name: "future nbf", mutate: func(c map[string]any) { c["nbf"] = now.Add(2 * time.Minute).Unix() }},
		{name: "malformed nbf", mutate: func(c map[string]any) { c["nbf"] = "tomorrow" }},
		{name: "missing expiration", mutate: func(c map[string]any) { delete(c, "exp") }},
		{name: "expired", mutate: func(c map[string]any) { c["exp"] = now.Add(-31 * time.Second).Unix() }},
		{name: "wrong issuer", mutate: func(c map[string]any) { c["iss"] = verifier.cfg.Issuer + "/" }},
		{name: "missing subject", mutate: func(c map[string]any) { delete(c, "sub") }},
		{name: "wrong audience", mutate: func(c map[string]any) { c["aud"] = "some-other-api" }},
		{name: "audience list without catalog", mutate: func(c map[string]any) { c["aud"] = []string{"openiptv-account-api", "some-other-api"} }},
		{name: "wrong azp", mutate: func(c map[string]any) { c["azp"] = "untrusted-client" }},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			candidate := cloneCatalogClaims(base)
			test.mutate(candidate)
			if _, err := verifier.Verify(context.Background(), signCatalogTestToken(t, key, "active", candidate)); err == nil {
				t.Fatal("token unexpectedly passed verification")
			}
		})
	}
}

func TestCatalogVerifierUsesConfiguredAudience(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, minimumCatalogRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		writeTestJWKS(t, w, "configured", &key.PublicKey)
	}))
	defer server.Close()
	now := time.Now().UTC().Truncate(time.Second)
	verifier := newKeycloakCatalogVerifier(AccountAuthConfig{
		Issuer: "https://identity.example.test/realms/custom", JWKSURL: server.URL,
		APIAudience: "configured-audience", AllowedAZP: []string{"openiptv-mobile"},
	})
	verifier.now = func() time.Time { return now }
	token := signCatalogTestToken(t, key, "configured", map[string]any{
		"iss": verifier.cfg.Issuer, "sub": "account-B", "aud": "configured-audience",
		"azp": "openiptv-mobile", "exp": now.Add(time.Minute).Unix(),
	})
	if _, err = verifier.Verify(context.Background(), token); err != nil {
		t.Fatalf("configured audience rejected: %v", err)
	}
}

func TestCatalogVerifierRefreshesFreshCacheOnceForUnknownKey(t *testing.T) {
	keyOne, err := rsa.GenerateKey(rand.Reader, minimumCatalogRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	keyTwo, err := rsa.GenerateKey(rand.Reader, minimumCatalogRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	var fetches atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if fetches.Add(1) == 1 {
			writeTestJWKS(t, w, "key-one", &keyOne.PublicKey)
			return
		}
		writeTestJWKS(t, w, "key-two", &keyTwo.PublicKey)
	}))
	defer server.Close()

	now := time.Now().UTC().Truncate(time.Second)
	verifier := newKeycloakCatalogVerifier(AccountAuthConfig{
		Issuer: "https://identity.example.test/realms/openiptv", JWKSURL: server.URL,
		APIAudience: catalogAPIAudience, AllowedAZP: []string{"openiptv-tv"}, JWKSCacheTTL: time.Hour,
	})
	verifier.now = func() time.Time { return now }
	claims := map[string]any{
		"iss": verifier.cfg.Issuer, "sub": "account-A", "aud": catalogAPIAudience,
		"azp": "openiptv-tv", "exp": now.Add(time.Minute).Unix(),
	}
	if _, err = verifier.Verify(context.Background(), signCatalogTestToken(t, keyOne, "key-one", claims)); err != nil {
		t.Fatalf("initial key rejected: %v", err)
	}
	rotated := signCatalogTestToken(t, keyTwo, "key-two", claims)
	if _, err = verifier.Verify(context.Background(), rotated); err == nil {
		t.Fatal("rotated key unexpectedly bypassed the bounded refresh cooldown")
	}
	if got := fetches.Load(); got != 1 {
		t.Fatalf("rotation inside cooldown fetched JWKS %d times, want 1", got)
	}
	now = now.Add(catalogJWKSRefreshCooldown + time.Millisecond)
	if _, err = verifier.Verify(context.Background(), rotated); err != nil {
		t.Fatalf("rotated key rejected: %v", err)
	}
	if got := fetches.Load(); got != 2 {
		t.Fatalf("fresh-cache rotation fetched JWKS %d times, want 2", got)
	}

	now = now.Add(catalogJWKSRefreshCooldown + time.Millisecond)
	unknown := signCatalogTestToken(t, keyTwo, "not-present", claims)
	for attempt := 0; attempt < 2; attempt++ {
		if _, err = verifier.Verify(context.Background(), unknown); err == nil {
			t.Fatal("unknown kid unexpectedly passed")
		}
	}
	if got := fetches.Load(); got != 3 {
		t.Fatalf("repeated unknown kid fetched JWKS %d times, want 3", got)
	}
	for index := 0; index < 50; index++ {
		candidate := signCatalogTestToken(t, keyTwo, fmt.Sprintf("random-%d", index), claims)
		if _, err = verifier.Verify(context.Background(), candidate); err == nil {
			t.Fatalf("random unknown kid %d unexpectedly passed", index)
		}
	}
	if got := fetches.Load(); got != 3 {
		t.Fatalf("distinct unknown kids amplified JWKS fetches to %d", got)
	}

	badSignature := signCatalogTestToken(t, keyOne, "key-two", claims)
	for attempt := 0; attempt < 50; attempt++ {
		if _, err = verifier.Verify(context.Background(), badSignature); err == nil {
			t.Fatal("invalid signature unexpectedly passed")
		}
	}
	if got := fetches.Load(); got != 3 {
		t.Fatalf("invalid signatures amplified JWKS fetches to %d", got)
	}
	now = now.Add(catalogJWKSRefreshCooldown + time.Millisecond)
	if _, err = verifier.Verify(context.Background(), badSignature); err == nil {
		t.Fatal("invalid signature unexpectedly passed after bounded refresh")
	}
	if got := fetches.Load(); got != 4 {
		t.Fatalf("invalid signature refresh count=%d, want 4", got)
	}
}

func TestCatalogVerifierServesStaleKeysDuringRefresh(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, minimumCatalogRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	var fetches atomic.Int32
	refreshStarted := make(chan struct{})
	releaseRefresh := make(chan struct{})
	unblock := sync.OnceFunc(func() { close(releaseRefresh) })
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if fetches.Add(1) == 1 {
			close(refreshStarted)
		}
		<-releaseRefresh
		writeTestJWKS(t, w, "active", &key.PublicKey)
	}))
	defer server.Close()

	now := time.Date(2026, time.August, 18, 12, 0, 0, 0, time.UTC)
	var nowNanos atomic.Int64
	nowNanos.Store(now.UnixNano())
	verifier := newKeycloakCatalogVerifier(AccountAuthConfig{
		Issuer: "https://identity.example.test/realms/openiptv", JWKSURL: server.URL,
		AllowedAZP: []string{"openiptv-tv"}, JWKSCacheTTL: time.Minute,
	})
	verifier.now = func() time.Time { return time.Unix(0, nowNanos.Load()).UTC() }
	verifier.keys["active"] = &key.PublicKey
	verifier.fetchedAt = now.Add(-verifier.cfg.JWKSCacheTTL)
	defer func() {
		unblock()
		verifier.refreshMu.Lock()
		verifier.refreshMu.Unlock()
	}()
	token := signCatalogTestToken(t, key, "active", map[string]any{
		"iss": verifier.cfg.Issuer, "sub": "account-A", "aud": catalogAPIAudience,
		"azp": "openiptv-tv", "exp": now.Add(time.Hour).Unix(),
	})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	results := make(chan error, 32)
	verify := func() {
		_, verifyErr := verifier.Verify(ctx, token)
		results <- verifyErr
	}
	waitForResult := func() {
		t.Helper()
		select {
		case verifyErr := <-results:
			if verifyErr != nil {
				t.Fatalf("stale key rejected: %v", verifyErr)
			}
		case <-time.After(time.Second):
			t.Fatal("cached-key request waited for the blocked JWKS refresh")
		}
	}
	go verify()
	waitForResult()
	select {
	case <-refreshStarted:
	case <-time.After(time.Second):
		t.Fatal("stale cache did not start a background refresh")
	}
	// Even after the cooldown, concurrent requests must share the running refresh.
	nowNanos.Add(int64(2 * catalogJWKSRefreshCooldown))
	for range cap(results) {
		go verify()
	}
	for range cap(results) {
		waitForResult()
	}
	cancel()
	unblock()
	verifier.refreshMu.Lock()
	verifier.refreshMu.Unlock()
	if got := fetches.Load(); got != 1 {
		t.Fatalf("concurrent stale requests fetched JWKS %d times, want 1", got)
	}
	verifier.keysMu.RLock()
	fetchedAt := verifier.fetchedAt
	verifier.keysMu.RUnlock()
	if !fetchedAt.Equal(verifier.now()) {
		t.Fatal("background refresh did not replace the cache after request cancellation")
	}
}

func TestCatalogVerifierRefreshesStaleCacheForUnknownKey(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, minimumCatalogRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	var fetches atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		fetches.Add(1)
		writeTestJWKS(t, w, "rotated", &key.PublicKey)
	}))
	defer server.Close()
	now := time.Now().UTC()
	verifier := newKeycloakCatalogVerifier(AccountAuthConfig{JWKSURL: server.URL})
	verifier.now = func() time.Time { return now }
	verifier.keys["active"] = &key.PublicKey
	verifier.fetchedAt = now.Add(-verifier.cfg.JWKSCacheTTL)
	got, err := verifier.signingKey(context.Background(), "rotated", false)
	if err != nil || !key.PublicKey.Equal(got) {
		t.Fatalf("unknown kid did not refresh the stale cache: key=%v err=%v", got, err)
	}
	if got := fetches.Load(); got != 1 {
		t.Fatalf("unknown kid fetched JWKS %d times, want 1", got)
	}
}

func TestCatalogVerifierThrottlesFailedColdAndStaleJWKSRefreshes(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, minimumCatalogRSAKeyBits)
	if err != nil {
		t.Fatal(err)
	}
	var fetches atomic.Int32
	var healthy atomic.Bool
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		fetches.Add(1)
		if !healthy.Load() {
			http.Error(w, "temporarily unavailable", http.StatusServiceUnavailable)
			return
		}
		writeTestJWKS(t, w, "active", &key.PublicKey)
	}))
	defer server.Close()

	baseTime := time.Date(2026, time.August, 18, 12, 0, 0, 0, time.UTC)
	var nowNanos atomic.Int64
	nowNanos.Store(baseTime.UnixNano())
	verifier := newKeycloakCatalogVerifier(AccountAuthConfig{
		Issuer: "https://identity.example.test/realms/openiptv", JWKSURL: server.URL,
		APIAudience: catalogAPIAudience, AllowedAZP: []string{"openiptv-tv"},
		JWKSCacheTTL: time.Minute,
	})
	verifier.now = func() time.Time { return time.Unix(0, nowNanos.Load()).UTC() }
	token := signCatalogTestToken(t, key, "active", map[string]any{
		"iss": verifier.cfg.Issuer, "sub": "account-A", "aud": catalogAPIAudience,
		"azp": "openiptv-tv", "exp": baseTime.Add(48 * time.Hour).Unix(),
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
	nowNanos.Store(baseTime.Add(catalogJWKSRefreshCooldown + time.Millisecond).UnixNano())
	if _, err = verifier.Verify(context.Background(), token); err == nil {
		t.Fatal("cold-cache retry unexpectedly succeeded while JWKS remained unavailable")
	}
	if got := fetches.Load(); got != 2 {
		t.Fatalf("cold-cache next-cooldown requests=%d, want 2", got)
	}

	healthy.Store(true)
	nowNanos.Store(baseTime.Add(2*catalogJWKSRefreshCooldown + 2*time.Millisecond).UnixNano())
	if _, err = verifier.Verify(context.Background(), token); err != nil {
		t.Fatalf("healthy cold-cache recovery failed: %v", err)
	}
	if got := fetches.Load(); got != 3 {
		t.Fatalf("healthy recovery requests=%d, want 3", got)
	}
	verifier.keysMu.RLock()
	lastGoodKey := verifier.keys["active"]
	lastGoodFetch := verifier.fetchedAt
	verifier.keysMu.RUnlock()

	healthy.Store(false)
	nowNanos.Store(lastGoodFetch.Add(verifier.cfg.JWKSCacheTTL + time.Millisecond).UnixNano())
	verifyConcurrently(true)
	verifier.refreshMu.Lock()
	verifier.refreshMu.Unlock()
	for attempt := 0; attempt < 5; attempt++ {
		if _, err = verifier.Verify(context.Background(), token); err != nil {
			t.Fatalf("stale-cache verification failed during JWKS outage: %v", err)
		}
	}
	verifier.refreshMu.Lock()
	verifier.refreshMu.Unlock()
	if got := fetches.Load(); got != 4 {
		t.Fatalf("stale-cache 503 requests=%d, want 4", got)
	}
	verifier.keysMu.RLock()
	preservedKey := verifier.keys["active"]
	preservedFetch := verifier.fetchedAt
	verifier.keysMu.RUnlock()
	if preservedKey != lastGoodKey || !preservedFetch.Equal(lastGoodFetch) {
		t.Fatal("failed stale refresh replaced the last-good JWKS generation")
	}

	nowNanos.Store(lastGoodFetch.Add(catalogJWKSMaxCacheAge).UnixNano())
	verifyConcurrently(false)
	if _, err = verifier.Verify(context.Background(), token); !errors.Is(err, errCatalogVerificationUnavailable) {
		t.Fatalf("hard-expired cache did not fail closed during JWKS outage: %v", err)
	}
	if got := fetches.Load(); got != 5 {
		t.Fatalf("hard-expired cache requests=%d, want 5", got)
	}
}

func cloneCatalogClaims(source map[string]any) map[string]any {
	clone := make(map[string]any, len(source))
	for key, value := range source {
		clone[key] = value
	}
	return clone
}

func signCatalogTestToken(t *testing.T, key *rsa.PrivateKey, keyID string, claims map[string]any) string {
	t.Helper()
	headerBytes, err := json.Marshal(map[string]any{"alg": "RS256", "kid": keyID, "typ": "JWT"})
	if err != nil {
		t.Fatal(err)
	}
	claimsBytes, err := json.Marshal(claims)
	if err != nil {
		t.Fatal(err)
	}
	header := base64.RawURLEncoding.EncodeToString(headerBytes)
	payload := base64.RawURLEncoding.EncodeToString(claimsBytes)
	digest := sha256.Sum256([]byte(header + "." + payload))
	signature, err := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, digest[:])
	if err != nil {
		t.Fatal(err)
	}
	return header + "." + payload + "." + base64.RawURLEncoding.EncodeToString(signature)
}

func writeTestJWKS(t *testing.T, w http.ResponseWriter, keyID string, key *rsa.PublicKey) {
	t.Helper()
	exponent := big.NewInt(int64(key.E)).Bytes()
	if err := json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]any{{
		"kty": "RSA", "kid": keyID, "use": "sig", "alg": "RS256",
		"n": base64.RawURLEncoding.EncodeToString(key.N.Bytes()),
		"e": base64.RawURLEncoding.EncodeToString(exponent),
	}}}); err != nil {
		t.Errorf("write JWKS: %v", err)
	}
}
