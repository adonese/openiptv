package config

import (
	"encoding/base64"
	"errors"
	"fmt"
	"net/url"
	"os"
	"strconv"
	"strings"
)

type Config struct {
	ListenAddress          string
	DatabaseURL            string
	PublicBaseURL          string
	OIDCIssuer             string
	OIDCJWKSURL            string
	APIAudience            string
	AllowedAZP             []string
	OIDCAuthorizationURL   string
	OIDCTokenURL           string
	PortalClientID         string
	PortalClientSecret     string
	PortalRedirectURL      string
	PortalSessionHours     int
	CookieSecure           bool
	CookieEncryptionKey    []byte
	CredentialKeysJSON     string
	ActiveCredentialKeyID  string
	IdempotencyKeysJSON    string
	ActiveIdempotencyKeyID string
	AllowedOrigins         []string
	MaxProvidersPerAccount int
}

// Load reads environment variables for container and local-development use.
// Production deployments should prefer LoadFiles so secrets stay encrypted at
// rest and are decrypted only in accountd memory.
func Load() (Config, error) {
	c := Config{
		ListenAddress:          env("ACCOUNT_LISTEN_ADDRESS", ":8080"),
		DatabaseURL:            os.Getenv("ACCOUNT_DATABASE_URL"),
		PublicBaseURL:          strings.TrimRight(os.Getenv("ACCOUNT_PUBLIC_BASE_URL"), "/"),
		OIDCIssuer:             strings.TrimRight(os.Getenv("ACCOUNT_OIDC_ISSUER"), "/"),
		OIDCJWKSURL:            os.Getenv("ACCOUNT_OIDC_JWKS_URL"),
		APIAudience:            env("ACCOUNT_OIDC_API_AUDIENCE", "openiptv-account-api"),
		AllowedAZP:             csv(env("ACCOUNT_OIDC_ALLOWED_AZP", "openiptv-tv,openiptv-mobile,openiptv-account-web")),
		OIDCAuthorizationURL:   os.Getenv("ACCOUNT_OIDC_AUTHORIZATION_URL"),
		OIDCTokenURL:           os.Getenv("ACCOUNT_OIDC_TOKEN_URL"),
		PortalClientID:         env("ACCOUNT_PORTAL_CLIENT_ID", "openiptv-account-web"),
		PortalClientSecret:     os.Getenv("ACCOUNT_PORTAL_CLIENT_SECRET"),
		PortalRedirectURL:      os.Getenv("ACCOUNT_PORTAL_REDIRECT_URL"),
		PortalSessionHours:     envInt("ACCOUNT_PORTAL_SESSION_HOURS", 8),
		CookieSecure:           envBool("ACCOUNT_COOKIE_SECURE", true),
		CredentialKeysJSON:     os.Getenv("ACCOUNT_CREDENTIAL_KEYS_JSON"),
		ActiveCredentialKeyID:  os.Getenv("ACCOUNT_CREDENTIAL_ACTIVE_KEY_ID"),
		IdempotencyKeysJSON:    os.Getenv("ACCOUNT_IDEMPOTENCY_KEYS_JSON"),
		ActiveIdempotencyKeyID: os.Getenv("ACCOUNT_IDEMPOTENCY_ACTIVE_KEY_ID"),
		AllowedOrigins:         csv(os.Getenv("ACCOUNT_ALLOWED_ORIGINS")),
		MaxProvidersPerAccount: envInt("ACCOUNT_MAX_PROVIDERS_PER_ACCOUNT", 20),
	}
	return validate(c, os.Getenv("ACCOUNT_COOKIE_ENCRYPTION_KEY"))
}

func validate(c Config, rawCookieKey string) (Config, error) {
	c.ListenAddress = strings.TrimSpace(c.ListenAddress)
	c.DatabaseURL = strings.TrimSpace(c.DatabaseURL)
	c.PublicBaseURL = strings.TrimRight(strings.TrimSpace(c.PublicBaseURL), "/")
	c.OIDCIssuer = strings.TrimRight(strings.TrimSpace(c.OIDCIssuer), "/")
	c.OIDCJWKSURL = strings.TrimSpace(c.OIDCJWKSURL)
	c.APIAudience = strings.TrimSpace(c.APIAudience)
	c.OIDCAuthorizationURL = strings.TrimSpace(c.OIDCAuthorizationURL)
	c.OIDCTokenURL = strings.TrimSpace(c.OIDCTokenURL)
	c.PortalClientID = strings.TrimSpace(c.PortalClientID)
	c.PortalClientSecret = strings.TrimSpace(c.PortalClientSecret)
	c.PortalRedirectURL = strings.TrimSpace(c.PortalRedirectURL)
	c.CredentialKeysJSON = strings.TrimSpace(c.CredentialKeysJSON)
	c.ActiveCredentialKeyID = strings.TrimSpace(c.ActiveCredentialKeyID)
	c.IdempotencyKeysJSON = strings.TrimSpace(c.IdempotencyKeysJSON)
	c.ActiveIdempotencyKeyID = strings.TrimSpace(c.ActiveIdempotencyKeyID)
	c.AllowedAZP = cleanList(c.AllowedAZP)
	c.AllowedOrigins = cleanList(c.AllowedOrigins)

	if c.PortalRedirectURL == "" && c.PublicBaseURL != "" {
		c.PortalRedirectURL = c.PublicBaseURL + "/portal/callback"
	}
	required := map[string]string{
		"database URL":              c.DatabaseURL,
		"public base URL":           c.PublicBaseURL,
		"OIDC issuer":               c.OIDCIssuer,
		"OIDC JWKS URL":             c.OIDCJWKSURL,
		"OIDC API audience":         c.APIAudience,
		"OIDC authorization URL":    c.OIDCAuthorizationURL,
		"OIDC token URL":            c.OIDCTokenURL,
		"portal client ID":          c.PortalClientID,
		"portal client secret":      c.PortalClientSecret,
		"portal redirect URL":       c.PortalRedirectURL,
		"credential keys JSON":      c.CredentialKeysJSON,
		"active credential key ID":  c.ActiveCredentialKeyID,
		"idempotency keys JSON":     c.IdempotencyKeysJSON,
		"active idempotency key ID": c.ActiveIdempotencyKeyID,
		"cookie encryption key":     rawCookieKey,
	}
	var errs []error
	for name, value := range required {
		if value == "" {
			errs = append(errs, fmt.Errorf("%s is required", name))
		}
	}
	for name, raw := range map[string]string{
		"public base URL":        c.PublicBaseURL,
		"OIDC issuer":            c.OIDCIssuer,
		"OIDC JWKS URL":          c.OIDCJWKSURL,
		"OIDC authorization URL": c.OIDCAuthorizationURL,
		"OIDC token URL":         c.OIDCTokenURL,
		"portal redirect URL":    c.PortalRedirectURL,
	} {
		if raw == "" {
			continue
		}
		u, err := url.Parse(raw)
		if err != nil || u.Scheme == "" || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" {
			errs = append(errs, fmt.Errorf("%s must be an absolute URL without credentials, query, or fragment", name))
		}
	}
	if len(c.AllowedAZP) == 0 {
		errs = append(errs, errors.New("at least one allowed OIDC authorized party is required"))
	}
	if rawCookieKey != "" {
		key, err := base64.StdEncoding.DecodeString(rawCookieKey)
		if err != nil || len(key) != 32 {
			errs = append(errs, errors.New("cookie encryption key must be base64 for exactly 32 bytes"))
		} else {
			c.CookieEncryptionKey = key
		}
	}
	if c.PortalSessionHours < 1 || c.PortalSessionHours > 168 {
		errs = append(errs, errors.New("portal session hours must be between 1 and 168"))
	}
	if c.MaxProvidersPerAccount < 1 || c.MaxProvidersPerAccount > 100 {
		errs = append(errs, errors.New("maximum providers per account must be between 1 and 100"))
	}
	for _, raw := range c.AllowedOrigins {
		u, err := url.Parse(raw)
		if err != nil || u.Scheme == "" || u.Host == "" || u.User != nil || u.Path != "" || u.RawQuery != "" || u.Fragment != "" {
			errs = append(errs, fmt.Errorf("allowed origin %q must contain only scheme and host", raw))
		}
	}
	return c, errors.Join(errs...)
}

func env(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
}

func csv(value string) []string {
	return cleanList(strings.Split(value, ","))
}

func cleanList(values []string) []string {
	out := make([]string, 0, len(values))
	seen := make(map[string]struct{}, len(values))
	for _, value := range values {
		value = strings.TrimSpace(value)
		if value == "" {
			continue
		}
		if _, duplicate := seen[value]; duplicate {
			continue
		}
		seen[value] = struct{}{}
		out = append(out, value)
	}
	return out
}

func envInt(name string, fallback int) int {
	value := os.Getenv(name)
	if value == "" {
		return fallback
	}
	number, err := strconv.Atoi(value)
	if err != nil {
		return fallback
	}
	return number
}

func envBool(name string, fallback bool) bool {
	value := os.Getenv(name)
	if value == "" {
		return fallback
	}
	parsed, err := strconv.ParseBool(value)
	if err != nil {
		return fallback
	}
	return parsed
}
