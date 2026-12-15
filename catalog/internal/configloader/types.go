package configloader

import (
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

const defaultMinimumCatalogRetainedRatio = 0.50

// Paths names every input needed to assemble the runtime configuration. The
// age identity is explicit so startup never depends on a process environment
// variable or on SOPS searching a service account's home directory.
type Paths struct {
	Config      string
	Secrets     string
	AgeIdentity string
}

// Values is the fully mapped result of the public configuration and encrypted
// secrets documents. Secret-bearing fields deliberately cannot be represented
// by the public settingsFile schema below.
type Values struct {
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
	ScheduledStreamChecks       bool
	ManagedAccountURL           string
	ManagedCatalogURL           string
	AccountAuth                 AccountAuthValues
	LegacyPersonalization       LegacyPersonalizationValues
	TelegramAlerts              TelegramAlertValues
	MediaSegments               MediaSegmentValues
	AnimeFiller                 AnimeFillerValues
	MetadataEnrichment          MetadataEnrichmentValues
	Recommendations             RecommendationValues
	SubtitleTranslation         SubtitleTranslationValues
	SubtitleSearch              SubtitleSearchValues
	GenreClassification         GenreClassificationValues
	StreamProbes                StreamProbeValues
}

type AccountAuthValues struct {
	Enabled      bool
	Issuer       string
	JWKSURL      string
	APIAudience  string
	AllowedAZP   []string
	ClockSkew    time.Duration
	JWKSCacheTTL time.Duration
}

type LegacyPersonalizationValues struct {
	Enabled bool
}

type TelegramAlertValues struct {
	Enabled         bool
	BotToken        string
	ChatID          string
	DedupeWindow    time.Duration
	MinimumInterval time.Duration
	RequestTimeout  time.Duration
}

type MediaSegmentValues struct {
	PrivateUseOnly bool
	SkipDB         SkipDBValues
	Analyzer       MediaSegmentAnalyzerValues
}

type SkipDBValues struct {
	Enabled       bool
	TMDBReadToken string
	TMDBAPIKey    string
}

type MediaSegmentAnalyzerValues struct {
	Enabled          bool
	BaseURL          string
	Token            string
	RequestTimeout   time.Duration
	AlgorithmVersion string
}

// AnimeFillerValues configures anime canon/filler labels and AniSkip
// segments. MyAnimeListSource defaults to "auto".
type AnimeFillerValues struct {
	Temporal          RecommendationTemporalValues
	Enabled           bool
	MyAnimeListSource string
	AniSkip           bool
	RefreshInterval   time.Duration
	RequestTimeout    time.Duration
}

type MetadataEnrichmentValues struct {
	TMDB TMDBMetadataValues
}

type TMDBMetadataValues struct {
	Enabled            bool
	Discovery          bool
	Episodes           bool
	ReadToken          string
	RequestTimeout     time.Duration
	MaximumConcurrency int
	RequestsPerMinute  int
	DailyRequestBudget int
	FactTTL            time.Duration
}

type RecommendationValues struct {
	AIReranker AIRecommendationValues
}

// SubtitleTranslationValues configures model translation of subtitle files.
// It reuses recommendations.ai_reranker's Temporal connection, and the worker
// reuses that block's OpenAI API key: only the worker ever holds the key.
type SubtitleTranslationValues struct {
	Enabled         bool
	Model           string
	ReasoningEffort string
	BatchTimeout    time.Duration
	DailyLimit      int
}

// SubtitleSearchValues configures the catalog's OpenSubtitles proxy for
// players that must not hold the API key. The key and the optional account
// login come only from the encrypted secrets.
type SubtitleSearchValues struct {
	Enabled        bool
	DailyLimit     int
	SearchCacheTTL time.Duration
	OpenSubtitles  OpenSubtitlesValues
}

type OpenSubtitlesValues struct {
	APIKey   string
	Username string
	Password string
}

// GenreClassificationValues configures model inference of genres for titles
// and live channels no other source classifies. Like subtitle translation it
// runs on recommendations.ai_reranker's Temporal worker with that block's key.
type GenreClassificationValues struct {
	Enabled         bool
	Model           string
	ReasoningEffort string
	BatchSize       int
	BatchTimeout    time.Duration
	DailyBatchLimit int
}

type AIRecommendationValues struct {
	Enabled         bool
	APIKey          string
	Model           string
	ReasoningEffort string
	RequestTimeout  time.Duration
	CandidateLimit  int
	Temporal        RecommendationTemporalValues
}

// Temporal uses only loopback or tailnet transport. Credentials never belong
// in workflow inputs or this public configuration.
type RecommendationTemporalValues struct {
	HostPort  string `yaml:"host_port"`
	Namespace string `yaml:"namespace"`
	TaskQueue string `yaml:"task_queue"`
}

type StreamProbeValues struct {
	Enabled bool
	Window  probecontract.DailyWindow
}

// settingsFile contains only values that are safe to commit as plaintext.
// Keep credentials out of this type so strict YAML decoding rejects accidental
// plaintext secrets instead of silently accepting or shadowing them.
type settingsFile struct {
	ListenAddr                  string                      `yaml:"listen_addr"`
	DatabaseURL                 string                      `yaml:"database_url"`
	ArchiveDatabaseURL          string                      `yaml:"archive_database_url"`
	AppReleaseDirectory         string                      `yaml:"app_release_directory"`
	Upstream                    upstreamPublic              `yaml:"upstream"`
	SyncInterval                string                      `yaml:"sync_interval"`
	ValidateInterval            string                      `yaml:"validate_interval"`
	ValidateTimeout             string                      `yaml:"validate_timeout"`
	ValidateConcurrency         int                         `yaml:"validate_concurrency"`
	ValidateBatchSize           int                         `yaml:"validate_batch_size"`
	MinimumCatalogRetainedRatio *float64                    `yaml:"minimum_catalog_retained_ratio"`
	SyncOnStart                 *bool                       `yaml:"sync_on_start"`
	CheckOnStart                *bool                       `yaml:"check_on_start"`
	ScheduledStreamChecks       *bool                       `yaml:"scheduled_stream_checks"`
	ManagedAccountURL           string                      `yaml:"managed_account_url"`
	ManagedCatalogURL           string                      `yaml:"managed_catalog_url"`
	AccountAuth                 accountAuthPublic           `yaml:"account_auth"`
	LegacyPersonalization       legacyPersonalizationPublic `yaml:"legacy_personalization"`
	Alerts                      alertsPublic                `yaml:"alerts"`
	MediaSegments               mediaSegmentsPublic         `yaml:"media_segments"`
	AnimeFiller                 animeFillerPublic           `yaml:"anime_filler"`
	MetadataEnrichment          metadataEnrichmentPublic    `yaml:"metadata_enrichment"`
	Recommendations             recommendationsPublic       `yaml:"recommendations"`
	SubtitleTranslation         subtitleTranslationPublic   `yaml:"subtitle_translation"`
	SubtitleSearch              subtitleSearchPublic        `yaml:"subtitle_search"`
	GenreClassification         genreClassificationPublic   `yaml:"genre_classification"`
	StreamProbes                streamProbePublic           `yaml:"stream_probes"`
}

type accountAuthPublic struct {
	Enabled      bool     `yaml:"enabled"`
	Issuer       string   `yaml:"issuer"`
	JWKSURL      string   `yaml:"jwks_url"`
	APIAudience  string   `yaml:"api_audience"`
	AllowedAZP   []string `yaml:"allowed_azp"`
	ClockSkew    string   `yaml:"clock_skew"`
	JWKSCacheTTL string   `yaml:"jwks_cache_ttl"`
}

type legacyPersonalizationPublic struct {
	Enabled bool `yaml:"enabled"`
}

type upstreamPublic struct {
	BaseURL      string `yaml:"base_url"`
	ProxyURL     string `yaml:"proxy_url"`
	ProviderName string `yaml:"provider_name"`
	UserAgent    string `yaml:"user_agent"`
}

type alertsPublic struct {
	Telegram telegramAlertPublic `yaml:"telegram"`
}

type telegramAlertPublic struct {
	Enabled         bool   `yaml:"enabled"`
	DedupeWindow    string `yaml:"dedupe_window"`
	MinimumInterval string `yaml:"minimum_interval"`
	RequestTimeout  string `yaml:"request_timeout"`
}

type mediaSegmentsPublic struct {
	PrivateUseOnly bool                       `yaml:"private_use_only"`
	SkipDB         skipDBPublic               `yaml:"skipdb"`
	Analyzer       mediaSegmentAnalyzerPublic `yaml:"analyzer"`
}

type skipDBPublic struct {
	Enabled bool `yaml:"enabled"`
}

type mediaSegmentAnalyzerPublic struct {
	Enabled          bool   `yaml:"enabled"`
	BaseURL          string `yaml:"base_url"`
	RequestTimeout   string `yaml:"request_timeout"`
	AlgorithmVersion string `yaml:"algorithm_version"`
}

type animeFillerPublic struct {
	Temporal          RecommendationTemporalValues `yaml:"temporal"`
	Enabled           bool                         `yaml:"enabled"`
	MyAnimeListSource string                       `yaml:"myanimelist_source"`
	AniSkip           *bool                        `yaml:"aniskip"`
	RefreshInterval   string                       `yaml:"refresh_interval"`
	RequestTimeout    string                       `yaml:"request_timeout"`
}

type metadataEnrichmentPublic struct {
	TMDB tmdbMetadataPublic `yaml:"tmdb"`
}

type tmdbMetadataPublic struct {
	Enabled            bool   `yaml:"enabled"`
	Discovery          bool   `yaml:"discovery"`
	Episodes           bool   `yaml:"episodes"`
	RequestTimeout     string `yaml:"request_timeout"`
	MaximumConcurrency int    `yaml:"maximum_concurrency"`
	RequestsPerMinute  int    `yaml:"requests_per_minute"`
	DailyRequestBudget int    `yaml:"daily_request_budget"`
	FactTTL            string `yaml:"fact_ttl"`
}

type recommendationsPublic struct {
	AIReranker aiRecommendationPublic `yaml:"ai_reranker"`
}

type subtitleTranslationPublic struct {
	Enabled         bool   `yaml:"enabled"`
	Model           string `yaml:"model"`
	ReasoningEffort string `yaml:"reasoning_effort"`
	BatchTimeout    string `yaml:"batch_timeout"`
	DailyLimit      int    `yaml:"daily_limit"`
}

type subtitleSearchPublic struct {
	Enabled        bool   `yaml:"enabled"`
	DailyLimit     int    `yaml:"daily_limit"`
	SearchCacheTTL string `yaml:"search_cache_ttl"`
}

type genreClassificationPublic struct {
	Enabled         bool   `yaml:"enabled"`
	Model           string `yaml:"model"`
	ReasoningEffort string `yaml:"reasoning_effort"`
	BatchSize       int    `yaml:"batch_size"`
	BatchTimeout    string `yaml:"batch_timeout"`
	DailyBatchLimit int    `yaml:"daily_batch_limit"`
}

type streamProbePublic struct {
	Enabled bool                      `yaml:"enabled"`
	Window  probecontract.DailyWindow `yaml:"window"`
}

type aiRecommendationPublic struct {
	Enabled         bool                         `yaml:"enabled"`
	Model           string                       `yaml:"model"`
	ReasoningEffort string                       `yaml:"reasoning_effort"`
	RequestTimeout  string                       `yaml:"request_timeout"`
	CandidateLimit  int                          `yaml:"candidate_limit"`
	Temporal        RecommendationTemporalValues `yaml:"temporal"`
}

// secretsFile is intentionally small: it is the complete allow-list of
// encrypted values accepted from the SOPS document.
type secretsFile struct {
	Upstream           upstreamSecrets           `yaml:"upstream"`
	Auth               authSecrets               `yaml:"auth"`
	Alerts             alertsSecrets             `yaml:"alerts"`
	MediaSegments      mediaSegmentSecrets       `yaml:"media_segments"`
	MetadataEnrichment metadataEnrichmentSecrets `yaml:"metadata_enrichment"`
	Recommendations    recommendationsSecrets    `yaml:"recommendations"`
	SubtitleSearch     subtitleSearchSecrets     `yaml:"subtitle_search"`
}

type upstreamSecrets struct {
	Username string `yaml:"username"`
	Password string `yaml:"password"`
}

type authSecrets struct {
	Read  credentialSecrets `yaml:"read"`
	Admin credentialSecrets `yaml:"admin"`
}

type credentialSecrets struct {
	Username string `yaml:"username"`
	Password string `yaml:"password"`
	Token    string `yaml:"token"`
}

type alertsSecrets struct {
	Telegram telegramAlertSecrets `yaml:"telegram"`
}

type telegramAlertSecrets struct {
	BotToken string `yaml:"bot_token"`
	ChatID   string `yaml:"chat_id"`
}

type mediaSegmentSecrets struct {
	SkipDB   skipDBSecrets               `yaml:"skipdb"`
	Analyzer mediaSegmentAnalyzerSecrets `yaml:"analyzer"`
}

type skipDBSecrets struct {
	TMDBReadToken string `yaml:"tmdb_read_token"`
	TMDBAPIKey    string `yaml:"tmdb_api_key"`
}

type mediaSegmentAnalyzerSecrets struct {
	Token string `yaml:"token"`
}

type metadataEnrichmentSecrets struct {
	TMDB tmdbMetadataSecrets `yaml:"tmdb"`
}

type tmdbMetadataSecrets struct {
	ReadToken string `yaml:"read_token"`
}

type recommendationsSecrets struct {
	AIReranker aiRecommendationSecrets `yaml:"ai_reranker"`
}

type aiRecommendationSecrets struct {
	APIKey string `yaml:"api_key"`
}

type subtitleSearchSecrets struct {
	OpenSubtitles openSubtitlesSecrets `yaml:"opensubtitles"`
}

type openSubtitlesSecrets struct {
	APIKey   string `yaml:"api_key"`
	Username string `yaml:"username"`
	Password string `yaml:"password"`
}
