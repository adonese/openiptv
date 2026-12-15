package configloader

import (
	"errors"
	"fmt"
	"strings"
	"time"
)

func mapFiles(settings settingsFile, secrets secretsFile) (Values, error) {
	syncInterval, err := configDuration(settings.SyncInterval, time.Hour)
	if err != nil {
		return Values{}, fmt.Errorf("sync_interval: %w", err)
	}
	validateInterval, err := configDuration(settings.ValidateInterval, 24*time.Hour)
	if err != nil {
		return Values{}, fmt.Errorf("validate_interval: %w", err)
	}
	validateTimeout, err := configDuration(settings.ValidateTimeout, 5*time.Second)
	if err != nil {
		return Values{}, fmt.Errorf("validate_timeout: %w", err)
	}
	telegramDedupeWindow, err := configDuration(settings.Alerts.Telegram.DedupeWindow, 15*time.Minute)
	if err != nil {
		return Values{}, fmt.Errorf("alerts.telegram.dedupe_window: %w", err)
	}
	telegramMinimumInterval, err := configDuration(settings.Alerts.Telegram.MinimumInterval, time.Minute)
	if err != nil {
		return Values{}, fmt.Errorf("alerts.telegram.minimum_interval: %w", err)
	}
	telegramRequestTimeout, err := configDuration(settings.Alerts.Telegram.RequestTimeout, 5*time.Second)
	if err != nil {
		return Values{}, fmt.Errorf("alerts.telegram.request_timeout: %w", err)
	}
	accountClockSkew, err := configDuration(settings.AccountAuth.ClockSkew, time.Minute)
	if err != nil {
		return Values{}, fmt.Errorf("account_auth.clock_skew: %w", err)
	}
	accountJWKSCacheTTL, err := configDuration(settings.AccountAuth.JWKSCacheTTL, 10*time.Minute)
	if err != nil {
		return Values{}, fmt.Errorf("account_auth.jwks_cache_ttl: %w", err)
	}
	analyzerRequestTimeout, err := configDuration(settings.MediaSegments.Analyzer.RequestTimeout, 90*time.Minute)
	if err != nil {
		return Values{}, fmt.Errorf("media_segments.analyzer.request_timeout: %w", err)
	}
	animeFillerRefreshInterval, err := configDuration(settings.AnimeFiller.RefreshInterval, 7*24*time.Hour)
	if err != nil {
		return Values{}, fmt.Errorf("anime_filler.refresh_interval: %w", err)
	}
	animeFillerRequestTimeout, err := configDuration(settings.AnimeFiller.RequestTimeout, 30*time.Second)
	if err != nil {
		return Values{}, fmt.Errorf("anime_filler.request_timeout: %w", err)
	}
	tmdbMetadataRequestTimeout, err := configDuration(settings.MetadataEnrichment.TMDB.RequestTimeout, 10*time.Second)
	if err != nil {
		return Values{}, fmt.Errorf("metadata_enrichment.tmdb.request_timeout: %w", err)
	}
	tmdbMetadataFactTTL, err := configDuration(settings.MetadataEnrichment.TMDB.FactTTL, 180*24*time.Hour)
	if err != nil {
		return Values{}, fmt.Errorf("metadata_enrichment.tmdb.fact_ttl: %w", err)
	}
	recommendationAIRequestTimeout, err := configDuration(
		settings.Recommendations.AIReranker.RequestTimeout, 45*time.Second,
	)
	if err != nil {
		return Values{}, fmt.Errorf("recommendations.ai_reranker.request_timeout: %w", err)
	}
	subtitleTranslationBatchTimeout, err := configDuration(settings.SubtitleTranslation.BatchTimeout, 90*time.Second)
	if err != nil {
		return Values{}, fmt.Errorf("subtitle_translation.batch_timeout: %w", err)
	}
	subtitleSearchCacheTTL, err := configDuration(settings.SubtitleSearch.SearchCacheTTL, 6*time.Hour)
	if err != nil {
		return Values{}, fmt.Errorf("subtitle_search.search_cache_ttl: %w", err)
	}
	genreClassificationBatchTimeout, err := configDuration(settings.GenreClassification.BatchTimeout, 90*time.Second)
	if err != nil {
		return Values{}, fmt.Errorf("genre_classification.batch_timeout: %w", err)
	}
	if settings.MinimumCatalogRetainedRatio != nil &&
		(*settings.MinimumCatalogRetainedRatio <= 0 || *settings.MinimumCatalogRetainedRatio > 1) {
		return Values{}, errors.New("minimum_catalog_retained_ratio must be greater than 0 and at most 1")
	}

	values := Values{
		ListenAddr:                  configString(settings.ListenAddr, ":8088"),
		DatabaseURL:                 strings.TrimSpace(settings.DatabaseURL),
		ArchiveDatabaseURL:          strings.TrimSpace(settings.ArchiveDatabaseURL),
		AppReleaseDirectory:         strings.TrimSpace(settings.AppReleaseDirectory),
		UpstreamBaseURL:             strings.TrimSpace(settings.Upstream.BaseURL),
		UpstreamProxyURL:            strings.TrimSpace(settings.Upstream.ProxyURL),
		UpstreamUsername:            strings.TrimSpace(secrets.Upstream.Username),
		UpstreamPassword:            secrets.Upstream.Password,
		ProviderName:                configString(settings.Upstream.ProviderName, "default"),
		UserAgent:                   configString(settings.Upstream.UserAgent, "OpenIPTV-Community/0.1"),
		ReadToken:                   strings.TrimSpace(secrets.Auth.Read.Token),
		AdminToken:                  strings.TrimSpace(secrets.Auth.Admin.Token),
		ReadUsername:                strings.TrimSpace(secrets.Auth.Read.Username),
		ReadPassword:                secrets.Auth.Read.Password,
		AdminUsername:               strings.TrimSpace(secrets.Auth.Admin.Username),
		AdminPassword:               secrets.Auth.Admin.Password,
		SyncInterval:                syncInterval,
		ValidateInterval:            validateInterval,
		ValidateTimeout:             validateTimeout,
		ValidateConcurrency:         configInt(settings.ValidateConcurrency, 24),
		ValidateBatchSize:           configInt(settings.ValidateBatchSize, 500),
		MinimumCatalogRetainedRatio: configFloat(settings.MinimumCatalogRetainedRatio, defaultMinimumCatalogRetainedRatio),
		SyncOnStart:                 configBool(settings.SyncOnStart, true),
		CheckOnStart:                configBool(settings.CheckOnStart, false),
		ScheduledStreamChecks:       configBool(settings.ScheduledStreamChecks, false),
		ManagedAccountURL:           strings.TrimRight(strings.TrimSpace(settings.ManagedAccountURL), "/"),
		ManagedCatalogURL:           strings.TrimRight(strings.TrimSpace(settings.ManagedCatalogURL), "/"),
		AccountAuth: AccountAuthValues{
			Enabled:      settings.AccountAuth.Enabled,
			Issuer:       strings.TrimSpace(settings.AccountAuth.Issuer),
			JWKSURL:      strings.TrimSpace(settings.AccountAuth.JWKSURL),
			APIAudience:  configString(settings.AccountAuth.APIAudience, "openiptv-catalog-api"),
			AllowedAZP:   cleanConfigList(settings.AccountAuth.AllowedAZP),
			ClockSkew:    accountClockSkew,
			JWKSCacheTTL: accountJWKSCacheTTL,
		},
		LegacyPersonalization: LegacyPersonalizationValues{
			Enabled: settings.LegacyPersonalization.Enabled,
		},
		TelegramAlerts: TelegramAlertValues{
			Enabled:         settings.Alerts.Telegram.Enabled,
			BotToken:        secrets.Alerts.Telegram.BotToken,
			ChatID:          strings.TrimSpace(secrets.Alerts.Telegram.ChatID),
			DedupeWindow:    telegramDedupeWindow,
			MinimumInterval: telegramMinimumInterval,
			RequestTimeout:  telegramRequestTimeout,
		},
		MediaSegments: MediaSegmentValues{
			PrivateUseOnly: settings.MediaSegments.PrivateUseOnly,
			SkipDB: SkipDBValues{
				Enabled:       settings.MediaSegments.SkipDB.Enabled,
				TMDBReadToken: strings.TrimSpace(secrets.MediaSegments.SkipDB.TMDBReadToken),
				TMDBAPIKey:    strings.TrimSpace(secrets.MediaSegments.SkipDB.TMDBAPIKey),
			},
			Analyzer: MediaSegmentAnalyzerValues{
				Enabled:          settings.MediaSegments.Analyzer.Enabled,
				BaseURL:          strings.TrimSpace(settings.MediaSegments.Analyzer.BaseURL),
				Token:            strings.TrimSpace(secrets.MediaSegments.Analyzer.Token),
				RequestTimeout:   analyzerRequestTimeout,
				AlgorithmVersion: configString(settings.MediaSegments.Analyzer.AlgorithmVersion, "intro-skipper-10.11-v1"),
			},
		},
		AnimeFiller: AnimeFillerValues{
			Temporal: RecommendationTemporalValues{
				HostPort:  configString(settings.AnimeFiller.Temporal.HostPort, "127.0.0.1:7233"),
				Namespace: configString(settings.AnimeFiller.Temporal.Namespace, "default"),
				TaskQueue: configString(settings.AnimeFiller.Temporal.TaskQueue, "openiptv-catalog"),
			},
			Enabled:           settings.AnimeFiller.Enabled,
			MyAnimeListSource: configString(settings.AnimeFiller.MyAnimeListSource, "auto"),
			AniSkip:           configBool(settings.AnimeFiller.AniSkip, true),
			RefreshInterval:   animeFillerRefreshInterval,
			RequestTimeout:    animeFillerRequestTimeout,
		},
		MetadataEnrichment: MetadataEnrichmentValues{
			TMDB: TMDBMetadataValues{
				Enabled:            settings.MetadataEnrichment.TMDB.Enabled,
				Discovery:          settings.MetadataEnrichment.TMDB.Discovery,
				Episodes:           settings.MetadataEnrichment.TMDB.Episodes,
				ReadToken:          strings.TrimSpace(secrets.MetadataEnrichment.TMDB.ReadToken),
				RequestTimeout:     tmdbMetadataRequestTimeout,
				MaximumConcurrency: configInt(settings.MetadataEnrichment.TMDB.MaximumConcurrency, 2),
				RequestsPerMinute:  configInt(settings.MetadataEnrichment.TMDB.RequestsPerMinute, 30),
				DailyRequestBudget: configInt(settings.MetadataEnrichment.TMDB.DailyRequestBudget, 1000),
				FactTTL:            tmdbMetadataFactTTL,
			},
		},
		Recommendations: RecommendationValues{AIReranker: AIRecommendationValues{
			Enabled:         settings.Recommendations.AIReranker.Enabled,
			APIKey:          strings.TrimSpace(secrets.Recommendations.AIReranker.APIKey),
			Model:           configString(settings.Recommendations.AIReranker.Model, "gpt-5.6-luna"),
			ReasoningEffort: configString(settings.Recommendations.AIReranker.ReasoningEffort, "none"),
			RequestTimeout:  recommendationAIRequestTimeout,
			CandidateLimit:  configInt(settings.Recommendations.AIReranker.CandidateLimit, 300),
			Temporal: RecommendationTemporalValues{
				HostPort:  strings.TrimSpace(settings.Recommendations.AIReranker.Temporal.HostPort),
				Namespace: configString(settings.Recommendations.AIReranker.Temporal.Namespace, "default"),
				TaskQueue: configString(settings.Recommendations.AIReranker.Temporal.TaskQueue, "openiptv-recommendations"),
			},
		}},
		SubtitleTranslation: SubtitleTranslationValues{
			Enabled: settings.SubtitleTranslation.Enabled,
			// The translation model defaults to the configured recommendation model.
			Model: configString(settings.SubtitleTranslation.Model,
				configString(settings.Recommendations.AIReranker.Model, "gpt-5.6-luna")),
			ReasoningEffort: configString(settings.SubtitleTranslation.ReasoningEffort, "low"),
			BatchTimeout:    subtitleTranslationBatchTimeout,
			DailyLimit:      configInt(settings.SubtitleTranslation.DailyLimit, 40),
		},
		SubtitleSearch: SubtitleSearchValues{
			Enabled:        settings.SubtitleSearch.Enabled,
			DailyLimit:     configInt(settings.SubtitleSearch.DailyLimit, 40),
			SearchCacheTTL: subtitleSearchCacheTTL,
			OpenSubtitles: OpenSubtitlesValues{
				APIKey:   strings.TrimSpace(secrets.SubtitleSearch.OpenSubtitles.APIKey),
				Username: strings.TrimSpace(secrets.SubtitleSearch.OpenSubtitles.Username),
				Password: secrets.SubtitleSearch.OpenSubtitles.Password,
			},
		},
		GenreClassification: GenreClassificationValues{
			Enabled: settings.GenreClassification.Enabled,
			// The genre model defaults to the configured recommendation model.
			Model: configString(settings.GenreClassification.Model,
				configString(settings.Recommendations.AIReranker.Model, "gpt-5.6-luna")),
			ReasoningEffort: configString(settings.GenreClassification.ReasoningEffort, "low"),
			BatchSize:       configInt(settings.GenreClassification.BatchSize, 80),
			BatchTimeout:    genreClassificationBatchTimeout,
			DailyBatchLimit: configInt(settings.GenreClassification.DailyBatchLimit, 300),
		},
		StreamProbes: StreamProbeValues{Enabled: settings.StreamProbes.Enabled, Window: settings.StreamProbes.Window},
	}
	if values.ValidateConcurrency < 1 {
		values.ValidateConcurrency = 1
	}
	if values.ValidateConcurrency > 128 {
		values.ValidateConcurrency = 128
	}
	if values.ValidateBatchSize < 1 {
		values.ValidateBatchSize = 1
	}
	if values.ValidateBatchSize > 5000 {
		values.ValidateBatchSize = 5000
	}
	if values.SyncInterval < time.Minute {
		values.SyncInterval = time.Minute
	}
	if values.ValidateInterval < time.Minute {
		values.ValidateInterval = time.Minute
	}
	if values.ValidateTimeout < time.Second {
		values.ValidateTimeout = time.Second
	}
	return values, nil
}

func cleanConfigList(values []string) []string {
	result := make([]string, len(values))
	for index, value := range values {
		result[index] = strings.TrimSpace(value)
	}
	return result
}

func configString(value, fallback string) string {
	value = strings.TrimSpace(value)
	if value == "" {
		return fallback
	}
	return value
}

func configInt(value, fallback int) int {
	if value == 0 {
		return fallback
	}
	return value
}

func configFloat(value *float64, fallback float64) float64 {
	if value == nil {
		return fallback
	}
	return *value
}

func configBool(value *bool, fallback bool) bool {
	if value == nil {
		return fallback
	}
	return *value
}

func configDuration(raw string, fallback time.Duration) (time.Duration, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return fallback, nil
	}
	value, err := time.ParseDuration(raw)
	if err != nil {
		return 0, err
	}
	return value, nil
}
