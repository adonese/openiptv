package main

import (
	"context"
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math/big"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	maximumCatalogAccessTokenBytes = 16 << 10
	maximumCatalogJWKSBytes        = 1 << 20
	minimumCatalogRSAKeyBits       = 2048
	catalogJWKSRefreshCooldown     = 5 * time.Second
	catalogJWKSRequestTimeout      = 5 * time.Second
	catalogJWKSMaxCacheAge         = 24 * time.Hour
)

var errCatalogVerificationUnavailable = errors.New("account verification temporarily unavailable")
var errCatalogJWKSRefreshCoolingDown = fmt.Errorf("%w: JWKS refresh is cooling down", errCatalogVerificationUnavailable)

// A dependency outage is not evidence that the caller's credentials are invalid.
// Keep authorization closed while allowing clients to retain and retry their session.
func writeCatalogVerificationError(w http.ResponseWriter, r *http.Request, err error) {
	if errors.Is(err, errCatalogVerificationUnavailable) {
		log.Printf("event=account_verification_unavailable method=%s path=%q error=%q", r.Method, r.URL.Path, err)
		w.Header().Set("Retry-After", "5")
		writeErrorMessage(w, http.StatusServiceUnavailable, "Account verification is temporarily unavailable. Try again shortly.")
		return
	}
	writeBearerUnauthorized(w)
}

type catalogAccessClaims struct {
	Issuer          string          `json:"iss"`
	Subject         string          `json:"sub"`
	Audience        catalogAudience `json:"aud"`
	AuthorizedParty string          `json:"azp"`
	Expiration      json.Number     `json:"exp"`
	NotBefore       json.Number     `json:"nbf"`
}

type catalogAudience []string

func (a *catalogAudience) UnmarshalJSON(data []byte) error {
	var single string
	if err := json.Unmarshal(data, &single); err == nil {
		if single == "" {
			return errors.New("JWT audience is empty")
		}
		*a = []string{single}
		return nil
	}
	var multiple []string
	if err := json.Unmarshal(data, &multiple); err != nil || len(multiple) == 0 {
		return errors.New("JWT audience is invalid")
	}
	seen := make(map[string]struct{}, len(multiple))
	for _, audience := range multiple {
		if audience == "" {
			return errors.New("JWT audience is empty")
		}
		if _, duplicate := seen[audience]; duplicate {
			return errors.New("JWT audience contains duplicates")
		}
		seen[audience] = struct{}{}
	}
	*a = multiple
	return nil
}

type catalogJWTHeader struct {
	Algorithm string `json:"alg"`
	KeyID     string `json:"kid"`
	Type      string `json:"typ"`
}

type catalogJWKSet struct {
	Keys []catalogJWK `json:"keys"`
}

type catalogJWK struct {
	KeyType   string   `json:"kty"`
	KeyID     string   `json:"kid"`
	Use       string   `json:"use"`
	Algorithm string   `json:"alg"`
	Modulus   string   `json:"n"`
	Exponent  string   `json:"e"`
	Chain     []string `json:"x5c"`
}

type catalogTokenVerifier interface {
	Verify(context.Context, string) (catalogAccessClaims, error)
}

type keycloakCatalogVerifier struct {
	cfg                AccountAuthConfig
	client             *http.Client
	now                func() time.Time
	refreshMu          sync.Mutex
	keysMu             sync.RWMutex
	keys               map[string]*rsa.PublicKey
	missing            map[string]time.Time
	fetchedAt          time.Time
	lastRefreshAttempt time.Time
}

func newKeycloakCatalogVerifier(cfg AccountAuthConfig) *keycloakCatalogVerifier {
	if cfg.APIAudience == "" {
		cfg.APIAudience = catalogAPIAudience
	}
	if cfg.ClockSkew == 0 {
		cfg.ClockSkew = time.Minute
	}
	if cfg.JWKSCacheTTL == 0 {
		cfg.JWKSCacheTTL = 10 * time.Minute
	}
	return &keycloakCatalogVerifier{
		cfg:     cfg,
		client:  &http.Client{Timeout: catalogJWKSRequestTimeout},
		now:     time.Now,
		keys:    make(map[string]*rsa.PublicKey),
		missing: make(map[string]time.Time),
	}
}

func (v *keycloakCatalogVerifier) Verify(ctx context.Context, raw string) (catalogAccessClaims, error) {
	var claims catalogAccessClaims
	if len(raw) == 0 || len(raw) > maximumCatalogAccessTokenBytes || strings.TrimSpace(raw) != raw {
		return claims, errors.New("malformed JWT")
	}
	parts := strings.Split(raw, ".")
	if len(parts) != 3 || parts[0] == "" || parts[1] == "" || parts[2] == "" {
		return claims, errors.New("malformed JWT")
	}
	headerBytes, err := base64.RawURLEncoding.DecodeString(parts[0])
	if err != nil {
		return claims, errors.New("malformed JWT header")
	}
	var header catalogJWTHeader
	if err := decodeSingleJSON(headerBytes, &header); err != nil {
		return claims, errors.New("malformed JWT header")
	}
	if header.Algorithm != "RS256" || header.KeyID == "" || len(header.KeyID) > 256 ||
		(header.Type != "" && !strings.EqualFold(header.Type, "JWT")) {
		return claims, errors.New("unsupported JWT header")
	}

	key, err := v.signingKey(ctx, header.KeyID, false)
	if err != nil {
		return claims, err
	}
	if err := verifyCatalogSignature(key, parts); err != nil {
		key, refreshErr := v.signingKey(ctx, header.KeyID, true)
		if refreshErr != nil {
			return claims, refreshErr
		}
		if verifyCatalogSignature(key, parts) != nil {
			return claims, errors.New("JWT signature verification failed")
		}
	}

	claimsBytes, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil || decodeSingleJSON(claimsBytes, &claims) != nil {
		return claims, errors.New("malformed JWT claims")
	}
	if claims.Issuer != v.cfg.Issuer {
		return claims, errors.New("JWT issuer mismatch")
	}
	if err := validateCatalogSubject(claims.Subject); err != nil {
		return claims, err
	}
	if !catalogStringContains(claims.Audience, v.cfg.APIAudience) {
		return claims, errors.New("JWT audience mismatch")
	}
	if claims.AuthorizedParty == "" || !catalogStringContains(v.cfg.AllowedAZP, claims.AuthorizedParty) {
		return claims, errors.New("JWT authorized party is not allowed")
	}
	expiresAt, err := catalogNumericDate(claims.Expiration)
	if err != nil {
		return claims, errors.New("JWT expiration is invalid")
	}
	now := v.now().UTC()
	if !now.Before(expiresAt.Add(v.cfg.ClockSkew)) {
		return claims, errors.New("JWT is expired")
	}
	if claims.NotBefore != "" {
		notBefore, err := catalogNumericDate(claims.NotBefore)
		if err != nil {
			return claims, errors.New("JWT not-before is invalid")
		}
		if now.Add(v.cfg.ClockSkew).Before(notBefore) {
			return claims, errors.New("JWT is not active")
		}
	}
	return claims, nil
}

func decodeSingleJSON(data []byte, destination any) error {
	decoder := json.NewDecoder(strings.NewReader(string(data)))
	decoder.UseNumber()
	if err := decoder.Decode(destination); err != nil {
		return err
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		return errors.New("multiple JSON values")
	}
	return nil
}

func verifyCatalogSignature(key *rsa.PublicKey, parts []string) error {
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return err
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	return rsa.VerifyPKCS1v15(key, crypto.SHA256, digest[:], signature)
}

func validateCatalogSubject(subject string) error {
	if strings.TrimSpace(subject) != subject || subject == "" || len(subject) > 512 ||
		strings.ContainsAny(subject, "\r\n\t\x00") {
		return errors.New("JWT subject is invalid")
	}
	return nil
}

func catalogNumericDate(number json.Number) (time.Time, error) {
	if number == "" {
		return time.Time{}, errors.New("numeric date is missing")
	}
	seconds, err := strconv.ParseInt(string(number), 10, 64)
	if err != nil || seconds <= 0 {
		return time.Time{}, errors.New("numeric date is invalid")
	}
	return time.Unix(seconds, 0).UTC(), nil
}

func catalogStringContains(values []string, expected string) bool {
	for _, value := range values {
		if value == expected {
			return true
		}
	}
	return false
}

func (v *keycloakCatalogVerifier) signingKey(ctx context.Context, keyID string, force bool) (*rsa.PublicKey, error) {
	v.keysMu.RLock()
	key := v.keys[keyID]
	cacheAge := v.now().Sub(v.fetchedAt)
	fresh := cacheAge >= 0 && cacheAge < v.cfg.JWKSCacheTTL
	missingAt, knownMissing := v.missing[keyID]
	fetchedAt := v.fetchedAt
	v.keysMu.RUnlock()
	if force {
		return v.refreshKnownKey(ctx, keyID, fetchedAt)
	}
	if key != nil && cacheAge >= 0 && cacheAge < catalogJWKSMaxCacheAge {
		if !fresh {
			v.refreshKeysInBackground()
		}
		return key, nil
	}
	if key == nil && fresh && knownMissing && missingAt.Equal(fetchedAt) &&
		cacheAge < catalogJWKSRefreshCooldown {
		return nil, errors.New("JWT signing key was not found")
	}
	// A fresh cache miss is the key-rotation signal. Force exactly one refresh
	// for this kid and cache the negative lookup for this JWKS generation.
	if key == nil && fresh {
		return v.refreshUnknownKey(ctx, keyID, fetchedAt)
	}
	if err := v.refreshKeys(ctx); err != nil {
		return nil, err
	}
	v.keysMu.RLock()
	key = v.keys[keyID]
	v.keysMu.RUnlock()
	if key == nil {
		v.rememberMissingKey(keyID)
		return nil, errors.New("JWT signing key was not found")
	}
	return key, nil
}

func (v *keycloakCatalogVerifier) refreshKnownKey(ctx context.Context, keyID string, observedFetch time.Time) (*rsa.PublicKey, error) {
	v.refreshMu.Lock()
	defer v.refreshMu.Unlock()

	v.keysMu.RLock()
	key := v.keys[keyID]
	currentFetch := v.fetchedAt
	v.keysMu.RUnlock()
	// A bad signature is attacker-controlled too. Permit at most one JWKS
	// refresh per global cooldown, then verify again against whichever cache
	// generation won the refresh race.
	if !currentFetch.Equal(observedFetch) {
		if key == nil {
			return nil, errors.New("JWT signing key was not found")
		}
		return key, nil
	}
	if err := v.fetchKeysWithCooldownLocked(ctx); err != nil {
		if errors.Is(err, errCatalogJWKSRefreshCoolingDown) && key != nil {
			return key, nil
		}
		return nil, err
	}
	v.keysMu.RLock()
	key = v.keys[keyID]
	v.keysMu.RUnlock()
	if key == nil {
		v.rememberMissingKey(keyID)
		return nil, errors.New("JWT signing key was not found")
	}
	return key, nil
}

func (v *keycloakCatalogVerifier) refreshUnknownKey(ctx context.Context, keyID string, observedFetch time.Time) (*rsa.PublicKey, error) {
	v.refreshMu.Lock()
	defer v.refreshMu.Unlock()

	v.keysMu.RLock()
	key := v.keys[keyID]
	currentFetch := v.fetchedAt
	v.keysMu.RUnlock()
	if key != nil {
		return key, nil
	}
	// Never let attacker-controlled, distinct kid values amplify outbound JWKS
	// requests. A rotated key can be discovered after at most this short
	// cooldown, while ordinary TTL expiry remains the freshness trigger.
	if !currentFetch.Equal(observedFetch) {
		v.rememberMissingKey(keyID)
		return nil, errors.New("JWT signing key was not found")
	}
	if err := v.fetchKeysWithCooldownLocked(ctx); err != nil {
		return nil, err
	}
	v.keysMu.RLock()
	key = v.keys[keyID]
	v.keysMu.RUnlock()
	if key == nil {
		v.rememberMissingKey(keyID)
		return nil, errors.New("JWT signing key was not found")
	}
	return key, nil
}

func (v *keycloakCatalogVerifier) rememberMissingKey(keyID string) {
	v.keysMu.Lock()
	if len(v.missing) >= 1024 {
		v.missing = make(map[string]time.Time)
	}
	v.missing[keyID] = v.fetchedAt
	v.keysMu.Unlock()
}

func (v *keycloakCatalogVerifier) refreshKeysInBackground() {
	// Share the rotation lock without making cached-key requests wait for it.
	if !v.refreshMu.TryLock() {
		return
	}
	go func() {
		defer v.refreshMu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), catalogJWKSRequestTimeout)
		defer cancel()
		if err := v.refreshKeysLocked(ctx); err != nil && !errors.Is(err, errCatalogJWKSRefreshCoolingDown) {
			log.Printf("event=account_jwks_refresh_failed error=%q", err)
		}
	}()
}

func (v *keycloakCatalogVerifier) refreshKeys(ctx context.Context) error {
	v.refreshMu.Lock()
	defer v.refreshMu.Unlock()
	return v.refreshKeysLocked(ctx)
}

func (v *keycloakCatalogVerifier) refreshKeysLocked(ctx context.Context) error {
	v.keysMu.RLock()
	age := v.now().Sub(v.fetchedAt)
	fresh := !v.fetchedAt.IsZero() && age >= 0 && age < v.cfg.JWKSCacheTTL && age < catalogJWKSMaxCacheAge
	v.keysMu.RUnlock()
	if fresh {
		return nil
	}
	return v.fetchKeysWithCooldownLocked(ctx)
}

// fetchKeysWithCooldownLocked gates every network attempt, including cold and
// ordinary TTL refreshes. The caller holds refreshMu.
func (v *keycloakCatalogVerifier) fetchKeysWithCooldownLocked(ctx context.Context) error {
	v.keysMu.Lock()
	now := v.now()
	if !v.lastRefreshAttempt.IsZero() && now.Before(v.lastRefreshAttempt.Add(catalogJWKSRefreshCooldown)) {
		v.keysMu.Unlock()
		return errCatalogJWKSRefreshCoolingDown
	}
	v.lastRefreshAttempt = now
	v.keysMu.Unlock()
	return v.fetchKeysLocked(ctx)
}

// fetchKeysLocked replaces the current key generation. The caller holds
// refreshMu, preventing concurrent cache replacement and duplicate refreshes.
func (v *keycloakCatalogVerifier) fetchKeysLocked(ctx context.Context) (err error) {
	defer func() {
		if err != nil {
			err = fmt.Errorf("%w: %v", errCatalogVerificationUnavailable, err)
		}
	}()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, v.cfg.JWKSURL, nil)
	if err != nil {
		return errors.New("JWKS request could not be created")
	}
	request.Header.Set("Accept", "application/json")
	response, err := v.client.Do(request)
	if err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return errors.New("JWKS request timed out")
		}
		return errors.New("JWKS request failed")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("JWKS request returned status %d", response.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, maximumCatalogJWKSBytes+1))
	if err != nil || len(body) > maximumCatalogJWKSBytes {
		return errors.New("JWKS response is invalid")
	}
	var set catalogJWKSet
	if err := decodeSingleJSON(body, &set); err != nil {
		return errors.New("JWKS response is invalid")
	}
	keys := make(map[string]*rsa.PublicKey, len(set.Keys))
	for _, candidate := range set.Keys {
		if candidate.KeyID == "" || candidate.KeyType != "RSA" ||
			(candidate.Use != "" && candidate.Use != "sig") ||
			(candidate.Algorithm != "" && candidate.Algorithm != "RS256") {
			continue
		}
		if _, duplicate := keys[candidate.KeyID]; duplicate {
			return errors.New("JWKS contains a duplicate key identifier")
		}
		key, err := catalogRSAKey(candidate)
		if err == nil && key.N.BitLen() >= minimumCatalogRSAKeyBits {
			keys[candidate.KeyID] = key
		}
	}
	if len(keys) == 0 {
		return errors.New("JWKS contains no usable signing keys")
	}
	v.keysMu.Lock()
	v.keys = keys
	v.missing = make(map[string]time.Time)
	v.fetchedAt = v.now()
	v.keysMu.Unlock()
	return nil
}

func catalogRSAKey(jwk catalogJWK) (*rsa.PublicKey, error) {
	if len(jwk.Chain) > 0 {
		certificateBytes, err := base64.StdEncoding.DecodeString(jwk.Chain[0])
		if err == nil {
			certificate, parseErr := x509.ParseCertificate(certificateBytes)
			if parseErr == nil {
				if key, ok := certificate.PublicKey.(*rsa.PublicKey); ok && key.E >= 3 {
					return key, nil
				}
			}
		}
	}
	modulus, err := base64.RawURLEncoding.DecodeString(jwk.Modulus)
	if err != nil || len(modulus) == 0 {
		return nil, errors.New("invalid RSA modulus")
	}
	exponentBytes, err := base64.RawURLEncoding.DecodeString(jwk.Exponent)
	if err != nil || len(exponentBytes) == 0 || len(exponentBytes) > 4 {
		return nil, errors.New("invalid RSA exponent")
	}
	exponent := 0
	for _, value := range exponentBytes {
		exponent = exponent<<8 | int(value)
	}
	if exponent < 3 || exponent%2 == 0 {
		return nil, errors.New("invalid RSA exponent")
	}
	return &rsa.PublicKey{N: new(big.Int).SetBytes(modulus), E: exponent}, nil
}

func strictBearerCredential(request *http.Request) (string, bool) {
	values := request.Header.Values("Authorization")
	if len(values) != 1 || strings.Contains(values[0], ",") {
		return "", false
	}
	scheme, credential, found := strings.Cut(strings.TrimSpace(values[0]), " ")
	if !found || !strings.EqualFold(scheme, "Bearer") || credential == "" ||
		strings.TrimSpace(credential) != credential || strings.ContainsAny(credential, " \t\r\n") {
		return "", false
	}
	return credential, true
}
