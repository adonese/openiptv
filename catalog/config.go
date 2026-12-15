package main

import (
	"errors"
	"fmt"
	"log"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/configloader"
	"openiptv/server/iptv-catalog/internal/probecontract"
)

const defaultConfigPath = "/etc/iptv-catalog/config.yaml"
const defaultSecretsPath = "/etc/iptv-catalog/secrets.enc.yaml"

const defaultMinimumCatalogRetainedRatio = 0.50
const catalogAPIAudience = "openiptv-catalog-api"

type Config struct {
	ListenAddr                  string
	DatabaseURL                 string
	ArchiveDatabaseURL          string
	AppReleaseDirectory         string
	UpstreamBaseURL             string
	UpstreamProxyURL            string
	UpstreamUsername            string
	UpstreamPassword            string
	ProviderName                string
	UserAgent                   string
	ReadToken                   string
	AdminToken                  string
	ReadUsername                string
	ReadPassword                string
	AdminUsername               string
	AdminPassword               string
	SyncInterval                time.Duration
	ValidateInterval            time.Duration
	ValidateTimeout             time.Duration
	ValidateConcurrency         int
	ValidateBatchSize           int
	MinimumCatalogRetainedRatio float64
	SyncOnStart                 bool
	CheckOnStart                bool
	ScheduledStreamChecks       bool // periodic server-side probes; see examples/catalog.yaml
	ManagedSourceRevision       int64
	ManagedAccountURL           string
	ManagedCatalogURL           string
	// How long a caller's provider list from the account service may be
	// reused; it is refreshed in the background after managedProviderRefreshAge.
	// LoadConfig sets defaultManagedProviderCacheTTL; zero fetches it on every
	// request.
	ManagedProviderCacheTTL time.Duration
	AccountAuth             AccountAuthConfig
	LegacyPersonalization   LegacyPersonalizationConfig
	TelegramAlerts          TelegramAlertConfig
	MediaSegments           MediaSegmentConfig
	AnimeFiller             AnimeFillerConfig
	MetadataEnrichment      MetadataEnrichmentConfig
	Recommendations         RecommendationConfig
	SubtitleTranslation     SubtitleTranslationConfig
	SubtitleSearch          SubtitleSearchConfig
	GenreClassification     GenreClassificationConfig
	StreamProbes            StreamProbeConfig

	// Owned provider headers exist only in a managed runtime. They are never
	// loaded from operator configuration, logged, or persisted with catalog rows.
	managedSourceHeaders map[string]string
}

type AccountAuthConfig struct {
	Enabled      bool
	Issuer       string
	JWKSURL      string
	APIAudience  string
	AllowedAZP   []string
	ClockSkew    time.Duration
	JWKSCacheTTL time.Duration
}

type LegacyPersonalizationConfig struct {
	Enabled bool
}

type TelegramAlertConfig struct {
	Enabled         bool
	BotToken        string
	ChatID          string
	DedupeWindow    time.Duration
	MinimumInterval time.Duration
	RequestTimeout  time.Duration
}

type MediaSegmentConfig struct {
	PrivateUseOnly bool
	SkipDB         SkipDBConfig
	Analyzer       MediaSegmentAnalyzerConfig
}

type SkipDBConfig struct {
	Enabled       bool
	TMDBReadToken string
	TMDBAPIKey    string
}

type MediaSegmentAnalyzerConfig struct {
	Enabled          bool
	BaseURL          string
	Token            string
	RequestTimeout   time.Duration
	AlgorithmVersion string
}

// AnimeFillerConfig labels anime episodes canon or filler from
// AnimeFillerList and MyAnimeList, and adds AniSkip segments. Both need the
// TMDB episode links that metadata_enrichment.tmdb.episodes produces.
type AnimeFillerConfig struct {
	Temporal          configloader.RecommendationTemporalValues
	Enabled           bool
	MyAnimeListSource string
	AniSkip           bool
	RefreshInterval   time.Duration
	RequestTimeout    time.Duration
}

type MetadataEnrichmentConfig struct {
	TMDB TMDBMetadataConfig
}

// TMDBMetadataConfig has one master switch for the TMDB source (token,
// request budget, and workflow runner) and two independent uses. Discovery
// feeds recommendation/canonical metadata and stays behind its own terms
// review. Episodes is display-only episode text and stills. Both default off.
type TMDBMetadataConfig struct {
	Enabled            bool
	Discovery          bool
	Episodes           bool
	ReadToken          string
	RequestTimeout     time.Duration
	MaximumConcurrency int
	RequestsPerMinute  int
	DailyRequestBudget int
	FactTTL            time.Duration
	// ReadTokenSource names the secrets key that supplied ReadToken. It is a
	// key name for operator logs, never a credential.
	ReadTokenSource string
}

const (
	tmdbReadTokenSourceMetadata = "metadata_enrichment.tmdb.read_token"
	tmdbReadTokenSourceSkipDB   = "media_segments.skipdb.tmdb_read_token"
)

// DiscoveryEnabled reports whether TMDB facts may feed recommendation and
// canonical discovery metadata.
func (c TMDBMetadataConfig) DiscoveryEnabled() bool { return c.Enabled && c.Discovery }

// EpisodesEnabled reports whether display-only TMDB episode metadata runs.
func (c TMDBMetadataConfig) EpisodesEnabled() bool { return c.Enabled && c.Episodes }

// resolveTMDBReadToken keeps discovery bound to its own secret. Display-only
// episode metadata may reuse the TMDB read token already installed for the
// SkipDB identity path, so enabling it needs no secrets-file change.
func resolveTMDBReadToken(tmdb TMDBMetadataConfig, skipDB SkipDBConfig) TMDBMetadataConfig {
	switch {
	case tmdb.ReadToken != "":
		tmdb.ReadTokenSource = tmdbReadTokenSourceMetadata
	case tmdb.Enabled && tmdb.Episodes && !tmdb.Discovery && skipDB.TMDBReadToken != "":
		tmdb.ReadToken = skipDB.TMDBReadToken
		tmdb.ReadTokenSource = tmdbReadTokenSourceSkipDB
	}
	return tmdb
}

type RecommendationConfig struct {
	ViewingContext bool
	ProfileHoldout bool
	AIReranker     AIRecommendationConfig
}

type AIRecommendationConfig struct {
	Enabled         bool
	APIKey          string
	Model           string
	ReasoningEffort string
	RequestTimeout  time.Duration
	CandidateLimit  int
	Temporal        configloader.RecommendationTemporalValues
}

// SubtitleTranslationConfig enables model translation of subtitle files
// through the recommendation worker's Temporal task queue. The catalog never
// holds the model credential; the worker uses recommendations.ai_reranker's.
type SubtitleTranslationConfig struct {
	Enabled         bool
	Model           string
	ReasoningEffort string
	BatchTimeout    time.Duration
	DailyLimit      int
}

// SubtitleSearchConfig enables the OpenSubtitles proxy (subtitle_search.go)
// for players that must not hold the API key. The key and the optional
// account login come only from the SOPS secrets.
type SubtitleSearchConfig struct {
	Enabled        bool
	DailyLimit     int
	SearchCacheTTL time.Duration
	OpenSubtitles  OpenSubtitlesConfig
}

type OpenSubtitlesConfig struct {
	APIKey   string
	Username string
	Password string
}

// GenreClassificationConfig enables model inference of genres for titles
// that TMDB and the provider leave unknown, and for live channels no genre
// rule matches. Batches run on the recommendation worker's Temporal queue; the
// catalog never holds the model credential.
type GenreClassificationConfig struct {
	Enabled         bool
	Model           string
	ReasoningEffort string
	BatchSize       int
	BatchTimeout    time.Duration
	DailyBatchLimit int
}

type StreamProbeConfig struct {
	Enabled bool
	Window  probecontract.DailyWindow
}

func LoadConfig(configPath, secretsPath, ageIdentityPath string) (Config, error) {
	file, err := configloader.Load(configloader.Paths{
		Config:      configPath,
		Secrets:     secretsPath,
		AgeIdentity: ageIdentityPath,
	})
	if err != nil {
		return Config{}, err
	}
	cfg := Config{
		ListenAddr:                  file.ListenAddr,
		DatabaseURL:                 file.DatabaseURL,
		ArchiveDatabaseURL:          file.ArchiveDatabaseURL,
		AppReleaseDirectory:         file.AppReleaseDirectory,
		UpstreamBaseURL:             file.UpstreamBaseURL,
		UpstreamProxyURL:            file.UpstreamProxyURL,
		UpstreamUsername:            file.UpstreamUsername,
		UpstreamPassword:            file.UpstreamPassword,
		ProviderName:                file.ProviderName,
		UserAgent:                   file.UserAgent,
		ReadToken:                   file.ReadToken,
		AdminToken:                  file.AdminToken,
		ReadUsername:                file.ReadUsername,
		ReadPassword:                file.ReadPassword,
		AdminUsername:               file.AdminUsername,
		AdminPassword:               file.AdminPassword,
		SyncInterval:                file.SyncInterval,
		ValidateInterval:            file.ValidateInterval,
		ValidateTimeout:             file.ValidateTimeout,
		ValidateConcurrency:         file.ValidateConcurrency,
		ValidateBatchSize:           file.ValidateBatchSize,
		MinimumCatalogRetainedRatio: file.MinimumCatalogRetainedRatio,
		SyncOnStart:                 file.SyncOnStart,
		CheckOnStart:                file.CheckOnStart,
		ScheduledStreamChecks:       file.ScheduledStreamChecks,
		ManagedAccountURL:           file.ManagedAccountURL,
		ManagedCatalogURL:           file.ManagedCatalogURL,
		ManagedProviderCacheTTL:     defaultManagedProviderCacheTTL,
		AccountAuth: AccountAuthConfig{
			Enabled:      file.AccountAuth.Enabled,
			Issuer:       file.AccountAuth.Issuer,
			JWKSURL:      file.AccountAuth.JWKSURL,
			APIAudience:  file.AccountAuth.APIAudience,
			AllowedAZP:   append([]string(nil), file.AccountAuth.AllowedAZP...),
			ClockSkew:    file.AccountAuth.ClockSkew,
			JWKSCacheTTL: file.AccountAuth.JWKSCacheTTL,
		},
		LegacyPersonalization: LegacyPersonalizationConfig{
			Enabled: file.LegacyPersonalization.Enabled,
		},
		TelegramAlerts: TelegramAlertConfig{
			Enabled:         file.TelegramAlerts.Enabled,
			BotToken:        file.TelegramAlerts.BotToken,
			ChatID:          file.TelegramAlerts.ChatID,
			DedupeWindow:    file.TelegramAlerts.DedupeWindow,
			MinimumInterval: file.TelegramAlerts.MinimumInterval,
			RequestTimeout:  file.TelegramAlerts.RequestTimeout,
		},
		MediaSegments: MediaSegmentConfig{
			PrivateUseOnly: file.MediaSegments.PrivateUseOnly,
			SkipDB: SkipDBConfig{
				Enabled:       file.MediaSegments.SkipDB.Enabled,
				TMDBReadToken: file.MediaSegments.SkipDB.TMDBReadToken,
				TMDBAPIKey:    file.MediaSegments.SkipDB.TMDBAPIKey,
			},
			Analyzer: MediaSegmentAnalyzerConfig{
				Enabled:          file.MediaSegments.Analyzer.Enabled,
				BaseURL:          file.MediaSegments.Analyzer.BaseURL,
				Token:            file.MediaSegments.Analyzer.Token,
				RequestTimeout:   file.MediaSegments.Analyzer.RequestTimeout,
				AlgorithmVersion: file.MediaSegments.Analyzer.AlgorithmVersion,
			},
		},
		AnimeFiller: AnimeFillerConfig{
			Temporal:          file.AnimeFiller.Temporal,
			Enabled:           file.AnimeFiller.Enabled,
			MyAnimeListSource: file.AnimeFiller.MyAnimeListSource,
			AniSkip:           file.AnimeFiller.AniSkip,
			RefreshInterval:   file.AnimeFiller.RefreshInterval,
			RequestTimeout:    file.AnimeFiller.RequestTimeout,
		},
		MetadataEnrichment: MetadataEnrichmentConfig{
			TMDB: TMDBMetadataConfig{
				Enabled:            file.MetadataEnrichment.TMDB.Enabled,
				Discovery:          file.MetadataEnrichment.TMDB.Discovery,
				Episodes:           file.MetadataEnrichment.TMDB.Episodes,
				ReadToken:          file.MetadataEnrichment.TMDB.ReadToken,
				RequestTimeout:     file.MetadataEnrichment.TMDB.RequestTimeout,
				MaximumConcurrency: file.MetadataEnrichment.TMDB.MaximumConcurrency,
				RequestsPerMinute:  file.MetadataEnrichment.TMDB.RequestsPerMinute,
				DailyRequestBudget: file.MetadataEnrichment.TMDB.DailyRequestBudget,
				FactTTL:            file.MetadataEnrichment.TMDB.FactTTL,
			},
		},
		Recommendations: RecommendationConfig{AIReranker: AIRecommendationConfig{
			Enabled:         file.Recommendations.AIReranker.Enabled,
			APIKey:          file.Recommendations.AIReranker.APIKey,
			Model:           file.Recommendations.AIReranker.Model,
			ReasoningEffort: file.Recommendations.AIReranker.ReasoningEffort,
			RequestTimeout:  file.Recommendations.AIReranker.RequestTimeout,
			CandidateLimit:  file.Recommendations.AIReranker.CandidateLimit,
			Temporal:        file.Recommendations.AIReranker.Temporal,
		}},
		SubtitleTranslation: SubtitleTranslationConfig{
			Enabled:         file.SubtitleTranslation.Enabled,
			Model:           file.SubtitleTranslation.Model,
			ReasoningEffort: file.SubtitleTranslation.ReasoningEffort,
			BatchTimeout:    file.SubtitleTranslation.BatchTimeout,
			DailyLimit:      file.SubtitleTranslation.DailyLimit,
		},
		SubtitleSearch: SubtitleSearchConfig{
			Enabled:        file.SubtitleSearch.Enabled,
			DailyLimit:     file.SubtitleSearch.DailyLimit,
			SearchCacheTTL: file.SubtitleSearch.SearchCacheTTL,
			OpenSubtitles: OpenSubtitlesConfig{
				APIKey:   file.SubtitleSearch.OpenSubtitles.APIKey,
				Username: file.SubtitleSearch.OpenSubtitles.Username,
				Password: file.SubtitleSearch.OpenSubtitles.Password,
			},
		},
		GenreClassification: genreClassificationConfigFromValues(file.GenreClassification),
		StreamProbes:        StreamProbeConfig{Enabled: file.StreamProbes.Enabled, Window: file.StreamProbes.Window},
	}
	cfg.MetadataEnrichment.TMDB = resolveTMDBReadToken(cfg.MetadataEnrichment.TMDB, cfg.MediaSegments.SkipDB)
	for name, target := range map[string]*bool{"IPTV_VIEWING_CONTEXT": &cfg.Recommendations.ViewingContext, "IPTV_PROFILE_HOLDOUT": &cfg.Recommendations.ProfileHoldout} {
		if value, ok := os.LookupEnv(name); ok {
			enabled, err := strconv.ParseBool(value)
			if err != nil {
				return Config{}, fmt.Errorf("%s must be a boolean", name)
			}
			*target = enabled
		}
	}
	return cfg, cfg.Validate()
}

func (c Config) Validate() error {
	if c.StreamProbes.Window.Timezone != "" {
		if err := c.StreamProbes.Window.Validate(); err != nil {
			return err
		}
	}
	if strings.TrimSpace(c.ListenAddr) == "" {
		return errors.New("listen_addr is required")
	}
	if strings.TrimSpace(c.DatabaseURL) == "" {
		return errors.New("database_url is required")
	}
	if err := validatePostgresURL("database_url", c.DatabaseURL); err != nil {
		return err
	}
	if strings.TrimSpace(c.ArchiveDatabaseURL) == "" {
		return errors.New("archive_database_url is required")
	}
	if err := validatePostgresURL("archive_database_url", c.ArchiveDatabaseURL); err != nil {
		return err
	}
	if postgresTargetIdentity(c.DatabaseURL) == postgresTargetIdentity(c.ArchiveDatabaseURL) {
		return errors.New("database_url and archive_database_url must identify different PostgreSQL databases")
	}
	if c.AppReleaseDirectory != "" {
		cleanReleaseDirectory := filepath.Clean(c.AppReleaseDirectory)
		if !filepath.IsAbs(c.AppReleaseDirectory) || cleanReleaseDirectory == string(filepath.Separator) {
			return errors.New("app_release_directory must be an absolute directory other than the filesystem root")
		}
	}
	if c.MinimumCatalogRetainedRatio < 0 || c.MinimumCatalogRetainedRatio > 1 {
		return errors.New("minimum_catalog_retained_ratio must be between 0 and 1")
	}
	if c.SyncOnStart || c.SyncInterval > 0 {
		if c.UpstreamBaseURL == "" {
			return errors.New("upstream.base_url is required")
		}
		if c.UpstreamUsername == "" || c.UpstreamPassword == "" {
			return errors.New("upstream.username and upstream.password are required")
		}
	}
	if err := validateUpstreamBaseURL(c.UpstreamBaseURL); err != nil {
		return err
	}
	if _, err := upstreamProxyAddress(c.UpstreamProxyURL); err != nil {
		return err
	}
	if err := validateCredential("auth.read", c.ReadUsername, c.ReadPassword, c.ReadToken); err != nil {
		return err
	}
	if err := validateCredential("auth.admin", c.AdminUsername, c.AdminPassword, c.AdminToken); err != nil {
		return err
	}
	if err := validateTelegramAlertConfig(c.TelegramAlerts); err != nil {
		return err
	}
	if err := validateManagedCatalogConfig(c); err != nil {
		return err
	}
	if err := validateAccountAuthConfig(c.AccountAuth); err != nil {
		return err
	}
	if err := validateLegacyPersonalizationConfig(c); err != nil {
		return err
	}
	if err := validateMediaSegmentConfig(c.MediaSegments); err != nil {
		return err
	}
	if err := validateMetadataEnrichmentConfig(c.MetadataEnrichment); err != nil {
		return err
	}
	if err := validateAnimeFillerConfig(c.AnimeFiller); err != nil {
		return err
	}
	if err := validateSubtitleTranslationConfig(c.SubtitleTranslation, c.Recommendations.AIReranker.Temporal); err != nil {
		return err
	}
	if err := validateSubtitleSearchConfig(c.SubtitleSearch); err != nil {
		return err
	}
	if err := validateGenreClassificationConfig(c.GenreClassification, c.Recommendations.AIReranker.Temporal); err != nil {
		return err
	}
	if err := validateAIRecommendationConfig(c.Recommendations.AIReranker); err != nil {
		return err
	}
	if c.StreamProbes.Enabled && strings.TrimSpace(c.AdminToken) == "" {
		return errors.New("stream_probes requires auth.admin.token")
	}
	return nil
}

func validateAIRecommendationConfig(cfg AIRecommendationConfig) error {
	// Hand-built Config values used by library callers predate this optional
	// section. Treat an entirely empty, disabled block as the default-off state;
	// file-loaded configuration receives explicit defaults from configloader.
	if !cfg.Enabled && cfg.APIKey == "" && cfg.Model == "" &&
		cfg.RequestTimeout == 0 && cfg.CandidateLimit == 0 && cfg.ReasoningEffort == "" && cfg.Temporal.HostPort == "" {
		return nil
	}
	if cfg.Model == "" || len(cfg.Model) > 128 || !safeSnapshotIdentifier(cfg.Model) {
		return errors.New("recommendations.ai_reranker.model must be a safe identifier")
	}
	if cfg.RequestTimeout < 5*time.Second || cfg.RequestTimeout > 2*time.Minute {
		return errors.New("recommendations.ai_reranker.request_timeout must be between 5s and 2m")
	}
	if cfg.CandidateLimit < 30 || cfg.CandidateLimit > maximumRecommendationAICandidateLimit {
		return fmt.Errorf("recommendations.ai_reranker.candidate_limit must be between 30 and %d", maximumRecommendationAICandidateLimit)
	}
	switch cfg.ReasoningEffort {
	case "", "none", "low", "medium", "high":
	default:
		return errors.New("recommendations.ai_reranker.reasoning_effort must be none, low, medium, or high")
	}
	if err := validateRecommendationTemporalConfig(cfg.Temporal); err != nil {
		return err
	}
	if !cfg.Enabled {
		return nil
	}
	if cfg.Temporal.HostPort != "" && cfg.APIKey == "" {
		return nil // Only the remote activity worker needs the API key.
	}
	if cfg.APIKey == "" || len(cfg.APIKey) > 2048 || strings.TrimSpace(cfg.APIKey) != cfg.APIKey ||
		strings.ContainsAny(cfg.APIKey, "\r\n\t ") {
		return errors.New("recommendations.ai_reranker.api_key is required and has an invalid format")
	}
	return nil
}

func validateSubtitleTranslationConfig(cfg SubtitleTranslationConfig, temporal configloader.RecommendationTemporalValues) error {
	if !cfg.Enabled {
		return nil
	}
	if cfg.Model == "" || len(cfg.Model) > 128 || !safeSnapshotIdentifier(cfg.Model) {
		return errors.New("subtitle_translation.model must be a safe identifier")
	}
	switch cfg.ReasoningEffort {
	case "none", "low", "medium", "high":
	default:
		return errors.New("subtitle_translation.reasoning_effort must be none, low, medium, or high")
	}
	if cfg.BatchTimeout < 10*time.Second || cfg.BatchTimeout > 3*time.Minute {
		return errors.New("subtitle_translation.batch_timeout must be between 10s and 3m")
	}
	if cfg.DailyLimit < 1 || cfg.DailyLimit > 1000 {
		return errors.New("subtitle_translation.daily_limit must be between 1 and 1000")
	}
	if temporal.HostPort == "" {
		return errors.New("subtitle_translation requires recommendations.ai_reranker.temporal")
	}
	return validateRecommendationTemporalConfig(temporal)
}

func validateSubtitleSearchConfig(cfg SubtitleSearchConfig) error {
	if !cfg.Enabled {
		return nil
	}
	key := cfg.OpenSubtitles.APIKey
	if key == "" || len(key) > 256 || strings.ContainsAny(key, "\r\n\t ") {
		return errors.New("subtitle_search.opensubtitles.api_key is required when subtitle_search is enabled")
	}
	login := cfg.OpenSubtitles
	if (login.Username == "") != (login.Password == "") {
		return errors.New("subtitle_search.opensubtitles.username and password must be configured together")
	}
	if len(login.Username) > 256 || len(login.Password) > 1024 || strings.ContainsAny(login.Username, "\r\n\t") {
		return errors.New("subtitle_search.opensubtitles.username or password has an invalid format")
	}
	if cfg.DailyLimit < 1 || cfg.DailyLimit > 1000 {
		return errors.New("subtitle_search.daily_limit must be between 1 and 1000")
	}
	if cfg.SearchCacheTTL < time.Minute || cfg.SearchCacheTTL > 7*24*time.Hour {
		return errors.New("subtitle_search.search_cache_ttl must be between 1m and 168h")
	}
	return nil
}

func validateGenreClassificationConfig(cfg GenreClassificationConfig, temporal configloader.RecommendationTemporalValues) error {
	if !cfg.Enabled {
		return nil
	}
	if cfg.Model == "" || len(cfg.Model) > 128 || !safeSnapshotIdentifier(cfg.Model) {
		return errors.New("genre_classification.model must be a safe identifier")
	}
	switch cfg.ReasoningEffort {
	case "none", "low", "medium", "high":
	default:
		return errors.New("genre_classification.reasoning_effort must be none, low, medium, or high")
	}
	if cfg.BatchSize < 1 || cfg.BatchSize > maximumGenreClassificationBatch {
		return fmt.Errorf("genre_classification.batch_size must be between 1 and %d", maximumGenreClassificationBatch)
	}
	if cfg.BatchTimeout < 10*time.Second || cfg.BatchTimeout > 3*time.Minute {
		return errors.New("genre_classification.batch_timeout must be between 10s and 3m")
	}
	if cfg.DailyBatchLimit < 1 || cfg.DailyBatchLimit > 5000 {
		return errors.New("genre_classification.daily_batch_limit must be between 1 and 5000")
	}
	if temporal.HostPort == "" {
		return errors.New("genre_classification requires recommendations.ai_reranker.temporal")
	}
	return validateRecommendationTemporalConfig(temporal)
}

func validateAnimeFillerConfig(cfg AnimeFillerConfig) error {
	if !cfg.Enabled {
		return nil
	}
	if cfg.MyAnimeListSource != MyAnimeListSourceAuto && cfg.MyAnimeListSource != MyAnimeListSourceJikan && cfg.MyAnimeListSource != MyAnimeListSourceHTML {
		return errors.New("anime_filler.myanimelist_source must be auto, jikan or myanimelist_html")
	}
	if cfg.RefreshInterval < 24*time.Hour || cfg.RefreshInterval > 30*24*time.Hour {
		return errors.New("anime_filler.refresh_interval must be between 24h and 720h")
	}
	if cfg.RequestTimeout < 5*time.Second || cfg.RequestTimeout > 2*time.Minute {
		return errors.New("anime_filler.request_timeout must be between 5s and 2m")
	}
	return validateRecommendationTemporalConfig(cfg.Temporal)
}

func validateMetadataEnrichmentConfig(cfg MetadataEnrichmentConfig) error {
	tmdb := cfg.TMDB
	if !tmdb.Enabled {
		return nil
	}
	if !tmdb.Discovery && !tmdb.Episodes {
		// Before the split, enabled alone meant discovery. Refuse to guess.
		return errors.New("metadata_enrichment.tmdb.enabled requires discovery or episodes to be true")
	}
	if tmdb.Discovery && tmdb.ReadTokenSource == tmdbReadTokenSourceSkipDB {
		return errors.New("metadata_enrichment.tmdb.discovery requires metadata_enrichment.tmdb.read_token")
	}
	if tmdb.ReadToken == "" || len(tmdb.ReadToken) > 2048 ||
		strings.TrimSpace(tmdb.ReadToken) != tmdb.ReadToken || strings.ContainsAny(tmdb.ReadToken, "\r\n\t ") {
		if tmdb.Episodes && !tmdb.Discovery {
			return errors.New("metadata_enrichment.tmdb.read_token or media_segments.skipdb.tmdb_read_token is required and has an invalid format")
		}
		return errors.New("metadata_enrichment.tmdb.read_token is required and has an invalid format")
	}
	if tmdb.RequestTimeout < time.Second || tmdb.RequestTimeout > 30*time.Second {
		return errors.New("metadata_enrichment.tmdb.request_timeout must be between 1s and 30s")
	}
	if tmdb.MaximumConcurrency < 1 || tmdb.MaximumConcurrency > 8 {
		return errors.New("metadata_enrichment.tmdb.maximum_concurrency must be between 1 and 8")
	}
	if tmdb.RequestsPerMinute < 2 || tmdb.RequestsPerMinute > 1000 {
		return errors.New("metadata_enrichment.tmdb.requests_per_minute must be between 2 and 1000")
	}
	if tmdb.DailyRequestBudget < 2 || tmdb.DailyRequestBudget > 1_000_000 {
		return errors.New("metadata_enrichment.tmdb.daily_request_budget must be between 2 and 1000000")
	}
	if tmdb.FactTTL < 24*time.Hour || tmdb.FactTTL > 180*24*time.Hour {
		return errors.New("metadata_enrichment.tmdb.fact_ttl must be between 24h and 4320h")
	}
	return nil
}

func validateMediaSegmentConfig(cfg MediaSegmentConfig) error {
	if !cfg.SkipDB.Enabled && !cfg.Analyzer.Enabled {
		return nil
	}
	if !cfg.PrivateUseOnly {
		return errors.New("media_segments.private_use_only must be true while private SkipDB caching or analysis is enabled")
	}
	if !cfg.Analyzer.Enabled {
		return nil
	}
	if err := validatePrivateAnalyzerURL(cfg.Analyzer.BaseURL); err != nil {
		return err
	}
	if cfg.Analyzer.RequestTimeout < 10*time.Second || cfg.Analyzer.RequestTimeout > 2*time.Hour {
		return errors.New("media_segments.analyzer.request_timeout must be between 10s and 2h")
	}
	if strings.TrimSpace(cfg.Analyzer.AlgorithmVersion) == "" || len(cfg.Analyzer.AlgorithmVersion) > 128 {
		return errors.New("media_segments.analyzer.algorithm_version is required and must not exceed 128 characters")
	}
	if cfg.Analyzer.Token == "" || len(cfg.Analyzer.Token) > 512 || strings.ContainsAny(cfg.Analyzer.Token, "\r\n\t ") {
		return errors.New("media_segments.analyzer.token is required and has an invalid format")
	}
	return nil
}

func validatePrivateAnalyzerURL(raw string) error {
	parsed, err := url.ParseRequestURI(strings.TrimSpace(raw))
	if err != nil || parsed.Host == "" || parsed.User != nil || parsed.RawQuery != "" || parsed.Fragment != "" {
		return errors.New("media_segments.analyzer.base_url must be an absolute private HTTP or HTTPS URL without credentials, query, or fragment")
	}
	if parsed.Scheme == "https" {
		return nil
	}
	if parsed.Scheme != "http" {
		return errors.New("media_segments.analyzer.base_url must use HTTPS, or HTTP on loopback/Tailscale")
	}
	host := parsed.Hostname()
	ip := net.ParseIP(host)
	if ip == nil || (!ip.IsLoopback() && !isTailscaleIP(ip)) {
		return errors.New("media_segments.analyzer HTTP base_url must use loopback or a Tailscale 100.64.0.0/10 address")
	}
	return nil
}

func isTailscaleIP(ip net.IP) bool {
	value := ip.To4()
	return value != nil && value[0] == 100 && value[1]&0xc0 == 0x40
}

func validateAccountAuthConfig(cfg AccountAuthConfig) error {
	if cfg.APIAudience == "" {
		cfg.APIAudience = catalogAPIAudience
	}
	if cfg.APIAudience != catalogAPIAudience {
		return fmt.Errorf("account_auth.api_audience must be %q", catalogAPIAudience)
	}
	if cfg.ClockSkew == 0 {
		cfg.ClockSkew = time.Minute
	}
	if cfg.JWKSCacheTTL == 0 {
		cfg.JWKSCacheTTL = 10 * time.Minute
	}
	if cfg.ClockSkew < 0 || cfg.ClockSkew > 5*time.Minute {
		return errors.New("account_auth.clock_skew must be between 0s and 5m")
	}
	if cfg.JWKSCacheTTL < time.Minute || cfg.JWKSCacheTTL > 24*time.Hour {
		return errors.New("account_auth.jwks_cache_ttl must be between 1m and 24h")
	}
	if !cfg.Enabled {
		return nil
	}
	if err := validateOIDCURL("account_auth.issuer", cfg.Issuer); err != nil {
		return err
	}
	if err := validateOIDCURL("account_auth.jwks_url", cfg.JWKSURL); err != nil {
		return err
	}
	if len(cfg.AllowedAZP) == 0 {
		return errors.New("account_auth.allowed_azp must contain at least one client")
	}
	seen := make(map[string]struct{}, len(cfg.AllowedAZP))
	for _, party := range cfg.AllowedAZP {
		party = strings.TrimSpace(party)
		if party == "" || len(party) > 128 || strings.ContainsAny(party, "\r\n\t /?#") {
			return errors.New("account_auth.allowed_azp contains an invalid client")
		}
		if _, duplicate := seen[party]; duplicate {
			return errors.New("account_auth.allowed_azp contains a duplicate client")
		}
		seen[party] = struct{}{}
	}
	return nil
}

func validateOIDCURL(name, raw string) error {
	parsed, err := url.ParseRequestURI(strings.TrimSpace(raw))
	if err != nil || parsed.Scheme != "https" || parsed.Host == "" || parsed.User != nil ||
		parsed.RawQuery != "" || parsed.Fragment != "" {
		return fmt.Errorf("%s must be an absolute HTTPS URL without credentials, query, or fragment", name)
	}
	return nil
}

func validateLegacyPersonalizationConfig(cfg Config) error {
	legacy := cfg.LegacyPersonalization
	if !legacy.Enabled {
		return nil
	}
	if cfg.ReadUsername == "" || cfg.ReadPassword == "" {
		return errors.New("legacy_personalization requires auth.read Basic credentials")
	}
	return nil
}

func validateTelegramAlertConfig(cfg TelegramAlertConfig) error {
	cfg = telegramAlertConfigWithDefaults(cfg)
	if cfg.DedupeWindow < time.Minute {
		return errors.New("alerts.telegram.dedupe_window must be at least 1m")
	}
	if cfg.MinimumInterval < time.Second {
		return errors.New("alerts.telegram.minimum_interval must be at least 1s")
	}
	if cfg.DedupeWindow < cfg.MinimumInterval {
		return errors.New("alerts.telegram.dedupe_window must not be shorter than minimum_interval")
	}
	if cfg.RequestTimeout < time.Second || cfg.RequestTimeout > 30*time.Second {
		return errors.New("alerts.telegram.request_timeout must be between 1s and 30s")
	}
	if !cfg.Enabled {
		return nil
	}
	if strings.TrimSpace(cfg.BotToken) == "" {
		return errors.New("alerts.telegram.bot_token is required when alerts are enabled")
	}
	if len(cfg.BotToken) > 256 || strings.TrimSpace(cfg.BotToken) != cfg.BotToken ||
		strings.ContainsAny(cfg.BotToken, "\r\n\t /?#") {
		return errors.New("alerts.telegram.bot_token has an invalid format")
	}
	if cfg.ChatID == "" {
		return errors.New("alerts.telegram.chat_id is required when alerts are enabled")
	}
	if len(cfg.ChatID) > 256 || strings.ContainsAny(cfg.ChatID, "\r\n") {
		return errors.New("alerts.telegram.chat_id has an invalid format")
	}
	return nil
}

func telegramAlertConfigWithDefaults(cfg TelegramAlertConfig) TelegramAlertConfig {
	if cfg.DedupeWindow == 0 {
		cfg.DedupeWindow = 15 * time.Minute
	}
	if cfg.MinimumInterval == 0 {
		cfg.MinimumInterval = time.Minute
	}
	if cfg.RequestTimeout == 0 {
		cfg.RequestTimeout = 5 * time.Second
	}
	return cfg
}

func validateUpstreamBaseURL(raw string) error {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return nil
	}
	parsed, err := url.ParseRequestURI(raw)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" {
		return errors.New("upstream.base_url must be an absolute HTTP or HTTPS URL")
	}
	if parsed.User != nil || parsed.RawQuery != "" || parsed.Fragment != "" || credentialPath.MatchString(raw) {
		return errors.New("upstream.base_url must not contain credentials or query parameters")
	}
	return nil
}

// statusSafeUpstreamOrigin deliberately exposes only the provider origin. A
// legacy database may predate URL validation, so status serialization must not
// trust the persisted base URL to be credential-free.
func statusSafeUpstreamOrigin(raw string) string {
	parsed, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" {
		return ""
	}
	return parsed.Scheme + "://" + parsed.Host
}

func (c Config) Print() {
	log.Printf("listen_addr=%s", c.ListenAddr)
	log.Printf("database_url=%s", postgresURLSummary(c.DatabaseURL))
	log.Printf("archive_database_url=%s", postgresURLSummary(c.ArchiveDatabaseURL))
	log.Printf("app_release_directory=%s", c.AppReleaseDirectory)
	log.Printf("upstream_base_url=%s", redactURL(c.UpstreamBaseURL))
	log.Printf("upstream_proxy_enabled=%t", c.UpstreamProxyURL != "")
	log.Printf("provider_name=%s", c.ProviderName)
	log.Printf("user_agent=%s", c.UserAgent)
	log.Printf("read_token_set=%t", c.ReadToken != "")
	log.Printf("admin_token_set=%t", c.AdminToken != "")
	log.Printf("read_basic_auth_set=%t", c.ReadUsername != "" && c.ReadPassword != "")
	log.Printf("admin_basic_auth_set=%t", c.AdminUsername != "" && c.AdminPassword != "")
	log.Printf("stream_probes_enabled=%t", c.StreamProbes.Enabled)
	log.Printf("sync_interval=%s", c.SyncInterval)
	log.Printf("validate_interval=%s", c.ValidateInterval)
	log.Printf("validate_timeout=%s", c.ValidateTimeout)
	log.Printf("validate_concurrency=%d", c.ValidateConcurrency)
	log.Printf("validate_batch_size=%d", c.ValidateBatchSize)
	log.Printf("minimum_catalog_retained_ratio=%s", formatMinimumCatalogRetainedRatio(c.MinimumCatalogRetainedRatio))
	log.Printf("sync_on_start=%t", c.SyncOnStart)
	log.Printf("check_on_start=%t", c.CheckOnStart)
	log.Printf("scheduled_stream_checks=%t", c.ScheduledStreamChecks)
	log.Printf("account_auth_enabled=%t", c.AccountAuth.Enabled)
	log.Printf("account_auth_issuer=%s", c.AccountAuth.Issuer)
	log.Printf("account_auth_audience=%s", c.AccountAuth.APIAudience)
	log.Printf("account_auth_allowed_azp_count=%d", len(c.AccountAuth.AllowedAZP))
	log.Printf("legacy_personalization_enabled=%t", c.LegacyPersonalization.Enabled)
	log.Printf("telegram_alerts_enabled=%t", c.TelegramAlerts.Enabled)
	log.Printf("telegram_alerts_dedupe_window=%s", c.TelegramAlerts.DedupeWindow)
	log.Printf("telegram_alerts_minimum_interval=%s", c.TelegramAlerts.MinimumInterval)
	log.Printf("telegram_alerts_request_timeout=%s", c.TelegramAlerts.RequestTimeout)
	log.Printf("media_segments_private_use_only=%t", c.MediaSegments.PrivateUseOnly)
	log.Printf("media_segments_skipdb_enabled=%t", c.MediaSegments.SkipDB.Enabled)
	log.Printf("media_segments_skipdb_tmdb_token_set=%t", c.MediaSegments.SkipDB.TMDBReadToken != "")
	log.Printf("media_segments_skipdb_tmdb_api_key_set=%t", c.MediaSegments.SkipDB.TMDBAPIKey != "")
	log.Printf("media_segments_analyzer_enabled=%t", c.MediaSegments.Analyzer.Enabled)
	log.Printf("media_segments_analyzer_token_set=%t", c.MediaSegments.Analyzer.Token != "")
	log.Printf("anime_filler_enabled=%t", c.AnimeFiller.Enabled)
	log.Printf("anime_filler_myanimelist_source=%s", c.AnimeFiller.MyAnimeListSource)
	log.Printf("anime_filler_aniskip=%t", c.AnimeFiller.AniSkip)
	log.Printf("anime_filler_refresh_interval=%s", c.AnimeFiller.RefreshInterval)
	log.Printf("metadata_enrichment_tmdb_enabled=%t", c.MetadataEnrichment.TMDB.Enabled)
	log.Printf("metadata_enrichment_tmdb_discovery=%t", c.MetadataEnrichment.TMDB.Discovery)
	log.Printf("metadata_enrichment_tmdb_episodes=%t", c.MetadataEnrichment.TMDB.Episodes)
	log.Printf("metadata_enrichment_tmdb_token_set=%t", c.MetadataEnrichment.TMDB.ReadToken != "")
	log.Printf("metadata_enrichment_tmdb_token_source=%s", c.MetadataEnrichment.TMDB.ReadTokenSource)
	log.Printf("metadata_enrichment_tmdb_request_timeout=%s", c.MetadataEnrichment.TMDB.RequestTimeout)
	log.Printf("metadata_enrichment_tmdb_maximum_concurrency=%d", c.MetadataEnrichment.TMDB.MaximumConcurrency)
	log.Printf("metadata_enrichment_tmdb_requests_per_minute=%d", c.MetadataEnrichment.TMDB.RequestsPerMinute)
	log.Printf("metadata_enrichment_tmdb_daily_request_budget=%d", c.MetadataEnrichment.TMDB.DailyRequestBudget)
	log.Printf("metadata_enrichment_tmdb_fact_ttl=%s", c.MetadataEnrichment.TMDB.FactTTL)
	log.Printf("event=recommendation_rollout viewing_context=%t profile_holdout=%t", c.Recommendations.ViewingContext, c.Recommendations.ProfileHoldout)
	log.Printf("recommendations_ai_reranker_enabled=%t", c.Recommendations.AIReranker.Enabled)
	log.Printf("recommendations_ai_reranker_key_set=%t", c.Recommendations.AIReranker.APIKey != "")
	log.Printf("subtitle_translation_enabled=%t subtitle_translation_model=%s", c.SubtitleTranslation.Enabled, c.SubtitleTranslation.Model)
	log.Printf("subtitle_search_enabled=%t opensubtitles_key_set=%t opensubtitles_login_set=%t subtitle_search_daily_limit=%d subtitle_search_cache_ttl=%s",
		c.SubtitleSearch.Enabled, c.SubtitleSearch.OpenSubtitles.APIKey != "", c.SubtitleSearch.OpenSubtitles.Username != "",
		c.SubtitleSearch.DailyLimit, c.SubtitleSearch.SearchCacheTTL)
	log.Printf("genre_classification_enabled=%t genre_classification_model=%s genre_classification_batch_size=%d genre_classification_daily_batch_limit=%d",
		c.GenreClassification.Enabled, c.GenreClassification.Model, c.GenreClassification.BatchSize, c.GenreClassification.DailyBatchLimit)
	log.Printf("recommendations_ai_reranker_model=%s", c.Recommendations.AIReranker.Model)
	log.Printf("recommendations_ai_reranker_reasoning_effort=%s", recommendationReasoningEffort(c.Recommendations.AIReranker.ReasoningEffort))
	log.Printf("recommendations_ai_reranker_temporal=%t", c.Recommendations.AIReranker.Temporal.HostPort != "")
	log.Printf("recommendations_ai_reranker_request_timeout=%s", c.Recommendations.AIReranker.RequestTimeout)
	log.Printf("recommendations_ai_reranker_candidate_limit=%d", c.Recommendations.AIReranker.CandidateLimit)
}

func validatePostgresURL(name, value string) error {
	parsed, err := url.Parse(value)
	if err != nil || (parsed.Scheme != "postgres" && parsed.Scheme != "postgresql") {
		return fmt.Errorf("%s must be a postgres:// or postgresql:// URL", name)
	}
	if strings.Trim(parsed.Path, "/") == "" {
		return fmt.Errorf("%s must name a database", name)
	}
	if parsed.User != nil {
		if _, hasPassword := parsed.User.Password(); hasPassword {
			return fmt.Errorf("%s must not contain a password; database credentials belong outside the public config", name)
		}
	}
	for key := range parsed.Query() {
		switch strings.ToLower(key) {
		case "password", "pass", "access_token", "token", "api_key", "apikey", "key":
			return fmt.Errorf("%s must not contain credential query parameters; database credentials belong outside the public config", name)
		}
	}
	return nil
}

func postgresTargetIdentity(value string) string {
	parsed, err := url.Parse(strings.TrimSpace(value))
	if err != nil {
		return ""
	}
	query := parsed.Query()
	host := parsed.Hostname()
	if configured := strings.TrimSpace(query.Get("host")); configured != "" {
		host = configured
	}
	port := parsed.Port()
	if configured := strings.TrimSpace(query.Get("port")); configured != "" {
		port = configured
	}
	user := ""
	if parsed.User != nil {
		user = parsed.User.Username()
	}
	if configured := strings.TrimSpace(query.Get("user")); configured != "" {
		user = configured
	}
	return strings.Join([]string{host, port, user, strings.Trim(parsed.Path, "/")}, "\x00")
}

func postgresURLSummary(value string) string {
	if strings.TrimSpace(value) == "" {
		return ""
	}
	parsed, err := url.Parse(value)
	if err != nil {
		return "<invalid>"
	}
	host := parsed.Hostname()
	if socket := parsed.Query().Get("host"); host == "" && socket != "" {
		host = socket
	}
	database := strings.Trim(parsed.Path, "/")
	if host == "" {
		host = "local"
	}
	return host + "/" + database
}

func formatMinimumCatalogRetainedRatio(value float64) string {
	return strconv.FormatFloat(value, 'f', -1, 64)
}

func validateCredential(name, username, password, token string) error {
	if (username == "") != (password == "") {
		return fmt.Errorf("%s.username and %s.password must be configured together", name, name)
	}
	if username == "" && token == "" {
		return nil
	}
	return nil
}

func redactURL(value string) string {
	if value == "" {
		return ""
	}
	value = credentialUserinfo.ReplaceAllString(value, "$1<redacted>:<redacted>@")
	value = credentialPath.ReplaceAllString(value, "/$1/<redacted>/<redacted>")
	value = credentialQuery.ReplaceAllString(value, "$1=<redacted>")
	return value
}

func redactError(err error) string {
	if err == nil {
		return ""
	}
	return redactURL(fmt.Sprint(err))
}
