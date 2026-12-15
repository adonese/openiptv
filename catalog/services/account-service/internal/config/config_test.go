package config

import (
	"strings"
	"testing"
)

func TestValidateAcceptsAccountBasePath(t *testing.T) {
	config, err := validate(validConfig(), "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
	if err != nil {
		t.Fatal(err)
	}
	if config.PublicBaseURL != "https://iptv.example/account" {
		t.Fatalf("public base URL = %q", config.PublicBaseURL)
	}
	if config.PortalRedirectURL != "https://iptv.example/account/portal/callback" {
		t.Fatalf("portal redirect URL = %q", config.PortalRedirectURL)
	}
	if len(config.CookieEncryptionKey) != 32 {
		t.Fatalf("cookie key length = %d", len(config.CookieEncryptionKey))
	}
}

func TestValidateRejectsOriginWithPath(t *testing.T) {
	config := validConfig()
	config.AllowedOrigins = []string{"https://app.example/path"}
	_, err := validate(config, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
	if err == nil || !strings.Contains(err.Error(), "allowed origin") {
		t.Fatalf("error = %v", err)
	}
}

func TestValidateRequiresDedicatedIdempotencyKeyring(t *testing.T) {
	config := validConfig()
	config.IdempotencyKeysJSON = ""
	config.ActiveIdempotencyKeyID = ""
	_, err := validate(config, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
	if err == nil || !strings.Contains(err.Error(), "idempotency keys JSON is required") ||
		!strings.Contains(err.Error(), "active idempotency key ID is required") {
		t.Fatalf("error = %v", err)
	}
}

func TestPublicFileCannotContainDatabaseSecret(t *testing.T) {
	var settings settingsFile
	err := decodeStrict([]byte("listen_address: ':8080'\ndatabase_url: postgres://secret\n"), &settings)
	if err == nil || !strings.Contains(err.Error(), "database_url") {
		t.Fatalf("error = %v", err)
	}
}

func TestProductionDatabaseURLRequiresPinnedTLS(t *testing.T) {
	valid := "postgresql://openiptv_account:secret@db.example.invalid/openiptv_account?sslmode=verify-full&sslrootcert=%2Fetc%2Fiptv-account%2Fpostgres-ca.crt"
	if err := validateProductionDatabaseURL(valid); err != nil {
		t.Fatal(err)
	}
	for _, invalid := range []string{
		"postgresql://openiptv_account:secret@db.example.invalid/openiptv_account?sslmode=require",
		"postgresql://openiptv_account:secret@db.example.invalid/openiptv_account?sslmode=verify-full",
		"postgresql://openiptv_account:secret@db.example.invalid/openiptv_account?sslmode=verify-full&sslrootcert=%2Ftmp%2Funtrusted.crt",
		"postgresql:///openiptv_account?sslmode=verify-full&sslrootcert=%2Fetc%2Fiptv-account%2Fpostgres-ca.crt",
		"postgresql://openiptv_account:secret@db.example.invalid/wrong_database?sslmode=verify-full&sslrootcert=%2Fetc%2Fiptv-account%2Fpostgres-ca.crt",
		"postgresql://openiptv_account:secret@db.example.invalid/openiptv_account?host=other&sslmode=verify-full&sslrootcert=%2Fetc%2Fiptv-account%2Fpostgres-ca.crt",
	} {
		if err := validateProductionDatabaseURL(invalid); err == nil {
			t.Fatalf("invalid production database URL was accepted")
		}
	}
}

func validConfig() Config {
	return Config{
		ListenAddress:          "127.0.0.1:8090",
		DatabaseURL:            "postgres://account:secret@database/openiptv_account",
		PublicBaseURL:          "https://iptv.example/account/",
		OIDCIssuer:             "https://auth.example/realms/openiptv",
		OIDCJWKSURL:            "https://auth.example/realms/openiptv/protocol/openid-connect/certs",
		APIAudience:            "openiptv-account-api",
		AllowedAZP:             []string{"openiptv-tv"},
		OIDCAuthorizationURL:   "https://auth.example/realms/openiptv/protocol/openid-connect/auth",
		OIDCTokenURL:           "https://auth.example/realms/openiptv/protocol/openid-connect/token",
		PortalClientID:         "openiptv-account-web",
		PortalClientSecret:     "portal-secret",
		PortalSessionHours:     8,
		CookieSecure:           true,
		CredentialKeysJSON:     `{"prod":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="}`,
		ActiveCredentialKeyID:  "prod",
		IdempotencyKeysJSON:    `{"idem-v1":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="}`,
		ActiveIdempotencyKeyID: "idem-v1",
		MaxProvidersPerAccount: 20,
	}
}
