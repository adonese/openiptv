package main

import (
	"bytes"
	"errors"
	"log"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"gopkg.in/yaml.v3"

	"openiptv/server/iptv-catalog/internal/configloader"
)

func TestLoadConfigDefaultsToReferenceValues(t *testing.T) {
	path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
`)
	cfg, err := loadConfig(t, path)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.ListenAddr != ":8088" {
		t.Fatalf("ListenAddr = %q, want :8088", cfg.ListenAddr)
	}
	if cfg.SyncInterval != time.Hour {
		t.Fatalf("SyncInterval = %s, want 1h", cfg.SyncInterval)
	}
	if cfg.ValidateInterval != 24*time.Hour {
		t.Fatalf("ValidateInterval = %s, want 24h", cfg.ValidateInterval)
	}
	if cfg.ValidateTimeout != 5*time.Second {
		t.Fatalf("ValidateTimeout = %s, want 5s", cfg.ValidateTimeout)
	}
	if cfg.ValidateConcurrency != 24 || cfg.ValidateBatchSize != 500 {
		t.Fatalf("validation defaults = %d/%d, want 24/500", cfg.ValidateConcurrency, cfg.ValidateBatchSize)
	}
	if cfg.MinimumCatalogRetainedRatio != defaultMinimumCatalogRetainedRatio {
		t.Fatalf("MinimumCatalogRetainedRatio = %.2f, want %.2f", cfg.MinimumCatalogRetainedRatio, defaultMinimumCatalogRetainedRatio)
	}
	if !cfg.SyncOnStart || cfg.CheckOnStart || cfg.ScheduledStreamChecks {
		t.Fatalf("startup defaults = %t/%t/%t, want true/false/false", cfg.SyncOnStart, cfg.CheckOnStart, cfg.ScheduledStreamChecks)
	}
	if cfg.TelegramAlerts.Enabled || cfg.TelegramAlerts.DedupeWindow != 15*time.Minute ||
		cfg.TelegramAlerts.MinimumInterval != time.Minute || cfg.TelegramAlerts.RequestTimeout != 5*time.Second {
		t.Fatalf("Telegram alert defaults = %#v", cfg.TelegramAlerts)
	}
	if ai := cfg.Recommendations.AIReranker; ai.Enabled || ai.APIKey != "" ||
		ai.Model != defaultRecommendationAIModel || ai.RequestTimeout != defaultRecommendationAITimeout ||
		ai.CandidateLimit != defaultRecommendationAICandidateLimit {
		t.Fatalf("AI recommendation defaults = %#v", ai)
	}
}

func TestLoadConfigMapsNightlyProbeWindow(t *testing.T) {
	path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
stream_probes:
  window:
    timezone: Asia/Dubai
    start_hour: 0
    end_hour: 6
`)
	cfg, err := loadConfig(t, path)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.StreamProbes.Window.Timezone != "Asia/Dubai" || cfg.StreamProbes.Window.StartHour != 0 || cfg.StreamProbes.Window.EndHour != 6 {
		t.Fatalf("window=%+v", cfg.StreamProbes.Window)
	}
}

func TestLoadConfigMapsFileBasedTelegramAlerts(t *testing.T) {
	path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
alerts:
  telegram:
    enabled: true
    bot_token: "123456:test-token"
    chat_id: " -100123456 "
    dedupe_window: 30m
    minimum_interval: 2m
    request_timeout: 8s
`)
	cfg, err := loadConfig(t, path)
	if err != nil {
		t.Fatal(err)
	}
	alerts := cfg.TelegramAlerts
	if !alerts.Enabled || alerts.BotToken != "123456:test-token" || alerts.ChatID != "-100123456" ||
		alerts.DedupeWindow != 30*time.Minute || alerts.MinimumInterval != 2*time.Minute ||
		alerts.RequestTimeout != 8*time.Second {
		t.Fatalf("Telegram alerts = %#v", alerts)
	}
}

func TestLoadConfigRejectsUnsafeTelegramAlerts(t *testing.T) {
	tests := []struct {
		name   string
		config string
		want   string
	}{
		{
			name: "missing token",
			config: `enabled: true
    chat_id: "-100123"`,
			want: "bot_token is required",
		},
		{
			name: "missing chat",
			config: `enabled: true
    bot_token: "123:test"`,
			want: "chat_id is required",
		},
		{
			name: "short dedupe",
			config: `enabled: false
    dedupe_window: 30s`,
			want: "dedupe_window must be at least 1m",
		},
		{
			name: "dedupe below global interval",
			config: `enabled: false
    dedupe_window: 2m
    minimum_interval: 3m`,
			want: "must not be shorter than minimum_interval",
		},
		{
			name: "long timeout",
			config: `enabled: false
    request_timeout: 31s`,
			want: "request_timeout must be between 1s and 30s",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
alerts:
  telegram:
    `+test.config)
			_, err := loadConfig(t, path)
			if err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("LoadConfig error = %v, want %q", err, test.want)
			}
		})
	}
}

func TestConfigPrintDoesNotExposeTelegramDestinationOrToken(t *testing.T) {
	previousWriter := log.Writer()
	previousFlags := log.Flags()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)
	Config{TelegramAlerts: TelegramAlertConfig{
		Enabled: true, BotToken: "123456:never-log", ChatID: "-100-secret-chat",
		DedupeWindow: 15 * time.Minute, MinimumInterval: time.Minute, RequestTimeout: 5 * time.Second,
	}, MetadataEnrichment: MetadataEnrichmentConfig{TMDB: TMDBMetadataConfig{
		Enabled: true, ReadToken: "never-log-metadata-token", RequestTimeout: 5 * time.Second,
		MaximumConcurrency: 2, RequestsPerMinute: 30, DailyRequestBudget: 1000,
		FactTTL: 30 * 24 * time.Hour,
	}}, Recommendations: RecommendationConfig{AIReranker: AIRecommendationConfig{
		Enabled: true, APIKey: "never-log-openai-key", Model: defaultRecommendationAIModel,
		RequestTimeout: defaultRecommendationAITimeout, CandidateLimit: defaultRecommendationAICandidateLimit,
	}}}.Print()
	for _, secret := range []string{"123456:never-log", "-100-secret-chat", "never-log-metadata-token", "never-log-openai-key"} {
		if strings.Contains(output.String(), secret) {
			t.Fatalf("Print leaked %q: %s", secret, output.String())
		}
	}
}

func TestConfigValidateAIRecommendationBoundaries(t *testing.T) {
	base := Config{
		ListenAddr: ":8088", DatabaseURL: "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
		Recommendations: RecommendationConfig{AIReranker: AIRecommendationConfig{
			Enabled: true, APIKey: "fixture-key", Model: defaultRecommendationAIModel,
			RequestTimeout: 45 * time.Second, CandidateLimit: 300,
		}},
	}
	if err := base.Validate(); err != nil {
		t.Fatalf("valid AI recommendation config rejected: %v", err)
	}
	tests := []struct {
		name   string
		mutate func(*Config)
		want   string
	}{
		{name: "key", mutate: func(c *Config) { c.Recommendations.AIReranker.APIKey = "" }, want: "api_key"},
		{name: "model", mutate: func(c *Config) { c.Recommendations.AIReranker.Model = "bad model" }, want: "model"},
		{name: "timeout", mutate: func(c *Config) { c.Recommendations.AIReranker.RequestTimeout = 3 * time.Second }, want: "request_timeout"},
		{name: "candidate limit", mutate: func(c *Config) { c.Recommendations.AIReranker.CandidateLimit = 501 }, want: "candidate_limit"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			cfg := base
			test.mutate(&cfg)
			if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("Validate error=%v, want containing %q", err, test.want)
			}
		})
	}
}

func TestConfigValidateTMDBMetadataBoundaries(t *testing.T) {
	base := Config{
		ListenAddr: ":8088", DatabaseURL: "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
		MetadataEnrichment: MetadataEnrichmentConfig{TMDB: TMDBMetadataConfig{
			Enabled: true, Discovery: true, ReadToken: "fixture-token", RequestTimeout: 10 * time.Second,
			MaximumConcurrency: 2, RequestsPerMinute: 30, DailyRequestBudget: 1000,
			FactTTL: 180 * 24 * time.Hour,
		}},
	}
	if err := base.Validate(); err != nil {
		t.Fatalf("valid TMDB metadata config rejected: %v", err)
	}
	tests := []struct {
		name   string
		mutate func(*Config)
		want   string
	}{
		{name: "token", mutate: func(c *Config) { c.MetadataEnrichment.TMDB.ReadToken = "" }, want: "read_token"},
		{name: "timeout", mutate: func(c *Config) { c.MetadataEnrichment.TMDB.RequestTimeout = 31 * time.Second }, want: "request_timeout"},
		{name: "concurrency", mutate: func(c *Config) { c.MetadataEnrichment.TMDB.MaximumConcurrency = 9 }, want: "maximum_concurrency"},
		{name: "minute budget", mutate: func(c *Config) { c.MetadataEnrichment.TMDB.RequestsPerMinute = 1 }, want: "requests_per_minute"},
		{name: "daily budget", mutate: func(c *Config) { c.MetadataEnrichment.TMDB.DailyRequestBudget = 1 }, want: "daily_request_budget"},
		{name: "ttl", mutate: func(c *Config) { c.MetadataEnrichment.TMDB.FactTTL = 181 * 24 * time.Hour }, want: "fact_ttl"},
		{name: "no use", mutate: func(c *Config) { c.MetadataEnrichment.TMDB.Discovery = false }, want: "requires discovery or episodes"},
		{name: "discovery borrowed token", mutate: func(c *Config) {
			c.MetadataEnrichment.TMDB.ReadTokenSource = tmdbReadTokenSourceSkipDB
		}, want: "discovery requires metadata_enrichment.tmdb.read_token"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			cfg := base
			test.mutate(&cfg)
			if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("Validate error=%v, want containing %q", err, test.want)
			}
		})
	}
}

func TestLoadConfigNestedAuthAndExplicitFalseValues(t *testing.T) {
	path := writeConfig(t, `
listen_addr: " 127.0.0.1:9090 "
upstream:
  base_url: " http://example.invalid/player_api.php "
  username: " user "
  password: " pass "
  provider_name: " Test "
  user_agent: " Agent "
  proxy_url: " socks5://127.0.0.1:1080 "
auth:
  read:
    username: " reader "
    password: read-secret
    token: " read-token "
  admin:
    username: " admin "
    password: admin-secret
    token: " admin-token "
sync_interval: 2h
validate_interval: 3h
validate_timeout: 8s
validate_concurrency: 9
validate_batch_size: 77
minimum_catalog_retained_ratio: 0.72
sync_on_start: false
check_on_start: false
scheduled_stream_checks: false
`)
	cfg, err := loadConfig(t, path)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.ListenAddr != "127.0.0.1:9090" || cfg.ProviderName != "Test" || cfg.UserAgent != "Agent" {
		t.Fatalf("trimmed strings were not mapped: %#v", cfg)
	}
	if cfg.UpstreamPassword != " pass " {
		t.Fatalf("UpstreamPassword = %q; YAML password must remain verbatim", cfg.UpstreamPassword)
	}
	if cfg.UpstreamProxyURL != "socks5://127.0.0.1:1080" {
		t.Fatal("provider relay setting was not loaded")
	}
	if cfg.ReadUsername != "reader" || cfg.ReadPassword != "read-secret" || cfg.ReadToken != "read-token" {
		t.Fatalf("read auth was not mapped: %#v", cfg)
	}
	if cfg.AdminUsername != "admin" || cfg.AdminPassword != "admin-secret" || cfg.AdminToken != "admin-token" {
		t.Fatalf("admin auth was not mapped: %#v", cfg)
	}
	if cfg.MinimumCatalogRetainedRatio != 0.72 {
		t.Fatalf("MinimumCatalogRetainedRatio = %.2f, want 0.72", cfg.MinimumCatalogRetainedRatio)
	}
	if cfg.SyncOnStart || cfg.CheckOnStart || cfg.ScheduledStreamChecks {
		t.Fatalf("explicit false startup values were lost: %t/%t/%t", cfg.SyncOnStart, cfg.CheckOnStart, cfg.ScheduledStreamChecks)
	}
}

func TestLoadConfigRejectsInvalidMinimumCatalogRetainedRatio(t *testing.T) {
	for _, ratio := range []string{"0", "-0.1", "1.1"} {
		t.Run(ratio, func(t *testing.T) {
			path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
minimum_catalog_retained_ratio: `+ratio)
			_, err := loadConfig(t, path)
			if err == nil || err.Error() != "minimum_catalog_retained_ratio must be greater than 0 and at most 1" {
				t.Fatalf("LoadConfig error = %v", err)
			}
		})
	}
}

func TestConfigPrintIncludesExactMinimumCatalogRetainedRatio(t *testing.T) {
	previousWriter := log.Writer()
	previousFlags := log.Flags()
	previousPrefix := log.Prefix()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
		log.SetPrefix(previousPrefix)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)
	log.SetPrefix("")

	Config{MinimumCatalogRetainedRatio: 0.725}.Print()
	if !strings.Contains(output.String(), "minimum_catalog_retained_ratio=0.725\n") {
		t.Fatalf("Print output did not include the exact retained ratio: %q", output.String())
	}
}

func TestLoadConfigRejectsUnitlessDuration(t *testing.T) {
	path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
sync_interval: "2"
`)
	_, err := loadConfig(t, path)
	if err == nil || !strings.Contains(err.Error(), `sync_interval: time: missing unit in duration "2"`) {
		t.Fatalf("LoadConfig error = %v", err)
	}
}

func TestLoadConfigDoesNotTrimNonBlankPath(t *testing.T) {
	path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
`)
	dir := filepath.Dir(path)
	_, err := LoadConfig(" "+path, filepath.Join(dir, "secrets.enc.yaml"), filepath.Join(dir, "age-identity.txt"))
	if err == nil || !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("LoadConfig error = %v, want missing untrimmed path", err)
	}
}

func TestConfigValidateRequiresBasicCredentialPair(t *testing.T) {
	cfg := Config{
		ListenAddr:         ":8088",
		DatabaseURL:        "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
		SyncInterval:       0,
		ReadUsername:       "reader",
		AdminPassword:      "secret",
		UpstreamBaseURL:    "",
		UpstreamUsername:   "",
	}
	if err := cfg.Validate(); err == nil || err.Error() != "auth.read.username and auth.read.password must be configured together" {
		t.Fatalf("read credential error = %v", err)
	}
	cfg.ReadPassword = "secret"
	if err := cfg.Validate(); err == nil || err.Error() != "auth.admin.username and auth.admin.password must be configured together" {
		t.Fatalf("admin credential error = %v", err)
	}
}

func TestConfigValidateRejectsCredentialBearingUpstreamBaseURL(t *testing.T) {
	for _, raw := range []string{
		"https://alice:secret@example.invalid/panel",
		"https://example.invalid/panel?username=alice&password=secret",
		"https://example.invalid/live/alice/secret",
	} {
		t.Run(redactURL(raw), func(t *testing.T) {
			cfg := Config{
				ListenAddr: ":8088", DatabaseURL: "postgres:///iptv?host=/var/run/postgresql",
				ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql", UpstreamBaseURL: raw,
			}
			if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), "must not contain credentials") {
				t.Fatalf("Validate error = %v", err)
			}
		})
	}
}

func TestConfigValidateRejectsDatabasePasswordInPublicURL(t *testing.T) {
	for _, databaseURL := range []string{
		"postgres://catalog:secret@localhost/iptv",
		"postgres:///iptv?host=/var/run/postgresql&password=secret",
	} {
		t.Run(postgresURLSummary(databaseURL), func(t *testing.T) {
			cfg := Config{
				ListenAddr:         ":8088",
				DatabaseURL:        databaseURL,
				ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
			}
			if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), "database credentials belong outside the public config") {
				t.Fatalf("Validate error = %v", err)
			}
		})
	}
}

func TestConfigValidateRequiresDistinctPostgresDatabases(t *testing.T) {
	cfg := Config{
		ListenAddr:         ":8088",
		DatabaseURL:        "postgres:///iptv?host=/var/run/postgresql&application_name=main",
		ArchiveDatabaseURL: "postgresql:///iptv?application_name=archive&host=/var/run/postgresql",
	}
	if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), "must identify different") {
		t.Fatalf("Validate error = %v", err)
	}
}

func TestConfigValidatePrivateMediaSegmentBoundaries(t *testing.T) {
	base := Config{
		ListenAddr: ":8088", DatabaseURL: "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
		MediaSegments: MediaSegmentConfig{
			PrivateUseOnly: true,
			SkipDB:         SkipDBConfig{Enabled: true},
			Analyzer: MediaSegmentAnalyzerConfig{
				Enabled: true, BaseURL: "http://100.64.0.11:8091", Token: "worker-token",
				RequestTimeout: 90 * time.Minute, AlgorithmVersion: "intro-skipper-10.11-v1",
			},
		},
	}
	if err := base.Validate(); err != nil {
		t.Fatalf("valid private media segment config rejected: %v", err)
	}
	tests := []struct {
		name   string
		mutate func(*Config)
		want   string
	}{
		{name: "private acknowledgement", mutate: func(c *Config) { c.MediaSegments.PrivateUseOnly = false }, want: "private_use_only"},
		{name: "public analyzer HTTP", mutate: func(c *Config) { c.MediaSegments.Analyzer.BaseURL = "http://203.0.113.5:8091" }, want: "loopback or a Tailscale"},
		{name: "missing analyzer token", mutate: func(c *Config) { c.MediaSegments.Analyzer.Token = "" }, want: "token is required"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			cfg := base
			test.mutate(&cfg)
			if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("Validate error=%v, want containing %q", err, test.want)
			}
		})
	}
}

func TestConfigValidateRequiresSafeAbsoluteAppReleaseDirectory(t *testing.T) {
	base := Config{
		ListenAddr:         ":8088",
		DatabaseURL:        "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
	}
	for _, directory := range []string{"relative/releases", "/"} {
		t.Run(directory, func(t *testing.T) {
			cfg := base
			cfg.AppReleaseDirectory = directory
			if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), "app_release_directory") {
				t.Fatalf("Validate(%q) error = %v", directory, err)
			}
		})
	}
	base.AppReleaseDirectory = "/var/lib/iptv-catalog/releases"
	if err := base.Validate(); err != nil {
		t.Fatalf("safe release directory was rejected: %v", err)
	}
}

func TestConfigValidateAccountAuthAndLegacyCompatibility(t *testing.T) {
	base := Config{
		ListenAddr:         ":8088",
		DatabaseURL:        "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
		ReadUsername:       "legacy-reader",
		ReadPassword:       "secret",
		AccountAuth: AccountAuthConfig{
			Enabled: true, Issuer: "https://identity.example.test/realms/openiptv",
			JWKSURL:     "https://identity.example.test/realms/openiptv/protocol/openid-connect/certs",
			APIAudience: catalogAPIAudience, AllowedAZP: []string{"openiptv-tv", "openiptv-mobile"},
			ClockSkew: time.Minute, JWKSCacheTTL: 10 * time.Minute,
		},
		LegacyPersonalization: LegacyPersonalizationConfig{Enabled: true},
	}
	if err := base.Validate(); err != nil {
		t.Fatalf("valid account rollout config rejected: %v", err)
	}
	tests := []struct {
		name   string
		mutate func(*Config)
		want   string
	}{
		{name: "non https issuer", mutate: func(c *Config) { c.AccountAuth.Issuer = "http://identity.example.test/realms/openiptv" }, want: "absolute HTTPS URL"},
		{name: "wrong audience", mutate: func(c *Config) { c.AccountAuth.APIAudience = "openiptv-account-api" }, want: "openiptv-catalog-api"},
		{name: "missing azp", mutate: func(c *Config) { c.AccountAuth.AllowedAZP = nil }, want: "allowed_azp"},
		{name: "duplicate azp", mutate: func(c *Config) { c.AccountAuth.AllowedAZP = []string{"openiptv-tv", "openiptv-tv"} }, want: "duplicate"},
		{name: "legacy without basic", mutate: func(c *Config) { c.ReadUsername, c.ReadPassword = "", "" }, want: "Basic credentials"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			cfg := base
			cfg.AccountAuth.AllowedAZP = append([]string(nil), base.AccountAuth.AllowedAZP...)
			test.mutate(&cfg)
			if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("Validate error=%v, want containing %q", err, test.want)
			}
		})
	}
}

func TestSampleConfigHasExplicitAccountRolloutSettings(t *testing.T) {
	data, err := os.ReadFile("testdata/config/catalog.yaml")
	if err != nil {
		t.Fatal(err)
	}
	var document struct {
		AccountAuth struct {
			Enabled     bool     `yaml:"enabled"`
			Issuer      string   `yaml:"issuer"`
			JWKSURL     string   `yaml:"jwks_url"`
			APIAudience string   `yaml:"api_audience"`
			AllowedAZP  []string `yaml:"allowed_azp"`
		} `yaml:"account_auth"`
		Legacy struct {
			Enabled bool `yaml:"enabled"`
		} `yaml:"legacy_personalization"`
		MediaSegments struct {
			PrivateUseOnly bool `yaml:"private_use_only"`
			SkipDB         struct {
				Enabled bool `yaml:"enabled"`
			} `yaml:"skipdb"`
			Analyzer struct {
				Enabled bool `yaml:"enabled"`
			} `yaml:"analyzer"`
		} `yaml:"media_segments"`
		AnimeFiller struct {
			Temporal          configloader.RecommendationTemporalValues `yaml:"temporal"`
			Enabled           bool                                      `yaml:"enabled"`
			MyAnimeListSource string                                    `yaml:"myanimelist_source"`
			AniSkip           bool                                      `yaml:"aniskip"`
			RefreshInterval   string                                    `yaml:"refresh_interval"`
		} `yaml:"anime_filler"`
		MetadataEnrichment struct {
			TMDB struct {
				Enabled            bool   `yaml:"enabled"`
				Discovery          bool   `yaml:"discovery"`
				Episodes           bool   `yaml:"episodes"`
				RequestTimeout     string `yaml:"request_timeout"`
				MaximumConcurrency int    `yaml:"maximum_concurrency"`
				RequestsPerMinute  int    `yaml:"requests_per_minute"`
				DailyRequestBudget int    `yaml:"daily_request_budget"`
				FactTTL            string `yaml:"fact_ttl"`
			} `yaml:"tmdb"`
		} `yaml:"metadata_enrichment"`
		Recommendations struct {
			AIReranker struct {
				Enabled         bool   `yaml:"enabled"`
				Model           string `yaml:"model"`
				ReasoningEffort string `yaml:"reasoning_effort"`
				RequestTimeout  string `yaml:"request_timeout"`
				CandidateLimit  int    `yaml:"candidate_limit"`
				Temporal        struct {
					HostPort  string `yaml:"host_port"`
					Namespace string `yaml:"namespace"`
					TaskQueue string `yaml:"task_queue"`
				} `yaml:"temporal"`
			} `yaml:"ai_reranker"`
		} `yaml:"recommendations"`
		CheckOnStart          *bool `yaml:"check_on_start"`
		ScheduledStreamChecks *bool `yaml:"scheduled_stream_checks"`
	}
	if err := yaml.Unmarshal(data, &document); err != nil {
		t.Fatal(err)
	}
	// Keep examples safe for providers with one connection per account.
	if document.CheckOnStart == nil || *document.CheckOnStart ||
		document.ScheduledStreamChecks == nil || *document.ScheduledStreamChecks {
		t.Fatal("examples must keep server-side stream checks paused")
	}
	if !document.AccountAuth.Enabled || document.AccountAuth.APIAudience != catalogAPIAudience ||
		document.AccountAuth.Issuer == "" || document.AccountAuth.JWKSURL == "" ||
		!reflect.DeepEqual(document.AccountAuth.AllowedAZP, []string{"openiptv-tv", "openiptv-mobile", "openiptv-web"}) {
		t.Fatalf("unexpected account auth fixture: %+v", document.AccountAuth)
	}
	if document.Legacy.Enabled {
		t.Fatalf("unexpected legacy fixture: %+v", document.Legacy)
	}
	if !document.MediaSegments.PrivateUseOnly || !document.MediaSegments.SkipDB.Enabled || document.MediaSegments.Analyzer.Enabled {
		t.Fatalf("unexpected private media segment fixture: %+v", document.MediaSegments)
	}
	if anime := document.AnimeFiller; !anime.Enabled || anime.MyAnimeListSource != MyAnimeListSourceAuto ||
		anime.Temporal.TaskQueue != "openiptv-catalog" || anime.Temporal.Namespace != "default" || anime.Temporal.HostPort != "temporal.example.test:7233" ||
		!anime.AniSkip || anime.RefreshInterval != "168h" {
		t.Fatalf("unexpected anime filler fixture: %+v", anime)
	}
	tmdb := document.MetadataEnrichment.TMDB
	if !tmdb.Enabled || !tmdb.Discovery || !tmdb.Episodes || tmdb.RequestTimeout != "10s" || tmdb.MaximumConcurrency != 4 ||
		tmdb.RequestsPerMinute != 300 || tmdb.DailyRequestBudget != 200000 || tmdb.FactTTL != "4320h" {
		t.Fatalf("unexpected TMDB metadata fixture: %+v", tmdb)
	}
	ai := document.Recommendations.AIReranker
	if !ai.Enabled || ai.Model != "test-model" || ai.ReasoningEffort != "low" || ai.RequestTimeout != "90s" || ai.CandidateLimit != 300 ||
		ai.Temporal.HostPort != "temporal.example.test:7233" || ai.Temporal.Namespace != "default" || ai.Temporal.TaskQueue != "openiptv-recommendations" {
		t.Fatalf("unexpected AI recommendation fixture: %+v", ai)
	}
}

func TestSampleAccountServiceConfigAllowsDedicatedWebClient(t *testing.T) {
	data, err := os.ReadFile("testdata/config/account.yaml")
	if err != nil {
		t.Fatal(err)
	}
	var document struct {
		OIDC struct {
			APIAudience string   `yaml:"api_audience"`
			AllowedAZP  []string `yaml:"allowed_azp"`
		} `yaml:"oidc"`
	}
	if err := yaml.Unmarshal(data, &document); err != nil {
		t.Fatal(err)
	}
	want := []string{"openiptv-tv", "openiptv-mobile", "openiptv-account-web", "openiptv-web"}
	if document.OIDC.APIAudience != "openiptv-account-api" || !reflect.DeepEqual(document.OIDC.AllowedAZP, want) {
		t.Fatalf("unexpected account-service OIDC fixture: %+v", document.OIDC)
	}
}

func TestRedactURLRemovesEverySupportedCredentialLocation(t *testing.T) {
	raw := "request http://alice:secret@example.invalid/live/alice/secret/1.ts?username=alice&password=secret"
	redacted := redactURL(raw)
	for _, secret := range []string{"alice", "secret"} {
		if strings.Contains(redacted, secret) {
			t.Fatalf("redactURL leaked %q in %q", secret, redacted)
		}
	}
	if !strings.Contains(redacted, "http://<redacted>:<redacted>@example.invalid") {
		t.Fatalf("userinfo was not recognizably redacted: %q", redacted)
	}
}

func writeConfig(t *testing.T, contents string) string {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "config.yaml")
	secretsPath := filepath.Join(dir, "secrets.enc.yaml")
	plainSecretsPath := filepath.Join(dir, "secrets.plain.yaml")
	ageIdentityPath := filepath.Join(dir, "age-identity.txt")

	var public map[string]any
	if err := yaml.Unmarshal([]byte(strings.TrimSpace(contents)+"\n"), &public); err != nil {
		t.Fatal(err)
	}
	if _, exists := public["database_url"]; !exists {
		public["database_url"] = "postgres:///iptv?host=/var/run/postgresql"
	}
	if _, exists := public["archive_database_url"]; !exists {
		public["archive_database_url"] = "postgres:///iptv_archive?host=/var/run/postgresql"
	}
	secrets := make(map[string]any)
	if upstream, ok := public["upstream"].(map[string]any); ok {
		secretUpstream := make(map[string]any)
		for _, key := range []string{"username", "password"} {
			if value, exists := upstream[key]; exists {
				secretUpstream[key] = value
				delete(upstream, key)
			}
		}
		if len(secretUpstream) > 0 {
			secrets["upstream"] = secretUpstream
		}
	}
	if auth, exists := public["auth"]; exists {
		secrets["auth"] = auth
		delete(public, "auth")
	}
	if alerts, ok := public["alerts"].(map[string]any); ok {
		if telegram, ok := alerts["telegram"].(map[string]any); ok {
			secretTelegram := make(map[string]any)
			for _, key := range []string{"bot_token", "chat_id"} {
				if value, exists := telegram[key]; exists {
					secretTelegram[key] = value
					delete(telegram, key)
				}
			}
			if len(secretTelegram) > 0 {
				secrets["alerts"] = map[string]any{"telegram": secretTelegram}
			}
		}
	}
	publicData, err := yaml.Marshal(public)
	if err != nil {
		t.Fatal(err)
	}
	secretData, err := yaml.Marshal(secrets)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, publicData, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(secretsPath, []byte("placeholder: ENC[AES256_GCM,data:test]\nsops:\n  mac: ENC[AES256_GCM,data:test]\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(plainSecretsPath, secretData, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(ageIdentityPath, []byte("fake identity\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	installConfigFakeSOPS(t, plainSecretsPath, ageIdentityPath)
	return path
}

func loadConfig(t *testing.T, configPath string) (Config, error) {
	t.Helper()
	dir := filepath.Dir(configPath)
	return LoadConfig(configPath, filepath.Join(dir, "secrets.enc.yaml"), filepath.Join(dir, "age-identity.txt"))
}

func installConfigFakeSOPS(t *testing.T, plaintextPath, expectedAgeIdentityPath string) {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "sops")
	script := `#!/bin/sh
set -eu
test "$1" = decrypt
test "${SOPS_AGE_KEY_FILE:-}" = "${FAKE_EXPECTED_AGE_KEY_FILE:-}"
/bin/cat >/dev/null
/bin/cat "$FAKE_SOPS_PLAINTEXT"
`
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	t.Setenv("FAKE_SOPS_PLAINTEXT", plaintextPath)
	t.Setenv("FAKE_EXPECTED_AGE_KEY_FILE", expectedAgeIdentityPath)
}

func TestRecommendationRolloutSwitches(t *testing.T) {
	path := writeConfig(t, `upstream:
  base_url: http://localhost
  username: fixture
  password: fixture
`)
	t.Setenv("IPTV_VIEWING_CONTEXT", "false")
	t.Setenv("IPTV_PROFILE_HOLDOUT", "true")
	cfg, err := loadConfig(t, path)
	if err != nil || cfg.Recommendations.ViewingContext || !cfg.Recommendations.ProfileHoldout {
		t.Fatalf("independent holdout switch failed: %v", err)
	}
	t.Setenv("IPTV_VIEWING_CONTEXT", "true")
	t.Setenv("IPTV_PROFILE_HOLDOUT", "false")
	cfg, err = loadConfig(t, path)
	if err != nil || !cfg.Recommendations.ViewingContext || cfg.Recommendations.ProfileHoldout {
		t.Fatalf("independent context switch failed: %v", err)
	}
	t.Setenv("IPTV_PROFILE_HOLDOUT", "maybe")
	if _, err = loadConfig(t, path); err == nil {
		t.Fatal("invalid rollout switch accepted")
	}
}
