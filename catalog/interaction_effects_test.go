package main

import (
	"database/sql"
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestInteractionAndEffectJobCommitAtomicallyAndDuplicateDoesNotEnqueue(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	event := interactionEvent("atomic-details", InteractionDetailsOpen, "media-one", now)
	if _, err := store.db.ExecContext(t.Context(), `
		CREATE TRIGGER reject_interaction_effect_job
		BEFORE INSERT ON workflow_jobs
		WHEN NEW.source='interaction'
		BEGIN
			SELECT RAISE(ABORT, 'injected workflow enqueue failure');
		END
	`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{event},
	}); err == nil {
		t.Fatal("interaction unexpectedly committed without its durable effect job")
	}
	assertInteractionEffectCounts(t, store, 0, 0, 0)
	if _, err := store.db.ExecContext(t.Context(), `DROP TRIGGER reject_interaction_effect_job`); err != nil {
		t.Fatal(err)
	}

	first := recordInteraction(t, store, event)
	if !first.Stored || first.Duplicate {
		t.Fatalf("first result = %#v", first)
	}
	duplicate := recordInteraction(t, store, event)
	if duplicate.Stored || !duplicate.Duplicate {
		t.Fatalf("duplicate result = %#v", duplicate)
	}
	assertInteractionEffectCounts(t, store, 1, 1, 1)
}

func TestInteractionEffectMigrationRollbackReapplyPreservesHistoryAndRefusesEffectLoss(t *testing.T) {
	store := newInteractionStore(t)
	if err := rollbackMainSchemaAfter(t.Context(), store.db, 7); err != nil {
		t.Fatal(err)
	}
	// The widened event constraint remains intentionally compatible across a
	// code rollback. Seed one row directly while the v8 effect tables are absent
	// and prove reapplying v8 preserves it.
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO interaction_events(
			profile_id, event_id, installation_id, session_id, canonical_work_id,
			subject_type, subject_id, event_type, event_at, client_event_at,
			received_at, payload_hash
		) VALUES(?, 'rollback-search', 'installation-1', 'session-1', 'work-one',
			'WORK', 'work-one', 'search_selection', ?, ?, ?, ?)
	`, defaultProfileID, now.UnixMilli(), now.UnixMilli(), now.UnixMilli(),
		strings.Repeat("a", 64)); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), store.db, mainSchemaMigrations); err != nil {
		t.Fatal(err)
	}
	var preserved int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM interaction_events
		WHERE profile_id=? AND event_id='rollback-search' AND event_type='search_selection'
	`, defaultProfileID).Scan(&preserved); err != nil || preserved != 1 {
		t.Fatalf("preserved search rows = %d err=%v", preserved, err)
	}
	var foreignKeyViolations int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM pragma_foreign_key_check
	`).Scan(&foreignKeyViolations); err != nil || foreignKeyViolations != 0 {
		t.Fatalf("foreign key violations after v8 reapply = %d err=%v", foreignKeyViolations, err)
	}

	event := interactionEvent("rollback-guard", InteractionDetailsOpen, "media-one", now.Add(time.Second))
	recordInteraction(t, store, event)
	if err := rollbackMainSchemaAfter(t.Context(), store.db, 8); err != nil {
		t.Fatal(err)
	}
	if err := rollbackSchemaMigration(
		t.Context(), store.db, mainSchemaMigrations[7],
	); err == nil {
		t.Fatal("rollback unexpectedly discarded a durable interaction effect")
	}
	assertInteractionEffectCounts(t, store, 2, 1, 1)
	var appliedVersion int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM schema_migrations WHERE version=8
	`).Scan(&appliedVersion); err != nil || appliedVersion != 1 {
		t.Fatalf("v8 ledger after refused rollback = %d err=%v", appliedVersion, err)
	}
}

func TestInteractionEffectSurvivesRestartAndWorkerReplayIsIdempotent(t *testing.T) {
	fixture := newSnapshotFixture(t)
	offer := interactionEffectTestOffer(t, fixture, "restart")
	eventAt := fixture.now.Add(time.Minute)
	event := interactionHealthEvent("restart-failure", InteractionPlaybackFailure, offer.OfferID, eventAt)
	recordInteraction(t, fixture.store, event)
	job := interactionEffectTestJob(t, fixture.store, event.EventID)
	handler := mustInteractionEffectHandler(t, fixture.store)
	if failure := handler.HandleWorkflowJob(t.Context(), job); failure != nil {
		t.Fatalf("first effect attempt = %#v", failure)
	}
	assertInteractionOfferHealth(t, fixture.store, offer.OfferID, 0, eventAt.UnixMilli(), 1)
	if err := fixture.store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(fixture.dbPath, "")
	if err != nil {
		t.Fatal(err)
	}
	fixture.store = reopened
	handler = mustInteractionEffectHandler(t, reopened)
	claimed := claimWorkflowTestJob(
		t, reopened, "restart-worker", []string{InteractionEffectWorkflowSource}, time.Minute, time.Now().UTC(),
	)
	if failure := handler.HandleWorkflowJob(t.Context(), *claimed); failure != nil {
		t.Fatalf("replayed effect attempt = %#v", failure)
	}
	if err := reopened.CompleteWorkflowJob(
		t.Context(), claimed.ID, claimed.LeaseOwner, claimed.LeaseToken, time.Now().UTC(),
	); err != nil {
		t.Fatal(err)
	}
	assertInteractionOfferHealth(t, reopened, offer.OfferID, 0, eventAt.UnixMilli(), 1)
	if revision := interactionEffectProfileRevision(t, reopened); revision != 1 {
		t.Fatalf("dirty revision after worker replay = %d, want 1", revision)
	}
	var dirtyEvents int
	if err := reopened.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM recommendation_profile_dirty_events
		WHERE profile_id=? AND idempotency_key=?
	`, defaultProfileID, "interaction:"+defaultProfileID+":"+event.EventID).Scan(&dirtyEvents); err != nil || dirtyEvents != 1 {
		t.Fatalf("exact-once dirty events = %d err=%v", dirtyEvents, err)
	}
}

func TestInteractionHealthSameMillisecondConcurrentFailuresAndOutOfOrderSuccess(t *testing.T) {
	fixture := newSnapshotFixture(t)
	offer := interactionEffectTestOffer(t, fixture, "same-ms")
	eventAt := fixture.now.Add(time.Minute)
	failures := []InteractionEvent{
		interactionHealthEvent("failure-a", InteractionPlaybackFailure, offer.OfferID, eventAt),
		interactionHealthEvent("failure-b", InteractionPlaybackFailure, offer.OfferID, eventAt),
	}
	for _, event := range failures {
		recordInteraction(t, fixture.store, event)
	}
	handler := mustInteractionEffectHandler(t, fixture.store)
	runner, err := NewWorkflowRunner(fixture.store, WorkflowRunnerConfig{
		Owner: "interaction-concurrent", Sources: []string{InteractionEffectWorkflowSource},
		Concurrency: 2, LeaseDuration: time.Second, RenewInterval: 100 * time.Millisecond,
		PollInterval: time.Millisecond, AttemptTimeout: time.Second,
	}, handler)
	if err != nil {
		t.Fatal(err)
	}
	runWorkflowRunnerUntil(t, runner, func() bool {
		return interactionEffectWorkflowStateCount(t, fixture.store, WorkflowJobSucceeded) == 2
	})
	assertInteractionOfferHealth(t, fixture.store, offer.OfferID, 0, eventAt.UnixMilli(), 2)
	if revision := interactionEffectProfileRevision(t, fixture.store); revision != 2 {
		t.Fatalf("dirty revision after two failures = %d, want 2", revision)
	}

	// At the same timestamp, event_id is the deterministic tie breaker. This
	// success sorts after both failures and resets them.
	success := interactionHealthEvent("zz-success", InteractionCompletion, offer.OfferID, eventAt)
	recordInteraction(t, fixture.store, success)
	runOneInteractionEffect(t, fixture.store)
	assertInteractionOfferHealth(t, fixture.store, offer.OfferID, eventAt.UnixMilli(), eventAt.UnixMilli(), 0)
	if revision := interactionEffectProfileRevision(t, fixture.store); revision != 3 {
		t.Fatalf("dirty revision after success = %d, want 3", revision)
	}

	// This delayed event sorts before the success. It is durably consumed but
	// cannot make the offer unhealthy or trigger another availability rebuild.
	delayed := interactionHealthEvent("aa-delayed", InteractionPlaybackFailure, offer.OfferID, eventAt)
	recordInteraction(t, fixture.store, delayed)
	runOneInteractionEffect(t, fixture.store)
	assertInteractionOfferHealth(t, fixture.store, offer.OfferID, eventAt.UnixMilli(), eventAt.UnixMilli(), 0)
	if revision := interactionEffectProfileRevision(t, fixture.store); revision != 3 {
		t.Fatalf("dirty revision after superseded failure = %d, want 3", revision)
	}
	var changed int
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT health_changed FROM interaction_effects
		WHERE profile_id=? AND event_id=?
	`, defaultProfileID, delayed.EventID).Scan(&changed); err != nil || changed != 0 {
		t.Fatalf("delayed health_changed = %d err=%v", changed, err)
	}
}

func TestInteractionEffectInvalidOfferIsPermanentAndFailureIsAvailabilityOnly(t *testing.T) {
	store := newInteractionStore(t)
	event := interactionHealthEvent(
		"missing-offer", InteractionPlaybackFailure, "offer-does-not-exist",
		time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond),
	)
	recordInteraction(t, store, event)
	var tasteChanged int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT taste_changed FROM interaction_effects WHERE profile_id=? AND event_id=?
	`, defaultProfileID, event.EventID).Scan(&tasteChanged); err != nil || tasteChanged != 0 {
		t.Fatalf("failure taste_changed = %d err=%v", tasteChanged, err)
	}
	handler := mustInteractionEffectHandler(t, store)
	runner := newWorkflowRunnerForTest(t, store, 1, handler)
	runWorkflowRunnerUntil(t, runner, func() bool {
		return interactionEffectWorkflowStateCount(t, store, WorkflowJobDead) == 1
	})
	job := interactionEffectTestJob(t, store, event.EventID)
	if job.AttemptCount != 1 || job.LastErrorCategory != "INVALID_OFFER" {
		t.Fatalf("invalid offer job = %#v", job)
	}
	var healthStatus string
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT health_status FROM interaction_effects WHERE profile_id=? AND event_id=?
	`, defaultProfileID, event.EventID).Scan(&healthStatus); err != nil ||
		healthStatus != interactionEffectHealthInvalidOffer {
		t.Fatalf("invalid offer health status = %q err=%v", healthStatus, err)
	}
	if revision := interactionEffectProfileRevision(t, store); revision != 0 {
		t.Fatalf("invalid offer dirty revision = %d, want 0", revision)
	}
}

func TestInteractionEffectPersistenceFailureRetriesThenCompletes(t *testing.T) {
	fixture := newSnapshotFixture(t)
	offer := interactionEffectTestOffer(t, fixture, "retry")
	event := interactionHealthEvent(
		"retry-failure", InteractionPlaybackFailure, offer.OfferID, fixture.now.Add(time.Minute),
	)
	recordInteraction(t, fixture.store, event)
	if _, err := fixture.store.db.ExecContext(t.Context(), `DROP TABLE interaction_offer_health_baselines`); err != nil {
		t.Fatal(err)
	}
	claimed := claimWorkflowTestJob(
		t, fixture.store, "retry-worker", []string{InteractionEffectWorkflowSource}, time.Minute, time.Now().UTC(),
	)
	handler := mustInteractionEffectHandler(t, fixture.store)
	failure := handler.HandleWorkflowJob(t.Context(), *claimed)
	if failure == nil || failure.Permanent || failure.Category != "PERSISTENCE_ERROR" {
		t.Fatalf("transient failure = %#v", failure)
	}
	retryAt := time.Now().UTC()
	retried, err := fixture.store.failWorkflowJob(
		t.Context(), claimed.ID, claimed.LeaseOwner, claimed.LeaseToken, *failure, retryAt,
		func(time.Duration) time.Duration { return 0 },
	)
	if err != nil || retried.State != WorkflowJobRetryWait || retried.AttemptCount != 1 {
		t.Fatalf("retry state = %#v err=%v", retried, err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		CREATE TABLE interaction_offer_health_baselines(
			offer_id TEXT PRIMARY KEY CHECK(length(offer_id) BETWEEN 1 AND 128),
			last_success_at INTEGER,
			last_failure_at INTEGER,
			consecutive_failures INTEGER NOT NULL CHECK(consecutive_failures >= 0),
			captured_at INTEGER NOT NULL
		)
	`); err != nil {
		t.Fatal(err)
	}
	claimed = claimWorkflowTestJob(
		t, fixture.store, "retry-worker", []string{InteractionEffectWorkflowSource},
		time.Minute, retryAt.Add(2*time.Second),
	)
	if failure := handler.HandleWorkflowJob(t.Context(), *claimed); failure != nil {
		t.Fatalf("retry effect = %#v", failure)
	}
	if err := fixture.store.CompleteWorkflowJob(
		t.Context(), claimed.ID, claimed.LeaseOwner, claimed.LeaseToken, time.Now().UTC(),
	); err != nil {
		t.Fatal(err)
	}
	assertInteractionOfferHealth(t, fixture.store, offer.OfferID, 0, event.EventAt.UnixMilli(), 1)
}

func TestSearchSelectionIsAcceptedAsWeakTasteAndNotWatchedSeed(t *testing.T) {
	fixture := newSnapshotFixture(t)
	offer := interactionEffectTestOffer(t, fixture, "search")
	event := interactionEvent(
		"search-selected", InteractionSearchSelection, offer.MediaID, fixture.now.Add(time.Minute),
	)
	event.CanonicalWorkID = offer.WorkID
	recordInteraction(t, fixture.store, event)
	runOneInteractionEffect(t, fixture.store)
	if revision := interactionEffectProfileRevision(t, fixture.store); revision != 1 {
		t.Fatalf("search selection dirty revision = %d, want 1", revision)
	}
	behaviors, err := fixture.store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil {
		t.Fatal(err)
	}
	var selected *RecommendationBehavior
	for index := range behaviors {
		if behaviors[index].EventID == event.EventID {
			selected = &behaviors[index]
			break
		}
	}
	if selected == nil || selected.EventType != SearchSelection {
		t.Fatalf("search behavior = %#v", selected)
	}
	work := recommendationWork(offer.WorkID, "Drama")
	profile := BuildTasteProfile(
		[]RecommendationBehavior{*selected},
		map[string]RecommendationWorkFeatures{offer.WorkID: work}, fixture.now.Add(2*time.Minute),
		DefaultRecommendationWeights(),
	)
	_, watched := profile.WatchedWorkID[offer.WorkID]
	if !profile.Warm() || len(profile.SeedWeights) != 0 || watched {
		t.Fatalf("search taste profile = %#v", profile)
	}
}

func interactionEffectTestOffer(t *testing.T, fixture *snapshotFixture, remoteID string) CatalogOfferingRecord {
	t.Helper()
	fixture.publishMedia(t, []Media{
		snapshotMovie(remoteID, "Effect "+remoteID, "Drama", 2026, 8, fixture.now),
	})
	return fixture.index(t, remoteID, CatalogOfferingIndexInput{Genres: []string{"Drama"}})
}

func interactionHealthEvent(
	eventID string,
	eventType InteractionEventType,
	offerID string,
	eventAt time.Time,
) InteractionEvent {
	event := interactionEvent(eventID, eventType, "", eventAt)
	event.OfferID = offerID
	switch eventType {
	case InteractionPlaybackFailure:
		event.FailureCategory = "network"
	case InteractionQualifiedPlay:
		engaged := int64(30_000)
		event.EngagedMS = &engaged
	case InteractionCompletion:
		duration := int64(60_000)
		event.DurationMS = &duration
	}
	return event
}

func mustInteractionEffectHandler(t *testing.T, store *Store) WorkflowHandler {
	t.Helper()
	handler, err := NewInteractionEffectWorkflowHandler(store)
	if err != nil {
		t.Fatal(err)
	}
	return handler
}

func TestInteractionEffectReconcilerRepairsRollbackWriteGapIdempotently(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC().Truncate(time.Millisecond)
	// Simulate the preserved pre-effect binary: it inserts a valid interaction
	// and current feedback state after v8 is already in the ledger, but cannot
	// create interaction_effects or workflow work.
	event := interactionEvent("rollback-gap", InteractionNotInterested, "media-one", now)
	normalized, err := normalizeInteraction(event, defaultProfileID, now)
	if err != nil {
		t.Fatal(err)
	}
	err = withSQLTransaction(t.Context(), store.db, func(tx *sql.Tx) error {
		result, err := tx.ExecContext(t.Context(), `
			INSERT INTO interaction_events(
				profile_id, event_id, installation_id, session_id, canonical_work_id, offer_id,
				media_id, subject_type, subject_id, item_id, delivery_id, snapshot_id,
				model_version, section_id, row_index, rank, event_type, event_at, client_event_at,
				received_at, payload_hash, position_ms, duration_ms, engaged_ms, failure_category,
				failure_code, failure_http_status, undo_event_id
			) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		`, normalized.ProfileID, normalized.EventID, normalized.InstallationID, normalized.SessionID,
			normalized.CanonicalWorkID, normalized.OfferID, normalized.MediaID,
			normalized.SubjectType, normalized.SubjectID, normalized.ItemID, normalized.DeliveryID,
			normalized.SnapshotID, normalized.ModelVersion, normalized.SectionID,
			nullableInt(normalized.RowIndex), nullableInt(normalized.Rank), normalized.EventType,
			normalized.EventAt.UnixMilli(), normalized.ClientEventAt.UnixMilli(), now.UnixMilli(),
			normalized.PayloadHash, nil, nil, nil, "", "", nil, "")
		if err != nil {
			return err
		}
		if changed, err := result.RowsAffected(); err != nil || changed != 1 {
			return fmt.Errorf("legacy event insert changed=%d: %w", changed, err)
		}
		_, err = tx.ExecContext(t.Context(), `
			INSERT INTO recommendation_feedback(
				profile_id, subject_type, subject_id, feedback_type, active, canonical_work_id,
				offer_id, media_id, event_at, source_event_id, updated_at, revision
			) VALUES(?, ?, ?, 'NOT_INTERESTED', 1, ?, ?, ?, ?, ?, ?, 1)
		`, normalized.ProfileID, normalized.SubjectType, normalized.SubjectID,
			normalized.CanonicalWorkID, normalized.OfferID, normalized.MediaID,
			normalized.EventAt.UnixMilli(), normalized.EventID, now.UnixMilli())
		return err
	})
	if err != nil {
		t.Fatal(err)
	}

	if repaired, err := store.ReconcileInteractionEffects(t.Context(), 100); err != nil || repaired != 1 {
		t.Fatalf("first reconciliation repaired=%d err=%v", repaired, err)
	}
	assertInteractionEffectCounts(t, store, 1, 1, 1)
	if repaired, err := store.ReconcileInteractionEffects(t.Context(), 100); err != nil || repaired != 0 {
		t.Fatalf("second reconciliation repaired=%d err=%v", repaired, err)
	}
	assertInteractionEffectCounts(t, store, 1, 1, 1)
	runOneInteractionEffect(t, store)
	if got := interactionEffectProfileRevision(t, store); got != 1 {
		t.Fatalf("reconciled dirty revision=%d, want 1", got)
	}
}

func runOneInteractionEffect(t *testing.T, store *Store) {
	t.Helper()
	claimed := claimWorkflowTestJob(
		t, store, "interaction-one", []string{InteractionEffectWorkflowSource}, time.Minute, time.Now().UTC(),
	)
	handler := mustInteractionEffectHandler(t, store)
	if failure := handler.HandleWorkflowJob(t.Context(), *claimed); failure != nil {
		t.Fatalf("interaction effect = %#v", failure)
	}
	if err := store.CompleteWorkflowJob(
		t.Context(), claimed.ID, claimed.LeaseOwner, claimed.LeaseToken, time.Now().UTC(),
	); err != nil {
		t.Fatal(err)
	}
}

func interactionEffectTestJob(t *testing.T, store *Store, eventID string) WorkflowJob {
	t.Helper()
	job, err := scanWorkflowJob(store.db.QueryRowContext(t.Context(), `
		SELECT `+workflowJobColumns+`
		FROM workflow_jobs
		WHERE source=? AND dedup_key=?
	`, InteractionEffectWorkflowSource, "profile:"+defaultProfileID+":event:"+eventID))
	if err != nil {
		t.Fatal(err)
	}
	return job
}

func assertInteractionEffectCounts(t *testing.T, store *Store, events, effects, jobs int) {
	t.Helper()
	var gotEvents, gotEffects, gotJobs int
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM interaction_events`).Scan(&gotEvents); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM interaction_effects`).Scan(&gotEffects); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM workflow_jobs WHERE source=?
	`, InteractionEffectWorkflowSource).Scan(&gotJobs); err != nil {
		t.Fatal(err)
	}
	if gotEvents != events || gotEffects != effects || gotJobs != jobs {
		t.Fatalf("event/effect/job counts = %d/%d/%d, want %d/%d/%d",
			gotEvents, gotEffects, gotJobs, events, effects, jobs)
	}
}

func assertInteractionOfferHealth(
	t *testing.T,
	store *Store,
	offerID string,
	wantSuccessMS, wantFailureMS int64,
	wantConsecutive int,
) {
	t.Helper()
	var success, failure sql.NullInt64
	var consecutive int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT last_playback_success_at, last_playback_failure_at, consecutive_playback_failures
		FROM catalog_offerings WHERE offer_id=?
	`, offerID).Scan(&success, &failure, &consecutive); err != nil {
		t.Fatal(err)
	}
	if success.Valid != (wantSuccessMS != 0) || (success.Valid && success.Int64 != wantSuccessMS) ||
		failure.Valid != (wantFailureMS != 0) || (failure.Valid && failure.Int64 != wantFailureMS) ||
		consecutive != wantConsecutive {
		t.Fatalf("offer health success=%#v failure=%#v consecutive=%d, want %d/%d/%d",
			success, failure, consecutive, wantSuccessMS, wantFailureMS, wantConsecutive)
	}
}

func interactionEffectProfileRevision(t *testing.T, store *Store) int64 {
	t.Helper()
	revision, err := loadRecommendationProfileRevision(t.Context(), store.db, defaultProfileID)
	if err != nil {
		t.Fatal(err)
	}
	return revision.DirtyRevision
}

func interactionEffectWorkflowStateCount(t *testing.T, store *Store, state WorkflowJobState) int {
	t.Helper()
	var count int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM workflow_jobs WHERE source=? AND state=?
	`, InteractionEffectWorkflowSource, state).Scan(&count); err != nil {
		t.Fatal(err)
	}
	return count
}
