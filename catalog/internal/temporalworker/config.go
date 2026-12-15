package temporalworker

import (
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"net/url"
	"os"
	"regexp"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

var sourceNamePattern = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,63}$`)

type Config struct {
	DatabaseURLFile        string         `yaml:"database_url_file"`
	CategoryGroupingCron   string         `yaml:"category_grouping_cron"`
	FootballFixturesCron   string         `yaml:"football_fixtures_cron"`
	SportsGuideCron        string         `yaml:"sports_guide_cron"`
	HTTPRequestTimeout     time.Duration  `yaml:"-"`
	HTTPRequestTimeoutText string         `yaml:"http_request_timeout"`
	Temporal               TemporalConfig `yaml:"temporal"`
	Sources                []SourceConfig `yaml:"sources"`
	// Public schedules of broadcast channels missing or mis-timed in the provider guide.
	SportsGuideSources []SportsGuideSourceConfig `yaml:"sports_guide_sources"`
}

type SportsGuideSourceConfig struct {
	Name string `yaml:"name"`
	Kind string `yaml:"kind"`
	// Fallback marks non-sports linear schedules that only fill missing or
	// placeholder provider EPG and never participate in sports fixture inference.
	Fallback bool `yaml:"fallback"`
	// URL contains {date}, replaced with each day as YYYY-MM-DD (YYYYMMDD for sky-uk and tv2000, epoch-ms start~end for mediaset).
	URL      string            `yaml:"url"`
	Timezone string            `yaml:"timezone"`
	Channel  string            `yaml:"channel"`
	Services map[string]string `yaml:"services"` // Publisher service ID to the exact broadcast edition (sky-uk, ard, mediaset).
	// Days read from today onward; yesterday is always read too.
	Days int `yaml:"days"`
	// Provider category prefixes ("AR", "4K") whose channels carry this feed.
	Regions  []string `yaml:"regions"`
	location *time.Location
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

type SourceConfig struct {
	Name            string `yaml:"name" json:"name"`
	LiveUpdates     bool   `yaml:"live_updates" json:"live_updates,omitempty"`
	Broadcaster     string `yaml:"broadcaster" json:"broadcaster"`
	League          string `yaml:"league" json:"league,omitempty"`
	ChannelName     string `yaml:"channel_name" json:"channel_name,omitempty"`
	URL             string `yaml:"url" json:"url"`
	DatePathDays    int    `yaml:"date_path_days" json:"date_path_days,omitempty"`
	MonthPathMonths int    `yaml:"month_path_months" json:"month_path_months,omitempty"`
}

func LoadConfig(path string) (Config, error) {
	payload, err := os.ReadFile(path)
	if err != nil {
		return Config{}, fmt.Errorf("read worker config: %w", err)
	}
	decoder := yaml.NewDecoder(strings.NewReader(string(payload)))
	decoder.KnownFields(true)
	var cfg Config
	if err := decoder.Decode(&cfg); err != nil {
		return Config{}, fmt.Errorf("decode worker config: %w", err)
	}
	if strings.TrimSpace(cfg.CategoryGroupingCron) == "" {
		cfg.CategoryGroupingCron = "0 * * * *"
	}
	if strings.TrimSpace(cfg.FootballFixturesCron) == "" {
		cfg.FootballFixturesCron = "0 */6 * * *"
	}
	if strings.TrimSpace(cfg.SportsGuideCron) == "" {
		cfg.SportsGuideCron = "20 * * * *"
	}
	if strings.TrimSpace(cfg.HTTPRequestTimeoutText) == "" {
		cfg.HTTPRequestTimeout = 30 * time.Second
	} else {
		cfg.HTTPRequestTimeout, err = time.ParseDuration(cfg.HTTPRequestTimeoutText)
		if err != nil {
			return Config{}, fmt.Errorf("http_request_timeout: %w", err)
		}
	}
	return cfg, cfg.Validate()
}

func (c Config) Validate() error {
	for name, value := range map[string]string{
		"database_url_file":   c.DatabaseURLFile,
		"temporal.host_port":  c.Temporal.HostPort,
		"temporal.namespace":  c.Temporal.Namespace,
		"temporal.task_queue": c.Temporal.TaskQueue,
	} {
		if strings.TrimSpace(value) == "" {
			return fmt.Errorf("%s is required", name)
		}
	}
	if c.HTTPRequestTimeout < 5*time.Second || c.HTTPRequestTimeout > 2*time.Minute {
		return errors.New("http_request_timeout must be between 5s and 2m")
	}
	if (c.Temporal.ClientCertFile == "") != (c.Temporal.ClientKeyFile == "") {
		return errors.New("temporal client certificate and key must be configured together")
	}
	seen := make(map[string]struct{}, len(c.Sources))
	for index := range c.Sources {
		source := &c.Sources[index]
		source.Name = strings.ToLower(strings.TrimSpace(source.Name))
		source.Broadcaster = strings.TrimSpace(source.Broadcaster)
		source.League = strings.TrimSpace(source.League)
		source.ChannelName = strings.TrimSpace(source.ChannelName)
		source.URL = strings.TrimSpace(source.URL)
		if source.Name == "" || source.Broadcaster == "" || source.URL == "" {
			return fmt.Errorf("sources[%d] requires name, broadcaster, and url", index)
		}
		if !sourceNamePattern.MatchString(source.Name) {
			return fmt.Errorf("football source %q must use lowercase letters, numbers, and hyphens", source.Name)
		}
		if len([]byte(source.Broadcaster)) > 128 || len([]byte(source.League)) > 256 ||
			len([]byte(source.ChannelName)) > 256 {
			return fmt.Errorf("football source %q broadcaster, league, or channel name is too long", source.Name)
		}
		if source.DatePathDays < 0 || source.DatePathDays > 31 {
			return fmt.Errorf("football source %q date_path_days must be between 0 and 31", source.Name)
		}
		if source.MonthPathMonths < 0 || source.MonthPathMonths > 2 {
			return fmt.Errorf("football source %q month_path_months must be between 0 and 2", source.Name)
		}
		if source.LiveUpdates && (source.DatePathDays > 0 || source.MonthPathMonths > 0) {
			return fmt.Errorf("football source %q live_updates cannot expand a full fixture calendar", source.Name)
		}
		if source.DatePathDays > 0 && source.MonthPathMonths > 0 {
			return fmt.Errorf("football source %q cannot combine date_path_days and month_path_months", source.Name)
		}
		if _, duplicate := seen[source.Name]; duplicate {
			return fmt.Errorf("football source %q is configured more than once", source.Name)
		}
		seen[source.Name] = struct{}{}
		parsed, err := url.ParseRequestURI(source.URL)
		if err != nil || parsed.Scheme != "https" || parsed.Host == "" || parsed.User != nil {
			return fmt.Errorf("football source %q must use an HTTPS URL without credentials", source.Name)
		}
	}
	if len(c.Sources) == 0 {
		return errors.New("at least one football source is required")
	}
	return c.validateSportsGuideSources()
}

var sportsGuideRegionPattern = regexp.MustCompile(`^[A-Z0-9]{1,5}$`)

func (c Config) validateSportsGuideSources() error {
	seen := make(map[string]struct{}, len(c.SportsGuideSources))
	seenServices := make(map[string]string)
	for index := range c.SportsGuideSources {
		source := &c.SportsGuideSources[index]
		source.Name = strings.ToLower(strings.TrimSpace(source.Name))
		source.Kind = strings.ToLower(strings.TrimSpace(source.Kind))
		source.URL = strings.TrimSpace(source.URL)
		source.Channel = strings.TrimSpace(source.Channel)
		if !sourceNamePattern.MatchString(source.Name) {
			return fmt.Errorf("sports_guide_sources[%d] name must use lowercase letters, numbers, and hyphens", index)
		}
		if _, duplicate := seen[source.Name]; duplicate {
			return fmt.Errorf("sports guide source %q is configured more than once", source.Name)
		}
		seen[source.Name] = struct{}{}
		if source.Kind == "movistar" && (source.Channel == "" || len([]byte(source.Channel)) > 128) {
			return fmt.Errorf("sports guide source %q needs a channel", source.Name)
		}
		if source.Kind != SportsGuideKindBein && source.Kind != "movistar" && source.Kind != "sky-uk" && source.Kind != tv2000Kind && source.Kind != SportsGuideKindARD && source.Kind != SportsGuideKindMediaset {
			return fmt.Errorf("sports guide source %q has unknown kind %q", source.Name, source.Kind)
		}
		if source.Kind == tv2000Kind && !source.Fallback {
			return fmt.Errorf("sports guide source %q must use TV2000 as a fallback", source.Name)
		}
		if source.Fallback && source.Kind == SportsGuideKindBein {
			return fmt.Errorf("sports guide source %q fallback is not supported for kind %q", source.Name, source.Kind)
		}
		if !source.Fallback && (source.Kind == SportsGuideKindARD || source.Kind == SportsGuideKindMediaset) {
			return fmt.Errorf("sports guide source %q kind %q requires fallback: true", source.Name, source.Kind)
		}
		if source.Fallback && (source.Kind == "sky-uk" || source.Kind == SportsGuideKindARD || source.Kind == SportsGuideKindMediaset) && len(source.Services) == 0 {
			return fmt.Errorf("sports guide source %q fallback %s source needs explicit services", source.Name, source.Kind)
		}
		parsed, err := url.ParseRequestURI(strings.ReplaceAll(source.URL, "{date}", "2026-01-01"))
		if err != nil || parsed.Scheme != "https" || parsed.Host == "" || parsed.User != nil ||
			!strings.Contains(source.URL, "{date}") {
			return fmt.Errorf("sports guide source %q must use an HTTPS URL with {date} and no credentials", source.Name)
		}
		if source.Kind == SportsGuideKindMediaset {
			listingTimes := parsed.Query()["byListingTime"]
			if strings.Count(source.URL, "{date}") != 1 || parsed.Fragment != "" ||
				len(listingTimes) != 1 || listingTimes[0] != "2026-01-01" || parsed.Query().Has("byCallSign") {
				return fmt.Errorf("sports guide source %q must set byListingTime={date} and configure call signs via services", source.Name)
			}
		}
		seenChannels := make(map[string]struct{}, len(source.Services))
		for id, channel := range source.Services {
			trimmed := strings.TrimSpace(channel)
			validID := (source.Kind == "sky-uk" && len(id) > 0 && len(id) <= 8 && strings.Trim(id, "0123456789") == "") ||
				(source.Kind == SportsGuideKindARD && ardServiceIDPattern.MatchString(id)) ||
				(source.Kind == SportsGuideKindMediaset && mediasetCallSignPattern.MatchString(id))
			if !validID || trimmed == "" || len([]byte(trimmed)) > 128 {
				return fmt.Errorf("sports guide source %q has an invalid service %q", source.Name, id)
			}
			key := strings.ToLower(trimmed)
			if _, duplicate := seenChannels[key]; duplicate {
				return fmt.Errorf("sports guide source %q maps multiple services to %q", source.Name, trimmed)
			}
			seenChannels[key] = struct{}{}
			source.Services[id] = trimmed
		}
		if source.Kind == "sky-uk" || source.Kind == SportsGuideKindARD || source.Kind == SportsGuideKindMediaset {
			services := source.Services
			if source.Kind == "sky-uk" && len(services) == 0 {
				services = skySportsServices
			}
			host := strings.ToLower(parsed.Host)
			for id := range services {
				publisherKey := source.Kind + "\x00" + host + "\x00" + id
				if previous, duplicate := seenServices[publisherKey]; duplicate {
					return fmt.Errorf("sports guide source %q duplicates service %q already configured in %q", source.Name, id, previous)
				}
				seenServices[publisherKey] = source.Name
			}
		}
		if source.Days == 0 {
			source.Days = 3
		}
		if source.Days < 1 || source.Days > 7 {
			return fmt.Errorf("sports guide source %q days must be between 1 and 7", source.Name)
		}
		if strings.TrimSpace(source.Timezone) == "" {
			source.Timezone = "UTC"
		}
		location, err := time.LoadLocation(strings.TrimSpace(source.Timezone))
		if err != nil {
			return fmt.Errorf("sports guide source %q timezone: %w", source.Name, err)
		}
		source.location = location
		if len(source.Regions) == 0 || len(source.Regions) > 8 {
			return fmt.Errorf("sports guide source %q needs one to eight regions", source.Name)
		}
		for regionIndex, region := range source.Regions {
			region = strings.ToUpper(strings.TrimSpace(region))
			if !sportsGuideRegionPattern.MatchString(region) {
				return fmt.Errorf("sports guide source %q region %q is invalid", source.Name, region)
			}
			source.Regions[regionIndex] = region
		}
	}
	return nil
}

func ReadSecretFile(path, label string) (string, error) {
	if strings.TrimSpace(path) == "" {
		return "", nil
	}
	payload, err := os.ReadFile(path)
	if err != nil {
		return "", fmt.Errorf("read %s: %w", label, err)
	}
	value := strings.TrimSpace(string(payload))
	if value == "" || strings.ContainsAny(value, "\r\n") {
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
