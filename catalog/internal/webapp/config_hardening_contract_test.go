package webapp

import (
	"bytes"
	"strings"
	"testing"
	"time"
)

func validProductionHardeningConfig() Config {
	return Config{
		ListenAddress:    "127.0.0.1:8091",
		PublicURL:        "https://web.example",
		CatalogURL:       "https://catalog.example",
		AccountURL:       "https://account.example",
		CatalogReadToken: "catalog-read-token",
		DatabaseURL:      "postgres:///openiptv_web",
		OIDCIssuer:       "https://identity.example/realms/openiptv",
		OIDCAuthorizeURL: "https://identity.example/realms/openiptv/protocol/openid-connect/auth",
		OIDCTokenURL:     "https://identity.example/realms/openiptv/protocol/openid-connect/token",
		OIDCJWKSURL:      "https://identity.example/realms/openiptv/protocol/openid-connect/certs",
		OIDCClientID:     "openiptv-web",
		OIDCClientSecret: "client-secret",
		OIDCRedirectURL:  "https://web.example/auth/callback",
		SessionKey:       bytes.Repeat([]byte{0x31}, 32),
		TicketKey:        bytes.Repeat([]byte{0x42}, 32),
		CookieSecure:     true,
		SessionLifetime:  8 * time.Hour,
		UpstreamTimeout:  8 * time.Second,
	}
}

func TestProductionConfigRejectsInsecureOIDCEndpoints(t *testing.T) {
	base := validProductionHardeningConfig()
	if err := base.Validate(); err != nil {
		t.Fatalf("valid baseline rejected: %v", err)
	}

	tests := []struct {
		name   string
		mutate func(*Config)
	}{
		{name: "issuer", mutate: func(config *Config) { config.OIDCIssuer = "http://identity.example/realms/openiptv" }},
		{name: "authorize endpoint", mutate: func(config *Config) { config.OIDCAuthorizeURL = "http://identity.example/auth" }},
		{name: "token endpoint", mutate: func(config *Config) { config.OIDCTokenURL = "http://identity.example/token" }},
		{name: "JWKS endpoint", mutate: func(config *Config) { config.OIDCJWKSURL = "http://identity.example/certs" }},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			config := base
			test.mutate(&config)
			if err := config.Validate(); err == nil || !strings.Contains(err.Error(), "HTTPS") {
				t.Fatalf("Validate() error = %v, want HTTPS rejection", err)
			}
		})
	}
}

func TestProductionConfigRequiresExplicitInsecureCatalogOptIn(t *testing.T) {
	config := validProductionHardeningConfig()
	config.CatalogURL = "http://catalog.example"
	if err := config.Validate(); err == nil || !strings.Contains(err.Error(), "IPTV_WEB_ALLOW_INSECURE_CATALOG") {
		t.Fatalf("Validate() error = %v, want explicit insecure-catalog rejection", err)
	}
	config.AllowInsecureCatalog = true
	if err := config.Validate(); err != nil {
		t.Fatalf("explicit private-overlay catalog opt-in rejected: %v", err)
	}
}

func TestProductionConfigNeverAllowsRemotePlaintextAccountAPI(t *testing.T) {
	config := validProductionHardeningConfig()
	config.AccountURL = "http://account.example/account"
	config.AllowInsecureCatalog = true
	if err := config.Validate(); err == nil || !strings.Contains(err.Error(), "account URL must use HTTPS") {
		t.Fatalf("Validate() error = %v, want plaintext account rejection", err)
	}
}

func TestProductionConfigRejectsExposedListeners(t *testing.T) {
	base := validProductionHardeningConfig()
	for _, address := range []string{"0.0.0.0:8091", "[::]:8091", "192.168.10.5:8091", ":8091", "not-an-address"} {
		t.Run(address, func(t *testing.T) {
			config := base
			config.ListenAddress = address
			if err := config.Validate(); err == nil || !strings.Contains(err.Error(), "loopback") {
				t.Fatalf("Validate() error = %v, want exposed-listener rejection", err)
			}
		})
	}
	for _, address := range []string{"127.0.0.1:8091", "[::1]:8091", "localhost:8091"} {
		t.Run("allow "+address, func(t *testing.T) {
			config := base
			config.ListenAddress = address
			if err := config.Validate(); err != nil {
				t.Fatalf("loopback listener rejected: %v", err)
			}
		})
	}
}

func TestProductionConfigAllowsLoopbackHTTPUpstreamsWithoutOptIn(t *testing.T) {
	config := validProductionHardeningConfig()
	config.CatalogURL = "http://127.0.0.1:8088"
	config.AccountURL = "http://[::1]:8090/account"
	if err := config.Validate(); err != nil {
		t.Fatalf("loopback HTTP upstream rejected: %v", err)
	}
	config.CatalogURL = "http://localhost:8088"
	if err := config.Validate(); err != nil {
		t.Fatalf("localhost HTTP upstream rejected: %v", err)
	}
}

func TestConfigRejectsCredentialBearingOrFragmentedServiceURLs(t *testing.T) {
	base := validProductionHardeningConfig()
	base.AllowInsecureCatalog = true
	tests := []struct {
		name   string
		mutate func(*Config)
	}{
		{name: "catalog credentials", mutate: func(config *Config) { config.CatalogURL = "https://user:secret@catalog.example" }},
		{name: "catalog fragment", mutate: func(config *Config) { config.CatalogURL = "https://catalog.example/#secret" }},
		{name: "account credentials", mutate: func(config *Config) { config.AccountURL = "http://user:secret@account.example/account" }},
		{name: "account fragment", mutate: func(config *Config) { config.AccountURL = "https://account.example/account#secret" }},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			config := base
			test.mutate(&config)
			if err := config.Validate(); err == nil || !strings.Contains(err.Error(), "credentials or fragment") {
				t.Fatalf("Validate() error = %v, want credential/fragment rejection", err)
			}
		})
	}
}

func TestProductionConfigRejectsMismatchedOIDCCallback(t *testing.T) {
	base := validProductionHardeningConfig()
	tests := []string{
		"http://web.example/auth/callback",
		"https://other.example/auth/callback",
		"https://web.example/other/callback",
		"https://web.example/auth/callback?next=/",
		"https://user@web.example/auth/callback",
	}
	for _, callback := range tests {
		t.Run(callback, func(t *testing.T) {
			config := base
			config.OIDCRedirectURL = callback
			if err := config.Validate(); err == nil || !strings.Contains(err.Error(), "redirect URL") {
				t.Fatalf("Validate() error = %v, want callback-origin rejection", err)
			}
		})
	}
}

func TestCatalogPreviewConfigRejectsExposedListeners(t *testing.T) {
	base := Config{
		ListenAddress:        "127.0.0.1:8092",
		PublicURL:            "http://127.0.0.1:8092",
		CatalogURL:           "http://catalog.example",
		AccountURL:           "https://account.example",
		CatalogReadToken:     "catalog-read-token",
		SessionKey:           bytes.Repeat([]byte{0x53}, 32),
		TicketKey:            bytes.Repeat([]byte{0x64}, 32),
		CatalogPreview:       true,
		AllowInsecureCatalog: true,
	}
	if err := base.Validate(); err != nil {
		t.Fatalf("loopback preview rejected: %v", err)
	}

	for _, address := range []string{"0.0.0.0:8092", "[::]:8092", "192.168.10.5:8092", ":8092"} {
		t.Run(address, func(t *testing.T) {
			config := base
			config.ListenAddress = address
			if err := config.Validate(); err == nil || !strings.Contains(err.Error(), "loopback") {
				t.Fatalf("Validate() error = %v, want exposed-listener rejection", err)
			}
		})
	}
}
