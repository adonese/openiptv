package main

import (
	"context"
	"errors"
	"log"
	"sync"
	"sync/atomic"
	"time"
)

type Service struct {
	cfg                   Config
	store                 *Store
	viewerProfileStore    *Store
	contextNamespace      string // Verified catalog namespace used for short-lived context joins.
	upstream              *XtreamClient
	episodeFetchTimeout   time.Duration
	vodDetailTimeout      time.Duration
	vodDetailFreshFor     time.Duration
	vodDetailStaleFor     time.Duration
	vodDetailMu           sync.Mutex
	vodDetailCalls        map[string]*vodDetailCall
	vodDetailClosed       bool
	vodDetailFetchSlots   chan struct{}
	vodDetailBatchSlots   chan struct{}
	vodDetailWG           sync.WaitGroup
	operationMu           sync.Mutex
	syncRunning           atomic.Bool
	checksRunning         atomic.Bool
	vodDetailBatchRunning atomic.Bool
	technicalInfoWake     chan struct{}
	technicalInfoSpacing  time.Duration
	homePrewarmRunning    atomic.Bool
	recommendations       *RecommendationPipeline
	metadataEnrichment    *MetadataEnrichmentWorkflowHandler
	episodeMetadata       *EpisodeMetadataPipeline
	mediaSegments         *MediaSegmentPipeline
	animeFiller           *AnimeFillerPipeline
	incidents             *IncidentReporter
	workflowAlertMu       sync.Mutex
	lastWorkflowDeadCheck time.Time
	accountVerifier       catalogTokenVerifier
	accountHomeCalls      inflightGroup[accountHomeBuildKey, accountHomeRepresentation]
	accountHomes          accountHomeCache
	seriesEpisodeCalls    inflightGroup[seriesEpisodeRequestKey, seriesEpisodeResponse]
	// Revalidation after a response was served from storage.
	seriesEpisodeRefreshes providerRefreshGroup[seriesEpisodeRequestKey]
	vodDetailRefreshes     providerRefreshGroup[string]
	epgRefreshes           providerRefreshGroup[epgCacheKey]
	epgCalls               inflightGroup[epgCacheKey, []Program]
	epgPrograms            epgProgramCache
	afterEnsureProvider    func()
	streamProbeRequests    chan streamProbeRequest
	providerAccount        atomic.Pointer[ProviderAccount]
	providerAccountCalls   inflightGroup[struct{}, ProviderAccount]
	providerAccountAlertMu sync.Mutex
	providerAccountAlerts  map[string]time.Time
	guideRunning           atomic.Bool
	liveKindMu             sync.Mutex
	liveKindQueued         atomic.Bool
	liveKindTitles         liveKindTitleCache
	liveDirectory          atomic.Pointer[liveDirectory]
	mediaGenreMu           sync.Mutex
	mediaGenreWake         chan struct{}
	guideStatus            atomic.Pointer[GuideStatus]
	fixtureGuideMatches    fixtureGuideMatchCache
	fixtureAffinityMu      sync.Mutex
	fixtureAffinity        map[string]int
	fixtureAffinityAt      time.Time
	sportsGuideCache       sportsGuideCache
	sportsEventsCache      sportsEventsCache
	footballMatches        *footballMatchCenter
	subtitleTranslations   *subtitleTranslationService
	subtitleSearch         *subtitleSearchService
	genreClassifier        *genreClassifier
}

type streamProbeRequest struct {
	series   []Media
	priority int
}

type SyncOptions struct {
	AllowDestructiveShrink bool
}

func NewService(cfg Config, store *Store) *Service {
	if store != nil {
		store.profileHoldout = cfg.Recommendations.ProfileHoldout
	}
	if cfg.MinimumCatalogRetainedRatio == 0 {
		cfg.MinimumCatalogRetainedRatio = defaultMinimumCatalogRetainedRatio
	}
	service := &Service{
		cfg:                   cfg,
		store:                 store,
		viewerProfileStore:    store,
		contextNamespace:      "main",
		upstream:              NewXtreamClient(cfg),
		footballMatches:       newFootballMatchCenter(),
		episodeFetchTimeout:   30 * time.Second,
		vodDetailTimeout:      5 * time.Second,
		vodDetailFreshFor:     24 * time.Hour,
		vodDetailStaleFor:     vodDetailServableFor,
		vodDetailCalls:        make(map[string]*vodDetailCall),
		vodDetailFetchSlots:   make(chan struct{}, maximumConcurrentVODDetailFetches),
		vodDetailBatchSlots:   make(chan struct{}, 1),
		technicalInfoWake:     make(chan struct{}, 1),
		mediaGenreWake:        make(chan struct{}, 1),
		technicalInfoSpacing:  technicalInfoBatchSpacing,
		incidents:             NewIncidentReporter(cfg.TelegramAlerts),
		lastWorkflowDeadCheck: time.Now().Add(-workflowDeadAlertInterval),
		streamProbeRequests:   make(chan streamProbeRequest, 64),
		seriesEpisodeRefreshes: providerRefreshGroup[seriesEpisodeRequestKey]{
			limit: maximumBackgroundEpisodeRefreshes, retryAfter: providerRefreshRetryAfter,
		},
		vodDetailRefreshes: providerRefreshGroup[string]{
			limit: maximumBackgroundVODDetailRefreshes, retryAfter: providerRefreshRetryAfter,
		},
		epgRefreshes: providerRefreshGroup[epgCacheKey]{
			limit: maximumBackgroundEPGRefreshes, retryAfter: epgRefreshRetryAfter,
		},
	}
	if cfg.AccountAuth.Enabled {
		service.accountVerifier = newKeycloakCatalogVerifier(cfg.AccountAuth)
	}
	// Discovery facts feed recommendations and stay behind their own switch;
	// display-only episode metadata can run without them.
	if cfg.MetadataEnrichment.TMDB.DiscoveryEnabled() {
		adapter, adapterErr := NewTMDBMetadataAdapter(cfg.MetadataEnrichment.TMDB)
		if adapterErr != nil {
			log.Printf("TMDB metadata enrichment unavailable: %v", redactError(adapterErr))
		} else if registry, registryErr := NewMetadataAdapterRegistry(adapter); registryErr != nil {
			log.Printf("metadata adapter registry unavailable: %v", redactError(registryErr))
		} else if handler, handlerErr := NewMetadataEnrichmentWorkflowHandler(
			store, registry, MetadataEnrichmentWorkflowConfig{MaximumBatchSize: 1},
		); handlerErr != nil {
			log.Printf("metadata enrichment workflow unavailable: %v", redactError(handlerErr))
		} else {
			service.metadataEnrichment = handler
		}
	}
	if episodePipeline, episodeErr := NewEpisodeMetadataPipeline(store, cfg.MetadataEnrichment.TMDB); episodeErr != nil {
		log.Printf("TMDB episode metadata unavailable: %v", redactError(episodeErr))
	} else {
		service.episodeMetadata = episodePipeline
		if episodePipeline != nil {
			episodePipeline.incidents = service.incidents
		}
	}
	var recommendationReranker RecommendationSnapshotReranker
	if cfg.Recommendations.AIReranker.Enabled {
		var reranker RecommendationSnapshotReranker
		var rerankerErr error
		if cfg.Recommendations.AIReranker.Temporal.HostPort != "" {
			reranker, rerankerErr = NewTemporalRecommendationReranker(cfg.Recommendations.AIReranker)
		} else {
			reranker, rerankerErr = NewOpenAIRecommendationReranker(cfg.Recommendations.AIReranker)
		}
		if rerankerErr != nil {
			log.Printf("AI recommendation reranker unavailable: %v", redactError(rerankerErr))
		} else {
			recommendationReranker = reranker
		}
	}
	pipeline, err := NewRecommendationPipeline(store, RecommendationPipelineConfig{
		CatalogMutex: &service.operationMu, MetadataEnrichment: service.metadataEnrichment,
		MetadataSource: tmdbMetadataSourceName, Reranker: recommendationReranker,
	})
	if err != nil {
		log.Printf("recommendation pipeline unavailable: %v", redactError(err))
	} else {
		service.recommendations = pipeline
	}
	if cfg.SubtitleTranslation.Enabled {
		service.subtitleTranslations = newSubtitleTranslationService(
			cfg.SubtitleTranslation, store, newTemporalSubtitleTranslationRunner(cfg.Recommendations.AIReranker.Temporal),
		)
	}
	if cfg.SubtitleSearch.Enabled {
		service.subtitleSearch = newSubtitleSearchService(cfg.SubtitleSearch, store, nil)
	}
	if cfg.GenreClassification.Enabled {
		service.genreClassifier = newGenreClassifier(cfg, newTemporalGenreClassificationRunner(cfg.Recommendations.AIReranker.Temporal))
	}
	segmentPipeline, err := NewMediaSegmentPipeline(store, cfg.MediaSegments)
	if err != nil {
		log.Printf("media segment pipeline unavailable: %v", redactError(err))
	} else {
		service.mediaSegments = segmentPipeline
	}
	animePipeline, err := NewAnimeFillerPipeline(store, cfg.AnimeFiller)
	if err != nil {
		log.Printf("anime filler pipeline unavailable: %v", redactError(err))
	} else {
		service.animeFiller = animePipeline
	}
	return service
}

func (s *Service) Close() {
	if s != nil {
		s.accountHomeCalls.Close()
		s.sportsEventsCache.calls.Close()
		s.providerAccountCalls.Close()
		// Cancel shared provider workers before waiting for the revalidations
		// that joined them, so shutdown never waits out a provider timeout.
		s.seriesEpisodeCalls.Close()
		s.epgCalls.Close()
		s.closeVODDetailCalls()
		s.seriesEpisodeRefreshes.close()
		s.vodDetailRefreshes.close()
		s.epgRefreshes.close()
		s.epgPrograms.close()
		s.subtitleTranslations.Close()
		if s.genreClassifier != nil {
			s.genreClassifier.runner.Close()
		}
		if s.animeFiller != nil {
			s.animeFiller.malRunner.Close()
		}
	}
	if s != nil && s.incidents != nil {
		s.incidents.Close()
	}
}

func (s *Service) reportUpstreamFailure(operation, target string, err error) {
	if s != nil && s.incidents != nil {
		s.incidents.ReportUpstream(operation, target, err)
	}
}

func (s *Service) reportStorageContention(operation, route string, status int, duration time.Duration, err error) {
	if s != nil && s.incidents != nil {
		s.incidents.ReportStorageContention(operation, route, status, duration, err)
	}
}

func (s *Service) RecommendationPipeline() *RecommendationPipeline {
	return s.recommendations
}

func (s *Service) MetadataEnrichmentWorkflow() *MetadataEnrichmentWorkflowHandler {
	return s.metadataEnrichment
}

func (s *Service) MediaSegmentPipeline() *MediaSegmentPipeline {
	return s.mediaSegments
}

func (s *Service) EpisodeMetadataPipeline() *EpisodeMetadataPipeline {
	return s.episodeMetadata
}

func (s *Service) AnimeFillerPipeline() *AnimeFillerPipeline {
	return s.animeFiller
}

func (s *Service) EnqueueCurrentRecommendations(ctx context.Context) error {
	if s.recommendations == nil {
		return errors.New("recommendation pipeline is unavailable")
	}
	_, _, catalogErr := s.recommendations.EnqueueCurrentCatalog(ctx)
	profilesErr := s.recommendations.EnqueueAllProfileSnapshots(ctx)
	_, _, metadataErr := s.recommendations.EnqueueMetadataRefreshPage(ctx)
	return errors.Join(catalogErr, profilesErr, metadataErr)
}

// EnqueueDefaultProfileRecommendations is the post-interaction trigger. It is
// safe to call after an applied interaction effect because the durable profile
// revision makes identical refresh requests deduplicate.
func (s *Service) EnqueueDefaultProfileRecommendations(ctx context.Context) error {
	if s.recommendations == nil {
		return errors.New("recommendation pipeline is unavailable")
	}
	_, _, err := s.recommendations.EnqueueDefaultProfileSnapshot(ctx)
	return err
}

func (s *Service) EnqueueAccountProfileRecommendations(ctx context.Context, profileID string) error {
	if s.recommendations == nil {
		return errors.New("recommendation pipeline is unavailable")
	}
	_, _, err := s.recommendations.EnqueueProfileSnapshot(ctx, profileID)
	return err
}

func (s *Service) Sync(ctx context.Context, reason string) error {
	return s.SyncWithOptions(ctx, reason, SyncOptions{})
}

func (s *Service) SyncWithOptions(ctx context.Context, reason string, options SyncOptions) error {
	if !s.syncRunning.CompareAndSwap(false, true) {
		return errors.New("sync already running")
	}
	defer s.syncRunning.Store(false)
	s.operationMu.Lock()
	defer s.operationMu.Unlock()

	start := time.Now()
	var provider Provider
	var providerReady bool
	var runID int64
	var runStarted bool
	var counts CountSet
	var err error
	defer func() {
		if err == nil {
			return
		}
		var upstreamErr *UpstreamError
		if errors.As(err, &upstreamErr) {
			s.reportUpstreamFailure("catalog_sync", "", err)
		}
		if isTransientStorageError(err) {
			s.reportStorageContention("catalog_sync", "background/catalog_sync", 0, time.Since(start), err)
		}
		if providerReady {
			_ = s.store.MarkProviderSyncError(context.Background(), provider.ID, err)
		}
		if runStarted {
			_ = s.store.FinishSyncRun(context.Background(), runID, "failed", redactError(err), counts)
		}
	}()

	provider, err = s.store.EnsureProvider(ctx, s.cfg)
	if err != nil {
		return err
	}
	providerReady = true
	if s.afterEnsureProvider != nil {
		s.afterEnsureProvider()
	}
	runID, err = s.store.StartSyncRun(ctx, reason)
	if err != nil {
		return err
	}
	runStarted = true
	nextGeneration, err := s.store.NextGeneration(ctx, provider.ID)
	if err != nil {
		return err
	}

	log.Printf("sync started reason=%s generation=%d", reason, nextGeneration)
	if err = s.syncPreflight(ctx); err != nil {
		return err
	}
	categories, categoryNames, err := s.upstream.FetchCategories(ctx)
	if err != nil {
		return err
	}
	counts, err = s.store.ReplaceCatalogWithOptions(ctx, provider, nextGeneration, categories, func(writer *CatalogTx) error {
		_, streamErr := s.upstream.StreamMedia(ctx, categoryNames, func(media Media) error {
			return writer.UpsertMedia(ctx, media)
		})
		return streamErr
	}, CatalogReplaceOptions{
		MinimumRetainedRatio:   s.cfg.MinimumCatalogRetainedRatio,
		AllowDestructiveShrink: options.AllowDestructiveShrink,
	})
	if err != nil {
		return err
	}
	if err = s.store.FinishSyncRun(ctx, runID, "succeeded", "", counts); err != nil {
		return err
	}
	if s.recommendations != nil {
		// Catalog publication is already durable and the sync run is succeeded.
		// A queue outage must not relabel or roll back that valid catalog.
		if _, _, enqueueErr := s.recommendations.EnqueueCurrentCatalog(ctx); enqueueErr != nil {
			log.Printf("recommendation indexing enqueue deferred: %v", redactError(enqueueErr))
		}
	}
	log.Printf("sync completed generation=%d live=%d movie=%d series=%d categories=%d duration=%s",
		nextGeneration, counts.Live, counts.Movie, counts.Series, counts.Categories, time.Since(start).Round(time.Millisecond))
	// The publish rewrote every media row, which evicts Home's pages, and may
	// have advanced the identity epoch: warm recent homes (and reconcile, if
	// needed) now rather than in the viewer's next request.
	if reason != "startup" {
		s.prewarmAccountHomes("publish", false)
		s.queueLiveKindRefresh("publish")
		s.wakeMediaGenreRefresh()
	}
	return nil
}

// untilScheduledSync is how long until a sync is due: SyncInterval after the
// last completed one. It is zero when none completed or it can't be read.
func (s *Service) untilScheduledSync(ctx context.Context) time.Duration {
	provider, err := s.store.Provider(ctx)
	if err != nil || provider == nil || provider.Generation == 0 || provider.LastSyncAt == nil {
		return 0
	}
	return max(time.Until(provider.LastSyncAt.Add(s.cfg.SyncInterval)), 0)
}

func (s *Service) Schedule(ctx context.Context) {
	// The first scheduled sync is counted from the last completed sync, not
	// from process start, so restarts neither add syncs nor push them back.
	// The startup sync, when it runs, is the one counted from.
	firstSync := s.cfg.SyncInterval
	if wait := s.untilScheduledSync(ctx); wait > 0 && wait < firstSync {
		firstSync = wait
	}
	syncTimer := time.NewTimer(firstSync)
	checkTicker := time.NewTicker(10 * time.Minute)
	guideTicker := time.NewTicker(15 * time.Minute)
	defer guideTicker.Stop()
	defer syncTimer.Stop()
	defer checkTicker.Stop()
	go s.runTechnicalInfoBackfill(ctx)
	go s.runMediaGenreRefresh(ctx)

	for {
		select {
		case <-ctx.Done():
			return
		case <-syncTimer.C:
			syncTimer.Reset(s.cfg.SyncInterval)
			go func() {
				if err := s.Sync(ctx, "schedule"); err != nil && !errors.Is(err, context.Canceled) {
					log.Printf("scheduled sync failed: %v", redactError(err))
				}
			}()
		case <-checkTicker.C:
			go s.store.runRetention(ctx, time.Now())
			go s.checkDeadWorkflowJobs(ctx, time.Now())
			s.prewarmAccountHomes("epoch", true)
			if !s.cfg.ScheduledStreamChecks {
				continue
			}
			go func() {
				n, err := s.RunCheckBatch(ctx)
				if err != nil && !errors.Is(err, context.Canceled) {
					log.Printf("scheduled stream check failed: %v", redactError(err))
				} else if n > 0 {
					log.Printf("scheduled stream check completed: checked=%d", n)
				}
			}()
		case <-guideTicker.C:
			// Refreshes when the published guide is older than its interval.
			go s.runGuideRefresh(ctx, "schedule")
		case request := <-s.streamProbeRequests:
			if _, err := s.store.RequestSeriesStreamProbes(
				ctx, request.series, request.priority, time.Now().UTC(),
			); err != nil && !errors.Is(err, context.Canceled) {
				log.Printf("stream probe request enqueue failed: %v", redactError(err))
			} else {
				s.wakeTechnicalInfoBackfill()
			}
		}
	}
}

func (s *Service) enqueueSeriesStreamProbeRequest(items []Media, priority int) {
	if s == nil || !s.cfg.StreamProbes.Enabled || len(items) == 0 {
		return
	}
	series := make([]Media, 0, len(items))
	for _, item := range items {
		if item.Type == ContentSeries && item.ID != "" && item.SourceHash != "" {
			series = append(series, Media{
				ID: item.ID, ProviderID: item.ProviderID, Type: item.Type,
				SourceHash: item.SourceHash,
			})
		}
	}
	if len(series) == 0 {
		return
	}
	select {
	case s.streamProbeRequests <- streamProbeRequest{series: series, priority: priority}:
	default:
		// Search cache warming is best-effort and idempotent. A later query or
		// details request retries if a burst fills the bounded request channel.
		log.Printf("stream probe request queue is full; deferred series=%d", len(series))
	}
}
