package config

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"

	"gopkg.in/yaml.v3"
)

type FilePaths struct {
	Config      string
	Secrets     string
	AgeIdentity string
}

type settingsFile struct {
	ListenAddress          string         `yaml:"listen_address"`
	PublicBaseURL          string         `yaml:"public_base_url"`
	OIDC                   oidcSettings   `yaml:"oidc"`
	Portal                 portalSettings `yaml:"portal"`
	AllowedOrigins         []string       `yaml:"allowed_origins"`
	MaxProvidersPerAccount int            `yaml:"max_providers_per_account"`
}

type oidcSettings struct {
	Issuer           string   `yaml:"issuer"`
	JWKSURL          string   `yaml:"jwks_url"`
	APIAudience      string   `yaml:"api_audience"`
	AllowedAZP       []string `yaml:"allowed_azp"`
	AuthorizationURL string   `yaml:"authorization_url"`
	TokenURL         string   `yaml:"token_url"`
}

type portalSettings struct {
	ClientID     string `yaml:"client_id"`
	RedirectURL  string `yaml:"redirect_url"`
	SessionHours int    `yaml:"session_hours"`
	CookieSecure *bool  `yaml:"cookie_secure"`
}

type secretsFile struct {
	DatabaseURL            string `yaml:"database_url"`
	PortalClientSecret     string `yaml:"portal_client_secret"`
	CookieEncryptionKey    string `yaml:"cookie_encryption_key"`
	CredentialKeysJSON     string `yaml:"credential_keys_json"`
	ActiveCredentialKeyID  string `yaml:"active_credential_key_id"`
	IdempotencyKeysJSON    string `yaml:"idempotency_keys_json"`
	ActiveIdempotencyKeyID string `yaml:"active_idempotency_key_id"`
}

// LoadFiles strictly reads public YAML and a SOPS/age-encrypted secrets YAML.
// Decrypted bytes are never written to disk.
func LoadFiles(paths FilePaths) (Config, error) {
	if strings.TrimSpace(paths.Config) == "" || strings.TrimSpace(paths.Secrets) == "" || strings.TrimSpace(paths.AgeIdentity) == "" {
		return Config{}, errors.New("config, secrets, and age identity paths are all required")
	}
	settingsData, err := os.ReadFile(paths.Config)
	if err != nil {
		return Config{}, fmt.Errorf("read public config: %w", err)
	}
	defer clear(settingsData)
	if hasSOPSMetadata(settingsData) {
		return Config{}, errors.New("public config must not be SOPS-encrypted")
	}
	var settings settingsFile
	if err := decodeStrict(settingsData, &settings); err != nil {
		return Config{}, fmt.Errorf("parse public config: %w", err)
	}

	encrypted, err := os.ReadFile(paths.Secrets)
	if err != nil {
		return Config{}, fmt.Errorf("read encrypted secrets: %w", err)
	}
	defer clear(encrypted)
	if !hasSOPSMetadata(encrypted) {
		return Config{}, errors.New("encrypted secrets lack SOPS metadata")
	}
	plain, err := decryptSOPS(paths.Secrets, paths.AgeIdentity, encrypted)
	if err != nil {
		return Config{}, err
	}
	defer clear(plain)
	var secrets secretsFile
	if err := decodeStrict(plain, &secrets); err != nil {
		return Config{}, fmt.Errorf("parse decrypted secrets: %w", err)
	}

	cookieSecure := true
	if settings.Portal.CookieSecure != nil {
		cookieSecure = *settings.Portal.CookieSecure
	}
	config := Config{
		ListenAddress:          defaultString(settings.ListenAddress, ":8080"),
		DatabaseURL:            secrets.DatabaseURL,
		PublicBaseURL:          settings.PublicBaseURL,
		OIDCIssuer:             settings.OIDC.Issuer,
		OIDCJWKSURL:            settings.OIDC.JWKSURL,
		APIAudience:            defaultString(settings.OIDC.APIAudience, "openiptv-account-api"),
		AllowedAZP:             settings.OIDC.AllowedAZP,
		OIDCAuthorizationURL:   settings.OIDC.AuthorizationURL,
		OIDCTokenURL:           settings.OIDC.TokenURL,
		PortalClientID:         defaultString(settings.Portal.ClientID, "openiptv-account-web"),
		PortalClientSecret:     secrets.PortalClientSecret,
		PortalRedirectURL:      settings.Portal.RedirectURL,
		PortalSessionHours:     defaultInt(settings.Portal.SessionHours, 8),
		CookieSecure:           cookieSecure,
		CredentialKeysJSON:     secrets.CredentialKeysJSON,
		ActiveCredentialKeyID:  secrets.ActiveCredentialKeyID,
		IdempotencyKeysJSON:    secrets.IdempotencyKeysJSON,
		ActiveIdempotencyKeyID: secrets.ActiveIdempotencyKeyID,
		AllowedOrigins:         settings.AllowedOrigins,
		MaxProvidersPerAccount: defaultInt(settings.MaxProvidersPerAccount, 20),
	}
	validated, err := validate(config, secrets.CookieEncryptionKey)
	if err != nil {
		return Config{}, err
	}
	if err := validateProductionDatabaseURL(validated.DatabaseURL); err != nil {
		return Config{}, err
	}
	return validated, nil
}

func validateProductionDatabaseURL(raw string) error {
	databaseURL, err := url.Parse(raw)
	if err != nil || (databaseURL.Scheme != "postgres" && databaseURL.Scheme != "postgresql") ||
		databaseURL.Hostname() == "" || databaseURL.User == nil ||
		databaseURL.User.Username() != "openiptv_account" || databaseURL.Path != "/openiptv_account" ||
		databaseURL.RawPath != "" || databaseURL.Fragment != "" {
		return errors.New("encrypted database URL must target openiptv_account with its dedicated application role")
	}
	if password, present := databaseURL.User.Password(); !present || password == "" {
		return errors.New("encrypted database URL must contain the account application credential")
	}
	query := databaseURL.Query()
	sslMode := query["sslmode"]
	rootCertificate := query["sslrootcert"]
	if len(query) != 2 || len(sslMode) != 1 || sslMode[0] != "verify-full" ||
		len(rootCertificate) != 1 || rootCertificate[0] != "/etc/iptv-account/postgres-ca.crt" {
		return errors.New("encrypted database URL must use sslmode=verify-full and the installed account PostgreSQL CA")
	}
	return nil
}

func decryptSOPS(filename, ageIdentityPath string, input []byte) ([]byte, error) {
	if !filepath.IsAbs(ageIdentityPath) {
		return nil, errors.New("age identity path must be absolute")
	}
	info, err := os.Stat(ageIdentityPath)
	if err != nil {
		return nil, fmt.Errorf("inspect age identity: %w", err)
	}
	if !info.Mode().IsRegular() || info.Mode().Perm()&0o077 != 0 {
		return nil, errors.New("age identity must be a regular file with mode 0600")
	}
	command := exec.Command("sops", "decrypt", "--input-type", "yaml", "--output-type", "yaml", "--filename-override", filename)
	command.Stdin = bytes.NewReader(input)
	command.Env = sopsEnvironment(ageIdentityPath)
	var stdout bytes.Buffer
	var stderr bytes.Buffer
	command.Stdout = &stdout
	command.Stderr = &stderr
	if err := command.Run(); err != nil {
		clear(stdout.Bytes())
		clear(stderr.Bytes())
		return nil, fmt.Errorf("decrypt secrets with sops: check the explicit age identity and file integrity: %w", err)
	}
	clear(stderr.Bytes())
	return stdout.Bytes(), nil
}

func sopsEnvironment(ageIdentityPath string) []string {
	environment := make([]string, 0, len(os.Environ())+1)
	for _, entry := range os.Environ() {
		name, _, _ := strings.Cut(entry, "=")
		switch name {
		case "SOPS_AGE_KEY", "SOPS_AGE_KEY_FILE", "SOPS_AGE_KEY_COMMAND":
			continue
		default:
			environment = append(environment, entry)
		}
	}
	return append(environment, "SOPS_AGE_KEY_FILE="+ageIdentityPath)
}

func decodeStrict(data []byte, destination any) error {
	decoder := yaml.NewDecoder(bytes.NewReader(data))
	decoder.KnownFields(true)
	if err := decoder.Decode(destination); err != nil {
		return err
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("multiple YAML documents are not allowed")
		}
		return err
	}
	return nil
}

func hasSOPSMetadata(data []byte) bool {
	var document yaml.Node
	if err := yaml.Unmarshal(data, &document); err != nil || len(document.Content) == 0 {
		return false
	}
	root := document.Content[0]
	if root.Kind != yaml.MappingNode {
		return false
	}
	for index := 0; index+1 < len(root.Content); index += 2 {
		if root.Content[index].Value == "sops" && root.Content[index+1].Kind == yaml.MappingNode {
			return true
		}
	}
	return false
}

func defaultString(value, fallback string) string {
	if strings.TrimSpace(value) == "" {
		return fallback
	}
	return value
}

func defaultInt(value, fallback int) int {
	if value == 0 {
		return fallback
	}
	return value
}
