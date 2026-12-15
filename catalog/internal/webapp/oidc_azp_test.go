package webapp

import (
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"testing"
	"time"
)

func TestJWTVerifierEnforcesAuthorizedPartyWheneverPresent(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	verifier := &jwtVerifier{
		issuer: "https://identity.example.test/realms/openiptv", audience: "openiptv-web",
		now: func() time.Time { return now }, cacheTTL: time.Hour,
		keys: map[string]*rsa.PublicKey{"test-key": &key.PublicKey}, fetchedAt: now,
	}
	tests := []struct {
		name string
		aud  any
		azp  string
		ok   bool
	}{
		{name: "single audience without azp", aud: "openiptv-web", ok: true},
		{name: "single audience matching azp", aud: "openiptv-web", azp: "openiptv-web", ok: true},
		{name: "single audience mismatched azp", aud: "openiptv-web", azp: "another-client"},
		{name: "multiple audiences matching azp", aud: []string{"openiptv-web", "account-api"}, azp: "openiptv-web", ok: true},
		{name: "multiple audiences without azp", aud: []string{"openiptv-web", "account-api"}},
		{name: "multiple audiences mismatched azp", aud: []string{"openiptv-web", "account-api"}, azp: "another-client"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			token := signedOIDCTestToken(t, key, now, test.aud, test.azp)
			_, err := verifier.Verify(context.Background(), token, "expected-nonce")
			if (err == nil) != test.ok {
				t.Fatalf("Verify() error = %v, want success=%t", err, test.ok)
			}
		})
	}
}

func signedOIDCTestToken(t *testing.T, key *rsa.PrivateKey, now time.Time, aud any, azp string) string {
	t.Helper()
	header, _ := json.Marshal(map[string]any{"alg": "RS256", "kid": "test-key"})
	claims := map[string]any{
		"iss": "https://identity.example.test/realms/openiptv", "sub": "viewer", "aud": aud,
		"exp": now.Add(5 * time.Minute).Unix(), "nonce": "expected-nonce",
	}
	if azp != "" {
		claims["azp"] = azp
	}
	payload, _ := json.Marshal(claims)
	encodedHeader := base64.RawURLEncoding.EncodeToString(header)
	encodedPayload := base64.RawURLEncoding.EncodeToString(payload)
	signingInput := encodedHeader + "." + encodedPayload
	digest := sha256.Sum256([]byte(signingInput))
	signature, err := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, digest[:])
	if err != nil {
		t.Fatal(err)
	}
	return signingInput + "." + base64.RawURLEncoding.EncodeToString(signature)
}
