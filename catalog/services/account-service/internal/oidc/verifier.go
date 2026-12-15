package oidc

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
	"math/big"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	maximumAccessTokenBytes   = 16 << 10
	maximumJWKSBytes          = 1 << 20
	maximumKeyIDBytes         = 256
	minimumRSAKeyBits         = 2048
	jwksRefreshCooldown       = 5 * time.Second
	maximumNegativeKeyEntries = 1024
)

// ErrVerificationUnavailable means authorization could not be checked because
// the signing-key service is unavailable, not because credentials are invalid.
var ErrVerificationUnavailable = errors.New("account verification temporarily unavailable")
var errJWKSRefreshCoolingDown = fmt.Errorf("%w: JWKS refresh is cooling down", ErrVerificationUnavailable)

type VerifierConfig struct {
	Issuer                   string
	JWKSURL                  string
	RequiredAudience         string
	AllowedAuthorizedParties []string
	HTTPClient               *http.Client
	ClockSkew                time.Duration
	CacheTTL                 time.Duration
}
type Verifier struct {
	cfg                VerifierConfig
	now                func() time.Time
	refreshMu          sync.Mutex
	mu                 sync.RWMutex
	keys               map[string]*rsa.PublicKey
	missing            map[string]time.Time
	fetchedAt          time.Time
	lastRefreshAttempt time.Time
}
type Claims struct {
	Issuer          string      `json:"iss"`
	Subject         string      `json:"sub"`
	Audience        stringList  `json:"aud"`
	AuthorizedParty string      `json:"azp"`
	Expiration      json.Number `json:"exp"`
	NotBefore       json.Number `json:"nbf"`
	IssuedAt        json.Number `json:"iat"`
	Email           string      `json:"email"`
	EmailVerified   bool        `json:"email_verified"`
	Name            string      `json:"name"`
	Nonce           string      `json:"nonce"`
}
type stringList []string

func (s *stringList) UnmarshalJSON(b []byte) error {
	var one string
	if err := json.Unmarshal(b, &one); err == nil {
		if one == "" {
			return errors.New("JWT audience is empty")
		}
		*s = []string{one}
		return nil
	}
	var many []string
	if err := json.Unmarshal(b, &many); err != nil || len(many) == 0 {
		return errors.New("JWT audience is invalid")
	}
	seen := make(map[string]struct{}, len(many))
	for _, audience := range many {
		if audience == "" {
			return errors.New("JWT audience is empty")
		}
		if _, duplicate := seen[audience]; duplicate {
			return errors.New("JWT audience contains duplicates")
		}
		seen[audience] = struct{}{}
	}
	*s = many
	return nil
}

type jwks struct {
	Keys []jwk `json:"keys"`
}
type jwk struct {
	Kty string   `json:"kty"`
	Kid string   `json:"kid"`
	Use string   `json:"use"`
	Alg string   `json:"alg"`
	N   string   `json:"n"`
	E   string   `json:"e"`
	X5C []string `json:"x5c"`
}
type header struct {
	Alg string `json:"alg"`
	Kid string `json:"kid"`
	Typ string `json:"typ"`
}

func NewVerifier(cfg VerifierConfig) *Verifier {
	if cfg.HTTPClient == nil {
		cfg.HTTPClient = &http.Client{Timeout: 5 * time.Second}
	}
	if cfg.ClockSkew == 0 {
		cfg.ClockSkew = 60 * time.Second
	}
	if cfg.CacheTTL == 0 {
		cfg.CacheTTL = 10 * time.Minute
	}
	return &Verifier{
		cfg: cfg, now: time.Now, keys: map[string]*rsa.PublicKey{},
		missing: map[string]time.Time{},
	}
}
func (v *Verifier) Verify(ctx context.Context, raw string) (Claims, error) {
	var claims Claims
	if len(raw) == 0 || len(raw) > maximumAccessTokenBytes || strings.TrimSpace(raw) != raw {
		return claims, errors.New("malformed JWT")
	}
	parts := strings.Split(raw, ".")
	if len(parts) != 3 || parts[0] == "" || parts[1] == "" || parts[2] == "" {
		return claims, errors.New("malformed JWT")
	}
	hb, err := base64.RawURLEncoding.DecodeString(parts[0])
	if err != nil {
		return claims, errors.New("malformed JWT header")
	}
	var h header
	if decodeSingleJSON(hb, &h) != nil {
		return claims, errors.New("malformed JWT header")
	}
	if h.Alg != "RS256" || h.Kid == "" || len(h.Kid) > maximumKeyIDBytes ||
		(h.Typ != "" && !strings.EqualFold(h.Typ, "JWT")) {
		return claims, errors.New("unsupported JWT signing algorithm")
	}
	key, err := v.key(ctx, h.Kid, false)
	if err != nil {
		return claims, err
	}
	sig, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return claims, errors.New("malformed JWT signature")
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if err = rsa.VerifyPKCS1v15(key, crypto.SHA256, digest[:], sig); err != nil {
		key, refreshErr := v.key(ctx, h.Kid, true)
		if refreshErr != nil {
			return claims, refreshErr
		}
		if err = rsa.VerifyPKCS1v15(key, crypto.SHA256, digest[:], sig); err != nil {
			return claims, errors.New("JWT signature verification failed")
		}
	}
	pb, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return claims, errors.New("malformed JWT claims")
	}
	if err = decodeSingleJSON(pb, &claims); err != nil {
		return claims, errors.New("malformed JWT claims")
	}
	now := v.now().UTC()
	exp, err := numberTime(claims.Expiration)
	if err != nil || !now.Before(exp.Add(v.cfg.ClockSkew)) {
		return claims, errors.New("JWT is expired")
	}
	if claims.NotBefore != "" {
		nbf, err := numberTime(claims.NotBefore)
		if err != nil || now.Add(v.cfg.ClockSkew).Before(nbf) {
			return claims, errors.New("JWT is not active")
		}
	}
	if claims.Issuer != v.cfg.Issuer {
		return claims, errors.New("JWT issuer mismatch")
	}
	if err := validateSubject(claims.Subject); err != nil {
		return claims, err
	}
	if v.cfg.RequiredAudience != "" && !contains(claims.Audience, v.cfg.RequiredAudience) {
		return claims, errors.New("JWT audience mismatch")
	}
	if len(v.cfg.AllowedAuthorizedParties) > 0 && !contains(v.cfg.AllowedAuthorizedParties, claims.AuthorizedParty) {
		return claims, errors.New("JWT authorized party is not allowed")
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

func validateSubject(subject string) error {
	if subject == "" || len(subject) > 512 || strings.TrimSpace(subject) != subject ||
		strings.ContainsAny(subject, "\r\n\t\x00") {
		return errors.New("JWT subject is invalid")
	}
	return nil
}

func numberTime(n json.Number) (time.Time, error) {
	if n == "" {
		return time.Time{}, errors.New("missing numeric date")
	}
	i, err := strconv.ParseInt(string(n), 10, 64)
	if err != nil || i <= 0 {
		return time.Time{}, errors.New("invalid numeric date")
	}
	return time.Unix(i, 0), nil
}
func contains(xs []string, want string) bool {
	for _, x := range xs {
		if x == want {
			return true
		}
	}
	return false
}
func (v *Verifier) key(ctx context.Context, kid string, force bool) (*rsa.PublicKey, error) {
	v.mu.RLock()
	key := v.keys[kid]
	now := v.now()
	cacheAge := now.Sub(v.fetchedAt)
	fresh := !v.fetchedAt.IsZero() && cacheAge >= 0 && cacheAge < v.cfg.CacheTTL
	missingAt, knownMissing := v.missing[kid]
	fetchedAt := v.fetchedAt
	v.mu.RUnlock()
	if force {
		return v.refreshKnownKey(ctx, kid, fetchedAt)
	}
	if key != nil && fresh {
		return key, nil
	}
	if key == nil && fresh && knownMissing && missingAt.Equal(fetchedAt) &&
		cacheAge < jwksRefreshCooldown {
		return nil, errors.New("JWT signing key was not found")
	}
	if key == nil && fresh {
		return v.refreshUnknownKey(ctx, kid, fetchedAt)
	}
	if err := v.refreshKeys(ctx); err != nil {
		return nil, err
	}
	v.mu.RLock()
	key = v.keys[kid]
	v.mu.RUnlock()
	if key == nil {
		v.rememberMissing(kid)
		return nil, errors.New("JWT signing key was not found")
	}
	return key, nil
}

func (v *Verifier) refreshKnownKey(ctx context.Context, kid string, observedFetch time.Time) (*rsa.PublicKey, error) {
	v.refreshMu.Lock()
	defer v.refreshMu.Unlock()

	v.mu.RLock()
	key := v.keys[kid]
	currentFetch := v.fetchedAt
	v.mu.RUnlock()
	if !currentFetch.Equal(observedFetch) {
		if key == nil {
			return nil, errors.New("JWT signing key was not found")
		}
		return key, nil
	}
	if err := v.fetchKeysWithCooldownLocked(ctx); err != nil {
		if errors.Is(err, errJWKSRefreshCoolingDown) && key != nil {
			return key, nil
		}
		return nil, err
	}
	v.mu.RLock()
	key = v.keys[kid]
	v.mu.RUnlock()
	if key == nil {
		v.rememberMissing(kid)
		return nil, errors.New("JWT signing key was not found")
	}
	return key, nil
}

func (v *Verifier) refreshUnknownKey(ctx context.Context, kid string, observedFetch time.Time) (*rsa.PublicKey, error) {
	v.refreshMu.Lock()
	defer v.refreshMu.Unlock()

	v.mu.RLock()
	key := v.keys[kid]
	currentFetch := v.fetchedAt
	v.mu.RUnlock()
	if key != nil {
		return key, nil
	}
	if !currentFetch.Equal(observedFetch) {
		v.rememberMissing(kid)
		return nil, errors.New("JWT signing key was not found")
	}
	if err := v.fetchKeysWithCooldownLocked(ctx); err != nil {
		return nil, err
	}
	v.mu.RLock()
	key = v.keys[kid]
	v.mu.RUnlock()
	if key == nil {
		v.rememberMissing(kid)
		return nil, errors.New("JWT signing key was not found")
	}
	return key, nil
}

func (v *Verifier) rememberMissing(kid string) {
	v.mu.Lock()
	if len(v.missing) >= maximumNegativeKeyEntries {
		v.missing = make(map[string]time.Time)
	}
	v.missing[kid] = v.fetchedAt
	v.mu.Unlock()
}

func (v *Verifier) refreshKeys(ctx context.Context) error {
	v.refreshMu.Lock()
	defer v.refreshMu.Unlock()
	v.mu.RLock()
	age := v.now().Sub(v.fetchedAt)
	fresh := !v.fetchedAt.IsZero() && age >= 0 && age < v.cfg.CacheTTL
	v.mu.RUnlock()
	if fresh {
		return nil
	}
	return v.fetchKeysWithCooldownLocked(ctx)
}

// fetchKeysWithCooldownLocked gates every network attempt, including cold and
// ordinary TTL refreshes. The caller holds refreshMu.
func (v *Verifier) fetchKeysWithCooldownLocked(ctx context.Context) error {
	v.mu.Lock()
	now := v.now()
	if !v.lastRefreshAttempt.IsZero() && now.Before(v.lastRefreshAttempt.Add(jwksRefreshCooldown)) {
		v.mu.Unlock()
		return errJWKSRefreshCoolingDown
	}
	v.lastRefreshAttempt = now
	v.mu.Unlock()
	return v.fetchKeysLocked(ctx)
}

// fetchKeysLocked atomically replaces one JWKS cache generation. The caller
// holds refreshMu so concurrent verification cannot amplify network refreshes.
func (v *Verifier) fetchKeysLocked(ctx context.Context) (err error) {
	defer func() {
		if err != nil {
			err = fmt.Errorf("%w: %v", ErrVerificationUnavailable, err)
		}
	}()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, v.cfg.JWKSURL, nil)
	if err != nil {
		return errors.New("JWKS request could not be created")
	}
	req.Header.Set("Accept", "application/json")
	resp, err := v.cfg.HTTPClient.Do(req)
	if err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return errors.New("JWKS request timed out")
		}
		return errors.New("JWKS request failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("JWKS request returned status %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maximumJWKSBytes+1))
	if err != nil || len(body) > maximumJWKSBytes {
		return errors.New("JWKS response is invalid")
	}
	var set jwks
	if err = decodeSingleJSON(body, &set); err != nil {
		return errors.New("JWKS response is invalid")
	}
	keys := map[string]*rsa.PublicKey{}
	for _, j := range set.Keys {
		if j.Kid == "" || len(j.Kid) > maximumKeyIDBytes || j.Kty != "RSA" ||
			(j.Use != "" && j.Use != "sig") || (j.Alg != "" && j.Alg != "RS256") {
			continue
		}
		if _, duplicate := keys[j.Kid]; duplicate {
			return errors.New("JWKS contains a duplicate key identifier")
		}
		key, err := rsaKey(j)
		if err == nil && key.N.BitLen() >= minimumRSAKeyBits {
			keys[j.Kid] = key
		}
	}
	if len(keys) == 0 {
		return errors.New("JWKS contained no usable RSA keys")
	}
	v.mu.Lock()
	v.keys = keys
	v.missing = make(map[string]time.Time)
	v.fetchedAt = v.now()
	v.mu.Unlock()
	return nil
}
func rsaKey(j jwk) (*rsa.PublicKey, error) {
	if len(j.X5C) > 0 {
		der, err := base64.StdEncoding.DecodeString(j.X5C[0])
		if err == nil {
			cert, err := x509.ParseCertificate(der)
			if err == nil {
				if key, ok := cert.PublicKey.(*rsa.PublicKey); ok && key.E >= 3 && key.E%2 == 1 {
					return key, nil
				}
			}
		}
	}
	nb, err := base64.RawURLEncoding.DecodeString(j.N)
	if err != nil || len(nb) == 0 {
		return nil, errors.New("invalid RSA modulus")
	}
	eb, err := base64.RawURLEncoding.DecodeString(j.E)
	if err != nil || len(eb) == 0 || len(eb) > 4 {
		return nil, errors.New("invalid RSA exponent")
	}
	e := 0
	for _, b := range eb {
		e = (e << 8) + int(b)
	}
	if e < 3 || e%2 == 0 {
		return nil, errors.New("invalid RSA exponent")
	}
	return &rsa.PublicKey{N: new(big.Int).SetBytes(nb), E: e}, nil
}
