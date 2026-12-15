package streamprobeworker

import (
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"

	"gopkg.in/yaml.v3"
)

type Config struct {
	WorkerID         string                    `yaml:"worker_id"`
	Window           probecontract.DailyWindow `yaml:"window"`
	WarmEpisodeCache bool                      `yaml:"warm_episode_cache"`
	WarmMovieCache   bool                      `yaml:"warm_movie_cache"`
	Catalog          CatalogConfig             `yaml:"catalog"`
	Probe            ProbeConfig               `yaml:"probe"`
	Temporal         TemporalConfig            `yaml:"temporal"`
}

type CatalogConfig struct {
	BaseURL   string `yaml:"base_url"`
	TokenFile string `yaml:"token_file"`
}

type ProbeConfig struct {
	FFprobePath   string        `yaml:"ffprobe_path"`
	Timeout       time.Duration `yaml:"-"`
	TimeoutText   string        `yaml:"timeout"`
	BatchSize     int           `yaml:"batch_size"`
	Concurrency   int           `yaml:"concurrency"`
	LeaseDuration time.Duration `yaml:"-"`
	LeaseText     string        `yaml:"lease_duration"`
}

type TemporalConfig struct {
	HostPort        string `yaml:"host_port"`
	Namespace       string `yaml:"namespace"`
	TaskQueue       string `yaml:"task_queue"`
	ServerName      string `yaml:"server_name"`
	CACertFile      string `yaml:"ca_cert_file"`
	ClientCertFile  string `yaml:"client_cert_file"`
	ClientKeyFile   string `yaml:"client_key_file"`
	BearerTokenFile string `yaml:"bearer_token_file"`
}

func LoadConfig(path string) (Config, error) {
	payload, err := os.ReadFile(path)
	if err != nil {
		return Config{}, fmt.Errorf("read stream probe worker config: %w", err)
	}
	decoder := yaml.NewDecoder(strings.NewReader(string(payload)))
	decoder.KnownFields(true)
	var cfg Config
	if err := decoder.Decode(&cfg); err != nil {
		return Config{}, fmt.Errorf("decode stream probe worker config: %w", err)
	}
	if strings.TrimSpace(cfg.WorkerID) == "" {
		cfg.WorkerID, _ = os.Hostname()
	}
	if strings.TrimSpace(cfg.Probe.FFprobePath) == "" {
		cfg.Probe.FFprobePath = "/usr/bin/ffprobe"
	}
	if strings.TrimSpace(cfg.Probe.TimeoutText) == "" {
		cfg.Probe.Timeout = 45 * time.Second
	} else if cfg.Probe.Timeout, err = time.ParseDuration(cfg.Probe.TimeoutText); err != nil {
		return Config{}, fmt.Errorf("probe.timeout: %w", err)
	}
	if strings.TrimSpace(cfg.Probe.LeaseText) == "" {
		cfg.Probe.LeaseDuration = 5 * time.Minute
	} else if cfg.Probe.LeaseDuration, err = time.ParseDuration(cfg.Probe.LeaseText); err != nil {
		return Config{}, fmt.Errorf("probe.lease_duration: %w", err)
	}
	if cfg.Probe.BatchSize == 0 {
		cfg.Probe.BatchSize = 1
	}
	if cfg.Probe.Concurrency == 0 {
		cfg.Probe.Concurrency = 1
	}
	return cfg, cfg.Validate()
}

func (c Config) Validate() error {
	if err := c.Window.Validate(); err != nil {
		return err
	}
	for name, value := range map[string]string{
		"worker_id":           c.WorkerID,
		"catalog.base_url":    c.Catalog.BaseURL,
		"catalog.token_file":  c.Catalog.TokenFile,
		"probe.ffprobe_path":  c.Probe.FFprobePath,
		"temporal.host_port":  c.Temporal.HostPort,
		"temporal.namespace":  c.Temporal.Namespace,
		"temporal.task_queue": c.Temporal.TaskQueue,
	} {
		if strings.TrimSpace(value) == "" {
			return fmt.Errorf("%s is required", name)
		}
	}
	if len(c.WorkerID) > 128 || strings.ContainsAny(c.WorkerID, "\r\n\t") {
		return errors.New("worker_id is invalid")
	}
	if !strings.HasPrefix(c.Probe.FFprobePath, "/") {
		return errors.New("probe.ffprobe_path must be absolute")
	}
	if c.Probe.Timeout < 5*time.Second || c.Probe.Timeout > 2*time.Minute {
		return errors.New("probe.timeout must be between 5s and 2m")
	}
	if c.Probe.LeaseDuration < time.Minute || c.Probe.LeaseDuration > 15*time.Minute {
		return errors.New("probe.lease_duration must be between 1m and 15m")
	}
	if c.Probe.BatchSize != 1 || c.Probe.Concurrency != 1 {
		return errors.New("nightly probing requires probe.batch_size and probe.concurrency to equal 1")
	}
	if (c.Temporal.ClientCertFile == "") != (c.Temporal.ClientKeyFile == "") {
		return errors.New("temporal client certificate and key must be configured together")
	}
	return validateCatalogBaseURL(c.Catalog.BaseURL)
}

func validateCatalogBaseURL(raw string) error {
	parsed, err := url.ParseRequestURI(strings.TrimSpace(raw))
	if err != nil || parsed.Host == "" || parsed.User != nil || parsed.RawQuery != "" || parsed.Fragment != "" {
		return errors.New("catalog.base_url must be an absolute URL without credentials, query, or fragment")
	}
	if parsed.Scheme == "https" {
		return nil
	}
	if parsed.Scheme != "http" {
		return errors.New("catalog.base_url must use HTTPS, or HTTP over loopback/Tailscale")
	}
	ip := net.ParseIP(parsed.Hostname())
	if ip == nil || (!ip.IsLoopback() && !isTailscaleIP(ip)) {
		return errors.New("HTTP catalog.base_url must use loopback or a Tailscale address")
	}
	return nil
}

func isTailscaleIP(ip net.IP) bool {
	value := ip.To4()
	return value != nil && value[0] == 100 && value[1]&0xc0 == 0x40
}

func ReadSecretFile(path, label string) (string, error) {
	payload, err := os.ReadFile(path)
	if err != nil {
		return "", fmt.Errorf("read %s: %w", label, err)
	}
	value := strings.TrimSpace(string(payload))
	if value == "" || len(value) > 2048 || strings.ContainsAny(value, "\r\n\t ") {
		return "", fmt.Errorf("%s is empty or malformed", label)
	}
	return value, nil
}

func (c Config) TLSConfig() (*tls.Config, error) {
	if c.Temporal.CACertFile == "" && c.Temporal.ClientCertFile == "" && c.Temporal.ServerName == "" {
		return nil, nil
	}
	tlsConfig := &tls.Config{MinVersion: tls.VersionTLS12, ServerName: strings.TrimSpace(c.Temporal.ServerName)}
	if c.Temporal.CACertFile != "" {
		payload, err := os.ReadFile(c.Temporal.CACertFile)
		if err != nil {
			return nil, fmt.Errorf("read Temporal CA certificate: %w", err)
		}
		roots := x509.NewCertPool()
		if !roots.AppendCertsFromPEM(payload) {
			return nil, errors.New("Temporal CA certificate contains no PEM certificate")
		}
		tlsConfig.RootCAs = roots
	}
	if c.Temporal.ClientCertFile != "" {
		certificate, err := tls.LoadX509KeyPair(c.Temporal.ClientCertFile, c.Temporal.ClientKeyFile)
		if err != nil {
			return nil, fmt.Errorf("load Temporal client certificate: %w", err)
		}
		tlsConfig.Certificates = []tls.Certificate{certificate}
	}
	return tlsConfig, nil
}
