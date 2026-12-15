package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// A runtime owns all mutable catalog state and background work for exactly one
// verified account/provider pair. The caller must resolve provider ownership
// before constructing it and must stop routing requests before Close.
type TenantRuntime struct {
	Service *Service
	Handler http.Handler
	Schema  string

	cancel            context.CancelFunc
	wg                sync.WaitGroup
	closeOnce         sync.Once
	closeErr          error
	ready             atomic.Bool
	completedRevision int64
}

func NewTenantRuntime(ctx context.Context, cfg Config, rootStore *Store, subject, remoteProviderID string) (*TenantRuntime, error) {
	if cfg.ManagedSourceRevision <= 0 {
		return nil, errors.New("managed source revision must be positive")
	}
	if err := ValidateManagedProviderEndpoint(cfg.UpstreamBaseURL); err != nil {
		return nil, err
	}
	store, schema, err := openTenantStore(ctx, cfg, rootStore, subject, remoteProviderID)
	if err != nil {
		return nil, err
	}
	completedRevision, err := store.managedSourceRevision(ctx)
	if err != nil || completedRevision > cfg.ManagedSourceRevision {
		_ = store.Close()
		if err != nil {
			return nil, err
		}
		return nil, errors.New("managed source revision was superseded")
	}
	// Shared compatibility/admin credentials never authorize a tenant runtime.
	cfg.ReadToken, cfg.ReadUsername, cfg.ReadPassword = "", "", ""
	cfg.AdminToken, cfg.AdminUsername, cfg.AdminPassword = "", "", ""
	cfg.LegacyPersonalization.Enabled = false
	// Managed accounts must not inherit the operator's private segment sources
	// or consume subscription connections with automatic playback probes.
	cfg.StreamProbes.Enabled = false
	cfg.MediaSegments = MediaSegmentConfig{}
	// Anime labels depend on TMDB episode links and the operator's sources.
	cfg.AnimeFiller = AnimeFillerConfig{}
	// TMDB episode metadata is an operator integration with one shared request
	// budget; account runtimes keep their own schemas and do not run it.
	cfg.MetadataEnrichment.TMDB.Episodes = false
	// Model genre inference spends the operator's model budget; account
	// catalogs keep TMDB and provider genres.
	cfg.GenreClassification = GenreClassificationConfig{}
	// OpenSubtitles downloads spend the operator's one account quota.
	cfg.SubtitleSearch = SubtitleSearchConfig{}
	cfg.CheckOnStart = false
	if cfg.SyncInterval <= 0 {
		cfg.SyncInterval = 12 * time.Hour
	}
	provider, err := store.EnsureProvider(ctx, cfg)
	if err != nil {
		_ = store.Close()
		return nil, err
	}
	if err := store.SetAccountCatalogAccess(ctx, subject, true); err != nil {
		_ = store.Close()
		return nil, err
	}
	if _, err := store.EnsureAccountScope(ctx, subject); err != nil {
		_ = store.Close()
		return nil, err
	}
	service := NewService(cfg, store)
	service.contextNamespace = schema
	service.upstream.client = managedXtreamHTTPClient(cfg.UpstreamProxyURL)
	runCtx, cancel := context.WithCancel(ctx)
	runtime := &TenantRuntime{Service: service, Schema: schema, cancel: cancel, completedRevision: completedRevision}
	runtime.ready.Store(provider.Generation > 0 && !cfg.SyncOnStart && completedRevision == cfg.ManagedSourceRevision)
	runtime.Handler = runtime.readinessHandler(service.Routes())
	if err := runtime.startWorkers(runCtx); err != nil {
		_ = runtime.Close()
		return nil, err
	}
	runtime.goRun(func() { runtime.schedule(runCtx, provider) })
	return runtime, nil
}

func (r *TenantRuntime) readinessHandler(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		if strings.HasPrefix(request.URL.Path, "/v1/") && request.URL.Path != "/v1/status" && !r.ready.Load() {
			setPrivateNoStore(w)
			w.Header().Set("Retry-After", "3")
			writeErrorCode(w, http.StatusServiceUnavailable, "catalog_sync_pending", "your provider catalog is still syncing")
			return
		}
		next.ServeHTTP(w, request)
	})
}

func (r *TenantRuntime) goRun(run func()) {
	r.wg.Add(1)
	go func() {
		defer r.wg.Done()
		run()
	}()
}

func (r *TenantRuntime) startWorkers(ctx context.Context) error {
	service := r.Service
	background := func(work func()) {
		r.goRun(func() {
			if waitCatalogBackground(ctx, catalogRestartGrace) {
				work()
			}
		})
	}
	start := func(label, source string, timeout time.Duration, handlers ...WorkflowHandler) error {
		if len(handlers) == 0 {
			return nil
		}
		runner, err := NewWorkflowRunner(service.store, WorkflowRunnerConfig{
			Owner: r.Schema + "-" + label, Sources: []string{source}, Concurrency: 1,
			LeaseDuration: timeout + time.Minute, RenewInterval: 10 * time.Second,
			PollInterval: 2 * time.Second, AttemptTimeout: timeout,
		}, handlers...)
		if err != nil {
			return err
		}
		background(func() { superviseWorkflowRunner(ctx, "account-"+label, runner) })
		return nil
	}
	if pipeline := service.RecommendationPipeline(); pipeline != nil {
		if err := start("recommendations", RecommendationWorkflowSource, 5*time.Minute, pipeline.Handlers()...); err != nil {
			return err
		}
		background(func() { reconcileCurrentRecommendations(ctx, service) })
	}
	if metadata := service.MetadataEnrichmentWorkflow(); metadata != nil {
		timeout := 2*service.cfg.MetadataEnrichment.TMDB.RequestTimeout + 15*time.Second
		if err := start("metadata", tmdbMetadataSourceName, timeout, metadata); err != nil {
			return err
		}
	}
	effects, err := NewInteractionEffectWorkflowHandler(service.store)
	if err != nil {
		return err
	}
	if err := start("interactions", InteractionEffectWorkflowSource, time.Minute, effects); err != nil {
		return err
	}
	background(func() { reconcileMissingInteractionEffects(ctx, service.store) })
	return nil
}

// Background catalog work is serial within each runtime. Unlike the legacy
// scheduler, it never leaves untracked goroutines running after namespace close.
func (r *TenantRuntime) schedule(ctx context.Context, provider Provider) {
	service := r.Service
	// Existing, revision-matched tenants can serve while maintenance waits.
	// A new or rotated source still receives its first sync immediately.
	if r.ready.Load() && !waitCatalogBackground(ctx, catalogRestartGrace) {
		return
	}
	syncCatalog := func(reason string) {
		if err := service.Sync(ctx, reason); err != nil {
			if !errors.Is(err, context.Canceled) {
				log.Printf("account catalog sync failed namespace=%s: %v", r.Schema, redactError(err))
			}
			return
		}
		if err := service.store.completeManagedSourceRevision(ctx, service.cfg.ManagedSourceRevision, r.completedRevision != service.cfg.ManagedSourceRevision); err != nil {
			if !errors.Is(err, context.Canceled) {
				log.Printf("account source checkpoint failed namespace=%s: %v", r.Schema, redactError(err))
			}
			return
		}
		r.completedRevision = service.cfg.ManagedSourceRevision
		r.ready.Store(true)
	}
	// Account catalogs resolve TMDB and provider genres after each sync; the
	// first pass also covers a catalog and facts stored before this runtime.
	refreshGenres := func(reason string, facts bool) {
		if err := service.RefreshMediaGenres(ctx, reason, true, facts); err != nil && !errors.Is(err, context.Canceled) {
			log.Printf("account media genres failed namespace=%s: %v", r.Schema, redactError(err))
		}
	}
	if !r.ready.Load() || service.cfg.SyncOnStart || provider.Generation == 0 || provider.LastSyncAt == nil || time.Since(*provider.LastSyncAt) >= service.cfg.SyncInterval {
		syncCatalog("account-startup")
	}
	refreshGenres("account-startup", true)
	if err := service.store.repairOrphanStreamChecks(ctx); err != nil && ctx.Err() == nil {
		log.Printf("account stream-check repair failed namespace=%s: %v", r.Schema, redactError(err))
	}
	interval := func() time.Duration {
		if !r.ready.Load() {
			return min(service.cfg.SyncInterval, 30*time.Second)
		}
		return service.cfg.SyncInterval
	}
	syncTimer := time.NewTimer(interval())
	defer syncTimer.Stop()
	guideTicker := time.NewTicker(15 * time.Minute)
	defer guideTicker.Stop()
	if r.ready.Load() {
		service.runGuideRefresh(ctx, "account-startup")
	}
	for {
		select {
		case <-ctx.Done():
			return
		case <-syncTimer.C:
			syncCatalog("account-schedule")
			refreshGenres("account-schedule", false)
			syncTimer.Reset(interval())
		case <-guideTicker.C:
			// Without a published guide, programme reads use per-channel EPG.
			if r.ready.Load() {
				service.runGuideRefresh(ctx, "account-schedule")
			}
		}
	}
}

func (r *TenantRuntime) Close() error {
	if r == nil {
		return nil
	}
	r.closeOnce.Do(func() {
		r.cancel()
		r.wg.Wait()
		r.Service.Close()
		r.Service.upstream.client.CloseIdleConnections()
		if err := r.Service.store.Close(); err != nil {
			r.closeErr = fmt.Errorf("close account catalog: %w", err)
		}
	})
	return r.closeErr
}
