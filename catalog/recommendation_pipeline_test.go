package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type recommendationPipelineFixture struct {
	store    *Store
	pipeline *RecommendationPipeline
	provider Provider
	now      *time.Time
	media    []Media
}

func TestRecommendationPipelineBatchesDeduplicatesAndRenewsBeforeExpiry(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "catalog.db", 2, 5)
	root, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || !inserted || root.JobType != RecommendationIndexWorkflowJobType {
		t.Fatalf("first reconcile job=%#v inserted=%t err=%v", root, inserted, err)
	}
	repeated, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || inserted || repeated.ID != root.ID {
		t.Fatalf("repeated reconcile job=%#v inserted=%t err=%v", repeated, inserted, err)
	}
	if strings.Contains(string(root.InputJSON), "stream.invalid") || strings.Contains(string(root.InputJSON), "secret") {
		t.Fatalf("root input leaked provider payload: %s", root.InputJSON)
	}

	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	first, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil || first.Stale || len(first.Rows) == 0 {
		t.Fatalf("first active snapshot=%#v err=%v", first, err)
	}
	assertRecommendationPipelineCounts(t, fixture.store, 4, 1, 5)

	var streamURL, metadataJSON string
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT stream_url, metadata_json FROM media WHERE id=?
	`, fixture.media[0].ID).Scan(&streamURL, &metadataJSON); err != nil {
		t.Fatal(err)
	}
	if streamURL != fixture.media[0].StreamURL || !strings.Contains(metadataJSON, "secret-direct-source") {
		t.Fatalf("provider columns changed stream=%q metadata=%s", streamURL, metadataJSON)
	}

	jobCount := recommendationWorkflowCount(t, fixture.store)
	job, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || inserted || job.JobType != RecommendationBuildWorkflowJobType ||
		recommendationWorkflowCount(t, fixture.store) != jobCount {
		t.Fatalf("warm reconcile job=%#v inserted=%t err=%v count=%d/%d",
			job, inserted, err, recommendationWorkflowCount(t, fixture.store), jobCount)
	}

	*fixture.now = first.ExpiresAt.Add(-recommendationRenewBefore / 2)
	renewal, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || !inserted || renewal.JobType != RecommendationBuildWorkflowJobType {
		t.Fatalf("renewal job=%#v inserted=%t err=%v", renewal, inserted, err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	second, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if second.SnapshotID == first.SnapshotID || !second.GeneratedAt.After(first.GeneratedAt) ||
		!second.ExpiresAt.After(first.ExpiresAt) {
		t.Fatalf("snapshot was not renewed first=%#v second=%#v", first, second)
	}
}

func TestRecommendationPipelineInteractionCannotOvertakeMultipageIndex(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "ordering.db", 2, 5)
	root, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil {
		t.Fatal(err)
	}

	claimed := claimRecommendationJob(t, fixture.store, "ordering-root", time.Minute)
	if claimed.ID != root.ID {
		t.Fatalf("claimed root id=%d want=%d", claimed.ID, root.ID)
	}
	if failure := fixture.pipeline.handleIndexJob(t.Context(), *claimed); failure != nil {
		t.Fatalf("root failure=%#v", failure)
	}
	completeRecommendationClaim(t, fixture.store, *claimed)

	if _, err := fixture.store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID,
		Events: []InteractionEvent{{
			EventID: "ordering-interaction", InstallationID: "installation", SessionID: "session",
			MediaID: fixture.media[0].ID, EventType: InteractionDetailsOpen, EventAt: time.Now().UTC(),
		}},
	}); err != nil {
		t.Fatal(err)
	}
	interactionJob, inserted, err := fixture.pipeline.EnqueueDefaultProfileSnapshot(t.Context())
	if err != nil || inserted || interactionJob.JobType != RecommendationIndexWorkflowJobType ||
		interactionJob.State != WorkflowJobPending {
		t.Fatalf("pre-index interaction job=%#v inserted=%t err=%v", interactionJob, inserted, err)
	}
	if got := recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType); got != 0 {
		t.Fatalf("build jobs before EOF=%d, want 0", got)
	}

	for {
		job := claimRecommendationJob(t, fixture.store, "ordering-pages", time.Minute)
		input, err := decodeRecommendationIndexInput(job.InputJSON)
		if err != nil {
			t.Fatal(err)
		}
		if failure := fixture.pipeline.handleIndexJob(t.Context(), *job); failure != nil {
			t.Fatalf("index job %d failure=%#v", job.ID, failure)
		}
		if !input.Complete {
			completeRecommendationClaim(t, fixture.store, *job)
			continue
		}

		build := pendingRecommendationBuild(t, fixture.store)
		failure := fixture.pipeline.handleBuildJob(t.Context(), build)
		if failure == nil || failure.Category != "INDEX_NOT_COMPLETE" {
			t.Fatalf("build before durable EOF failure=%#v", failure)
		}
		if got := recommendationSnapshotCount(t, fixture.store); got != 0 {
			t.Fatalf("snapshots before durable EOF=%d, want 0", got)
		}
		completeRecommendationClaim(t, fixture.store, *job)
		break
	}

	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	assertRecommendationPipelineCounts(t, fixture.store, 4, 1, 5)
	if _, err := fixture.store.LoadActiveRecommendationSnapshot(
		t.Context(), defaultProfileID, *fixture.now,
	); err != nil {
		t.Fatal(err)
	}
}

func TestRecommendationExposureDoesNotInvalidateOrBlockPendingBuild(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "exposure-build.db", 2, 3)
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	var build WorkflowJob
	for build.ID == 0 {
		job := claimRecommendationJob(t, fixture.store, "exposure-index", time.Minute)
		if job.JobType == RecommendationBuildWorkflowJobType {
			build = *job
			break
		}
		input, err := decodeRecommendationIndexInput(job.InputJSON)
		if err != nil {
			t.Fatal(err)
		}
		if failure := fixture.pipeline.handleIndexJob(t.Context(), *job); failure != nil {
			t.Fatalf("index job %d failure=%#v", job.ID, failure)
		}
		completeRecommendationClaim(t, fixture.store, *job)
		if input.Complete {
			build = pendingRecommendationBuild(t, fixture.store)
		}
	}

	if _, err := fixture.store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID,
		Events: []InteractionEvent{{
			EventID: "exposure-before-build", InstallationID: "installation", SessionID: "session",
			MediaID: fixture.media[0].ID, ItemID: "item-1", DeliveryID: "delivery-1",
			EventType: InteractionRecommendationExposure, EventAt: fixture.now.Add(time.Second),
		}},
	}); err != nil {
		t.Fatal(err)
	}
	reconciled, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || inserted || reconciled.ID != build.ID {
		t.Fatalf("exposure reconciliation job=%#v inserted=%t build=%d err=%v", reconciled, inserted, build.ID, err)
	}
	if got := recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType); got != 1 {
		t.Fatalf("build jobs after exposure=%d, want 1", got)
	}
	claimedBuild := claimRecommendationJob(t, fixture.store, "exposure-build", time.Minute)
	if claimedBuild.ID != build.ID {
		t.Fatalf("claimed build id=%d, want %d", claimedBuild.ID, build.ID)
	}
	if failure := fixture.pipeline.handleBuildJob(t.Context(), *claimedBuild); failure != nil {
		t.Fatalf("pending build failed after exposure: %#v", failure)
	}
	completeRecommendationClaim(t, fixture.store, *claimedBuild)
	if _, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now); err != nil {
		t.Fatal(err)
	}
}

func TestRecommendationPipelineRestartRepeatsPageWithoutDuplicateChildOrSnapshot(t *testing.T) {
	directory := t.TempDir()
	dbPath := filepath.Join(directory, "restart.db")
	now := time.Date(2026, 8, 13, 12, 20, 0, 0, time.UTC)
	store, provider, media := openRecommendationPipelineStore(t, dbPath, now, 5)
	pipeline, err := NewRecommendationPipeline(store, RecommendationPipelineConfig{
		IndexBatchSize: 2, CandidateLimit: 100, Now: func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}
	root, _, err := pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	claimed := claimRecommendationJob(t, store, "crashed-worker", 5*time.Millisecond)
	if claimed.ID != root.ID {
		t.Fatalf("claimed id=%d want root=%d", claimed.ID, root.ID)
	}
	if failure := pipeline.handleIndexJob(t.Context(), *claimed); failure != nil {
		t.Fatalf("pre-crash handler failure=%#v", failure)
	}
	if got := recommendationJobTypeCount(t, store, RecommendationIndexWorkflowJobType); got != 2 {
		t.Fatalf("index jobs before restart=%d, want 2", got)
	}
	time.Sleep(10 * time.Millisecond)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(dbPath, "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = reopened.Close() })
	restarted, err := NewRecommendationPipeline(reopened, RecommendationPipelineConfig{
		IndexBatchSize: 2, CandidateLimit: 100, Now: func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, reopened, restarted)

	rootAfter, err := workflowJobByID(t.Context(), reopened.db, root.ID)
	if err != nil {
		t.Fatal(err)
	}
	if rootAfter.State != WorkflowJobSucceeded || rootAfter.AttemptCount != 2 {
		t.Fatalf("recovered root=%#v", rootAfter)
	}
	assertRecommendationPipelineCounts(t, reopened, 5, 1, len(media))
	var completionMarkers int
	if err := reopened.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM workflow_jobs
		WHERE source=? AND job_type=? AND input_json LIKE '%"complete":true%'
	`, RecommendationWorkflowSource, RecommendationIndexWorkflowJobType).Scan(&completionMarkers); err != nil {
		t.Fatal(err)
	}
	if completionMarkers != 2 {
		t.Fatalf("at-least-once completion markers=%d want=2", completionMarkers)
	}
	if got := recommendationSnapshotCount(t, reopened); got != 1 {
		t.Fatalf("snapshot revisions after restart=%d, want 1", got)
	}
	if provider.Generation != 1 {
		t.Fatalf("fixture provider generation=%d", provider.Generation)
	}
}

func newRecommendationPipelineFixture(
	t *testing.T,
	name string,
	batchSize int,
	mediaCount int,
) recommendationPipelineFixture {
	t.Helper()
	now := time.Date(2026, 8, 13, 12, 20, 0, 0, time.UTC)
	store, provider, media := openRecommendationPipelineStore(
		t, filepath.Join(t.TempDir(), name), now, mediaCount,
	)
	t.Cleanup(func() { _ = store.Close() })
	pipeline, err := NewRecommendationPipeline(store, RecommendationPipelineConfig{
		IndexBatchSize: batchSize, CandidateLimit: 100, Now: func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}
	return recommendationPipelineFixture{
		store: store, pipeline: pipeline, provider: provider, now: &now, media: media,
	}
}

func openRecommendationPipelineStore(
	t *testing.T,
	path string,
	now time.Time,
	mediaCount int,
) (*Store, Provider, []Media) {
	t.Helper()
	store, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	provider, err := store.EnsureProvider(t.Context(), Config{
		ProviderName: "recommendation-pipeline-test", UpstreamBaseURL: "http://example.invalid",
		UpstreamUsername: "user", UpstreamPassword: "pass", UserAgent: "test",
	})
	if err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	media := make([]Media, 0, mediaCount)
	for index := 0; index < mediaCount; index++ {
		mediaType := ContentMovie
		category := "movies"
		if index == mediaCount-1 {
			mediaType = ContentSeries
			category = "series"
		}
		year := 2010 + index
		rating := 7 + float64(index)/10
		remoteID := fmt.Sprintf("item-%02d", index)
		media = append(media, Media{
			ID: stableMediaID(provider.ID, mediaType, remoteID), ProviderID: provider.ID,
			RemoteID: remoteID, Type: mediaType, CategoryRemoteID: category,
			Name: fmt.Sprintf("Pipeline Title %02d", index), Year: &year, Rating: &rating,
			Genre: "Drama,Adventure", StreamURL: "https://user:pass@stream.invalid/" + remoteID,
			Metadata: map[string]string{
				"language": "en", "tmdb_id": fmt.Sprintf("%d", 1000+index),
				"xtream:direct_source": "secret-direct-source",
			},
		})
	}
	_, err = store.ReplaceCatalog(t.Context(), provider, 1, []Category{
		{ProviderID: provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies"},
		{ProviderID: provider.ID, RemoteID: "series", Type: ContentSeries, Name: "Series"},
	}, func(writer *CatalogTx) error {
		for _, item := range media {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE providers SET last_sync_at=?, updated_at=? WHERE id=?
	`, now.UnixMilli(), now.UnixMilli(), provider.ID); err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	provider.Generation = 1
	provider.LastSyncAt = &now
	return store, provider, media
}

func runRecommendationPipelineUntilSettled(
	t *testing.T,
	store *Store,
	pipeline *RecommendationPipeline,
) {
	t.Helper()
	runner, err := NewWorkflowRunner(store, WorkflowRunnerConfig{
		Owner: "recommendation-pipeline-test", Sources: []string{RecommendationWorkflowSource},
		Concurrency: 1, LeaseDuration: time.Second, RenewInterval: 100 * time.Millisecond,
		PollInterval: time.Millisecond, AttemptTimeout: 3 * time.Second,
	}, pipeline.Handlers()...)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	finished := make(chan error, 1)
	go func() { finished <- runner.Run(ctx) }()
	for {
		var unsettled int
		err := store.db.QueryRowContext(t.Context(), `
			SELECT COUNT(*) FROM workflow_jobs
			WHERE source=? AND state NOT IN ('SUCCEEDED', 'DEAD')
		`, RecommendationWorkflowSource).Scan(&unsettled)
		if err == nil && unsettled == 0 && recommendationJobTypeCount(
			t, store, RecommendationBuildWorkflowJobType,
		) > 0 {
			break
		}
		select {
		case runErr := <-finished:
			cancel()
			t.Fatalf("recommendation runner stopped early: %v", runErr)
		case <-ctx.Done():
			cancel()
			rows, _ := store.db.QueryContext(t.Context(), `
				SELECT id, job_type, state, attempt_count, last_error_category, last_error
				FROM workflow_jobs WHERE source=? ORDER BY id
			`, RecommendationWorkflowSource)
			var states []string
			if rows != nil {
				for rows.Next() {
					var id, attempts int
					var jobType, state, category, message string
					_ = rows.Scan(&id, &jobType, &state, &attempts, &category, &message)
					states = append(states, fmt.Sprintf("%d:%s:%s:%d:%s:%s", id, jobType, state, attempts, category, message))
				}
				_ = rows.Close()
			}
			t.Fatalf("recommendation runner did not settle: %v jobs=%v", err, states)
		case <-time.After(5 * time.Millisecond):
		}
	}
	cancel()
	if err := <-finished; err != nil {
		t.Fatalf("recommendation runner shutdown: %v", err)
	}
}

func claimRecommendationJob(t *testing.T, store *Store, owner string, lease time.Duration) *WorkflowJob {
	t.Helper()
	job, err := store.ClaimWorkflowJob(
		t.Context(), owner, []string{RecommendationWorkflowSource}, lease, time.Now().UTC(),
	)
	if err != nil || job == nil {
		t.Fatalf("claim recommendation job=%#v err=%v", job, err)
	}
	return job
}

func completeRecommendationClaim(t *testing.T, store *Store, job WorkflowJob) {
	t.Helper()
	if err := store.CompleteWorkflowJob(
		t.Context(), job.ID, job.LeaseOwner, job.LeaseToken, time.Now().UTC(),
	); err != nil {
		t.Fatal(err)
	}
}

func pendingRecommendationBuild(t *testing.T, store *Store) WorkflowJob {
	t.Helper()
	job, err := scanWorkflowJob(store.db.QueryRowContext(t.Context(), `
		SELECT `+workflowJobColumns+`
		FROM workflow_jobs
		WHERE source=? AND job_type=? AND state='PENDING'
		ORDER BY id LIMIT 1
	`, RecommendationWorkflowSource, RecommendationBuildWorkflowJobType))
	if err != nil {
		t.Fatal(err)
	}
	return job
}

func assertRecommendationPipelineCounts(
	t *testing.T,
	store *Store,
	wantIndex int,
	wantBuild int,
	wantOfferings int,
) {
	t.Helper()
	if got := recommendationJobTypeCount(t, store, RecommendationIndexWorkflowJobType); got != wantIndex {
		t.Fatalf("index job count=%d want=%d", got, wantIndex)
	}
	if got := recommendationJobTypeCount(t, store, RecommendationBuildWorkflowJobType); got != wantBuild {
		t.Fatalf("build job count=%d want=%d", got, wantBuild)
	}
	var offerings int
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM catalog_offerings`).Scan(&offerings); err != nil {
		t.Fatal(err)
	}
	if offerings != wantOfferings {
		t.Fatalf("offering count=%d want=%d", offerings, wantOfferings)
	}
	var duplicates int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM (
			SELECT provider_id, media_id FROM catalog_offerings GROUP BY provider_id, media_id HAVING COUNT(*)>1
		)
	`).Scan(&duplicates); err != nil {
		t.Fatal(err)
	}
	if duplicates != 0 {
		t.Fatalf("duplicate catalog offerings=%d", duplicates)
	}
}

func recommendationJobTypeCount(t *testing.T, store *Store, jobType string) int {
	t.Helper()
	var count int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM workflow_jobs WHERE source=? AND job_type=?
	`, RecommendationWorkflowSource, jobType).Scan(&count); err != nil {
		t.Fatal(err)
	}
	return count
}

func recommendationWorkflowCount(t *testing.T, store *Store) int {
	t.Helper()
	var count int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM workflow_jobs WHERE source=?
	`, RecommendationWorkflowSource).Scan(&count); err != nil {
		t.Fatal(err)
	}
	return count
}

func recommendationSnapshotCount(t *testing.T, store *Store) int {
	t.Helper()
	var count int
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM recommendation_snapshots`).Scan(&count); err != nil {
		t.Fatal(err)
	}
	return count
}

func TestRecommendationPipelineRejectsNonCanonicalPayloads(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "validation.db", 2, 1)
	tests := []WorkflowJob{
		{
			JobType: RecommendationIndexWorkflowJobType, Source: RecommendationWorkflowSource,
			AlgorithmVersion: recommendationIndexAlgorithmVersion,
			InputJSON:        json.RawMessage(`{"provider_id":1,"expected_generation":1,"batch_size":2,"unknown":true}`),
		},
		{
			JobType: RecommendationBuildWorkflowJobType, Source: RecommendationWorkflowSource,
			AlgorithmVersion: recommendationBuildAlgorithmVersion,
			InputJSON:        json.RawMessage(`{}`),
		},
	}
	for _, job := range tests {
		var failure *WorkflowFailure
		if job.JobType == RecommendationIndexWorkflowJobType {
			failure = fixture.pipeline.handleIndexJob(t.Context(), job)
		} else {
			failure = fixture.pipeline.handleBuildJob(t.Context(), job)
		}
		if failure == nil || failure.Category != "MALFORMED_JOB_INPUT" {
			t.Fatalf("malformed job %s failure=%#v", job.JobType, failure)
		}
	}
	if _, err := fixture.store.LoadActiveRecommendationSnapshot(
		t.Context(), defaultProfileID, *fixture.now,
	); !errors.Is(err, ErrRecommendationSnapshotNotFound) {
		t.Fatalf("malformed job active snapshot err=%v", err)
	}
}

func TestRecommendationPipelineIncrementalRefreshAndIdentityReview(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "incremental.db", 2, 3)
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)

	mediaID := fixture.media[0].ID
	var workID string
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT work_id FROM catalog_offerings WHERE media_id=?
	`, mediaID).Scan(&workID); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE media SET rating=9.9 WHERE id=?
	`, mediaID); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE recommendation_pipeline_generations
		SET status='INDEXING', index_pass=2, after_media_id='', completed_at=NULL, updated_at=?
		WHERE provider_id=? AND generation=? AND index_algorithm_version=?
	`, fixture.now.UnixMilli(), fixture.provider.ID, fixture.provider.Generation,
		recommendationIndexAlgorithmVersion); err != nil {
		t.Fatal(err)
	}
	page, _, err := fixture.pipeline.loadRecommendationMediaPage(t.Context(), recommendationIndexJobInput{
		ProviderID: fixture.provider.ID, ExpectedGeneration: fixture.provider.Generation,
		BatchSize: 2, Pass: 2,
	})
	if err != nil || len(page) != 1 || page[0].IndexState != "DIRTY" {
		t.Fatalf("feature-only page=%#v err=%v", page, err)
	}
	if err := fixture.pipeline.processIndexPage(t.Context(), recommendationIndexJobInput{
		ProviderID: fixture.provider.ID, ExpectedGeneration: fixture.provider.Generation,
		BatchSize: 2, Pass: 2,
	}, *fixture.now); err != nil {
		t.Fatal(err)
	}
	var refreshedRating float64
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT rating FROM content_works WHERE work_id=?
	`, workID).Scan(&refreshedRating); err != nil {
		t.Fatal(err)
	}
	if refreshedRating != 9.9 {
		t.Fatalf("feature-only rating=%v want=9.9", refreshedRating)
	}

	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE media SET name='Identity Changed' WHERE id=?
	`, mediaID); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE recommendation_pipeline_generations
		SET status='INDEXING', index_pass=3, after_media_id='', completed_at=NULL, updated_at=?
		WHERE provider_id=? AND generation=? AND index_algorithm_version=?
	`, fixture.now.UnixMilli(), fixture.provider.ID, fixture.provider.Generation,
		recommendationIndexAlgorithmVersion); err != nil {
		t.Fatal(err)
	}
	page, _, err = fixture.pipeline.loadRecommendationMediaPage(t.Context(), recommendationIndexJobInput{
		ProviderID: fixture.provider.ID, ExpectedGeneration: fixture.provider.Generation,
		BatchSize: 2, Pass: 3,
	})
	if err != nil || len(page) != 1 || page[0].IndexState != "REVIEW_REQUIRED" {
		t.Fatalf("identity-change page=%#v err=%v", page, err)
	}
	if err := fixture.pipeline.processIndexPage(t.Context(), recommendationIndexJobInput{
		ProviderID: fixture.provider.ID, ExpectedGeneration: fixture.provider.Generation,
		BatchSize: 2, Pass: 3,
	}, *fixture.now); err != nil {
		t.Fatal(err)
	}
	var state, reason, retainedWorkID, algorithm string
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT state, review_reason, work_id, index_algorithm_version
		FROM recommendation_catalog_index_state WHERE provider_id=? AND media_id=?
	`, fixture.provider.ID, mediaID).Scan(&state, &reason, &retainedWorkID, &algorithm); err != nil {
		t.Fatal(err)
	}
	if state != "REVIEW_REQUIRED" || reason != "IDENTITY_INPUT_CHANGED" || retainedWorkID != workID {
		t.Fatalf("identity review state=%q reason=%q work=%q want=%q", state, reason, retainedWorkID, workID)
	}
	// The pass is recorded, so the per-generation algorithm backfill does not
	// return the row for the same review on every publish.
	if algorithm != recommendationIndexAlgorithmVersion {
		t.Fatalf("reviewed row algorithm=%q want=%q", algorithm, recommendationIndexAlgorithmVersion)
	}
}

func TestRecommendationPipelinePlansUseBoundedIndexes(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "plans.db", 2, 3)
	tests := []struct {
		name  string
		query string
		args  []any
		index string
	}{
		{
			name: "dirty keyset",
			query: `SELECT m.id FROM recommendation_catalog_index_state s
				JOIN media m ON m.provider_id=s.provider_id AND m.id=s.media_id
				WHERE s.provider_id=? AND m.generation=? AND s.state='DIRTY' AND s.media_id>?
				ORDER BY s.media_id LIMIT ?`,
			args:  []any{fixture.provider.ID, fixture.provider.Generation, "", 201},
			index: "recommendation_catalog_index_pending",
		},
		{
			name: "canonical exact identity",
			query: `SELECT work_id
				FROM content_works INDEXED BY content_works_exact_identity_ordered
				WHERE media_type=? AND normalized_title=? AND identity_year=? AND identity_year>0
				ORDER BY work_id LIMIT 3`,
			args:  []any{ContentSeries, "bounded identity", 2024},
			index: "content_works_exact_identity_ordered",
		},
		{
			name: "candidate order",
			query: `SELECT work_id FROM content_works
				ORDER BY popularity DESC, rating DESC, added_at DESC, work_id LIMIT ?`,
			args: []any{100}, index: "content_works_recommendation_candidates",
		},
		{
			name: "profile behavior",
			query: `SELECT event_id FROM interaction_events
				WHERE profile_id=? ORDER BY event_at DESC, event_id DESC LIMIT ?`,
			args: []any{defaultProfileID, 5000}, index: "interaction_events_profile_behavior_time",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			plan := snapshotQueryPlan(t, fixture.store.db, test.query, test.args...)
			if strings.Contains(plan, "USE TEMP B-TREE") || !strings.Contains(plan, test.index) {
				t.Fatalf("query plan missed bounded index %q:\n%s", test.index, plan)
			}
		})
	}
}

func TestRecommendationPipelineDeadJobRequiresExplicitRequeue(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "dead.db", 2, 3)
	root, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE workflow_jobs SET state='DEAD', completed_at=?, updated_at=? WHERE id=?
	`, fixture.now.UnixMilli(), fixture.now.UnixMilli(), root.ID); err != nil {
		t.Fatal(err)
	}
	job, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || inserted || job.ID != root.ID || job.State != WorkflowJobDead {
		t.Fatalf("dead reconcile job=%#v inserted=%t err=%v", job, inserted, err)
	}
	var generationState string
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT status FROM recommendation_pipeline_generations
		WHERE provider_id=? AND generation=? AND index_algorithm_version=?
	`, fixture.provider.ID, fixture.provider.Generation, recommendationIndexAlgorithmVersion).Scan(&generationState); err != nil {
		t.Fatal(err)
	}
	if generationState != "DEAD" {
		t.Fatalf("generation state=%q want DEAD", generationState)
	}
	if err := fixture.store.RequeueDeadWorkflowJob(t.Context(), root.ID, time.Now().UTC()); err != nil {
		t.Fatal(err)
	}
	job, inserted, err = fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || inserted || job.State != WorkflowJobPending {
		t.Fatalf("explicitly requeued job=%#v inserted=%t err=%v", job, inserted, err)
	}
}

func TestRecommendationPipelineConvergesAfterV7RollbackReapplyWithTerminalHistory(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "rollback-reapply.db", 2, 3)
	root, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	root, err = workflowJobByID(t.Context(), fixture.store.db, root.ID)
	if err != nil || root.State != WorkflowJobSucceeded {
		t.Fatalf("root before rollback=%#v err=%v", root, err)
	}

	clearRecommendationDiscoveryForRollback(t, fixture.store)
	if err := rollbackMainSchemaAfter(t.Context(), fixture.store.db, 6); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), fixture.store.db, mainSchemaMigrations); err != nil {
		t.Fatalf("reapply v7-v9: %v", err)
	}

	recovery, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || !inserted || recovery.ID == root.ID || recovery.State != WorkflowJobPending {
		t.Fatalf("recovery job=%#v inserted=%t old_root=%d err=%v", recovery, inserted, root.ID, err)
	}
	recoveryInput, err := decodeRecommendationIndexInput(recovery.InputJSON)
	if err != nil || recoveryInput.Pass != 2 || recoveryInput.AfterMediaID != "" {
		t.Fatalf("recovery input=%#v err=%v", recoveryInput, err)
	}

	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	state, found, err := fixture.pipeline.loadGenerationState(
		t.Context(), fixture.provider.ID, fixture.provider.Generation,
	)
	if err != nil || !found || state.Status != "COMPLETE" || state.IndexPass != 2 {
		t.Fatalf("recovered generation state=%#v found=%t err=%v", state, found, err)
	}
	snapshot, err := fixture.store.LoadActiveRecommendationSnapshot(
		t.Context(), defaultProfileID, *fixture.now,
	)
	if err != nil || snapshot.SnapshotID == "" || snapshot.Stale {
		t.Fatalf("recovered snapshot=%#v err=%v", snapshot, err)
	}

	clearRecommendationDiscoveryForRollback(t, fixture.store)
	if err := rollbackMainSchemaAfter(t.Context(), fixture.store.db, 6); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), fixture.store.db, mainSchemaMigrations); err != nil {
		t.Fatalf("second reapply v7-v9: %v", err)
	}
	recovery, inserted, err = fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || !inserted || recovery.State != WorkflowJobPending {
		t.Fatalf("second recovery job=%#v inserted=%t err=%v", recovery, inserted, err)
	}
	recoveryInput, err = decodeRecommendationIndexInput(recovery.InputJSON)
	if err != nil || recoveryInput.Pass != 3 || recoveryInput.AfterMediaID != "" {
		t.Fatalf("second recovery input=%#v err=%v", recoveryInput, err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	state, found, err = fixture.pipeline.loadGenerationState(
		t.Context(), fixture.provider.ID, fixture.provider.Generation,
	)
	if err != nil || !found || state.Status != "COMPLETE" || state.IndexPass != 3 {
		t.Fatalf("second recovered generation state=%#v found=%t err=%v", state, found, err)
	}
	var violations int
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM pragma_foreign_key_check
	`).Scan(&violations); err != nil || violations != 0 {
		t.Fatalf("foreign key violations=%d err=%v", violations, err)
	}
}

func clearRecommendationDiscoveryForRollback(t *testing.T, store *Store) {
	t.Helper()
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE recommendation_snapshot_items
		SET media_type='', genres_json='[]', original_language='', origin_country='',
			rating=0, popularity=0, added_at=NULL, attributions_json='[]'
	`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `DELETE FROM metadata_facts WHERE field='popularity'`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `DELETE FROM metadata_overrides WHERE field='popularity'`); err != nil {
		t.Fatal(err)
	}
}

func TestRecommendationProfileDirtyOnceIsTransactionalAndIdempotent(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "dirty-once.db", 2, 1)
	err := withSQLTransaction(t.Context(), fixture.store.db, func(tx *sql.Tx) error {
		revision, applied, err := markRecommendationProfileDirtyOnceTx(
			t.Context(), tx, defaultProfileID, "interaction:event-1", *fixture.now,
		)
		if err != nil || !applied || revision != 1 {
			return fmt.Errorf("first dirty revision=%d applied=%t: %w", revision, applied, err)
		}
		revision, applied, err = markRecommendationProfileDirtyOnceTx(
			t.Context(), tx, defaultProfileID, "interaction:event-1", *fixture.now,
		)
		if err != nil || applied || revision != 1 {
			return fmt.Errorf("duplicate dirty revision=%d applied=%t: %w", revision, applied, err)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}

func TestRecommendationReconciliationCoalescesDirtyBurstAndStillBuildsNightly(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "dirty-reconcile.db", 2, 2)
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	var priorBuildID int64
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT current_build_job_id FROM recommendation_profile_pipeline_state
		WHERE profile_id=?
	`, defaultProfileID).Scan(&priorBuildID); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.MarkRecommendationProfileDirty(
		t.Context(), defaultProfileID, fixture.now.Add(time.Second),
	); err != nil {
		t.Fatal(err)
	}
	job, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || inserted || job.ID != priorBuildID || job.JobType != RecommendationBuildWorkflowJobType {
		t.Fatalf("dirty reconcile job=%#v inserted=%t prior=%d err=%v", job, inserted, priorBuildID, err)
	}
	var dirtyRevision, publishedRevision int64
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT dirty_revision, published_dirty_revision
		FROM recommendation_profile_pipeline_state WHERE profile_id=?
	`, defaultProfileID).Scan(&dirtyRevision, &publishedRevision); err != nil {
		t.Fatal(err)
	}
	if dirtyRevision != 1 || publishedRevision != 0 {
		t.Fatalf("same-day revisions dirty=%d published=%d", dirtyRevision, publishedRevision)
	}
	*fixture.now = fixture.now.UTC().Truncate(recommendationRefreshBucket).Add(recommendationRefreshBucket)
	job, inserted, err = fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil || !inserted || job.ID == priorBuildID || job.JobType != RecommendationBuildWorkflowJobType {
		t.Fatalf("nightly reconcile job=%#v inserted=%t prior=%d err=%v", job, inserted, priorBuildID, err)
	}
	input, err := decodeRecommendationBuildInput(job.InputJSON)
	if err != nil || input.DirtyRevision != 1 || input.RefreshEpochMS != fixture.now.UnixMilli() {
		t.Fatalf("nightly build input=%#v err=%v", input, err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT dirty_revision, published_dirty_revision
		FROM recommendation_profile_pipeline_state WHERE profile_id=?
	`, defaultProfileID).Scan(&dirtyRevision, &publishedRevision); err != nil {
		t.Fatal(err)
	}
	if dirtyRevision != 1 || publishedRevision != dirtyRevision {
		t.Fatalf("nightly revisions dirty=%d published=%d", dirtyRevision, publishedRevision)
	}
}

func TestRecommendationNewCatalogGenerationWaitsForNextNightlyEpoch(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "same-epoch-generation.db", 2, 2)
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	first, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	firstBuilds := recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType)

	newMedia := append([]Media(nil), fixture.media...)
	year := 2026
	rating := 8.8
	newMedia = append(newMedia, Media{
		ID:         stableMediaID(fixture.provider.ID, ContentMovie, "same-epoch-new"),
		ProviderID: fixture.provider.ID, RemoteID: "same-epoch-new", Type: ContentMovie,
		CategoryRemoteID: "movies", Name: "Same Epoch Addition", Year: &year, Rating: &rating,
		Genre: "Drama", StreamURL: "https://stream.invalid/same-epoch-new",
	})
	if _, err := fixture.store.ReplaceCatalog(t.Context(), fixture.provider, 2, []Category{
		{ProviderID: fixture.provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies"},
		{ProviderID: fixture.provider.ID, RemoteID: "series", Type: ContentSeries, Name: "Series"},
	}, func(writer *CatalogTx) error {
		for _, item := range newMedia {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE providers SET last_sync_at=?, updated_at=? WHERE id=?
	`, fixture.now.UnixMilli(), fixture.now.UnixMilli(), fixture.provider.ID); err != nil {
		t.Fatal(err)
	}
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	second, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if second.SnapshotID != first.SnapshotID ||
		recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType) != firstBuilds {
		t.Fatalf("same-day generation changed snapshot first=%s second=%s builds=%d/%d",
			first.SnapshotID, second.SnapshotID,
			recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType), firstBuilds)
	}
	*fixture.now = fixture.now.UTC().Truncate(recommendationRefreshBucket).Add(recommendationRefreshBucket)
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	second, err = fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if second.SnapshotID == first.SnapshotID ||
		recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType) != firstBuilds+1 {
		t.Fatalf("nightly generation did not publish distinct build first=%s second=%s builds=%d/%d",
			first.SnapshotID, second.SnapshotID,
			recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType), firstBuilds)
	}
	var currentBuildID int64
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT current_build_job_id FROM recommendation_profile_pipeline_state WHERE profile_id=?
	`, defaultProfileID).Scan(&currentBuildID); err != nil {
		t.Fatal(err)
	}
	current, err := workflowJobByID(t.Context(), fixture.store.db, currentBuildID)
	if err != nil {
		t.Fatal(err)
	}
	input, err := decodeRecommendationBuildInput(current.InputJSON)
	if err != nil || input.ExpectedGeneration != 2 || current.State != WorkflowJobSucceeded {
		t.Fatalf("current generation build=%#v input=%#v err=%v", current, input, err)
	}
}

func TestRecommendationGenerationEnqueueIsMonotonicAndFencedToCurrentCatalog(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "generation-fence.db", 2, 2)
	root, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	duplicate, inserted, err := fixture.pipeline.EnqueueGeneration(
		t.Context(), fixture.provider.ID, fixture.provider.Generation, *fixture.now,
	)
	if err != nil || inserted || duplicate.ID != root.ID {
		t.Fatalf("completed generation duplicate=%#v inserted=%t root=%d err=%v", duplicate, inserted, root.ID, err)
	}
	state, found, err := fixture.pipeline.loadGenerationState(
		t.Context(), fixture.provider.ID, fixture.provider.Generation,
	)
	if err != nil || !found || state.Status != "COMPLETE" {
		t.Fatalf("completed generation regressed state=%#v found=%t err=%v", state, found, err)
	}

	if _, err := fixture.store.ReplaceCatalog(t.Context(), fixture.provider, 2, []Category{
		{ProviderID: fixture.provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies"},
		{ProviderID: fixture.provider.ID, RemoteID: "series", Type: ContentSeries, Name: "Series"},
	}, func(writer *CatalogTx) error {
		for _, item := range fixture.media {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	currentRoot, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	redirected, inserted, err := fixture.pipeline.EnqueueGeneration(
		t.Context(), fixture.provider.ID, 1, *fixture.now,
	)
	if err != nil || inserted || redirected.ID != currentRoot.ID {
		t.Fatalf("stale enqueue redirect=%#v inserted=%t current=%d err=%v", redirected, inserted, currentRoot.ID, err)
	}
	currentState, found, err := fixture.pipeline.loadGenerationState(t.Context(), fixture.provider.ID, 2)
	if err != nil || !found || currentState.Status != "INDEXING" {
		t.Fatalf("current generation after stale enqueue=%#v found=%t err=%v", currentState, found, err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	currentState, found, err = fixture.pipeline.loadGenerationState(t.Context(), fixture.provider.ID, 2)
	if err != nil || !found || currentState.Status != "COMPLETE" {
		t.Fatalf("current generation did not converge=%#v found=%t err=%v", currentState, found, err)
	}
}

func TestRecommendationPipelineEnqueuesMetadataOnlyForPlayableCatalogWorks(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "playable-metadata.db", 4, 4)
	unplayable := fixture.media[0]
	if unplayable.Type != ContentMovie {
		t.Fatalf("fixture first media type=%s", unplayable.Type)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `UPDATE media SET stream_url='' WHERE id=?`, unplayable.ID); err != nil {
		t.Fatal(err)
	}
	hidden := fixture.media[1]
	if _, err := fixture.store.db.ExecContext(t.Context(), `UPDATE media SET hidden=1 WHERE id=?`, hidden.ID); err != nil {
		t.Fatal(err)
	}
	adapter := &metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("pipeline-metadata", 2, 100, 1000),
	}
	handler := newMetadataPersistenceTestHandler(t, fixture.store, func() time.Time { return *fixture.now }, adapter)
	pipeline, err := NewRecommendationPipeline(fixture.store, RecommendationPipelineConfig{
		IndexBatchSize: 4, CandidateLimit: 100, Now: func() time.Time { return *fixture.now },
		MetadataEnrichment: handler, MetadataSource: "pipeline-metadata",
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, pipeline)

	rows, err := fixture.store.db.QueryContext(t.Context(), `
		SELECT input_json FROM workflow_jobs
		WHERE source='pipeline-metadata' AND job_type=? ORDER BY id
	`, MetadataEnrichmentWorkflowJobType)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	requests := make([]EnrichmentRequest, 0, 2)
	for rows.Next() {
		var inputJSON string
		if err := rows.Scan(&inputJSON); err != nil {
			t.Fatal(err)
		}
		input, err := decodeMetadataEnrichmentJobInput([]byte(inputJSON))
		if err != nil || len(input.Requests) != 1 {
			t.Fatalf("metadata job input=%s decoded=%#v err=%v", inputJSON, input, err)
		}
		requests = append(requests, input.enrichmentRequests()[0])
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	if len(requests) != 2 {
		t.Fatalf("metadata requests=%#v want two playable works", requests)
	}
	for _, request := range requests {
		if request.Title == unplayable.Name || request.Title == hidden.Name ||
			request.MediaType != ContentMovie && request.MediaType != ContentSeries ||
			len(request.Fields) != len(tmdbDiscoveryMetadataFields) {
			t.Fatalf("metadata request=%#v", request)
		}
	}
	if scanned, enqueued, err := pipeline.EnqueueMetadataRefreshPage(t.Context()); err != nil ||
		scanned != 2 || enqueued != 0 {
		t.Fatalf("metadata refresh scanned=%d enqueued=%d err=%v", scanned, enqueued, err)
	}
}

func TestRecommendationFeedbackRebuildsAfterCooldownWithoutWaitingForMidnight(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "feedback-cooldown.db", 2, 2)
	// Use a fixed midday clock so this can never accidentally test a nightly
	// rollover. Snapshot persistence uses wall time, so fence completed_at below.
	*fixture.now = time.Date(2026, 9, 20, 12, 0, 0, 0, time.UTC)
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	first, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(),
		`UPDATE recommendation_snapshots SET completed_at=? WHERE snapshot_id=?`,
		fixture.now.UnixMilli(), first.SnapshotID); err != nil {
		t.Fatal(err)
	}
	before := recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType)
	if _, err := fixture.store.MarkRecommendationProfileDirty(t.Context(), defaultProfileID, *fixture.now); err != nil {
		t.Fatal(err)
	}
	if _, inserted, err := fixture.pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID); err != nil || inserted {
		t.Fatalf("feedback burst must coalesce: inserted=%v err=%v", inserted, err)
	}
	*fixture.now = fixture.now.Add(recommendationFeedbackRefreshInterval + time.Minute)
	// A second signal just before reconciliation must NOT postpone the deadline.
	if _, err := fixture.store.MarkRecommendationProfileDirty(t.Context(), defaultProfileID, *fixture.now); err != nil {
		t.Fatal(err)
	}
	if _, inserted, err := fixture.pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID); err != nil || !inserted {
		t.Fatalf("changed taste should rebuild after cooldown: inserted=%v err=%v", inserted, err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	second, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if second.SnapshotID == first.SnapshotID {
		t.Fatal("expected a fresh snapshot after feedback")
	}
	if count := recommendationJobTypeCount(t, fixture.store, RecommendationBuildWorkflowJobType); count != before+1 {
		t.Fatalf("build count=%d, want %d", count, before+1)
	}
	if _, inserted, err := fixture.pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID); err != nil || inserted {
		t.Fatalf("unchanged state must not rebuild: inserted=%v err=%v", inserted, err)
	}
}

// hookRecommendationReranker runs a callback while a snapshot build is in
// progress, which is where a slow remote rerank leaves the build waiting.
type hookRecommendationReranker struct {
	during func()
	calls  int
}

func (*hookRecommendationReranker) Version() string { return "hook-test" }

func (r *hookRecommendationReranker) Rerank(_ context.Context, request RecommendationRerankRequest) ([]plannedSnapshotRow, error) {
	r.calls++
	if r.during != nil {
		r.during()
	}
	return clonePlannedSnapshotRows(request.Rows), nil
}

// newWallClockRecommendationPipeline uses the wall clock, because snapshot
// publication times come from it, and stays clear of the UTC day boundary.
func newWallClockRecommendationPipeline(t *testing.T, name string, reranker RecommendationSnapshotReranker) (recommendationPipelineFixture, *RecommendationPipeline) {
	t.Helper()
	fixture := newRecommendationPipelineFixture(t, name, 4, 4)
	now := time.Now().UTC().Truncate(time.Millisecond)
	if sinceMidnight := now.Sub(now.Truncate(recommendationRefreshBucket)); sinceMidnight < time.Hour || sinceMidnight > 22*time.Hour {
		t.Skip("cooldown scenario needs an hour on both sides of the UTC day boundary")
	}
	*fixture.now = now
	pipeline, err := NewRecommendationPipeline(fixture.store, RecommendationPipelineConfig{
		IndexBatchSize: 4, CandidateLimit: 100, Now: func() time.Time { return *fixture.now }, Reranker: reranker,
	})
	if err != nil {
		t.Fatal(err)
	}
	return fixture, pipeline
}

func recommendationProfileBuildState(t *testing.T, store *Store, profileID string) (current sql.NullInt64, published string, publishedRevision, dirtyRevision int64) {
	t.Helper()
	if err := store.db.QueryRow(`
		SELECT current_build_job_id, published_snapshot_id, published_dirty_revision, dirty_revision
		FROM recommendation_profile_pipeline_state WHERE profile_id=?
	`, profileID).Scan(&current, &published, &publishedRevision, &dirtyRevision); err != nil {
		t.Fatal(err)
	}
	return current, published, publishedRevision, dirtyRevision
}

// runRecommendationBuildClaim runs one build the way the workflow runner does:
// leased while it runs, then completed.
func runRecommendationBuildClaim(t *testing.T, store *Store, pipeline *RecommendationPipeline, jobID int64) {
	t.Helper()
	claimed := claimRecommendationJob(t, store, "build-test", time.Minute)
	if claimed.ID != jobID {
		t.Fatalf("claimed job %d, want build %d", claimed.ID, jobID)
	}
	if failure := pipeline.handleBuildJob(t.Context(), *claimed); failure != nil {
		t.Fatalf("build %d failed: %#v", jobID, failure)
	}
	completeRecommendationClaim(t, store, *claimed)
}

func TestRecommendationFeedbackDuringBuildWaitsForCooldownAfterPublication(t *testing.T) {
	hook := &hookRecommendationReranker{}
	fixture, pipeline := newWallClockRecommendationPipeline(t, "feedback-during-build.db", hook)
	start := *fixture.now
	if _, _, err := pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, pipeline)
	first, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, start)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(),
		`UPDATE recommendation_snapshots SET completed_at=? WHERE snapshot_id=?`,
		start.Add(-31*time.Minute).UnixMilli(), first.SnapshotID); err != nil {
		t.Fatal(err)
	}
	eventAt := start.Add(-time.Hour)
	markDirty := func() {
		t.Helper()
		eventAt = eventAt.Add(time.Second)
		if _, err := fixture.store.MarkRecommendationProfileDirty(t.Context(), defaultProfileID, eventAt); err != nil {
			t.Fatal(err)
		}
	}
	markDirty()
	build, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID)
	if err != nil || !inserted {
		t.Fatalf("feedback after the cooldown must rebuild: inserted=%v err=%v", inserted, err)
	}
	// A playback checkpoint and a reconcile tick land while the build waits on
	// its remote rerank.
	hook.during = func() {
		markDirty()
		duringBuild, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID)
		if err != nil || inserted || duringBuild.ID != build.ID {
			t.Errorf("feedback during a build queued another build: job=%d inserted=%v err=%v", duringBuild.ID, inserted, err)
		}
	}
	runRecommendationBuildClaim(t, fixture.store, pipeline, build.ID)
	hook.during = nil
	second, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, start)
	if err != nil || second.SnapshotID == first.SnapshotID {
		t.Fatalf("feedback build did not publish: %v", err)
	}
	current, published, publishedRevision, dirtyRevision := recommendationProfileBuildState(t, fixture.store, defaultProfileID)
	if published != second.SnapshotID || publishedRevision != dirtyRevision-1 || current.Int64 != build.ID {
		t.Fatalf("publication not recorded: current=%v published=%s/%d dirty=%d want %s/%d",
			current, published, publishedRevision, dirtyRevision, second.SnapshotID, dirtyRevision-1)
	}

	// The mid-build feedback waits for the cooldown from this publication, then
	// schedules exactly one follow-up.
	*fixture.now = start.Add(recommendationFeedbackRefreshInterval - time.Minute)
	if _, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID); err != nil || inserted {
		t.Fatalf("follow-up ran inside the cooldown: inserted=%v err=%v", inserted, err)
	}
	*fixture.now = start.Add(recommendationFeedbackRefreshInterval + time.Minute)
	followUp, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID)
	if err != nil || !inserted {
		t.Fatalf("follow-up after the cooldown: inserted=%v err=%v", inserted, err)
	}
	markDirty()
	if again, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID); err != nil || inserted || again.ID != followUp.ID {
		t.Fatalf("second follow-up queued beside the first: job=%d inserted=%v err=%v", again.ID, inserted, err)
	}

	// A build that can no longer run (retries exhausted, or a crashed worker's
	// expired lease) does not hold the profile.
	if _, err := fixture.store.db.ExecContext(t.Context(),
		`UPDATE workflow_jobs SET state='DEAD', completed_at=? WHERE id=?`, start.UnixMilli(), followUp.ID); err != nil {
		t.Fatal(err)
	}
	replacement, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), defaultProfileID)
	if err != nil || !inserted || replacement.ID == followUp.ID {
		t.Fatalf("dead build blocked the profile: job=%d inserted=%v err=%v", replacement.ID, inserted, err)
	}
	if failure := pipeline.handleBuildJob(t.Context(), followUp); failure != nil {
		t.Fatalf("superseded build: %#v", failure)
	}
	if active, _ := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, start); active.SnapshotID != second.SnapshotID {
		t.Fatal("a superseded build published")
	}

	// A new UTC day is not held back by the cooldown or by an in-flight build:
	// the stale build hands over to the new day's build as it finishes.
	*fixture.now = start.Truncate(recommendationRefreshBucket).Add(recommendationRefreshBucket + time.Minute)
	runRecommendationBuildClaim(t, fixture.store, pipeline, replacement.ID)
	current, _, _, _ = recommendationProfileBuildState(t, fixture.store, defaultProfileID)
	nextDay, err := workflowJobByID(t.Context(), fixture.store.db, current.Int64)
	if err != nil || nextDay.ID == replacement.ID || nextDay.State != WorkflowJobPending {
		t.Fatalf("new day build=%#v err=%v", nextDay, err)
	}
	runRecommendationBuildClaim(t, fixture.store, pipeline, nextDay.ID)
	if active, _ := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now); active.SnapshotID == second.SnapshotID {
		t.Fatal("new UTC day did not publish")
	}
}

func TestRecommendationStartSnapshotDefersButDoesNotSuppressFirstPipelineBuild(t *testing.T) {
	hook := &hookRecommendationReranker{}
	fixture, pipeline := newWallClockRecommendationPipeline(t, "start-snapshot.db", hook)
	start := *fixture.now
	if _, _, err := pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, pipeline)

	viewer, err := fixture.store.EnsureAccountScope(t.Context(), "start-snapshot-viewer")
	if err != nil {
		t.Fatal(err)
	}
	if err := fixture.store.buildViewerRecommendationSnapshot(t.Context(), viewer); err != nil {
		t.Fatal(err)
	}
	startSnapshot, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), viewer.StorageProfileID, start)
	if err != nil {
		t.Fatal(err)
	}
	hook.calls = 0
	if err := pipeline.EnqueueAllProfileSnapshots(t.Context()); err != nil {
		t.Fatal(err)
	}
	current, _, _, _ := recommendationProfileBuildState(t, fixture.store, viewer.StorageProfileID)
	if current.Valid {
		t.Fatalf("first pipeline build queued right after the start snapshot: job %d", current.Int64)
	}
	// Feedback one minute after the start snapshot waits for its cooldown too.
	*fixture.now = start.Add(time.Minute)
	if _, err := fixture.store.MarkRecommendationProfileDirty(t.Context(), viewer.StorageProfileID, *fixture.now); err != nil {
		t.Fatal(err)
	}
	if _, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), viewer.StorageProfileID); err != nil || inserted {
		t.Fatalf("feedback rebuilt inside the start snapshot's cooldown: inserted=%v err=%v", inserted, err)
	}

	// The same day, once the cooldown has passed, the pipeline's own build (with
	// the reranker) replaces the start snapshot and records its publication.
	*fixture.now = start.Add(recommendationFeedbackRefreshInterval + time.Minute)
	build, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), viewer.StorageProfileID)
	if err != nil || !inserted {
		t.Fatalf("first pipeline build after the cooldown: inserted=%v err=%v", inserted, err)
	}
	runRecommendationBuildClaim(t, fixture.store, pipeline, build.ID)
	replaced, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), viewer.StorageProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	_, published, _, _ := recommendationProfileBuildState(t, fixture.store, viewer.StorageProfileID)
	if replaced.SnapshotID == startSnapshot.SnapshotID || replaced.ModelVersion != pipeline.modelVersion ||
		hook.calls != 1 || published != replaced.SnapshotID {
		t.Fatalf("start snapshot %s (%s) not replaced by pipeline build: active=%s model=%s reranks=%d published=%q",
			startSnapshot.SnapshotID, startSnapshot.ModelVersion, replaced.SnapshotID, replaced.ModelVersion, hook.calls, published)
	}
}

func TestRecommendationBuildQueuedBeforeStartSnapshotWaitsForItsCooldown(t *testing.T) {
	fixture, pipeline := newWallClockRecommendationPipeline(t, "start-snapshot-race.db", nil)
	if _, _, err := pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, pipeline)
	viewer, err := fixture.store.EnsureAccountScope(t.Context(), "start-snapshot-race")
	if err != nil {
		t.Fatal(err)
	}
	build, inserted, err := pipeline.EnqueueProfileSnapshot(t.Context(), viewer.StorageProfileID)
	if err != nil || !inserted {
		t.Fatalf("first build: inserted=%v err=%v", inserted, err)
	}
	if err := fixture.store.buildViewerRecommendationSnapshot(t.Context(), viewer); err != nil {
		t.Fatal(err)
	}
	claimed := claimRecommendationJob(t, fixture.store, "start-race", time.Minute)
	if claimed.ID != build.ID {
		t.Fatalf("claimed %d, want %d", claimed.ID, build.ID)
	}
	failure := pipeline.handleBuildJob(t.Context(), *claimed)
	if failure == nil || !failure.Deferred || failure.RetryAfter <= recommendationFeedbackRefreshInterval-time.Minute ||
		failure.RetryAfter > recommendationFeedbackRefreshInterval+time.Minute {
		t.Fatalf("build queued before the start snapshot ran inside its cooldown: %#v", failure)
	}
	deferred, err := fixture.store.FailWorkflowJob(t.Context(), claimed.ID, claimed.LeaseOwner, claimed.LeaseToken, *failure, time.Now().UTC())
	if err != nil || deferred.State != WorkflowJobRetryWait || deferred.AttemptCount != 0 {
		t.Fatalf("deferred build=%#v err=%v", deferred, err)
	}
}
