package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	RecommendationWorkflowSource        = "recommendation"
	RecommendationIndexWorkflowJobType  = "recommendation_index_catalog"
	RecommendationBuildWorkflowJobType  = "recommendation_build_snapshot"
	recommendationIndexAlgorithmVersion = "recommendation-index-v4"
	recommendationBuildAlgorithmVersion = "recommendation-snapshot-v1"
	recommendationPipelineModelVersion  = "content-v10"
	// Canonical indexing performs several durable identity writes per item. Keep
	// a page comfortably below the workflow renewal interval so a transaction
	// cannot hold row/index locks through its own lease-renewal window.
	defaultRecommendationIndexBatchSize = 25
	maximumRecommendationIndexBatchSize = 500
	recommendationSnapshotLifetime      = 48 * time.Hour
	recommendationRefreshBucket         = 24 * time.Hour
	recommendationRenewBefore           = 30 * time.Minute
	recommendationMetadataRefreshPage   = 25
)

type RecommendationPipelineConfig struct {
	IndexBatchSize     int
	CandidateLimit     int
	Now                func() time.Time
	CatalogMutex       *sync.Mutex
	MetadataEnrichment *MetadataEnrichmentWorkflowHandler
	MetadataSource     string
	Reranker           RecommendationSnapshotReranker
}

type RecommendationPipeline struct {
	store                      *Store
	indexBatchSize             int
	candidateLimit             int
	now                        func() time.Time
	catalogMutex               *sync.Mutex
	metadataEnrichment         *MetadataEnrichmentWorkflowHandler
	metadataSource             string
	reranker                   RecommendationSnapshotReranker
	modelVersion               string
	executionMu                sync.Mutex
	metadataRefreshMu          sync.Mutex
	metadataRefreshAfterWorkID string
	metadataSkipMu             sync.Mutex
	metadataSkipped            int
	metadataNextSkipLog        time.Time
}

type recommendationIndexWorkflowHandler struct {
	pipeline *RecommendationPipeline
}

type recommendationBuildWorkflowHandler struct {
	pipeline *RecommendationPipeline
}

type recommendationIndexJobInput struct {
	ProviderID         int64  `json:"provider_id"`
	ExpectedGeneration int64  `json:"expected_generation"`
	AfterMediaID       string `json:"after_media_id,omitempty"`
	BatchSize          int    `json:"batch_size"`
	Pass               int    `json:"pass"`
	Complete           bool   `json:"complete,omitempty"`
}

type recommendationBuildJobInput struct {
	ReplacesRevision     int64  `json:"replaces_revision,omitempty"`
	ProfileID            string `json:"profile_id"`
	ProviderID           int64  `json:"provider_id"`
	ExpectedGeneration   int64  `json:"expected_generation"`
	IndexCompletionJobID int64  `json:"index_completion_job_id"`
	DirtyRevision        int64  `json:"dirty_revision"`
	RefreshEpochMS       int64  `json:"refresh_epoch_ms"`
	RequestedAtMS        int64  `json:"requested_at_ms"`
	ModelVersion         string `json:"model_version"`
	RecommendationPolicy string `json:"recommendation_policy"`
	CandidateLimit       int    `json:"candidate_limit"`
}

type recommendationMediaPageItem struct {
	MediaID               string
	SourceHash            string
	IndexedSourceHash     string
	IdentityHash          string
	IndexedIdentityHash   string
	InputHash             string
	IndexedInputHash      string
	IndexedMatchAlgorithm string
	IndexState            string
	MediaType             string
	Title                 string
	Year                  int
	RuntimeMS             int64
	Genre                 string
	Cast                  string
	Director              string
	Rating                float64
	HasRating             bool
	AddedAtMS             int64
	HasAddedAt            bool
	ExistingWorkID        string
	ExistingOfferID       string
	Metadata              map[string]string
	Playable              bool
}

var errRecommendationGenerationSuperseded = errors.New("recommendation generation was superseded")
var errRecommendationGenerationMoved = errors.New("provider generation moved before recommendation enqueue")
var errRecommendationGenerationStateMoved = errors.New("recommendation generation state moved during recovery")

func (p *RecommendationPipeline) handleIndexCompletion(
	ctx context.Context,
	job WorkflowJob,
	input recommendationIndexJobInput,
	observedAt time.Time,
) *WorkflowFailure {
	hasRemaining, err := p.hasRecommendationMediaAfter(ctx, input)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation index completion could not be verified", 0)
	}
	if hasRemaining {
		next := input
		next.Complete = false
		if _, _, err := p.enqueueIndex(ctx, next); err != nil {
			return recommendationPipelineFailure("CHILD_ENQUEUE_ERROR", "remaining recommendation index page could not be enqueued", time.Second)
		}
		return recommendationPipelineFailure("INDEX_NOT_COMPLETE", "recommendation index completion moved", time.Second)
	}
	result, err := p.store.db.ExecContext(ctx, `
		UPDATE recommendation_pipeline_generations
		SET status='COMPLETE', current_job_id=?, completion_job_id=?, completed_at=?, updated_at=?
		WHERE provider_id=? AND generation=? AND index_algorithm_version=? AND status='INDEXING'
	`, job.ID, job.ID, p.nowMS(), p.nowMS(), input.ProviderID, input.ExpectedGeneration,
		recommendationIndexAlgorithmVersion)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation index completion could not be recorded", 0)
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation index completion could not be recorded", 0)
	}
	if changed != 1 {
		state, found, loadErr := p.loadGenerationState(ctx, input.ProviderID, input.ExpectedGeneration)
		if loadErr != nil {
			return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation generation state could not be read", 0)
		}
		if !found || state.Status == "SUPERSEDED" {
			return nil
		}
		if state.Status != "COMPLETE" {
			return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation generation completion is inconsistent", 0)
		}
		// An at-least-once page may have enqueued two equivalent completion
		// markers after a lease expiry. The first successful marker is the
		// authoritative fence; later markers are successful no-ops.
		return nil
	}
	// Builds for the new generation must rank its newly indexed works.
	p.store.invalidateRecommendationCatalogIndex()
	if err := p.enqueueAllCurrentBuilds(
		ctx, input.ProviderID, input.ExpectedGeneration, observedAt, job.ID,
	); err != nil {
		return recommendationPipelineFailure("CHILD_ENQUEUE_ERROR", "recommendation snapshot build could not be enqueued", time.Second)
	}
	return nil
}

func (p *RecommendationPipeline) processIndexPage(
	ctx context.Context,
	input recommendationIndexJobInput,
	observedAt time.Time,
) error {
	page, hasMore, err := p.loadRecommendationMediaPage(ctx, input)
	if err != nil {
		return err
	}
	skipped := 0
	err = withSQLTransaction(ctx, p.store.db, func(tx *sql.Tx) error {
		var generation int64
		if err := tx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, input.ProviderID).Scan(&generation); err != nil {
			return err
		}
		if generation != input.ExpectedGeneration {
			return errRecommendationGenerationSuperseded
		}
		metadataRequests := make(map[string]EnrichmentRequest)
		for _, media := range page {
			if media.IndexState == "REVIEW_REQUIRED" {
				if _, err := tx.ExecContext(ctx, `
					UPDATE recommendation_catalog_index_state
					SET state='REVIEW_REQUIRED', observed_identity_hash=?, observed_input_hash=?,
						review_reason='IDENTITY_INPUT_CHANGED', index_algorithm_version=?, updated_at=?
					WHERE provider_id=? AND media_id=?
				`, media.IdentityHash, media.InputHash, recommendationIndexAlgorithmVersion, p.nowMS(),
					input.ProviderID, media.MediaID); err != nil {
					return err
				}
				continue
			}
			offeringInput := recommendationOfferingInput(input.ProviderID, media.MediaID, media.Metadata, observedAt)
			record, indexErr := indexCatalogOfferingTx(ctx, tx, offeringInput)
			if errors.Is(indexErr, ErrInvalidRecommendationSnapshot) {
				if _, err := tx.ExecContext(ctx, `
					UPDATE recommendation_catalog_index_state
					SET state='REVIEW_REQUIRED', review_reason='INVALID_PROVIDER_RECORD',
						index_algorithm_version=?, updated_at=?
					WHERE provider_id=? AND media_id=?
				`, recommendationIndexAlgorithmVersion, p.nowMS(), input.ProviderID, media.MediaID); err != nil {
					return err
				}
				continue
			}
			if indexErr != nil {
				return indexErr
			}
			if _, err := tx.ExecContext(ctx, `
				UPDATE recommendation_catalog_index_state
				SET state='INDEXED', indexed_source_hash=?, observed_source_hash=?,
					indexed_identity_hash=?, observed_identity_hash=?,
					indexed_input_hash=?, observed_input_hash=?,
					index_algorithm_version=?, canonical_match_algorithm_version=?,
					work_id=?, offer_id=?, indexed_generation=?, review_reason='', indexed_at=?, updated_at=?
				WHERE provider_id=? AND media_id=?
			`, media.SourceHash, media.SourceHash, media.IdentityHash, media.IdentityHash,
				media.InputHash, media.InputHash,
				recommendationIndexAlgorithmVersion, record.MatchAlgorithmVersion, record.WorkID,
				record.OfferID, input.ExpectedGeneration, p.nowMS(), p.nowMS(), input.ProviderID, media.MediaID); err != nil {
				return err
			}
			if p.metadataEnrichment != nil && media.Playable {
				presentation := parseProviderSearchTitle(media.Title)
				title := strings.TrimSpace(presentation.CanonicalTitle)
				if title == "" || presentation.Confidence < 0.80 {
					title = strings.TrimSpace(media.Title)
				}
				year := media.Year
				if year == 0 && presentation.Year != nil {
					year = *presentation.Year
				}
				request := EnrichmentRequest{
					WorkID: record.WorkID, MediaType: media.MediaType, Title: title, Year: year,
					ExternalIDs: normalizedExternalIdentities(offeringInput.ExternalIDs),
					Fields:      append([]MetadataField(nil), tmdbDiscoveryMetadataFields...),
				}
				if current, found := metadataRequests[record.WorkID]; found {
					request.ExternalIDs = normalizedExternalIdentities(append(current.ExternalIDs, request.ExternalIDs...))
					if current.Year > 0 && request.Year == 0 {
						request.Year = current.Year
					}
					if current.Title < request.Title {
						request.Title = current.Title
					}
				}
				metadataRequests[record.WorkID] = request
			}
		}
		if p.metadataEnrichment != nil && len(metadataRequests) > 0 {
			workIDs := make([]string, 0, len(metadataRequests))
			for workID := range metadataRequests {
				workIDs = append(workIDs, workID)
			}
			sort.Strings(workIDs)
			for _, workID := range workIDs {
				if _, _, err := p.metadataEnrichment.enqueueWithExecutor(
					ctx, tx, p.metadataSource, []EnrichmentRequest{metadataRequests[workID]}, time.Time{},
				); err != nil {
					if errors.Is(err, errInvalidEnrichmentRequest) {
						skipped++
						continue
					}
					return err
				}
			}
		}
		next := input
		next.AfterMediaID = ""
		if len(page) > 0 {
			next.AfterMediaID = page[len(page)-1].MediaID
		}
		if !hasMore {
			next.Complete = true
		}
		nextJob, _, err := p.enqueueIndexWithExecutor(ctx, tx, next)
		if err != nil {
			return err
		}
		result, err := tx.ExecContext(ctx, `
			UPDATE recommendation_pipeline_generations
			SET after_media_id=?, current_job_id=?, updated_at=?
			WHERE provider_id=? AND generation=? AND index_algorithm_version=? AND status='INDEXING'
		`, next.AfterMediaID, nextJob.ID, p.nowMS(), input.ProviderID,
			input.ExpectedGeneration, recommendationIndexAlgorithmVersion)
		if err != nil {
			return err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if changed != 1 {
			return errRecommendationGenerationSuperseded
		}
		return nil
	})
	if err == nil {
		p.logSkippedMetadataRequests(skipped)
	}
	return err
}

type recommendationGenerationState struct {
	Status          string
	IndexPass       int
	CurrentJobID    int64
	CompletionJobID int64
}

func (p *RecommendationPipeline) nowMS() int64 {
	return p.now().UTC().Truncate(time.Millisecond).UnixMilli()
}

func (p *RecommendationPipeline) loadGenerationState(
	ctx context.Context, providerID, generation int64,
) (recommendationGenerationState, bool, error) {
	var state recommendationGenerationState
	var current, completion sql.NullInt64
	err := p.store.db.QueryRowContext(ctx, `
		SELECT status, index_pass, current_job_id, completion_job_id
		FROM recommendation_pipeline_generations
		WHERE provider_id=? AND generation=? AND index_algorithm_version=?
	`, providerID, generation, recommendationIndexAlgorithmVersion).Scan(
		&state.Status, &state.IndexPass, &current, &completion,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return state, false, nil
	}
	if err != nil {
		return state, false, err
	}
	state.CurrentJobID = current.Int64
	state.CompletionJobID = completion.Int64
	return state, true, nil
}

func NewRecommendationPipeline(store *Store, config RecommendationPipelineConfig) (*RecommendationPipeline, error) {
	if store == nil || store.db == nil {
		return nil, errors.New("recommendation pipeline store is required")
	}
	batchSize := config.IndexBatchSize
	if batchSize <= 0 {
		batchSize = defaultRecommendationIndexBatchSize
	}
	if batchSize > maximumRecommendationIndexBatchSize {
		return nil, fmt.Errorf("recommendation index batch cannot exceed %d", maximumRecommendationIndexBatchSize)
	}
	candidateLimit := config.CandidateLimit
	if candidateLimit <= 0 {
		candidateLimit = maximumSnapshotCandidateWorks
	}
	if candidateLimit > maximumSnapshotCandidateWorks {
		candidateLimit = maximumSnapshotCandidateWorks
	}
	now := config.Now
	if now == nil {
		now = time.Now
	}
	metadataSource := strings.ToLower(strings.TrimSpace(config.MetadataSource))
	if config.MetadataEnrichment != nil && metadataSource == "" {
		metadataSource = tmdbMetadataSourceName
	}
	modelVersion := recommendationPipelineModelVersion
	if config.Reranker != nil {
		version := strings.TrimSpace(config.Reranker.Version())
		if version == "" || len(version) > 96 || !safeSnapshotIdentifier(version) || publishedArm(modelVersion+"~"+version) != "baseline" {
			return nil, errors.New("recommendation reranker version must be a safe identifier")
		}
		modelVersion += "~" + version
	}
	return &RecommendationPipeline{
		store: store, indexBatchSize: batchSize, candidateLimit: candidateLimit,
		now: now, catalogMutex: config.CatalogMutex,
		metadataEnrichment: config.MetadataEnrichment,
		metadataSource:     metadataSource,
		reranker:           config.Reranker,
		modelVersion:       modelVersion,
	}, nil
}

func (p *RecommendationPipeline) Handlers() []WorkflowHandler {
	return []WorkflowHandler{
		recommendationIndexWorkflowHandler{pipeline: p},
		recommendationBuildWorkflowHandler{pipeline: p},
	}
}

// EnqueueCurrentCatalog reconciles the durable pipeline with the provider's
// current generation. No job is created before the first catalog publication.
func (p *RecommendationPipeline) EnqueueCurrentCatalog(ctx context.Context) (WorkflowJob, bool, error) {
	providerID, generation, observedAt, err := p.currentProviderGeneration(ctx)
	if errors.Is(err, sql.ErrNoRows) {
		return WorkflowJob{}, false, nil
	}
	if err != nil {
		return WorkflowJob{}, false, err
	}
	if generation <= 0 {
		return WorkflowJob{}, false, nil
	}
	state, found, err := p.loadGenerationState(ctx, providerID, generation)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	if !found {
		job, inserted, enqueueErr := p.EnqueueGeneration(ctx, providerID, generation, observedAt)
		if enqueueErr != nil || job.State != WorkflowJobSucceeded {
			return job, inserted, enqueueErr
		}
		// A v7 rollback/reapply deliberately retains workflow history while
		// recreating generation state. The pass-1 deduplication key can therefore
		// resolve to its old terminal job; recover with a new pass instead of
		// leaving the recreated generation permanently INDEXING.
		state, found, err = p.loadGenerationState(ctx, providerID, generation)
		if err != nil {
			return WorkflowJob{}, false, err
		}
		if !found {
			return WorkflowJob{}, false, errors.New("recommendation generation disappeared after enqueue")
		}
		return p.recoverSucceededCurrentIndex(ctx, providerID, generation, state)
	}
	if state.Status == "COMPLETE" && state.CompletionJobID > 0 {
		return p.enqueueCurrentBuild(
			ctx, defaultProfileID, providerID, generation, observedAt, state.CompletionJobID, 0,
		)
	}
	if state.CurrentJobID <= 0 {
		return WorkflowJob{}, false, errors.New("recommendation generation has no current job")
	}
	job, err := workflowJobByID(ctx, p.store.db, state.CurrentJobID)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	if job.State == WorkflowJobSucceeded && (state.Status == "PENDING" || state.Status == "INDEXING") {
		return p.recoverSucceededCurrentIndex(ctx, providerID, generation, state)
	}
	if job.State == WorkflowJobDead && state.Status != "DEAD" {
		_, err = p.store.db.ExecContext(ctx, `
			UPDATE recommendation_pipeline_generations
			SET status='DEAD', updated_at=?
			WHERE provider_id=? AND generation=? AND index_algorithm_version=?
		`, p.nowMS(), providerID, generation, recommendationIndexAlgorithmVersion)
		if err != nil {
			return WorkflowJob{}, false, err
		}
	}
	if state.Status == "DEAD" && job.State != WorkflowJobDead {
		_, err = p.store.db.ExecContext(ctx, `
			UPDATE recommendation_pipeline_generations
			SET status='INDEXING', updated_at=?
			WHERE provider_id=? AND generation=? AND index_algorithm_version=?
		`, p.nowMS(), providerID, generation, recommendationIndexAlgorithmVersion)
		if err != nil {
			return WorkflowJob{}, false, err
		}
	}
	return job, false, nil
}

// recoverSucceededCurrentIndex repairs the only terminal-current invariant the
// normal index chain cannot produce: PENDING/INDEXING generation state pointing
// at a SUCCEEDED job. Migration v7 rollback/reapply can create it because the
// pipeline tables are rebuilt while the durable workflow history is retained.
// A new pass gives every recovery job a distinct deduplication identity.
func (p *RecommendationPipeline) recoverSucceededCurrentIndex(
	ctx context.Context,
	providerID int64,
	generation int64,
	state recommendationGenerationState,
) (WorkflowJob, bool, error) {
	for {
		if state.IndexPass <= 0 || state.CurrentJobID <= 0 {
			return WorkflowJob{}, false, errors.New("recommendation generation cannot recover its current index job")
		}
		input := recommendationIndexJobInput{
			ProviderID: providerID, ExpectedGeneration: generation,
			BatchSize: p.indexBatchSize, Pass: state.IndexPass + 1,
		}
		var job WorkflowJob
		var inserted bool
		err := withSQLTransaction(ctx, p.store.db, func(tx *sql.Tx) error {
			var currentGeneration int64
			if err := tx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, providerID).Scan(
				&currentGeneration,
			); err != nil {
				return err
			}
			if currentGeneration != generation {
				return errRecommendationGenerationMoved
			}
			var enqueueErr error
			job, inserted, enqueueErr = p.enqueueIndexWithExecutor(ctx, tx, input)
			if enqueueErr != nil {
				return enqueueErr
			}
			result, updateErr := tx.ExecContext(ctx, `
				UPDATE recommendation_pipeline_generations
				SET status='INDEXING', index_pass=?, after_media_id='', current_job_id=?,
					completion_job_id=NULL, completed_at=NULL, updated_at=?
				WHERE provider_id=? AND generation=? AND index_algorithm_version=?
					AND status IN ('PENDING', 'INDEXING') AND index_pass=? AND current_job_id=?
			`, input.Pass, job.ID, p.nowMS(), providerID, generation,
				recommendationIndexAlgorithmVersion, state.IndexPass, state.CurrentJobID)
			if updateErr != nil {
				return updateErr
			}
			changed, updateErr := result.RowsAffected()
			if updateErr != nil {
				return updateErr
			}
			if changed != 1 {
				return errRecommendationGenerationStateMoved
			}
			return nil
		})
		if errors.Is(err, errRecommendationGenerationMoved) ||
			errors.Is(err, errRecommendationGenerationStateMoved) {
			return p.EnqueueCurrentCatalog(ctx)
		}
		if err != nil || job.State != WorkflowJobSucceeded {
			return job, inserted, err
		}

		// Repeated rollback/reapply cycles can leave several historical root
		// passes terminal. Skip all of them in this reconciliation rather than
		// waiting one 30-second cycle per retained pass.
		var found bool
		state, found, err = p.loadGenerationState(ctx, providerID, generation)
		if err != nil {
			return WorkflowJob{}, false, err
		}
		if !found {
			return WorkflowJob{}, false, errors.New("recommendation generation disappeared during recovery")
		}
	}
}

// EnqueueGeneration creates the stable root for one published catalog. The
// exact same generation returns the existing durable job across restarts.
func (p *RecommendationPipeline) EnqueueGeneration(
	ctx context.Context,
	providerID int64,
	generation int64,
	observedAt time.Time,
) (WorkflowJob, bool, error) {
	if providerID <= 0 || generation <= 0 {
		return WorkflowJob{}, false, errors.New("provider_id and generation must be positive")
	}
	input := recommendationIndexJobInput{
		ProviderID: providerID, ExpectedGeneration: generation,
		BatchSize: p.indexBatchSize, Pass: 1,
	}
	var job WorkflowJob
	var inserted bool
	err := withSQLTransaction(ctx, p.store.db, func(tx *sql.Tx) error {
		nowMS := p.nowMS()
		var currentGeneration int64
		if err := tx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, providerID).Scan(
			&currentGeneration,
		); err != nil {
			return err
		}
		if currentGeneration != generation {
			return errRecommendationGenerationMoved
		}
		if _, err := tx.ExecContext(ctx, `
			UPDATE recommendation_pipeline_generations
			SET status='SUPERSEDED', updated_at=?
			WHERE provider_id=? AND index_algorithm_version=? AND generation<?
				AND status NOT IN ('COMPLETE', 'DEAD', 'SUPERSEDED')
		`, nowMS, providerID, recommendationIndexAlgorithmVersion, generation); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO recommendation_pipeline_generations(
				provider_id, generation, index_algorithm_version, status, index_pass,
				observed_at, created_at, updated_at
			) VALUES(?, ?, ?, 'PENDING', 1, ?, ?, ?)
			ON CONFLICT(provider_id, generation, index_algorithm_version) DO NOTHING
		`, providerID, generation, recommendationIndexAlgorithmVersion,
			observedAt.UTC().UnixMilli(), nowMS, nowMS); err != nil {
			return err
		}
		// Give each index algorithm one bounded pass over an unchanged catalog.
		// This backfills newly introduced canonicalization and enrichment work
		// without requiring a provider generation change. Rows the pass leaves
		// for review record the algorithm too, so later generations skip them.
		if _, err := tx.ExecContext(ctx, `
			UPDATE recommendation_catalog_index_state AS state
			SET state='DIRTY', review_reason='', updated_at=?
			WHERE state.provider_id=? AND state.index_algorithm_version<>?
				AND EXISTS (
					SELECT 1 FROM media
					WHERE media.provider_id=state.provider_id
						AND media.id=state.media_id AND media.generation=?
				)
		`, nowMS, providerID, recommendationIndexAlgorithmVersion, generation); err != nil {
			return err
		}
		var err error
		job, inserted, err = p.enqueueIndexWithExecutor(ctx, tx, input)
		if err != nil {
			return err
		}
		result, err := tx.ExecContext(ctx, `
			UPDATE recommendation_pipeline_generations
			SET status='INDEXING', current_job_id=?, updated_at=?
			WHERE provider_id=? AND generation=? AND index_algorithm_version=?
				AND status IN ('PENDING', 'INDEXING')
		`, job.ID, nowMS, providerID, generation, recommendationIndexAlgorithmVersion)
		if err != nil {
			return err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if changed == 0 {
			// An already-complete/dead generation is monotonic. Return its current
			// durable job without reactivating it below.
			return nil
		}
		return nil
	})
	if errors.Is(err, errRecommendationGenerationMoved) {
		return p.EnqueueCurrentCatalog(ctx)
	}
	return job, inserted, err
}

// EnqueueDefaultProfileSnapshot is the interaction-trigger contract. Calling
// it after an accepted interaction effect captures the durable profile
// revision, so repeated calls without a taste or availability change dedupe.
func (p *RecommendationPipeline) EnqueueDefaultProfileSnapshot(ctx context.Context) (WorkflowJob, bool, error) {
	return p.EnqueueProfileSnapshot(ctx, defaultProfileID)
}

func (p *RecommendationPipeline) EnqueueProfileSnapshot(
	ctx context.Context,
	profileID string,
) (WorkflowJob, bool, error) {
	if _, err := profileByID(ctx, p.store.db, profileID); err != nil {
		return WorkflowJob{}, false, err
	}
	return p.enqueueProfileSnapshot(ctx, profileID, 0)
}

// enqueueProfileSnapshot schedules the profile's build for the current catalog.
// finishingJobID names a build job that is completing and therefore no longer
// holds the profile's single in-flight build.
func (p *RecommendationPipeline) enqueueProfileSnapshot(
	ctx context.Context,
	profileID string,
	finishingJobID int64,
) (WorkflowJob, bool, error) {
	providerID, generation, observedAt, err := p.currentProviderGeneration(ctx)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	state, found, err := p.loadGenerationState(ctx, providerID, generation)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	if !found || state.Status != "COMPLETE" || state.CompletionJobID <= 0 {
		return p.EnqueueCurrentCatalog(ctx)
	}
	return p.enqueueCurrentBuild(
		ctx, profileID, providerID, generation, observedAt, state.CompletionJobID, finishingJobID,
	)
}

func (p *RecommendationPipeline) EnqueueAllProfileSnapshots(ctx context.Context) error {
	providerID, generation, observedAt, err := p.currentProviderGeneration(ctx)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil || generation <= 0 {
		return err
	}
	state, found, err := p.loadGenerationState(ctx, providerID, generation)
	if err != nil {
		return err
	}
	if !found || state.Status != "COMPLETE" || state.CompletionJobID <= 0 {
		return nil
	}
	return p.enqueueAllCurrentBuilds(ctx, providerID, generation, observedAt, state.CompletionJobID)
}

type recommendationMetadataRefreshCandidate struct {
	WorkID      string
	MediaType   string
	Title       string
	Year        int
	ExternalIDs []ExternalIdentity
}

// EnqueueMetadataRefreshPage walks current playable works with a keyset cursor.
// Enrichment jobs are bucketed by the adapter fact TTL, so unmatched works do
// not hammer the upstream while expired facts become eligible again.
func (p *RecommendationPipeline) EnqueueMetadataRefreshPage(ctx context.Context) (int, int, error) {
	if p == nil || p.metadataEnrichment == nil {
		return 0, 0, nil
	}
	p.metadataRefreshMu.Lock()
	defer p.metadataRefreshMu.Unlock()
	_, descriptor, source, err := p.metadataEnrichment.sourceAdapter(p.metadataSource)
	if err != nil {
		return 0, 0, err
	}
	now := p.now().UTC().Truncate(time.Millisecond)
	load := func(after string) ([]recommendationMetadataRefreshCandidate, error) {
		rows, err := p.store.db.QueryContext(ctx, `
			SELECT w.work_id, w.media_type, w.display_title, w.identity_year
			FROM content_works w
			WHERE w.work_id>?
				AND EXISTS (
					SELECT 1
					FROM catalog_offerings offering
					JOIN recommendation_catalog_index_state index_state
						ON index_state.provider_id=offering.provider_id
						AND index_state.media_id=offering.media_id
						AND index_state.work_id=offering.work_id
						AND index_state.offer_id=offering.offer_id
						AND index_state.state='INDEXED'
					JOIN media m ON m.id=offering.media_id AND m.provider_id=offering.provider_id
					JOIN providers provider ON provider.id=m.provider_id AND provider.generation=m.generation
					WHERE offering.work_id=w.work_id AND m.hidden=0
						AND (m.type='SERIES' OR trim(m.stream_url)<>'')
				)
				AND NOT EXISTS (
					SELECT 1 FROM metadata_facts fact
					WHERE fact.work_id=w.work_id AND fact.source=? AND fact.field='title'
						AND fact.source_version=? AND fact.observed_at<=?
						AND (fact.expires_at IS NULL OR fact.expires_at>?)
				)
			ORDER BY w.work_id
			LIMIT ?
		`, after, source, strings.TrimSpace(descriptor.AlgorithmVersion), now.UnixMilli(),
			now.UnixMilli(), recommendationMetadataRefreshPage)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		result := make([]recommendationMetadataRefreshCandidate, 0, recommendationMetadataRefreshPage)
		for rows.Next() {
			var candidate recommendationMetadataRefreshCandidate
			if err := rows.Scan(&candidate.WorkID, &candidate.MediaType, &candidate.Title, &candidate.Year); err != nil {
				return nil, err
			}
			result = append(result, candidate)
		}
		return result, rows.Err()
	}
	candidates, err := load(p.metadataRefreshAfterWorkID)
	if err != nil {
		return 0, 0, err
	}
	if len(candidates) == 0 && p.metadataRefreshAfterWorkID != "" {
		candidates, err = load("")
		if err != nil {
			return 0, 0, err
		}
	}
	if len(candidates) == 0 {
		p.metadataRefreshAfterWorkID = ""
		return 0, 0, nil
	}
	workIDs := make([]string, len(candidates))
	byWorkID := make(map[string]*recommendationMetadataRefreshCandidate, len(candidates))
	for index := range candidates {
		workIDs[index] = candidates[index].WorkID
		byWorkID[candidates[index].WorkID] = &candidates[index]
	}
	externalRows, err := p.store.db.QueryContext(ctx, `
		SELECT work_id, source, external_id
		FROM content_work_external_identities
		WHERE work_id IN (`+placeholders(len(workIDs))+`)
		ORDER BY work_id, source, external_id
	`, stringArguments(workIDs)...)
	if err != nil {
		return 0, 0, err
	}
	for externalRows.Next() {
		var workID string
		var identity ExternalIdentity
		if err := externalRows.Scan(&workID, &identity.Source, &identity.ID); err != nil {
			externalRows.Close()
			return 0, 0, err
		}
		if candidate := byWorkID[workID]; candidate != nil && len(candidate.ExternalIDs) < maximumMetadataExternalIDs {
			candidate.ExternalIDs = append(candidate.ExternalIDs, identity)
		}
	}
	if err := externalRows.Close(); err != nil {
		return 0, 0, err
	}
	if err := externalRows.Err(); err != nil {
		return 0, 0, err
	}

	enqueued, skipped := 0, 0
	err = withSQLTransaction(ctx, p.store.db, func(tx *sql.Tx) error {
		for _, candidate := range candidates {
			_, inserted, err := p.metadataEnrichment.enqueueWithExecutor(ctx, tx, source, []EnrichmentRequest{{
				WorkID: candidate.WorkID, MediaType: candidate.MediaType, Title: candidate.Title,
				Year: candidate.Year, ExternalIDs: normalizedExternalIdentities(candidate.ExternalIDs),
				Fields: append([]MetadataField(nil), tmdbDiscoveryMetadataFields...),
			}}, time.Time{})
			if errors.Is(err, errInvalidEnrichmentRequest) {
				skipped++
				continue
			}
			if err != nil {
				return err
			}
			if inserted {
				enqueued++
			}
		}
		return nil
	})
	if err != nil {
		return len(candidates), 0, err
	}
	p.metadataRefreshAfterWorkID = candidates[len(candidates)-1].WorkID
	p.logSkippedMetadataRequests(skipped)
	return len(candidates), enqueued, nil
}

// Both enqueue paths report committed skips. Never log provider metadata.
func (p *RecommendationPipeline) logSkippedMetadataRequests(count int) {
	p.metadataSkipMu.Lock()
	defer p.metadataSkipMu.Unlock()
	p.metadataSkipped += count
	now := p.now()
	if p.metadataSkipped > 0 && !now.Before(p.metadataNextSkipLog) {
		log.Printf("event=recommendation_metadata_skipped count=%d", p.metadataSkipped)
		p.metadataSkipped = 0
		p.metadataNextSkipLog = now.Add(time.Hour)
	}
}

func stringArguments(values []string) []any {
	result := make([]any, len(values))
	for index, value := range values {
		result[index] = value
	}
	return result
}

func (recommendationIndexWorkflowHandler) JobType() string {
	return RecommendationIndexWorkflowJobType
}

func (h recommendationIndexWorkflowHandler) HandleWorkflowJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	return h.pipeline.handleIndexJob(ctx, job)
}

func (recommendationBuildWorkflowHandler) JobType() string {
	return RecommendationBuildWorkflowJobType
}

func (h recommendationBuildWorkflowHandler) HandleWorkflowJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	return h.pipeline.handleBuildJob(ctx, job)
}

func (p *RecommendationPipeline) handleIndexJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	if job.JobType != RecommendationIndexWorkflowJobType || job.Source != RecommendationWorkflowSource ||
		job.AlgorithmVersion != recommendationIndexAlgorithmVersion {
		return recommendationPipelineFailure("INVALID_JOB_CONTRACT", "recommendation index job contract is invalid", 0)
	}
	input, err := decodeRecommendationIndexInput(job.InputJSON)
	if err != nil {
		return recommendationPipelineFailure("MALFORMED_JOB_INPUT", "recommendation index job input is invalid", 0)
	}

	p.executionMu.Lock()
	defer p.executionMu.Unlock()
	if p.catalogMutex != nil {
		p.catalogMutex.Lock()
		defer p.catalogMutex.Unlock()
	}
	currentProvider, currentGeneration, observedAt, err := p.currentProviderGeneration(ctx)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "current catalog generation could not be read", 0)
	}
	if currentProvider != input.ProviderID || currentGeneration != input.ExpectedGeneration {
		if _, _, err := p.EnqueueCurrentCatalog(ctx); err != nil {
			return recommendationPipelineFailure("RECONCILE_ERROR", "current catalog could not be reconciled", time.Second)
		}
		return nil
	}
	state, found, err := p.loadGenerationState(ctx, input.ProviderID, input.ExpectedGeneration)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation generation state could not be read", 0)
	}
	if !found || state.Status == "SUPERSEDED" {
		return nil
	}
	if state.Status == "DEAD" {
		if state.CurrentJobID != job.ID || job.State != WorkflowJobLeased {
			return nil
		}
		if _, err := p.store.db.ExecContext(ctx, `
			UPDATE recommendation_pipeline_generations
			SET status='INDEXING', updated_at=?
			WHERE provider_id=? AND generation=? AND index_algorithm_version=?
				AND status='DEAD' AND current_job_id=?
		`, p.nowMS(), input.ProviderID, input.ExpectedGeneration,
			recommendationIndexAlgorithmVersion, job.ID); err != nil {
			return recommendationPipelineFailure("PERSISTENCE_ERROR", "requeued recommendation generation could not resume", 0)
		}
	}
	if input.Complete {
		return p.handleIndexCompletion(ctx, job, input, observedAt)
	}
	if err := p.processIndexPage(ctx, input, observedAt); errors.Is(err, errRecommendationGenerationSuperseded) {
		if _, _, err := p.EnqueueCurrentCatalog(ctx); err != nil {
			return recommendationPipelineFailure("RECONCILE_ERROR", "current catalog could not be reconciled", time.Second)
		}
		return nil
	} else if err != nil {
		return recommendationPipelineFailure("INDEX_ERROR", "recommendation catalog page could not be indexed", 0)
	}
	return nil
}

func (p *RecommendationPipeline) handleBuildJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	if job.JobType != RecommendationBuildWorkflowJobType || job.Source != RecommendationWorkflowSource ||
		job.AlgorithmVersion != recommendationBuildAlgorithmVersion {
		return recommendationPipelineFailure("INVALID_JOB_CONTRACT", "recommendation build job contract is invalid", 0)
	}
	input, err := decodeRecommendationBuildInput(job.InputJSON)
	if err != nil {
		return recommendationPipelineFailure("MALFORMED_JOB_INPUT", "recommendation build job input is invalid", 0)
	}

	p.executionMu.Lock()
	defer p.executionMu.Unlock()
	if p.catalogMutex != nil {
		p.catalogMutex.Lock()
		defer p.catalogMutex.Unlock()
	}
	// Only the profile's current build may publish. Scheduling never replaces a
	// build that is still queued, leased or waiting to retry, so a job that is
	// not current was superseded before it started and has nothing to do.
	var currentBuildJobID sql.NullInt64
	err = p.store.db.QueryRowContext(ctx, `
		SELECT current_build_job_id FROM recommendation_profile_pipeline_state WHERE profile_id=?
	`, input.ProfileID).Scan(&currentBuildJobID)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "current recommendation build could not be read", 0)
	}
	if !currentBuildJobID.Valid || currentBuildJobID.Int64 != job.ID {
		return nil
	}
	currentProvider, currentGeneration, _, err := p.currentProviderGeneration(ctx)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "current catalog generation could not be read", 0)
	}
	if currentProvider != input.ProviderID || currentGeneration != input.ExpectedGeneration {
		if _, _, err := p.enqueueProfileSnapshot(ctx, input.ProfileID, job.ID); err != nil {
			return recommendationPipelineFailure("RECONCILE_ERROR", "current catalog could not be reconciled", time.Second)
		}
		return nil
	}
	completionReady, err := p.indexCompletionSucceeded(ctx, input)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation index completion could not be read", 0)
	}
	if !completionReady {
		return recommendationPipelineFailure("INDEX_NOT_COMPLETE", "recommendation index completion is not durable", time.Second)
	}
	arm, err := p.store.recommendationArm(ctx, p.store.db, input.ProfileID)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation assignment unavailable", 0)
	}
	if input.ModelVersion != modelInArm(p.modelVersion, arm) {
		if _, _, err := p.enqueueProfileSnapshot(ctx, input.ProfileID, job.ID); err != nil {
			return recommendationPipelineFailure("RECONCILE_ERROR", "current recommendation model could not be reconciled", time.Second)
		}
		return nil
	}
	currentRefreshEpoch := p.refreshEpoch(p.now())
	if input.RefreshEpochMS != currentRefreshEpoch {
		if _, _, err := p.enqueueProfileSnapshot(ctx, input.ProfileID, job.ID); err != nil {
			return recommendationPipelineFailure("RECONCILE_ERROR", "current recommendation refresh could not be enqueued", time.Second)
		}
		return nil
	}
	// A build queued just before a new viewer's start snapshot was published
	// waits out that publication's cooldown without spending an attempt.
	if wait, err := p.startSnapshotCooldown(ctx, input.ProfileID, input.RefreshEpochMS); err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "start recommendation snapshot could not be read", 0)
	} else if wait > 0 {
		return &WorkflowFailure{
			Category: "START_SNAPSHOT_COOLDOWN", Message: "new viewer start snapshot is still in its cooldown",
			RetryAfter: wait, Deferred: true,
		}
	}
	// Feedback recorded after this job was queued is part of the build: its
	// events are durable before the revision moves, and the ranking reads them.
	// Record the revision read here, not the one requested, as published.
	revision, err := loadRecommendationProfileRevision(ctx, p.store.db, input.ProfileID)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation dirty revision could not be read", 0)
	}
	generatedAt := time.UnixMilli(input.RequestedAtMS).UTC()
	buildRequest := RecommendationSnapshotBuildRequest{
		ProfileID: input.ProfileID, ModelVersion: input.ModelVersion,
		BuildKey: recommendationBuildKey(input), GeneratedAt: generatedAt,
		ExpiresAt:   generatedAt.Add(recommendationSnapshotLifetime),
		ProviderIDs: []int64{input.ProviderID}, IncludeLocked: false,
		CandidateLimit: input.CandidateLimit, AlgorithmSalt: recommendationRankSalt(input),
		Reranker: p.reranker,
	}
	_, expectedSnapshotID, _, normalizeErr := normalizeSnapshotBuildRequest(buildRequest)
	if normalizeErr != nil {
		return recommendationPipelineFailure("INVALID_JOB_CONTRACT", "recommendation build request is invalid", 0)
	}
	// Only the current build reaches this point, so a newer active snapshot can
	// only be one published outside the pipeline, such as a new viewer's start
	// snapshot. This build replaces it and records the publication.
	//
	// A retry after publication reuses the snapshot an earlier attempt built;
	// it reflects only the revision this job was queued for.
	publishedRevision := revision.DirtyRevision
	if _, existingErr := p.store.loadRecommendationSnapshotByID(ctx, expectedSnapshotID, generatedAt); existingErr == nil {
		publishedRevision = input.DirtyRevision
	} else if !errors.Is(existingErr, ErrRecommendationSnapshotNotFound) {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "recommendation snapshot could not be read", 0)
	}
	published, err := p.store.BuildRecommendationSnapshot(ctx, buildRequest)
	if err != nil {
		return recommendationPipelineFailure("SNAPSHOT_BUILD_ERROR", "recommendation snapshot could not be published", 0)
	}
	result, err := p.store.db.ExecContext(ctx, `
		UPDATE recommendation_profile_pipeline_state
		SET published_dirty_revision=?, published_refresh_epoch=?, published_snapshot_id=?, updated_at=?
		WHERE profile_id=? AND current_build_job_id=?
	`, publishedRevision, input.RefreshEpochMS, published.SnapshotID, p.nowMS(), input.ProfileID, job.ID)
	if err != nil {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "published recommendation state could not be recorded", 0)
	}
	if changed, changeErr := result.RowsAffected(); changeErr != nil || changed != 1 {
		return recommendationPipelineFailure("PERSISTENCE_ERROR", "published recommendation state pointer changed", 0)
	}
	// Feedback that arrived during the build is a newer dirty revision. Its
	// follow-up build waits for the cooldown from this publication; a new UTC
	// day or ranking model is scheduled at once.
	if _, _, err := p.enqueueProfileSnapshot(ctx, input.ProfileID, job.ID); err != nil {
		return recommendationPipelineFailure("RECONCILE_ERROR", "new recommendation state could not be enqueued", time.Second)
	}
	return nil
}

func (p *RecommendationPipeline) enqueueIndex(
	ctx context.Context,
	input recommendationIndexJobInput,
) (WorkflowJob, bool, error) {
	if err := validateRecommendationIndexInput(input); err != nil {
		return WorkflowJob{}, false, err
	}
	stage := "page"
	if input.Complete {
		stage = "complete"
	}
	dedupKey := "generation:" + strconv.FormatInt(input.ProviderID, 10) + ":" +
		strconv.FormatInt(input.ExpectedGeneration, 10) + ":" + stage + ":" +
		strconv.Itoa(input.Pass) + ":" + stableIdentifier("cursor", input.AfterMediaID)
	return p.enqueueWorkflow(ctx, EnqueueWorkflowJob{
		JobType: RecommendationIndexWorkflowJobType, Source: RecommendationWorkflowSource,
		DedupKey: dedupKey, Input: input, AlgorithmVersion: recommendationIndexAlgorithmVersion,
		MaxAttempts: 8,
	})
}

func (p *RecommendationPipeline) enqueueIndexWithExecutor(
	ctx context.Context,
	executor workflowJobExecutor,
	input recommendationIndexJobInput,
) (WorkflowJob, bool, error) {
	if err := validateRecommendationIndexInput(input); err != nil {
		return WorkflowJob{}, false, err
	}
	stage := "page"
	if input.Complete {
		stage = "complete"
	}
	dedupKey := "generation:" + strconv.FormatInt(input.ProviderID, 10) + ":" +
		strconv.FormatInt(input.ExpectedGeneration, 10) + ":" + stage + ":" +
		strconv.Itoa(input.Pass) + ":" + stableIdentifier("cursor", input.AfterMediaID)
	return enqueueWorkflowJob(ctx, executor, EnqueueWorkflowJob{
		JobType: RecommendationIndexWorkflowJobType, Source: RecommendationWorkflowSource,
		DedupKey: dedupKey, Input: input, AlgorithmVersion: recommendationIndexAlgorithmVersion,
		MaxAttempts: 8,
	}, time.Now().UTC())
}

func (p *RecommendationPipeline) enqueueBuild(
	ctx context.Context,
	input recommendationBuildJobInput,
) (WorkflowJob, bool, error) {
	if err := validateRecommendationBuildInput(input); err != nil {
		return WorkflowJob{}, false, err
	}
	dedupKey := "profile:" + input.ProfileID + ":" + recommendationBuildKey(input)
	return p.enqueueWorkflow(ctx, EnqueueWorkflowJob{
		JobType: RecommendationBuildWorkflowJobType, Source: RecommendationWorkflowSource,
		DedupKey: dedupKey, Input: input, AlgorithmVersion: recommendationBuildAlgorithmVersion,
		MaxAttempts: 8,
	})
}

func (p *RecommendationPipeline) enqueueWorkflow(
	ctx context.Context,
	request EnqueueWorkflowJob,
) (WorkflowJob, bool, error) {
	return p.store.EnqueueWorkflowJob(ctx, request)
}

func (p *RecommendationPipeline) enqueueCurrentBuild(
	ctx context.Context,
	profileID string,
	providerID int64,
	generation int64,
	observedAt time.Time,
	completionJobID int64,
	finishingJobID int64,
) (WorkflowJob, bool, error) {
	input, err := p.buildInputForCurrentState(
		ctx, profileID, providerID, generation, observedAt, completionJobID,
	)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	header, headerErr := loadActiveRecommendationSnapshotHeader(ctx, p.store.db, profileID, p.now())
	if headerErr != nil && !errors.Is(headerErr, ErrRecommendationSnapshotNotFound) {
		return WorkflowJob{}, false, headerErr
	}
	if headerErr == nil && publishedArm(header.ModelVersion) != publishedArm(input.ModelVersion) {
		input.ReplacesRevision = header.Revision
	}
	expectedStateHash, err := recommendationBuildInputHash(input)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	var currentJobID sql.NullInt64
	var requestedStateHash, publishedSnapshotID string
	var requestedRevision, requestedEpoch, publishedEpoch, publishedRevision int64
	err = p.store.db.QueryRowContext(ctx, `
		SELECT current_build_job_id, requested_state_hash,
			requested_dirty_revision, requested_refresh_epoch,
			published_refresh_epoch, published_snapshot_id, published_dirty_revision
		FROM recommendation_profile_pipeline_state WHERE profile_id=?
	`, profileID).Scan(&currentJobID, &requestedStateHash, &requestedRevision, &requestedEpoch,
		&publishedEpoch, &publishedSnapshotID, &publishedRevision)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return WorkflowJob{}, false, err
	}
	// One build per profile. While the current build is queued, leased or
	// waiting to retry it owns the profile: it records its publication and then
	// reconciles again, so feedback that arrives meanwhile waits for the cooldown
	// from that publication instead of queueing a second build. A crashed
	// worker's lease expires into RETRY_WAIT or DEAD under the normal workflow
	// rules, so an abandoned build cannot hold the profile forever.
	if currentJobID.Valid && currentJobID.Int64 != finishingJobID {
		current, loadErr := workflowJobByID(ctx, p.store.db, currentJobID.Int64)
		if loadErr != nil && !errors.Is(loadErr, sql.ErrNoRows) {
			return WorkflowJob{}, false, loadErr
		}
		if loadErr == nil && recommendationBuildInFlight(current.State) {
			return current, false, nil
		}
	}
	keepCurrent := func() (WorkflowJob, bool, error) {
		if !currentJobID.Valid {
			return WorkflowJob{}, false, nil
		}
		job, loadErr := workflowJobByID(ctx, p.store.db, currentJobID.Int64)
		if loadErr != nil {
			return WorkflowJob{}, false, loadErr
		}
		return job, false, nil
	}
	if publishedSnapshotID == "" && input.ReplacesRevision == 0 {
		wait, err := p.startSnapshotCooldown(ctx, profileID, input.RefreshEpochMS)
		if err != nil {
			return WorkflowJob{}, false, err
		}
		if wait > 0 {
			return keepCurrent()
		}
	}
	// Keep today's published ranking stable during a burst of feedback, not for
	// the whole day. Dirty taste state may rebuild after a bounded cooldown;
	// unchanged catalogs retain the existing daily exploration schedule.
	// Measure from immutable publication time, not dirty_at/updated_at: continuous
	// feedback must not keep moving the deadline and starve a refresh forever.
	if publishedSnapshotID != "" && publishedEpoch == input.RefreshEpochMS && input.ReplacesRevision == 0 {
		var publishedModel string
		var publishedAt int64
		if err := p.store.db.QueryRowContext(ctx, `
			SELECT model_version, COALESCE(completed_at, generated_at)
			FROM recommendation_snapshots WHERE snapshot_id=?`,
			publishedSnapshotID).Scan(&publishedModel, &publishedAt); err != nil {
			return WorkflowJob{}, false, err
		}
		// A deployed ranking fix must replace the previous model immediately,
		// even if that model already published today's otherwise stable feed.
		if publishedModel == input.ModelVersion &&
			!recommendationFeedbackRefreshDue(p.nowMS(), publishedAt, input.DirtyRevision, publishedRevision) {
			return keepCurrent()
		}
	}
	if currentJobID.Valid && requestedRevision == input.DirtyRevision &&
		requestedEpoch == input.RefreshEpochMS && requestedStateHash == expectedStateHash {
		return keepCurrent()
	}
	var job WorkflowJob
	var inserted bool
	err = withSQLTransaction(ctx, p.store.db, func(tx *sql.Tx) error {
		request := EnqueueWorkflowJob{
			JobType: RecommendationBuildWorkflowJobType, Source: RecommendationWorkflowSource,
			DedupKey: "profile:" + input.ProfileID + ":" + recommendationBuildKey(input),
			Input:    input, AlgorithmVersion: recommendationBuildAlgorithmVersion, MaxAttempts: 8,
		}
		var enqueueErr error
		job, inserted, enqueueErr = enqueueWorkflowJob(ctx, tx, request, time.Now().UTC())
		if enqueueErr != nil {
			return enqueueErr
		}
		_, enqueueErr = tx.ExecContext(ctx, `
			INSERT INTO recommendation_profile_pipeline_state(
				profile_id, requested_state_hash, requested_dirty_revision,
				requested_refresh_epoch, current_build_job_id, updated_at
			) VALUES(?, ?, ?, ?, ?, ?)
			ON CONFLICT(profile_id) DO UPDATE SET
				requested_state_hash=excluded.requested_state_hash,
				requested_dirty_revision=excluded.requested_dirty_revision,
				requested_refresh_epoch=excluded.requested_refresh_epoch,
				current_build_job_id=excluded.current_build_job_id,
				updated_at=excluded.updated_at
		`, input.ProfileID, job.InputHash, input.DirtyRevision, input.RefreshEpochMS, job.ID, p.nowMS())
		return enqueueErr
	})
	return job, inserted, err
}

// startSnapshotCooldown is how long a profile must wait for its first pipeline
// build while its feed is a new viewer's start snapshot, which is published
// outside the pipeline. That publication starts the usual cooldown: the first
// pipeline build (with the AI reranker when enabled) runs 30 minutes later, or
// at the next UTC day, whether or not feedback arrived, instead of reshuffling
// a feed the viewer has only just been shown.
func (p *RecommendationPipeline) startSnapshotCooldown(
	ctx context.Context,
	profileID string,
	refreshEpochMS int64,
) (time.Duration, error) {
	var startedAt int64
	var model string
	err := p.store.db.QueryRowContext(ctx, `
		SELECT COALESCE(s.completed_at, s.generated_at),s.model_version
		FROM recommendation_active_snapshots a
		JOIN recommendation_snapshots s ON s.snapshot_id=a.snapshot_id
		WHERE a.profile_id=? AND s.status='COMPLETE' AND NOT EXISTS(
			SELECT 1 FROM recommendation_profile_pipeline_state state
			WHERE state.profile_id=a.profile_id AND state.published_snapshot_id<>''
		)
	`, profileID).Scan(&startedAt, &model)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, nil
	}
	if err != nil {
		return 0, err
	}
	nowMS := p.nowMS()
	arm, err := p.store.recommendationArm(ctx, p.store.db, profileID)
	if err != nil {
		return 0, err
	}
	if publishedArm(model) != arm || p.refreshEpoch(time.UnixMilli(startedAt)) != refreshEpochMS ||
		recommendationRefreshCooldownElapsed(nowMS, startedAt) {
		return 0, nil
	}
	return time.Duration(startedAt+recommendationFeedbackRefreshInterval.Milliseconds()-nowMS) * time.Millisecond, nil
}

func recommendationBuildInFlight(state WorkflowJobState) bool {
	return state == WorkflowJobPending || state == WorkflowJobLeased || state == WorkflowJobRetryWait
}

func (p *RecommendationPipeline) enqueueAllCurrentBuilds(
	ctx context.Context,
	providerID int64,
	generation int64,
	observedAt time.Time,
	completionJobID int64,
) error {
	rows, err := p.store.db.QueryContext(ctx, `SELECT p.id FROM profiles p
		WHERE NOT EXISTS (SELECT 1 FROM account_profiles a JOIN account_viewer_profiles v
		ON v.subject_id=a.subject_id AND v.profile_id=a.profile_id
		WHERE a.storage_profile_id=p.id AND v.deleted_at IS NOT NULL) ORDER BY p.id`)
	if err != nil {
		return err
	}
	var profileIDs []string
	for rows.Next() {
		var profileID string
		if err := rows.Scan(&profileID); err != nil {
			_ = rows.Close()
			return err
		}
		profileIDs = append(profileIDs, profileID)
	}
	if err := rows.Close(); err != nil {
		return err
	}
	for _, profileID := range profileIDs {
		if _, _, err := p.enqueueCurrentBuild(
			ctx, profileID, providerID, generation, observedAt, completionJobID, 0,
		); err != nil {
			return err
		}
	}
	return nil
}

func (p *RecommendationPipeline) indexCompletionSucceeded(
	ctx context.Context,
	build recommendationBuildJobInput,
) (bool, error) {
	job, err := workflowJobByID(ctx, p.store.db, build.IndexCompletionJobID)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if job.JobType != RecommendationIndexWorkflowJobType ||
		job.Source != RecommendationWorkflowSource ||
		job.AlgorithmVersion != recommendationIndexAlgorithmVersion ||
		job.State != WorkflowJobSucceeded {
		return false, nil
	}
	input, err := decodeRecommendationIndexInput(job.InputJSON)
	if err != nil {
		return false, nil
	}
	return input.Complete && input.ProviderID == build.ProviderID &&
		input.ExpectedGeneration == build.ExpectedGeneration, nil
}

func (p *RecommendationPipeline) hasRecommendationMediaAfter(
	ctx context.Context,
	input recommendationIndexJobInput,
) (bool, error) {
	var exists bool
	err := p.store.db.QueryRowContext(ctx, `
		SELECT EXISTS(
			SELECT 1 FROM recommendation_catalog_index_state s
			JOIN media m ON m.provider_id=s.provider_id AND m.id=s.media_id
			WHERE s.provider_id=? AND m.generation=? AND s.state='DIRTY' AND s.media_id>?
		)
	`, input.ProviderID, input.ExpectedGeneration, input.AfterMediaID).Scan(&exists)
	return exists, err
}

func (p *RecommendationPipeline) loadRecommendationMediaPage(
	ctx context.Context,
	input recommendationIndexJobInput,
) ([]recommendationMediaPageItem, bool, error) {
	rows, err := p.store.db.QueryContext(ctx, `
		SELECT m.id, m.source_hash, m.type, m.name, COALESCE(m.year, 0),
			COALESCE(m.duration_ms, 0), m.genre, m.cast_names, m.director,
			m.rating, m.added_at, m.metadata_json,
			CASE WHEN m.hidden=0 AND (m.type='SERIES' OR trim(m.stream_url)<>'') THEN 1 ELSE 0 END,
			s.indexed_source_hash, s.indexed_identity_hash, s.indexed_input_hash,
			s.canonical_match_algorithm_version,
			s.state, s.work_id, s.offer_id
		FROM recommendation_catalog_index_state s
		JOIN media m ON m.provider_id=s.provider_id AND m.id=s.media_id
		WHERE s.provider_id=? AND m.generation=? AND s.state='DIRTY' AND s.media_id>?
		ORDER BY s.media_id
		LIMIT ?
	`, input.ProviderID, input.ExpectedGeneration, input.AfterMediaID, input.BatchSize+1)
	if err != nil {
		return nil, false, err
	}
	defer rows.Close()
	items := make([]recommendationMediaPageItem, 0, input.BatchSize+1)
	for rows.Next() {
		var item recommendationMediaPageItem
		var metadataJSON string
		var rating sql.NullFloat64
		var addedAt sql.NullInt64
		var playable int
		if err := rows.Scan(&item.MediaID, &item.SourceHash, &item.MediaType, &item.Title,
			&item.Year, &item.RuntimeMS, &item.Genre, &item.Cast, &item.Director,
			&rating, &addedAt, &metadataJSON, &playable, &item.IndexedSourceHash,
			&item.IndexedIdentityHash, &item.IndexedInputHash,
			&item.IndexedMatchAlgorithm, &item.IndexState, &item.ExistingWorkID,
			&item.ExistingOfferID); err != nil {
			return nil, false, err
		}
		if err := json.Unmarshal([]byte(metadataJSON), &item.Metadata); err != nil {
			item.Metadata = nil
		}
		item.IdentityHash = recommendationIdentityHash(item)
		item.Rating, item.HasRating = rating.Float64, rating.Valid
		item.AddedAtMS, item.HasAddedAt = addedAt.Int64, addedAt.Valid
		item.Playable = playable != 0
		item.InputHash = recommendationIndexInputHash(item)
		identityChanged := item.IndexedIdentityHash == "" || item.IndexedIdentityHash != item.IdentityHash
		algorithmOnlyUpgrade := item.IndexedMatchAlgorithm != canonicalMatchAlgorithmVersion &&
			item.IndexedSourceHash != "" && item.IndexedSourceHash == item.SourceHash
		if item.ExistingOfferID != "" && identityChanged && !algorithmOnlyUpgrade {
			item.IndexState = "REVIEW_REQUIRED"
		}
		items = append(items, item)
	}
	if err := rows.Err(); err != nil {
		return nil, false, err
	}
	hasMore := len(items) > input.BatchSize
	if hasMore {
		items = items[:input.BatchSize]
	}
	return items, hasMore, nil
}

func (p *RecommendationPipeline) currentProviderGeneration(ctx context.Context) (int64, int64, time.Time, error) {
	var providerID, generation int64
	var lastSyncAt sql.NullInt64
	err := p.store.db.QueryRowContext(ctx, `
		SELECT id, generation, last_sync_at
		FROM providers
		WHERE id=?
	`, defaultProviderID).Scan(&providerID, &generation, &lastSyncAt)
	if err != nil {
		return 0, 0, time.Time{}, err
	}
	observedAt := p.now().UTC().Truncate(time.Millisecond)
	if lastSyncAt.Valid && lastSyncAt.Int64 > 0 {
		observedAt = time.UnixMilli(lastSyncAt.Int64).UTC()
	}
	return providerID, generation, observedAt, nil
}

func (p *RecommendationPipeline) activeGeneration(ctx context.Context, providerID int64) (int64, error) {
	var generation int64
	err := p.store.db.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, providerID).Scan(&generation)
	return generation, err
}

func (p *RecommendationPipeline) buildInput(
	profileID string,
	providerID int64,
	generation int64,
	observedAt time.Time,
	completionJobID int64,
) recommendationBuildJobInput {
	refreshEpoch := p.refreshEpoch(p.now())
	requestedAt := observedAt.UTC().Truncate(time.Millisecond).UnixMilli()
	if refreshEpoch > requestedAt {
		requestedAt = refreshEpoch
	}
	if requestedAt <= 0 {
		requestedAt = 1
	}
	return recommendationBuildJobInput{
		ProfileID: profileID, ProviderID: providerID, ExpectedGeneration: generation,
		IndexCompletionJobID: completionJobID,
		RefreshEpochMS:       refreshEpoch, RequestedAtMS: requestedAt,
		ModelVersion:         p.modelVersion,
		RecommendationPolicy: "unlocked-only", CandidateLimit: p.candidateLimit,
	}
}

func (p *RecommendationPipeline) buildInputForCurrentState(
	ctx context.Context,
	profileID string,
	providerID int64,
	generation int64,
	observedAt time.Time,
	completionJobID int64,
) (recommendationBuildJobInput, error) {
	input := p.buildInput(profileID, providerID, generation, observedAt, completionJobID)
	arm, err := p.store.recommendationArm(ctx, p.store.db, profileID)
	if err != nil {
		return input, err
	}
	input.ModelVersion = modelInArm(p.modelVersion, arm)
	revision, err := loadRecommendationProfileRevision(ctx, p.store.db, profileID)
	if err != nil {
		return recommendationBuildJobInput{}, err
	}
	input.DirtyRevision = revision.DirtyRevision
	if !revision.DirtyAt.IsZero() && revision.DirtyAt.UnixMilli() > input.RequestedAtMS {
		input.RequestedAtMS = revision.DirtyAt.UnixMilli()
	}
	return input, nil
}

func recommendationBuildInputHash(input recommendationBuildJobInput) (string, error) {
	payload, err := json.Marshal(input)
	if err != nil {
		return "", fmt.Errorf("marshal recommendation build input: %w", err)
	}
	digest := sha256.Sum256(payload)
	return hex.EncodeToString(digest[:]), nil
}

func (p *RecommendationPipeline) refreshEpoch(now time.Time) int64 {
	now = now.UTC().Truncate(time.Millisecond)
	return now.Truncate(recommendationRefreshBucket).UnixMilli()
}

func recommendationBuildKey(input recommendationBuildJobInput) string {
	key := stableIdentifier(
		"refresh", input.ProfileID, strconv.FormatInt(input.ProviderID, 10),
		strconv.FormatInt(input.ExpectedGeneration, 10),
		strconv.FormatInt(input.IndexCompletionJobID, 10),
		strconv.FormatInt(input.DirtyRevision, 10),
		strconv.FormatInt(input.RefreshEpochMS, 10), strconv.FormatInt(input.RequestedAtMS, 10),
		input.ModelVersion, input.RecommendationPolicy, strconv.Itoa(input.CandidateLimit),
	)
	// An arm switch can revisit a successful immutable job in the same UTC day.
	if input.ReplacesRevision > 0 {
		return stableIdentifier("replacement", key, strconv.FormatInt(input.ReplacesRevision, 10))
	}
	return key
}

func recommendationOfferingInput(
	providerID int64,
	mediaID string,
	metadata map[string]string,
	observedAt time.Time,
) CatalogOfferingIndexInput {
	input := CatalogOfferingIndexInput{
		ProviderID: providerID, MediaID: mediaID, ObservedAt: observedAt,
		Language: firstMetadataValue(metadata, "language", "original_language"),
		Country:  firstMetadataValue(metadata, "country", "origin_country"),
		Aliases: splitRecommendationMetadata(firstMetadataValue(
			metadata, "aliases", "alternative_titles", "alternative_title", "original_title",
		), maximumCanonicalAliases),
		Tags:       splitRecommendationMetadata(firstMetadataValue(metadata, "tags", "keywords"), maximumCanonicalFeatureValues),
		Creators:   splitRecommendationMetadata(firstMetadataValue(metadata, "creators", "creator"), maximumCanonicalFeatureValues),
		Franchise:  firstMetadataValue(metadata, "franchise"),
		Collection: firstMetadataValue(metadata, "collection"),
	}
	for _, identity := range []struct {
		source string
		keys   []string
	}{
		{source: "tmdb", keys: []string{"tmdb_id", "tmdb"}},
		{source: "imdb", keys: []string{"imdb_id", "imdb"}},
		{source: "tvdb", keys: []string{"tvdb_id", "tvdb"}},
		{source: "wikidata", keys: []string{"wikidata_id", "wikidata"}},
	} {
		if value := firstMetadataValue(metadata, identity.keys...); value != "" &&
			validateMetadataOpaqueID("external identity id", value, 256, true) == nil {
			input.ExternalIDs = append(input.ExternalIDs, ExternalIdentity{Source: identity.source, ID: value})
		}
	}
	if value := firstMetadataValue(metadata, "popularity"); value != "" {
		if parsed, err := strconv.ParseFloat(value, 64); err == nil && parsed >= 0 {
			if parsed > 1 && parsed <= 100 {
				parsed /= 100
			}
			if parsed <= 1 {
				input.Popularity = parsed
			}
		}
	}
	return input
}

func recommendationIdentityHash(item recommendationMediaPageItem) string {
	externalIDs := make([]ExternalIdentity, 0, 4)
	for _, identity := range []struct {
		source string
		keys   []string
	}{
		{source: "tmdb", keys: []string{"tmdb_id", "tmdb"}},
		{source: "imdb", keys: []string{"imdb_id", "imdb"}},
		{source: "tvdb", keys: []string{"tvdb_id", "tvdb"}},
		{source: "wikidata", keys: []string{"wikidata_id", "wikidata"}},
	} {
		if value := firstMetadataValue(item.Metadata, identity.keys...); value != "" {
			externalIDs = append(externalIDs, ExternalIdentity{Source: identity.source, ID: value})
		}
	}
	metadataIdentities := make([]string, 0, len(externalIDs))
	for _, identity := range normalizedExternalIdentities(externalIDs) {
		metadataIdentities = append(metadataIdentities, identity.Source+":"+identity.ID)
	}
	aliases := splitRecommendationMetadata(firstMetadataValue(
		item.Metadata, "aliases", "alternative_titles", "alternative_title", "original_title",
	), maximumCanonicalAliases)
	for index := range aliases {
		aliases[index] = normalizeCanonicalTitle(aliases[index])
	}
	presentation := parseProviderIndexTitle(item.Title)
	identityTitle := item.Title
	identityYear := item.Year
	if presentation.Confidence >= 0.80 && strings.TrimSpace(presentation.CanonicalTitle) != "" {
		identityTitle = presentation.CanonicalTitle
		if identityYear == 0 && presentation.Year != nil {
			identityYear = *presentation.Year
		}
	}
	payload := strings.Join([]string{
		strings.ToUpper(item.MediaType), normalizeCanonicalTitle(identityTitle), strconv.Itoa(identityYear),
		strconv.FormatInt(item.RuntimeMS, 10),
		strings.ToLower(firstMetadataValue(item.Metadata, "language", "original_language")),
		strings.Join(aliases, "\x1e"), strings.Join(metadataIdentities, "\x1e"),
	}, "\x1f")
	digest := sha256.Sum256([]byte(payload))
	return hex.EncodeToString(digest[:])
}

func recommendationIndexInputHash(item recommendationMediaPageItem) string {
	metadataJSON, _ := json.Marshal(item.Metadata)
	rating := ""
	if item.HasRating {
		rating = strconv.FormatFloat(item.Rating, 'g', -1, 64)
	}
	addedAt := ""
	if item.HasAddedAt {
		addedAt = strconv.FormatInt(item.AddedAtMS, 10)
	}
	payload := strings.Join([]string{
		item.SourceHash, item.IdentityHash, item.Genre, item.Cast, item.Director,
		rating, addedAt, string(metadataJSON),
	}, "\x1f")
	digest := sha256.Sum256([]byte(payload))
	return hex.EncodeToString(digest[:])
}

func firstMetadataValue(metadata map[string]string, keys ...string) string {
	for _, key := range keys {
		if value := strings.TrimSpace(metadata[key]); value != "" {
			return value
		}
	}
	return ""
}

func splitRecommendationMetadata(value string, limit int) []string {
	values := strings.FieldsFunc(value, func(char rune) bool {
		return char == ',' || char == ';' || char == '|'
	})
	result := make([]string, 0, min(len(values), limit))
	for _, value := range values {
		value = strings.TrimSpace(value)
		if value != "" && len(value) <= 512 {
			result = append(result, value)
		}
		if len(result) == limit {
			break
		}
	}
	return result
}

func decodeRecommendationIndexInput(payload json.RawMessage) (recommendationIndexJobInput, error) {
	var input recommendationIndexJobInput
	if err := decodeRecommendationPipelineInput(payload, &input); err != nil {
		return input, err
	}
	return input, validateRecommendationIndexInput(input)
}

func decodeRecommendationBuildInput(payload json.RawMessage) (recommendationBuildJobInput, error) {
	var input recommendationBuildJobInput
	if err := decodeRecommendationPipelineInput(payload, &input); err != nil {
		return input, err
	}
	return input, validateRecommendationBuildInput(input)
}

func decodeRecommendationPipelineInput(payload json.RawMessage, target any) error {
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(target); err != nil {
		return err
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return errors.New("recommendation workflow input must contain one JSON value")
	}
	return nil
}

func validateRecommendationIndexInput(input recommendationIndexJobInput) error {
	if input.ProviderID <= 0 || input.ExpectedGeneration <= 0 ||
		input.BatchSize <= 0 || input.BatchSize > maximumRecommendationIndexBatchSize ||
		input.Pass <= 0 || len(input.AfterMediaID) > 256 {
		return errors.New("invalid recommendation index input")
	}
	return nil
}

func validateRecommendationBuildInput(input recommendationBuildJobInput) error {
	if validateInteractionIdentifier("profile_id", input.ProfileID, 64, true) != nil ||
		input.ProviderID <= 0 || input.ExpectedGeneration <= 0 ||
		input.IndexCompletionJobID <= 0 || input.RequestedAtMS <= 0 || input.RefreshEpochMS <= 0 ||
		input.RefreshEpochMS%recommendationRefreshBucket.Milliseconds() != 0 ||
		input.RequestedAtMS < input.RefreshEpochMS || input.DirtyRevision < 0 || input.ReplacesRevision < 0 ||
		!validRecommendationPipelineModelVersion(input.ModelVersion) || input.RecommendationPolicy != "unlocked-only" ||
		input.CandidateLimit <= 0 || input.CandidateLimit > maximumSnapshotCandidateWorks {
		return errors.New("invalid recommendation build input")
	}
	return nil
}

func validRecommendationPipelineModelVersion(value string) bool {
	if value == recommendationPipelineModelVersion {
		return true
	}
	return strings.HasPrefix(value, recommendationPipelineModelVersion+"~") &&
		len(value) <= 128 && safeSnapshotIdentifier(value)
}

func recommendationPipelineFailure(category, message string, retryAfter time.Duration) *WorkflowFailure {
	permanent := category == "INVALID_JOB_CONTRACT" || category == "MALFORMED_JOB_INPUT"
	return &WorkflowFailure{Category: category, Message: message, RetryAfter: retryAfter, Permanent: permanent}
}

var (
	_ WorkflowHandler = recommendationIndexWorkflowHandler{}
	_ WorkflowHandler = recommendationBuildWorkflowHandler{}
)
