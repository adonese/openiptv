package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"openiptv/server/iptv-catalog/internal/configloader"
)

const (
	recommendationReconcileInterval    = 30 * time.Second
	interactionEffectReconcileInterval = 30 * time.Second
	recommendationRunnerMinBackoff     = time.Second
	recommendationRunnerMaxBackoff     = 30 * time.Second
)

func main() {
	log.SetFlags(log.LstdFlags | log.Lmicroseconds | log.LUTC)

	var printConfig bool
	var configPath string
	var secretsPath string
	var ageIdentityPath string
	var encryptSecretsPath string
	var decryptSecretsPath string
	var secretsOutputPath string
	var skipStartupSync bool
	var skipStartupCheck bool
	var runDefaultOwnerMigration bool
	var defaultOwnerMigrationAction string
	var defaultOwnerMigrationID string
	var defaultOwnerSubjectFile string
	var defaultOwnerServiceStopped bool
	var runProgressTombstoneRecovery bool
	var progressRecoveryAction string
	var progressRecoveryMigrationID string
	var progressRecoveryOwnerSubjectFile string
	var progressRecoveryExpectedCount int
	var progressRecoveryExpectedDigest string
	var progressRecoveryServiceStopped bool
	var progressRecoveryBackupVerified bool
	var skipDBImportPath string
	var episodeMetadataBackfillAction string
	var recommendationWorker bool
	var recommendationCheck bool
	var subtitleTranslationCheck bool
	var subtitleTranslationCheckFile string
	flag.StringVar(&configPath, "config", defaultConfigPath, "path to plaintext non-secret YAML configuration")
	flag.StringVar(&secretsPath, "secrets", defaultSecretsPath, "path to SOPS-encrypted YAML secrets")
	flag.StringVar(&ageIdentityPath, "age-key", "", "absolute path to the age identity used for SOPS decryption")
	flag.BoolVar(&printConfig, "print-config", false, "print non-secret configuration and exit")
	flag.StringVar(&encryptSecretsPath, "encrypt-secrets", "", "encrypt a plaintext YAML secrets file with SOPS")
	flag.StringVar(&decryptSecretsPath, "decrypt-secrets", "", "decrypt a SOPS YAML secrets file")
	flag.StringVar(&secretsOutputPath, "secrets-output", "", "output path for -encrypt-secrets or -decrypt-secrets")
	flag.BoolVar(&skipStartupSync, "skip-startup-sync", false, "skip only the configured startup sync; scheduled sync remains enabled")
	flag.BoolVar(&skipStartupCheck, "skip-startup-check", false, "skip only the configured startup check; scheduled checks remain enabled")
	flag.BoolVar(&runDefaultOwnerMigration, "default-owner-migration", false, "run the controlled legacy default-owner migration and exit")
	flag.StringVar(&defaultOwnerMigrationAction, "default-owner-action", defaultOwnerActionDryRun, "default-owner action: dry-run, apply, resume, or rollback")
	flag.StringVar(&defaultOwnerMigrationID, "default-owner-migration-id", "", "explicit checkpoint identifier required by apply, resume, and rollback")
	flag.StringVar(&defaultOwnerSubjectFile, "default-owner-sub-file", "", "mode-0600 file containing the explicit Keycloak subject")
	flag.BoolVar(&defaultOwnerServiceStopped, "default-owner-service-stopped", false, "confirm all catalog personalization writers are stopped before any default-owner action opens the store")
	flag.BoolVar(&runProgressTombstoneRecovery, "progress-tombstone-recovery", false, "run the reviewed same-timestamp progress tombstone recovery and exit")
	flag.StringVar(&progressRecoveryAction, "progress-recovery-action", progressTombstoneRecoveryActionDryRun, "progress tombstone recovery action: dry-run or apply")
	flag.StringVar(&progressRecoveryMigrationID, "progress-recovery-migration-id", "", "completed default-owner migration checkpoint to inspect")
	flag.StringVar(&progressRecoveryOwnerSubjectFile, "progress-recovery-owner-sub-file", "", "mode-0600 file containing the migrated Keycloak subject")
	flag.IntVar(&progressRecoveryExpectedCount, "progress-recovery-expected-count", 0, "explicit expected candidate count; this recovery requires exactly 2")
	flag.StringVar(&progressRecoveryExpectedDigest, "progress-recovery-expected-digest", "", "exact reviewed dry-run candidate SHA-256 digest required by apply")
	flag.BoolVar(&progressRecoveryServiceStopped, "progress-recovery-service-stopped", false, "confirm all catalog personalization writers are stopped before recovery opens the store")
	flag.BoolVar(&progressRecoveryBackupVerified, "progress-recovery-backup-verified", false, "confirm a matched external PostgreSQL backup was taken and verified")
	flag.StringVar(&skipDBImportPath, "skipdb-import", "", "import an absolute-path SkipDB JSON dump atomically and exit")
	flag.StringVar(&episodeMetadataBackfillAction, "episode-metadata-backfill", "", "start, pause, restart, or status the TMDB episode metadata backfill cursor and exit")
	flag.BoolVar(&recommendationWorker, "recommendation-worker", false, "run only the private Temporal recommendation worker; no catalog database access")
	flag.BoolVar(&recommendationCheck, "recommendation-check", false, "run one synthetic recommendation through Temporal and exit")
	flag.BoolVar(&subtitleTranslationCheck, "subtitle-translation-check", false, "translate three synthetic subtitle cues through Temporal and exit")
	flag.StringVar(&subtitleTranslationCheckFile, "subtitle-translation-check-file", "", "with -subtitle-translation-check, translate this English SubRip file into Arabic and print it")
	flag.Parse()

	if encryptSecretsPath != "" || decryptSecretsPath != "" || secretsOutputPath != "" {
		if encryptSecretsPath != "" && decryptSecretsPath != "" {
			log.Fatal("-encrypt-secrets and -decrypt-secrets are mutually exclusive")
		}
		if secretsOutputPath == "" {
			log.Fatal("-secrets-output is required for secrets encryption or decryption")
		}
		switch {
		case encryptSecretsPath != "":
			if err := EncryptSecrets(encryptSecretsPath, secretsOutputPath); err != nil {
				log.Fatal(err)
			}
			log.Printf("encrypted secrets written to %s", secretsOutputPath)
		case decryptSecretsPath != "":
			if err := DecryptSecrets(decryptSecretsPath, secretsOutputPath, ageIdentityPath); err != nil {
				log.Fatal(err)
			}
			log.Printf("decrypted secrets written to %s with mode 0600", secretsOutputPath)
		default:
			log.Fatal("-secrets-output requires -encrypt-secrets or -decrypt-secrets")
		}
		return
	}

	if subtitleTranslationCheck {
		values, err := configloader.Load(configloader.Paths{Config: configPath, Secrets: secretsPath, AgeIdentity: ageIdentityPath})
		if err != nil {
			log.Fatal(err)
		}
		if err := runSubtitleTranslationCheck(context.Background(), values, subtitleTranslationCheckFile); err != nil {
			log.Fatal(err)
		}
		return
	}
	if recommendationWorker || recommendationCheck {
		if recommendationWorker && recommendationCheck {
			log.Fatal("-recommendation-worker and -recommendation-check are mutually exclusive")
		}
		if err := runRecommendationWorker(configloader.Paths{Config: configPath, Secrets: secretsPath, AgeIdentity: ageIdentityPath}, recommendationCheck); err != nil {
			log.Fatal(err)
		}
		return
	}
	cfg, err := LoadConfig(configPath, secretsPath, ageIdentityPath)
	if err != nil {
		log.Fatal(err)
	}
	if printConfig {
		cfg.Print()
		return
	}
	maintenanceModes := 0
	for _, enabled := range []bool{
		runDefaultOwnerMigration, runProgressTombstoneRecovery, skipDBImportPath != "",
		episodeMetadataBackfillAction != "",
	} {
		if enabled {
			maintenanceModes++
		}
	}
	if maintenanceModes > 1 {
		log.Fatal("-default-owner-migration, -progress-tombstone-recovery, -skipdb-import, and -episode-metadata-backfill are mutually exclusive")
	}
	if episodeMetadataBackfillAction != "" {
		status, backfillErr := runEpisodeMetadataBackfillCommand(cfg, episodeMetadataBackfillAction)
		if backfillErr != nil {
			log.Fatal(backfillErr)
		}
		encoder := json.NewEncoder(os.Stdout)
		encoder.SetIndent("", "  ")
		if err := encoder.Encode(status); err != nil {
			log.Fatal(err)
		}
		return
	}
	var defaultOwnerOptions DefaultOwnerMigrationOptions
	if runDefaultOwnerMigration {
		defaultOwnerSubject, subjectErr := readDefaultOwnerSubjectFile(defaultOwnerSubjectFile)
		if subjectErr != nil {
			log.Fatal(subjectErr)
		}
		defaultOwnerOptions, err = validateDefaultOwnerMigrationOptions(DefaultOwnerMigrationOptions{
			Action:                     defaultOwnerMigrationAction,
			MigrationID:                defaultOwnerMigrationID,
			OwnerSubject:               defaultOwnerSubject,
			LegacyCompatibilityEnabled: cfg.LegacyPersonalization.Enabled,
			ServiceStoppedConfirmed:    defaultOwnerServiceStopped,
		})
		if err != nil {
			log.Fatal(redactDefaultOwnerMigrationError(err, defaultOwnerSubject))
		}
	}
	var progressRecoveryOptions ProgressTombstoneRecoveryOptions
	if runProgressTombstoneRecovery {
		ownerSubject, subjectErr := readProgressRecoverySubjectFile(progressRecoveryOwnerSubjectFile)
		if subjectErr != nil {
			log.Fatal(subjectErr)
		}
		progressRecoveryOptions, err = validateProgressTombstoneRecoveryOptions(ProgressTombstoneRecoveryOptions{
			Action:                     progressRecoveryAction,
			MigrationID:                progressRecoveryMigrationID,
			OwnerSubject:               ownerSubject,
			ExpectedCount:              progressRecoveryExpectedCount,
			ExpectedDigest:             progressRecoveryExpectedDigest,
			LegacyCompatibilityEnabled: cfg.LegacyPersonalization.Enabled,
			ServiceStoppedConfirmed:    progressRecoveryServiceStopped,
			BackupVerified:             progressRecoveryBackupVerified,
		})
		if err != nil {
			log.Fatal(redactDefaultOwnerMigrationError(err, ownerSubject))
		}
	}
	if runProgressTombstoneRecovery {
		store, openErr := OpenProgressTombstoneRecoveryStore(
			cfg.DatabaseURL,
			progressRecoveryOptions.Action == progressTombstoneRecoveryActionDryRun,
		)
		if openErr != nil {
			log.Fatal(redactDefaultOwnerMigrationError(openErr, progressRecoveryOptions.OwnerSubject))
		}
		defer store.Close()
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Minute)
		defer cancel()
		result, recoveryErr := store.RunProgressTombstoneRecovery(ctx, progressRecoveryOptions)
		if recoveryErr != nil {
			log.Fatal(redactDefaultOwnerMigrationError(recoveryErr, progressRecoveryOptions.OwnerSubject))
		}
		encoder := json.NewEncoder(os.Stdout)
		encoder.SetIndent("", "  ")
		if err := encoder.Encode(result); err != nil {
			log.Fatal(err)
		}
		return
	}
	if skipDBImportPath != "" {
		result, importErr := runSkipDBImport(cfg, skipDBImportPath)
		if importErr != nil {
			log.Fatal(importErr)
		}
		encoder := json.NewEncoder(os.Stdout)
		encoder.SetIndent("", "  ")
		if err := encoder.Encode(result); err != nil {
			log.Fatal(err)
		}
		return
	}
	store, err := OpenStore(cfg.DatabaseURL, cfg.ArchiveDatabaseURL)
	if err != nil {
		log.Fatal(err)
	}
	defer store.Close()
	if runDefaultOwnerMigration {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Minute)
		defer cancel()
		result, migrationErr := store.RunDefaultOwnerMigration(ctx, defaultOwnerOptions)
		if migrationErr != nil {
			log.Fatal(redactDefaultOwnerMigrationError(migrationErr, defaultOwnerOptions.OwnerSubject))
		}
		encoder := json.NewEncoder(os.Stdout)
		encoder.SetIndent("", "  ")
		if err := encoder.Encode(result); err != nil {
			log.Fatal(err)
		}
		return
	}
	service := NewService(cfg, store)
	defer service.Close()

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	handler := service.Routes()
	if cfg.ManagedAccountURL != "" {
		managed := NewManagedCatalogs(ctx, service)
		defer managed.Close()
		handler = managed.Handler()
	}
	server := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           logRequests(handler, service.incidents),
		ReadHeaderTimeout: 10 * time.Second,
	}

	listener, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		log.Fatalf("http listener failed: %v", err)
	}
	var serverClosed atomic.Bool
	go func() {
		log.Printf("iptv-catalog listening on %s", cfg.ListenAddr)
		if err := server.Serve(listener); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("http server failed: %v", err)
		}
		serverClosed.Store(true)
	}()

	backgroundDone := make(chan struct{})
	go func() {
		defer close(backgroundDone)
		runCatalogBackground(ctx, service, skipStartupSync, skipStartupCheck)
	}()

	<-ctx.Done()
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if !serverClosed.Load() {
		_ = server.Shutdown(shutdownCtx)
	}
	<-backgroundDone
}

// On an existing catalog let interactive reads use the disk first. Bootstrap
// of an empty provider is serving-critical and starts immediately.
const catalogRestartGrace = time.Minute

func waitCatalogBackground(ctx context.Context, delay time.Duration) bool {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return ctx.Err() == nil
	}
}

func runCatalogBackground(ctx context.Context, service *Service, skipStartupSync, skipStartupCheck bool) {
	cfg, store := service.cfg, service.store
	provider, err := store.Provider(ctx)
	if err != nil && ctx.Err() == nil {
		log.Printf("startup catalog state: %s", redactError(err))
	}
	empty := err == nil && (provider == nil || provider.Generation == 0)
	syncDue := cfg.SyncOnStart && !skipStartupSync && service.untilScheduledSync(ctx) == 0
	published := false
	initialSync := func() {
		err := service.Sync(ctx, "startup")
		published = err == nil
		if err != nil && ctx.Err() == nil {
			log.Printf("startup sync failed: %s", redactError(err))
		}
	}
	if empty && syncDue {
		initialSync()
	}
	log.Printf("startup catalog maintenance deferred for %s", catalogRestartGrace)
	if !waitCatalogBackground(ctx, catalogRestartGrace) {
		return
	}

	// These finite scans used to compete with each other and with the first
	// TV requests. Finish each before starting the next or draining job queues.
	// Make the published lineup available before waiting for upstream downloads.
	// The later classification incorporates the new catalog and guide, if either changes.
	if !empty && service.liveDirectory.Load() == nil {
		if err := service.RefreshLiveKinds(ctx, "published-startup"); err != nil && ctx.Err() == nil {
			log.Printf("startup published live directory: %s", redactError(err))
		}
	}
	if !empty && syncDue {
		initialSync()
	}
	if ctx.Err() != nil {
		return
	}
	service.runGuideRefresh(ctx, "startup")
	genreCtx, cancelGenre := context.WithTimeout(ctx, mediaGenreRefreshTimeout)
	genreErr := service.RefreshMediaGenres(genreCtx, "startup", true, true)
	cancelGenre()
	if genreErr != nil && ctx.Err() == nil {
		log.Printf("startup media genres failed: %s", redactError(genreErr))
	}
	if err := service.RefreshLiveKinds(ctx, "startup"); err != nil && ctx.Err() == nil {
		log.Printf("startup live kinds failed: %s", redactError(err))
	}
	if published && ctx.Err() == nil && service.homePrewarmRunning.CompareAndSwap(false, true) {
		service.runHomePrewarm(ctx, "publish", false)
		service.homePrewarmRunning.Store(false)
	}
	if service.RecommendationPipeline() != nil && ctx.Err() == nil {
		store.prewarmRecommendationCatalogIndex(ctx)
	}
	if ctx.Err() != nil {
		return
	}
	if err := store.repairOrphanStreamChecks(ctx); err != nil && ctx.Err() == nil {
		log.Printf("startup stream-check repair failed: %s", redactError(err))
	}
	store.runRetention(ctx, time.Now())
	service.checkDeadWorkflowJobs(ctx, time.Now())
	if cfg.CheckOnStart && !skipStartupCheck {
		if _, err := service.RunCheckBatch(ctx); err != nil && ctx.Err() == nil {
			log.Printf("startup check batch failed: %s", redactError(err))
		}
	}
	if ctx.Err() != nil {
		return
	}

	var recommendationRuntime sync.WaitGroup
	if pipeline := service.RecommendationPipeline(); pipeline != nil {
		recommendationRuntime.Add(1)
		go func() {
			defer recommendationRuntime.Done()
			reconcileCurrentRecommendations(ctx, service)
		}()

		runner, err := NewWorkflowRunner(store, WorkflowRunnerConfig{
			Owner:          fmt.Sprintf("recommendation-%d-%d", os.Getpid(), time.Now().UTC().UnixNano()),
			Sources:        []string{RecommendationWorkflowSource},
			Concurrency:    1,
			LeaseDuration:  2 * time.Minute,
			RenewInterval:  30 * time.Second,
			PollInterval:   time.Second,
			AttemptTimeout: 5 * time.Minute,
		}, pipeline.Handlers()...)
		if err != nil {
			log.Printf("recommendation workflow runner unavailable: %v", redactError(err))
		} else {
			recommendationRuntime.Add(1)
			go func() {
				defer recommendationRuntime.Done()
				superviseRecommendationRunner(ctx, runner)
			}()
		}
	}
	// One TMDB runner serves discovery enrichment and display-only episode
	// metadata, so both share its concurrency and the persisted request budget.
	var tmdbHandlers []WorkflowHandler
	var attemptTimeout time.Duration
	if metadataHandler := service.MetadataEnrichmentWorkflow(); metadataHandler != nil {
		// One enrichment can perform a conservative lookup followed by a details
		// request. Leave both bounded HTTP calls enough room inside the job lease.
		tmdbHandlers = append(tmdbHandlers, metadataHandler)
		attemptTimeout = 2*cfg.MetadataEnrichment.TMDB.RequestTimeout + 15*time.Second
	}
	if episodePipeline := service.EpisodeMetadataPipeline(); episodePipeline != nil {
		tmdbHandlers = append(tmdbHandlers, episodePipeline.Handlers()...)
		attemptTimeout = max(attemptTimeout, episodeMetadataAttemptTimeout(cfg.MetadataEnrichment.TMDB.RequestTimeout))
		recommendationRuntime.Add(1)
		go func() {
			defer recommendationRuntime.Done()
			runEpisodeMetadataBackfill(ctx, episodePipeline)
		}()
	}
	if len(tmdbHandlers) > 0 {
		metadataRunner, runnerErr := NewWorkflowRunner(store, WorkflowRunnerConfig{
			Owner:          fmt.Sprintf("metadata-tmdb-%d-%d", os.Getpid(), time.Now().UTC().UnixNano()),
			Sources:        []string{tmdbMetadataSourceName},
			Concurrency:    cfg.MetadataEnrichment.TMDB.MaximumConcurrency,
			LeaseDuration:  attemptTimeout + time.Minute,
			RenewInterval:  10 * time.Second,
			PollInterval:   time.Second,
			AttemptTimeout: attemptTimeout,
		}, tmdbHandlers...)
		if runnerErr != nil {
			log.Printf("TMDB metadata workflow runner unavailable: %v", redactError(runnerErr))
		} else {
			recommendationRuntime.Add(1)
			go func() {
				defer recommendationRuntime.Done()
				superviseWorkflowRunner(ctx, "TMDB metadata", metadataRunner)
			}()
		}
	}
	if service.genreClassifier != nil {
		recommendationRuntime.Add(1)
		go func() {
			defer recommendationRuntime.Done()
			service.runGenreClassification(ctx)
		}()
	}
	if effectHandler, effectErr := NewInteractionEffectWorkflowHandler(store); effectErr != nil {
		log.Printf("interaction effect workflow unavailable: %v", redactError(effectErr))
	} else {
		recommendationRuntime.Add(1)
		go func() {
			defer recommendationRuntime.Done()
			reconcileMissingInteractionEffects(ctx, store)
		}()
		effectRunner, runnerErr := NewWorkflowRunner(store, WorkflowRunnerConfig{
			Owner:          fmt.Sprintf("interaction-effects-%d-%d", os.Getpid(), time.Now().UTC().UnixNano()),
			Sources:        []string{InteractionEffectWorkflowSource},
			Concurrency:    1,
			LeaseDuration:  30 * time.Second,
			RenewInterval:  10 * time.Second,
			PollInterval:   time.Second,
			AttemptTimeout: time.Minute,
		}, effectHandler)
		if runnerErr != nil {
			log.Printf("interaction effect workflow runner unavailable: %v", redactError(runnerErr))
		} else {
			recommendationRuntime.Add(1)
			go func() {
				defer recommendationRuntime.Done()
				superviseWorkflowRunner(ctx, "interaction effect", effectRunner)
			}()
		}
	}
	if pipeline := service.MediaSegmentPipeline(); pipeline != nil {
		attemptTimeout := 5 * time.Minute
		if cfg.MediaSegments.Analyzer.Enabled {
			attemptTimeout = cfg.MediaSegments.Analyzer.RequestTimeout + time.Minute
		}
		segmentRunner, runnerErr := NewWorkflowRunner(store, WorkflowRunnerConfig{
			Owner:          fmt.Sprintf("media-segments-%d-%d", os.Getpid(), time.Now().UTC().UnixNano()),
			Sources:        []string{MediaSegmentWorkflowSource},
			Concurrency:    1,
			LeaseDuration:  attemptTimeout + 5*time.Minute,
			RenewInterval:  time.Minute,
			PollInterval:   time.Second,
			AttemptTimeout: attemptTimeout,
		}, pipeline.Handlers()...)
		if runnerErr != nil {
			log.Printf("media segment workflow runner unavailable: %v", redactError(runnerErr))
		} else {
			recommendationRuntime.Add(1)
			go func() {
				defer recommendationRuntime.Done()
				superviseWorkflowRunner(ctx, "media segment", segmentRunner)
			}()
		}
	}

	if pipeline := service.AnimeFillerPipeline(); pipeline != nil {
		// One slow worker: every source is rate limited per host, and an
		// attempt finishes any document it started.
		fillerRunner, runnerErr := NewWorkflowRunner(store, WorkflowRunnerConfig{
			Owner:          fmt.Sprintf("anime-filler-%d-%d", os.Getpid(), time.Now().UTC().UnixNano()),
			Sources:        []string{AnimeFillerWorkflowSource},
			Concurrency:    1,
			LeaseDuration:  animeFillerAttemptTimeout + 5*time.Minute,
			RenewInterval:  time.Minute,
			PollInterval:   time.Second,
			AttemptTimeout: animeFillerAttemptTimeout,
		}, pipeline.Handlers()...)
		if runnerErr != nil {
			log.Printf("anime filler workflow runner unavailable: %v", redactError(runnerErr))
		} else {
			recommendationRuntime.Add(2)
			go func() {
				defer recommendationRuntime.Done()
				superviseWorkflowRunner(ctx, "anime filler", fillerRunner)
			}()
			go func() {
				defer recommendationRuntime.Done()
				runAnimeFillerRefresh(ctx, pipeline)
			}()
		}
	}

	recommendationRuntime.Add(1)
	go func() { defer recommendationRuntime.Done(); service.Schedule(ctx) }()
	if pipeline := service.MediaSegmentPipeline(); pipeline != nil && pipeline.tmdb != nil {
		count, err := pipeline.EnqueueCachedSeriesBackfill(ctx)
		if err != nil && ctx.Err() == nil {
			log.Printf("media segment identity backfill enqueue failed: %s", redactError(err))
		} else if count > 0 {
			log.Printf("media segment identity backfill enqueued series=%d", count)
		}
	}
	recommendationRuntime.Wait()
}

func runSkipDBImport(cfg Config, path string) (SkipDBImportResult, error) {
	if !cfg.MediaSegments.PrivateUseOnly || !cfg.MediaSegments.SkipDB.Enabled {
		return SkipDBImportResult{}, errors.New("-skipdb-import requires media_segments.private_use_only and media_segments.skipdb.enabled")
	}
	if !filepath.IsAbs(path) {
		return SkipDBImportResult{}, errors.New("-skipdb-import requires an absolute path")
	}
	fileInfo, err := os.Stat(path)
	if err != nil {
		return SkipDBImportResult{}, err
	}
	if !fileInfo.Mode().IsRegular() {
		return SkipDBImportResult{}, errors.New("-skipdb-import path must identify a regular file")
	}
	dump, err := os.Open(path)
	if err != nil {
		return SkipDBImportResult{}, err
	}
	defer dump.Close()
	store, err := OpenSkipDBImportStore(cfg.DatabaseURL)
	if err != nil {
		return SkipDBImportResult{}, err
	}
	defer store.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Minute)
	defer cancel()
	return store.ImportSkipDBDump(ctx, dump, time.Now().UTC())
}

// runEpisodeMetadataBackfillCommand changes or reports the persisted backfill
// cursor without starting a server; the running service performs the work.
func runEpisodeMetadataBackfillCommand(cfg Config, action string) (EpisodeMetadataBackfillStatus, error) {
	switch action {
	case EpisodeBackfillActionStart, EpisodeBackfillActionPause, EpisodeBackfillActionRestart, EpisodeBackfillActionStatus:
	default:
		return EpisodeMetadataBackfillStatus{}, errors.New("-episode-metadata-backfill must be start, pause, restart, or status")
	}
	store, err := OpenEpisodeMetadataMaintenanceStore(cfg.DatabaseURL)
	if err != nil {
		return EpisodeMetadataBackfillStatus{}, err
	}
	defer store.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	if err := store.ApplyEpisodeMetadataBackfillAction(ctx, action, time.Now()); err != nil {
		return EpisodeMetadataBackfillStatus{}, err
	}
	return store.EpisodeMetadataBackfillStatus(ctx, cfg.MetadataEnrichment.TMDB.EpisodesEnabled(), time.Now())
}

func reconcileCurrentRecommendations(ctx context.Context, service *Service) {
	reconcile := func() {
		if err := service.EnqueueCurrentRecommendations(ctx); err != nil && !errors.Is(err, context.Canceled) {
			log.Printf("recommendation reconciliation failed: %v", redactError(err))
		}
	}

	reconcile()
	ticker := time.NewTicker(recommendationReconcileInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			reconcile()
		}
	}
}

func reconcileMissingInteractionEffects(ctx context.Context, store *Store) {
	reconcile := func() {
		repaired, err := store.ReconcileInteractionEffects(ctx, 500)
		if err != nil && !errors.Is(err, context.Canceled) {
			log.Printf("interaction effect reconciliation failed: %v", redactError(err))
		} else if repaired > 0 {
			log.Printf("interaction effects reconciled count=%d", repaired)
		}
	}
	reconcile()
	ticker := time.NewTicker(interactionEffectReconcileInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			reconcile()
		}
	}
}

func superviseRecommendationRunner(ctx context.Context, runner *WorkflowRunner) {
	superviseWorkflowRunner(ctx, "recommendation", runner)
}

func superviseWorkflowRunner(ctx context.Context, label string, runner *WorkflowRunner) {
	backoff := recommendationRunnerMinBackoff
	for ctx.Err() == nil {
		err := runner.Run(ctx)
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			log.Printf("%s workflow runner failed; retrying in %s: %v", label, backoff, redactError(err))
		} else {
			log.Printf("%s workflow runner stopped; retrying in %s", label, backoff)
		}

		timer := time.NewTimer(backoff)
		select {
		case <-ctx.Done():
			if !timer.Stop() {
				select {
				case <-timer.C:
				default:
				}
			}
			return
		case <-timer.C:
		}
		backoff *= 2
		if backoff > recommendationRunnerMaxBackoff {
			backoff = recommendationRunnerMaxBackoff
		}
	}
}

func logRequests(next http.Handler, incidents *IncidentReporter) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rw := &statusWriter{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(rw, r)
		duration := time.Since(start).Round(time.Millisecond)
		if rw.storageContention != nil && incidents != nil {
			route := requestRouteLabel(r)
			incidents.ReportStorageContention(r.Method+" "+route, route, rw.status, duration, rw.storageContention)
		}
		shape := ""
		if r.Method == http.MethodGet && r.URL.Path == "/v1/media" && duration >= 500*time.Millisecond {
			q := r.URL.Query()
			sort, _ := parseMediaSort(q.Get("sort"))
			shape = fmt.Sprintf(" type=%q sort=%q limit=%d cursor=%t genre=%t category=%t search=%t",
				normalizeType(q.Get("type")), sort, parseLimit(q.Get("limit"), 100), q.Get("cursor") != "",
				q.Get("genre") != "", q.Get("category_id") != "" || q.Get("category_prefix") != "", q.Get("q") != "")
		}
		log.Printf("%s %s %d %s request_id=%s%s", r.Method, r.URL.Path, rw.status, duration,
			rw.Header().Get(requestIDHeader), shape)
	})
}

type statusWriter struct {
	http.ResponseWriter
	status            int
	wroteHeader       bool
	storageContention error
}

func (w *statusWriter) WriteHeader(status int) {
	if w.wroteHeader {
		return
	}
	w.wroteHeader = true
	w.status = status
	w.ResponseWriter.WriteHeader(status)
}

func (w *statusWriter) Write(data []byte) (int, error) {
	if !w.wroteHeader {
		w.WriteHeader(http.StatusOK)
	}
	return w.ResponseWriter.Write(data)
}

// Unwrap lets http.ResponseController reach optional capabilities implemented
// by the underlying server writer without bypassing status capture.
func (w *statusWriter) Unwrap() http.ResponseWriter {
	return w.ResponseWriter
}

func (w *statusWriter) Flush() {
	_ = w.FlushError()
}

func (w *statusWriter) FlushError() error {
	if !w.wroteHeader {
		w.WriteHeader(http.StatusOK)
	}
	return http.NewResponseController(w.ResponseWriter).Flush()
}

func (w *statusWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	return http.NewResponseController(w.ResponseWriter).Hijack()
}

func (w *statusWriter) Push(target string, options *http.PushOptions) error {
	pusher, ok := w.ResponseWriter.(http.Pusher)
	if !ok {
		return http.ErrNotSupported
	}
	return pusher.Push(target, options)
}

func (w *statusWriter) ReadFrom(reader io.Reader) (int64, error) {
	if !w.wroteHeader {
		w.WriteHeader(http.StatusOK)
	}
	if readerFrom, ok := w.ResponseWriter.(io.ReaderFrom); ok {
		return readerFrom.ReadFrom(reader)
	}
	return io.Copy(struct{ io.Writer }{w.ResponseWriter}, reader)
}

func (w *statusWriter) setStorageContention(err error) {
	if w.storageContention == nil && isTransientStorageError(err) {
		w.storageContention = err
	}
}

func annotateStorageContention(w http.ResponseWriter, err error) {
	if annotator, ok := w.(interface{ setStorageContention(error) }); ok {
		annotator.setStorageContention(err)
	}
}

func requestRouteLabel(r *http.Request) string {
	path := r.URL.Path
	if strings.HasPrefix(path, "/v1/media/") {
		tail := strings.Trim(strings.TrimPrefix(path, "/v1/media/"), "/")
		parts := strings.Split(tail, "/")
		if len(parts) == 3 && parts[0] != "" && parts[1] == "episodes" && parts[2] != "" {
			return "/v1/media/{series_id}/episodes/{episode_id}"
		}
	}
	switch {
	case strings.HasPrefix(path, "/v1/progress/"):
		return "/v1/progress/{media_id}"
	case strings.HasPrefix(path, "/v1/media/") && strings.HasSuffix(strings.TrimRight(path, "/"), "/episodes"):
		return "/v1/media/{media_id}/episodes"
	case strings.HasPrefix(path, "/v1/media/") && strings.HasSuffix(strings.TrimRight(path, "/"), "/segments"):
		return "/v1/media/{media_id}/segments"
	case strings.HasPrefix(path, "/v1/media/") &&
		(strings.HasSuffix(strings.TrimRight(path, "/"), "/programs") || strings.HasSuffix(strings.TrimRight(path, "/"), "/epg")):
		return "/v1/media/{media_id}/programs"
	case strings.HasPrefix(path, "/v1/media/"):
		return "/v1/media/{media_id}"
	case strings.HasPrefix(path, "/admin/workflows/"):
		return "/admin/workflows/{id}/requeue"
	default:
		return path
	}
}
