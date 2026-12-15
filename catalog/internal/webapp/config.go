package webapp

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config contains only web-facing settings. Provider credentials stay in the
// account service and catalog; this process receives opaque API tokens.
type Config struct {
	ListenAddress        string
	PublicURL            string
	CatalogURL           string
	AccountURL           string
	CatalogReadToken     string
	DatabaseURL          string
	OIDCIssuer           string
	OIDCAuthorizeURL     string
	OIDCTokenURL         string
	OIDCJWKSURL          string
	OIDCClientID         string
	OIDCClientSecret     string
	OIDCRedirectURL      string
	SessionKey           []byte
	TicketKey            []byte
	CookieSecure         bool
	Demo                 bool
	CatalogPreview       bool
	AllowPrivateStreams  bool
	StreamProxyURL       string
	AllowInsecureCatalog bool
	SessionLifetime      time.Duration
	UpstreamTimeout      time.Duration
}

// NewCatalogPreviewConfig uses real catalog data with an ephemeral local-only
// viewer session. It exists for development/integration checks and cannot
// mutate account state.
func NewCatalogPreviewConfig(listenAddress, publicURL, catalogURL, readToken string) (Config, error) {
	sessionKey := make([]byte, 32)
	ticketKey := make([]byte, 32)
	if _, err := rand.Read(sessionKey); err != nil {
		return Config{}, err
	}
	if _, err := rand.Read(ticketKey); err != nil {
		return Config{}, err
	}
	config := Config{
		ListenAddress: listenAddress, PublicURL: strings.TrimRight(publicURL, "/"),
		CatalogURL: strings.TrimRight(catalogURL, "/"), AccountURL: strings.TrimRight(envOr("IPTV_WEB_ACCOUNT_URL", "http://127.0.0.1:8090/account"), "/"),
		CatalogReadToken: readToken, SessionKey: sessionKey, TicketKey: ticketKey,
		CatalogPreview: true, CookieSecure: false, AllowInsecureCatalog: true,
		StreamProxyURL:  strings.TrimSpace(os.Getenv("IPTV_WEB_STREAM_PROXY_URL")),
		SessionLifetime: 8 * time.Hour, UpstreamTimeout: 8 * time.Second,
	}
	if config.CatalogReadToken == "" {
		return Config{}, errors.New("catalog preview requires a read token")
	}
	return config, config.Validate()
}

func ConfigFromEnv() (Config, error) {
	return ConfigFromEnvWithDemo(false)
}

func ConfigFromEnvWithDemo(forceDemo bool) (Config, error) {
	c := Config{
		ListenAddress:        envOr("IPTV_WEB_LISTEN_ADDRESS", "127.0.0.1:8091"),
		PublicURL:            strings.TrimRight(envOr("IPTV_WEB_PUBLIC_URL", "http://127.0.0.1:8091"), "/"),
		CatalogURL:           strings.TrimRight(envOr("IPTV_WEB_CATALOG_URL", "http://127.0.0.1:8088"), "/"),
		AccountURL:           strings.TrimRight(envOr("IPTV_WEB_ACCOUNT_URL", "http://127.0.0.1:8090/account"), "/"),
		CatalogReadToken:     os.Getenv("IPTV_WEB_CATALOG_READ_TOKEN"),
		DatabaseURL:          os.Getenv("IPTV_WEB_DATABASE_URL"),
		OIDCIssuer:           strings.TrimRight(os.Getenv("IPTV_WEB_OIDC_ISSUER"), "/"),
		OIDCAuthorizeURL:     os.Getenv("IPTV_WEB_OIDC_AUTHORIZE_URL"),
		OIDCTokenURL:         os.Getenv("IPTV_WEB_OIDC_TOKEN_URL"),
		OIDCJWKSURL:          os.Getenv("IPTV_WEB_OIDC_JWKS_URL"),
		OIDCClientID:         envOr("IPTV_WEB_OIDC_CLIENT_ID", "openiptv-web"),
		OIDCClientSecret:     os.Getenv("IPTV_WEB_OIDC_CLIENT_SECRET"),
		OIDCRedirectURL:      os.Getenv("IPTV_WEB_OIDC_REDIRECT_URL"),
		CookieSecure:         envBool("IPTV_WEB_COOKIE_SECURE", true),
		Demo:                 forceDemo || envBool("IPTV_WEB_DEMO", false),
		AllowPrivateStreams:  envBool("IPTV_WEB_ALLOW_PRIVATE_STREAMS", false),
		StreamProxyURL:       strings.TrimSpace(os.Getenv("IPTV_WEB_STREAM_PROXY_URL")),
		AllowInsecureCatalog: envBool("IPTV_WEB_ALLOW_INSECURE_CATALOG", false),
		SessionLifetime:      8 * time.Hour,
		UpstreamTimeout:      8 * time.Second,
	}
	if c.OIDCRedirectURL == "" {
		c.OIDCRedirectURL = c.PublicURL + "/auth/callback"
	}
	var err error
	if c.SessionKey, err = secretKey("IPTV_WEB_SESSION_KEY", c.Demo, "session"); err != nil {
		return Config{}, err
	}
	if c.TicketKey, err = secretKey("IPTV_WEB_TICKET_KEY", c.Demo, "ticket"); err != nil {
		return Config{}, err
	}
	if raw := os.Getenv("IPTV_WEB_SESSION_LIFETIME"); raw != "" {
		c.SessionLifetime, err = time.ParseDuration(raw)
		if err != nil || c.SessionLifetime < 5*time.Minute || c.SessionLifetime > 7*24*time.Hour {
			return Config{}, errors.New("IPTV_WEB_SESSION_LIFETIME must be between 5m and 168h")
		}
	}
	if raw := os.Getenv("IPTV_WEB_UPSTREAM_TIMEOUT"); raw != "" {
		c.UpstreamTimeout, err = time.ParseDuration(raw)
		if err != nil || c.UpstreamTimeout < time.Second || c.UpstreamTimeout > time.Minute {
			return Config{}, errors.New("IPTV_WEB_UPSTREAM_TIMEOUT must be between 1s and 1m")
		}
	}
	if err := c.Validate(); err != nil {
		return Config{}, err
	}
	return c, nil
}

func (c Config) Validate() error {
	if _, err := streamProxyAddress(c.StreamProxyURL); err != nil {
		return err
	}
	for name, raw := range map[string]string{
		"public URL": c.PublicURL, "catalog URL": c.CatalogURL, "account URL": c.AccountURL,
	} {
		parsed, err := url.Parse(raw)
		if err != nil || parsed.Host == "" || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.User != nil || parsed.Fragment != "" {
			return fmt.Errorf("%s must be an absolute HTTP(S) URL without credentials or fragment", name)
		}
		if parsed.Scheme == "http" && !loopbackURL(parsed) && !c.Demo {
			if name == "account URL" {
				return errors.New("account URL must use HTTPS unless it is loopback")
			}
			if name == "catalog URL" && !c.AllowInsecureCatalog {
				return errors.New("catalog URL must use HTTPS unless it is loopback or IPTV_WEB_ALLOW_INSECURE_CATALOG is explicitly enabled")
			}
		}
	}
	if len(c.SessionKey) != 32 || len(c.TicketKey) != 32 {
		return errors.New("session and ticket keys must each be 32 bytes")
	}
	if c.Demo {
		return nil
	}
	if !loopbackListenAddress(c.ListenAddress) {
		return errors.New("production web must listen on a loopback address")
	}
	if c.CatalogPreview {
		if c.CatalogReadToken == "" {
			return errors.New("catalog preview requires a read token")
		}
		return nil
	}
	public, _ := url.Parse(c.PublicURL)
	if public.Scheme != "https" || !c.CookieSecure {
		return errors.New("production web requires an HTTPS public URL and secure __Host- cookies")
	}
	missing := make([]string, 0, 8)
	for name, value := range map[string]string{
		"IPTV_WEB_DATABASE_URL":       c.DatabaseURL,
		"IPTV_WEB_OIDC_ISSUER":        c.OIDCIssuer,
		"IPTV_WEB_OIDC_AUTHORIZE_URL": c.OIDCAuthorizeURL,
		"IPTV_WEB_OIDC_TOKEN_URL":     c.OIDCTokenURL,
		"IPTV_WEB_OIDC_JWKS_URL":      c.OIDCJWKSURL,
		"IPTV_WEB_OIDC_CLIENT_SECRET": c.OIDCClientSecret,
	} {
		if value == "" {
			missing = append(missing, name)
		}
	}
	if len(missing) > 0 {
		return fmt.Errorf("production configuration is missing %s", strings.Join(missing, ", "))
	}
	if public.User != nil || public.RawQuery != "" || public.Fragment != "" || (public.Path != "" && public.Path != "/") {
		return errors.New("production public URL must be an origin without credentials, query, fragment or path")
	}
	for name, raw := range map[string]string{
		"OIDC issuer": c.OIDCIssuer, "OIDC authorize URL": c.OIDCAuthorizeURL,
		"OIDC token URL": c.OIDCTokenURL, "OIDC JWKS URL": c.OIDCJWKSURL,
	} {
		parsed, err := url.Parse(raw)
		if err != nil || parsed.Scheme != "https" || parsed.Host == "" || parsed.User != nil || parsed.Fragment != "" {
			return fmt.Errorf("%s must be an absolute HTTPS URL without credentials or fragment", name)
		}
	}
	callback, err := url.Parse(c.OIDCRedirectURL)
	if err != nil || callback.Scheme != "https" || !strings.EqualFold(callback.Scheme, public.Scheme) || !strings.EqualFold(callback.Host, public.Host) || callback.Path != "/auth/callback" || callback.RawQuery != "" || callback.Fragment != "" || callback.User != nil {
		return errors.New("OIDC redirect URL must be the public origin followed by /auth/callback")
	}
	return nil
}

// A local SOCKS relay can change playback egress without changing the server's
// routing or sending provider URLs to browsers. Require a literal loopback
// address so this unauthenticated hop cannot accidentally cross a network.
func streamProxyAddress(raw string) (string, error) {
	if raw == "" {
		return "", nil
	}
	u, err := url.Parse(raw)
	if err == nil && u.Scheme == "socks5" && u.User == nil && u.Path == "" && u.RawQuery == "" && !u.ForceQuery && u.Fragment == "" {
		ip := net.ParseIP(u.Hostname())
		port, portErr := strconv.Atoi(u.Port())
		if ip != nil && ip.IsLoopback() && portErr == nil && port > 0 && port <= 65535 {
			return net.JoinHostPort(ip.String(), strconv.Itoa(port)), nil
		}
	}
	return "", errors.New("IPTV_WEB_STREAM_PROXY_URL must be socks5://<loopback-IP>:<port> without credentials, path, query or fragment")
}

func loopbackListenAddress(address string) bool {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		return false
	}
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func loopbackURL(parsed *url.URL) bool {
	host := parsed.Hostname()
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func envOr(name, fallback string) string {
	if value := strings.TrimSpace(os.Getenv(name)); value != "" {
		return value
	}
	return fallback
}

func envBool(name string, fallback bool) bool {
	raw := strings.TrimSpace(os.Getenv(name))
	if raw == "" {
		return fallback
	}
	value, err := strconv.ParseBool(raw)
	if err != nil {
		return fallback
	}
	return value
}

func secretKey(name string, demo bool, label string) ([]byte, error) {
	raw := strings.TrimSpace(os.Getenv(name))
	if raw == "" && demo {
		hash := sha256.Sum256([]byte("openiptv-web-demo-" + label))
		return hash[:], nil
	}
	decoded, err := base64.RawURLEncoding.DecodeString(raw)
	if err != nil || len(decoded) != 32 {
		return nil, fmt.Errorf("%s must be an unpadded base64url-encoded 32-byte key", name)
	}
	return decoded, nil
}
