package main

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
)

func newInteractionStore(t *testing.T) *Store {
	t.Helper()
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	return store
}

func interactionEvent(eventID string, eventType InteractionEventType, mediaID string, eventAt time.Time) InteractionEvent {
	return InteractionEvent{
		EventID: eventID, InstallationID: "installation-1", SessionID: "session-1",
		MediaID: mediaID, EventType: eventType, EventAt: eventAt,
	}
}

func recordInteraction(t *testing.T, store *Store, event InteractionEvent) InteractionResult {
	t.Helper()
	response, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID,
		Events:    []InteractionEvent{event},
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(response.Results) != 1 {
		t.Fatalf("interaction response = %#v", response)
	}
	return response.Results[0]
}

func TestInteractionMigrationSeedsDefaultAndUpgradesV2WithoutChangingPlayback(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "catalog.db")
	db := openMigrationTestDB(t, path)
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations[:2]); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(`
		INSERT INTO playback_progress(
			media_id, media_type, parent_series_id, position_ms, duration_ms,
			completed, removed, played_at, event_id, updated_at, revision
		) VALUES('legacy-movie', 'MOVIE', '', 123, 1000, 0, 0, 10, 'legacy-event', 11, 7)
	`); err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}

	store, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	profile, err := store.DefaultProfile(t.Context())
	if err != nil {
		store.Close()
		t.Fatal(err)
	}
	if profile.ID != defaultProfileID || profile.Name != "Default" || profile.CreatedAt.IsZero() {
		store.Close()
		t.Fatalf("default profile = %#v", profile)
	}
	state, err := store.PlaybackState(t.Context(), "legacy-movie")
	if err != nil || state.PositionMS != 123 || state.Revision != 7 {
		store.Close()
		t.Fatalf("legacy playback = %#v err=%v", state, err)
	}
	if got := migrationLedgerRows(t, store.db); len(got) != len(mainSchemaMigrations) {
		store.Close()
		t.Fatalf("migration ledger = %#v", got)
	}
	createdAt := profile.CreatedAt
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	profile, err = reopened.DefaultProfile(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if !profile.CreatedAt.Equal(createdAt) {
		t.Fatalf("default profile was reseeded: before=%s after=%s", createdAt, profile.CreatedAt)
	}
	var profiles int
	if err := reopened.db.QueryRow(`SELECT COUNT(*) FROM profiles WHERE id='default'`).Scan(&profiles); err != nil || profiles != 1 {
		t.Fatalf("default profiles = %d err=%v", profiles, err)
	}
}

func TestInteractionMigrationRollbackAndRepair(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "rollback.db"))
	defer db.Close()
	interactionMigrations := mainSchemaMigrations[:3]
	if err := applySchemaMigrations(t.Context(), db, interactionMigrations); err != nil {
		t.Fatal(err)
	}
	if err := rollbackSchemaMigration(t.Context(), db, interactionMigrations[2]); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"profiles", "interaction_events", "recommendation_exposures", "recommendation_feedback"} {
		if tableExists(t, db, table) {
			t.Fatalf("rollback left %s", table)
		}
	}
	if got := migrationLedgerRows(t, db); len(got) != 2 {
		t.Fatalf("ledger after rollback = %#v", got)
	}
	if err := applySchemaMigrations(t.Context(), db, interactionMigrations); err != nil {
		t.Fatal(err)
	}
	if !tableExists(t, db, "profiles") {
		t.Fatal("v3 did not reapply")
	}
	if _, err := db.Exec(`
		INSERT INTO interaction_events(
			profile_id, event_id, installation_id, session_id, event_type,
			event_at, client_event_at, received_at, payload_hash
		) VALUES('missing', 'fk-event', 'installation', 'session', 'details_open', 1, 1, 1, ?)
	`, strings.Repeat("a", 64)); err == nil {
		t.Fatal("interaction event without a profile bypassed its foreign key")
	}
	if _, err := db.Exec(`DELETE FROM profiles WHERE id='default'`); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations); err != nil {
		t.Fatal(err)
	}
	var repaired int
	if err := db.QueryRow(`SELECT COUNT(*) FROM profiles WHERE id='default'`).Scan(&repaired); err != nil || repaired != 1 {
		t.Fatalf("repaired default profiles = %d err=%v", repaired, err)
	}
	var foreignKeyViolations int
	if err := db.QueryRow(`SELECT COUNT(*) FROM pragma_foreign_key_check`).Scan(&foreignKeyViolations); err != nil || foreignKeyViolations != 0 {
		t.Fatalf("foreign-key violations = %d err=%v", foreignKeyViolations, err)
	}
}

func TestInteractionIdempotencyConflictAndBatchRollback(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	event := interactionEvent("feedback-1", InteractionNotInterested, "media-1", now)
	first := recordInteraction(t, store, event)
	if !first.Stored || first.Duplicate || !first.StateApplied {
		t.Fatalf("first result = %#v", first)
	}

	equivalent := event
	equivalent.EventAt = event.EventAt.In(time.FixedZone("offset", 4*60*60))
	equivalent.InstallationID = " installation-1 "
	equivalent.SessionID = " session-1 "
	equivalent.EventType = InteractionEventType(strings.ToUpper(string(equivalent.EventType)))
	retry := recordInteraction(t, store, equivalent)
	if retry.Stored || !retry.Duplicate || retry.StateApplied || !retry.CanonicalEventAt.Equal(first.CanonicalEventAt) {
		t.Fatalf("retry result = %#v", retry)
	}

	changed := event
	changed.MediaID = "media-2"
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{changed},
	}); !errors.Is(err, ErrInteractionEventConflict) {
		t.Fatalf("changed payload error = %v", err)
	}

	newEvent := interactionEvent("rolled-back", InteractionDetailsOpen, "media-3", now.Add(time.Second))
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID,
		Events:    []InteractionEvent{newEvent, changed},
	}); !errors.Is(err, ErrInteractionEventConflict) {
		t.Fatalf("batch conflict error = %v", err)
	}
	var rolledBack int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events WHERE event_id='rolled-back'`).Scan(&rolledBack); err != nil || rolledBack != 0 {
		t.Fatalf("rolled-back event count = %d err=%v", rolledBack, err)
	}
	var feedbackRows int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM recommendation_feedback`).Scan(&feedbackRows); err != nil || feedbackRows != 1 {
		t.Fatalf("feedback rows = %d err=%v", feedbackRows, err)
	}
}

func TestInteractionRepeatWithinBatchFollowsRetrySemantics(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	loved := interactionEvent("in-batch-rating", InteractionLovedIt, "media-1", now)
	details := interactionEvent("in-batch-details", InteractionDetailsOpen, "media-2", now.Add(time.Second))
	equivalent := loved
	equivalent.EventType = InteractionEventType(strings.ToUpper(string(loved.EventType)))
	equivalent.EventAt = loved.EventAt.In(time.FixedZone("offset", 4*60*60))
	response, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{loved, details, equivalent},
	})
	if err != nil {
		t.Fatalf("repeated identical event rejected the batch: %v", err)
	}
	if len(response.Results) != 3 {
		t.Fatalf("results = %#v", response.Results)
	}
	first, other, repeat := response.Results[0], response.Results[1], response.Results[2]
	if !first.Stored || first.Duplicate || !first.StateApplied || !other.Stored {
		t.Fatalf("first copies = %#v %#v", first, other)
	}
	if repeat.EventID != loved.EventID || repeat.Stored || !repeat.Duplicate || repeat.StateApplied ||
		!repeat.CanonicalEventAt.Equal(first.CanonicalEventAt) {
		t.Fatalf("in-batch repeat = %#v, want duplicate of %#v", repeat, first)
	}
	var events, effects int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events`).Scan(&events); err != nil || events != 2 {
		t.Fatalf("stored events = %d err=%v", events, err)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_effects`).Scan(&effects); err != nil || effects != 2 {
		t.Fatalf("queued effects = %d err=%v", effects, err)
	}

	// An identical repeat of an already-stored event stays a duplicate inside a
	// batch, while a changed payload under a reused ID is the usual conflict.
	retry, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{loved, loved},
	})
	if err != nil || len(retry.Results) != 2 || !retry.Results[0].Duplicate || !retry.Results[1].Duplicate ||
		!retry.Results[1].CanonicalEventAt.Equal(first.CanonicalEventAt) {
		t.Fatalf("stored repeat = %#v err=%v", retry, err)
	}
	changed := loved
	changed.EventType = InteractionNotMyThing
	fresh := interactionEvent("in-batch-fresh", InteractionDetailsOpen, "media-3", now.Add(2*time.Second))
	freshRepeat := fresh
	freshRepeat.MediaID = "media-4"
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{fresh, freshRepeat},
	}); !errors.Is(err, ErrInteractionEventConflict) {
		t.Fatalf("changed in-batch repeat error = %v", err)
	}
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{changed},
	}); !errors.Is(err, ErrInteractionEventConflict) {
		t.Fatalf("changed cross-batch payload error = %v", err)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events`).Scan(&events); err != nil || events != 2 {
		t.Fatalf("conflicting batches stored events = %d err=%v", events, err)
	}
}

func TestInteractionBatchSupportsEveryTypedEvent(t *testing.T) {
	store := newInteractionStore(t)
	base := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	positionMS, durationMS, engagedMS := int64(120_000), int64(2_400_000), int64(60_000)
	httpStatus := 503
	events := []InteractionEvent{
		interactionEvent("all-exposure", InteractionRecommendationExposure, "media-1", base),
		interactionEvent("all-details", InteractionDetailsOpen, "media-1", base.Add(time.Millisecond)),
		interactionEvent("all-start", InteractionPlaybackStart, "media-1", base.Add(2*time.Millisecond)),
		interactionEvent("all-qualified", InteractionQualifiedPlay, "media-1", base.Add(3*time.Millisecond)),
		interactionEvent("all-progress", InteractionProgress, "media-1", base.Add(4*time.Millisecond)),
		interactionEvent("all-completion", InteractionCompletion, "media-1", base.Add(5*time.Millisecond)),
		interactionEvent("all-failure", InteractionPlaybackFailure, "media-1", base.Add(6*time.Millisecond)),
		interactionEvent("all-favorite", InteractionFavorite, "media-1", base.Add(7*time.Millisecond)),
		interactionEvent("all-more-like-this", InteractionMoreLikeThis, "media-1", base.Add(8*time.Millisecond)),
		interactionEvent("all-not-interested", InteractionNotInterested, "media-1", base.Add(9*time.Millisecond)),
		interactionEvent("all-remove", InteractionRemoveContinueWatching, "media-1", base.Add(10*time.Millisecond)),
		interactionEvent("all-already-watched", InteractionAlreadyWatched, "media-1", base.Add(11*time.Millisecond)),
		interactionEvent("all-undo", InteractionUndoFeedback, "", base.Add(12*time.Millisecond)),
	}
	events[0].ItemID = "item-1"
	events[0].DeliveryID = "delivery-1"
	events[3].EngagedMS = &engagedMS
	events[4].PositionMS = &positionMS
	events[4].DurationMS = &durationMS
	events[5].DurationMS = &durationMS
	events[6].FailureCategory = "upstream"
	events[6].FailureCode = "unavailable"
	events[6].FailureHTTPStatus = &httpStatus
	events[12].UndoEventID = events[7].EventID

	response, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: events,
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(response.Results) != len(events) {
		t.Fatalf("results = %#v", response.Results)
	}
	for index, result := range response.Results {
		if !result.Stored || result.Duplicate {
			t.Fatalf("result[%d] = %#v", index, result)
		}
	}
	for _, index := range []int{0, 7, 8, 9, 11, 12} {
		if !response.Results[index].StateApplied {
			t.Fatalf("derived result[%d] = %#v", index, response.Results[index])
		}
	}
	for _, index := range []int{1, 2, 3, 4, 5, 6, 10} {
		if response.Results[index].StateApplied {
			t.Fatalf("telemetry result[%d] = %#v", index, response.Results[index])
		}
	}
	for _, feedbackType := range []string{"MORE_LIKE_THIS", "NOT_INTERESTED", "ALREADY_WATCHED"} {
		feedback, err := store.RecommendationFeedback(
			t.Context(), defaultProfileID, interactionSubjectMedia, "media-1", feedbackType,
		)
		if err != nil || !feedback.Active {
			t.Fatalf("%s feedback = %#v err=%v", feedbackType, feedback, err)
		}
	}
	favorite, err := store.RecommendationFeedback(
		t.Context(), defaultProfileID, interactionSubjectMedia, "media-1", "FAVORITE",
	)
	if err != nil || favorite.Active || favorite.SourceEventID != "all-undo" {
		t.Fatalf("favorite after in-batch undo = %#v err=%v", favorite, err)
	}
}

func TestInteractionFutureClampIsRetryStableAndDurableAcrossRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "catalog.db")
	store, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	event := interactionEvent(
		"future-1", InteractionNotInterested, "missing-after-refresh",
		time.Now().UTC().Add(24*time.Hour),
	)
	before := time.Now().UTC().Truncate(time.Millisecond)
	first := recordInteraction(t, store, event)
	after := time.Now().UTC().Truncate(time.Millisecond)
	if first.CanonicalEventAt.Before(before) || first.CanonicalEventAt.After(after) ||
		first.CanonicalEventAt.Equal(event.EventAt) {
		store.Close()
		t.Fatalf("future event was not clamped: %#v", first)
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	feedback, err := reopened.RecommendationFeedback(
		t.Context(), defaultProfileID, interactionSubjectMedia, "missing-after-refresh", "NOT_INTERESTED",
	)
	if err != nil || !feedback.Active || feedback.SourceEventID != event.EventID {
		t.Fatalf("durable feedback = %#v err=%v", feedback, err)
	}
	retry := recordInteraction(t, reopened, event)
	if !retry.Duplicate || retry.Stored || !retry.CanonicalEventAt.Equal(first.CanonicalEventAt) {
		t.Fatalf("durable retry = %#v want timestamp %s", retry, first.CanonicalEventAt)
	}
}

func TestConcurrentInteractionRetryStoresExactlyOnce(t *testing.T) {
	store := newInteractionStore(t)
	event := interactionEvent("concurrent-1", InteractionDetailsOpen, "media-1", time.Now().UTC())
	const writers = 12
	results := make(chan InteractionResult, writers)
	errorsSeen := make(chan error, writers)
	var start sync.WaitGroup
	start.Add(1)
	var workers sync.WaitGroup
	for range writers {
		workers.Add(1)
		go func() {
			defer workers.Done()
			start.Wait()
			response, err := store.RecordInteractionBatch(context.Background(), InteractionBatchRequest{
				ProfileID: defaultProfileID, Events: []InteractionEvent{event},
			})
			if err != nil {
				errorsSeen <- err
				return
			}
			results <- response.Results[0]
		}()
	}
	start.Done()
	workers.Wait()
	close(results)
	close(errorsSeen)
	for err := range errorsSeen {
		t.Errorf("concurrent retry: %v", err)
	}
	stored, duplicates := 0, 0
	for result := range results {
		if result.Stored {
			stored++
		}
		if result.Duplicate {
			duplicates++
		}
	}
	if stored != 1 || duplicates != writers-1 {
		t.Fatalf("stored=%d duplicates=%d", stored, duplicates)
	}
}

func TestRecommendationExposureDedupeUsesDeliverySessionAndItem(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC().Truncate(time.Millisecond)
	exposure := interactionEvent("exposure-1", InteractionRecommendationExposure, "media-1", now)
	exposure.ItemID = "item-1"
	exposure.DeliveryID = "delivery-1"
	first := recordInteraction(t, store, exposure)
	if !first.Stored || !first.StateApplied {
		t.Fatalf("first exposure = %#v", first)
	}
	duplicateExposure := exposure
	duplicateExposure.EventID = "exposure-2"
	second := recordInteraction(t, store, duplicateExposure)
	if !second.Stored || second.Duplicate || second.StateApplied {
		t.Fatalf("deduped exposure = %#v", second)
	}
	otherSession := exposure
	otherSession.EventID = "exposure-3"
	otherSession.SessionID = "session-2"
	third := recordInteraction(t, store, otherSession)
	if !third.Stored || !third.StateApplied {
		t.Fatalf("other-session exposure = %#v", third)
	}
	otherDelivery := exposure
	otherDelivery.EventID = "exposure-4"
	otherDelivery.DeliveryID = "delivery-2"
	fourth := recordInteraction(t, store, otherDelivery)
	if !fourth.Stored || !fourth.StateApplied {
		t.Fatalf("other-delivery exposure = %#v", fourth)
	}
	otherItem := exposure
	otherItem.EventID = "exposure-5"
	otherItem.ItemID = "item-2"
	fifth := recordInteraction(t, store, otherItem)
	if !fifth.Stored || !fifth.StateApplied {
		t.Fatalf("other-item exposure = %#v", fifth)
	}
	var events, exposures int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events`).Scan(&events); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM recommendation_exposures`).Scan(&exposures); err != nil {
		t.Fatal(err)
	}
	if events != 5 || exposures != 4 {
		t.Fatalf("events=%d exposures=%d", events, exposures)
	}
}

func TestInteractionProfileIsolationAtStoreBoundary(t *testing.T) {
	store := newInteractionStore(t)
	if _, err := store.db.Exec(`
		INSERT INTO profiles(id, name, created_at, updated_at) VALUES('other', 'Other', 1, 1)
	`); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	event := interactionEvent("shared-event-id", InteractionFavorite, "media-1", now)
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{event},
	}); err != nil {
		t.Fatal(err)
	}
	event.ProfileID = "other"
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: "other", Events: []InteractionEvent{event},
	}); err != nil {
		t.Fatal(err)
	}
	for _, profileID := range []string{defaultProfileID, "other"} {
		feedback, err := store.RecommendationFeedback(
			t.Context(), profileID, interactionSubjectMedia, "media-1", "FAVORITE",
		)
		if err != nil || !feedback.Active || feedback.ProfileID != profileID {
			t.Fatalf("%s feedback = %#v err=%v", profileID, feedback, err)
		}
	}
	var events int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events WHERE event_id='shared-event-id'`).Scan(&events); err != nil || events != 2 {
		t.Fatalf("isolated event rows = %d err=%v", events, err)
	}
	if _, err := store.Feed(t.Context(), feedOptions{ProfileID: "other"}); !errors.Is(err, ErrInteractionProfileNotFound) {
		t.Fatalf("non-default feed profile error = %v", err)
	}
}

func TestFeedbackKindsLWWAndExactUndo(t *testing.T) {
	store := newInteractionStore(t)
	base := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	notInterested := interactionEvent("not-interested-1", InteractionNotInterested, "media-1", base)
	if result := recordInteraction(t, store, notInterested); !result.StateApplied {
		t.Fatalf("not interested = %#v", result)
	}
	favorite := interactionEvent("favorite-1", InteractionFavorite, "media-1", base.Add(time.Second))
	if result := recordInteraction(t, store, favorite); !result.StateApplied {
		t.Fatalf("favorite = %#v", result)
	}
	for _, feedbackType := range []string{"NOT_INTERESTED", "FAVORITE"} {
		feedback, err := store.RecommendationFeedback(
			t.Context(), defaultProfileID, interactionSubjectMedia, "media-1", feedbackType,
		)
		if err != nil || !feedback.Active {
			t.Fatalf("%s feedback = %#v err=%v", feedbackType, feedback, err)
		}
	}

	older := interactionEvent("not-interested-old", InteractionNotInterested, "media-1", base.Add(-time.Minute))
	if result := recordInteraction(t, store, older); !result.Stored || result.StateApplied {
		t.Fatalf("older feedback = %#v", result)
	}
	undo := interactionEvent("undo-1", InteractionUndoFeedback, "", base.Add(2*time.Minute))
	undo.UndoEventID = notInterested.EventID
	if result := recordInteraction(t, store, undo); !result.StateApplied {
		t.Fatalf("undo = %#v", result)
	}
	feedback, err := store.RecommendationFeedback(
		t.Context(), defaultProfileID, interactionSubjectMedia, "media-1", "NOT_INTERESTED",
	)
	if err != nil || feedback.Active || feedback.SourceEventID != undo.EventID || feedback.Revision != 2 {
		t.Fatalf("feedback after undo = %#v err=%v", feedback, err)
	}

	reapplied := interactionEvent("not-interested-2", InteractionNotInterested, "media-1", base.Add(3*time.Minute))
	if result := recordInteraction(t, store, reapplied); !result.StateApplied {
		t.Fatalf("reapplied = %#v", result)
	}
	staleUndo := interactionEvent("undo-stale", InteractionUndoFeedback, "", base.Add(4*time.Minute))
	staleUndo.UndoEventID = notInterested.EventID
	if result := recordInteraction(t, store, staleUndo); result.StateApplied {
		t.Fatalf("stale undo = %#v", result)
	}
	feedback, err = store.RecommendationFeedback(
		t.Context(), defaultProfileID, interactionSubjectMedia, "media-1", "NOT_INTERESTED",
	)
	if err != nil || !feedback.Active || feedback.SourceEventID != reapplied.EventID {
		t.Fatalf("feedback after stale undo = %#v err=%v", feedback, err)
	}

	sameTimeWinner := interactionEvent("z-same-time", InteractionFavorite, "media-2", base)
	sameTimeLoser := interactionEvent("a-same-time", InteractionFavorite, "media-2", base)
	if result := recordInteraction(t, store, sameTimeWinner); !result.StateApplied {
		t.Fatalf("same-time winner = %#v", result)
	}
	if result := recordInteraction(t, store, sameTimeLoser); result.StateApplied {
		t.Fatalf("same-time loser = %#v", result)
	}
}

func TestUndoRejectsNonFeedbackCrossProfileAndMismatchedTarget(t *testing.T) {
	store := newInteractionStore(t)
	base := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	details := interactionEvent("details-target", InteractionDetailsOpen, "media-1", base)
	recordInteraction(t, store, details)
	nonFeedbackUndo := interactionEvent("undo-details", InteractionUndoFeedback, "", base.Add(time.Second))
	nonFeedbackUndo.UndoEventID = details.EventID
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{nonFeedbackUndo},
	}); !errors.Is(err, ErrInteractionUndoTarget) {
		t.Fatalf("non-feedback undo error = %v", err)
	}

	feedback := interactionEvent("feedback-target", InteractionFavorite, "media-1", base.Add(2*time.Second))
	recordInteraction(t, store, feedback)
	mismatch := interactionEvent("undo-mismatch", InteractionUndoFeedback, "media-2", base.Add(3*time.Second))
	mismatch.UndoEventID = feedback.EventID
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{mismatch},
	}); !errors.Is(err, ErrInteractionUndoTarget) {
		t.Fatalf("mismatched-target undo error = %v", err)
	}

	if _, err := store.db.Exec(`
		INSERT INTO profiles(id, name, created_at, updated_at) VALUES('other', 'Other', 1, 1)
	`); err != nil {
		t.Fatal(err)
	}
	crossProfile := interactionEvent("undo-cross-profile", InteractionUndoFeedback, "", base.Add(4*time.Second))
	crossProfile.ProfileID = "other"
	crossProfile.UndoEventID = feedback.EventID
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: "other", Events: []InteractionEvent{crossProfile},
	}); !errors.Is(err, ErrInteractionUndoTarget) {
		t.Fatalf("cross-profile undo error = %v", err)
	}

	var failedUndoEvents int
	if err := store.db.QueryRow(`
		SELECT COUNT(*) FROM interaction_events WHERE event_id LIKE 'undo-%'
	`).Scan(&failedUndoEvents); err != nil || failedUndoEvents != 0 {
		t.Fatalf("failed undo events = %d err=%v", failedUndoEvents, err)
	}
}

func TestFeedbackSuppressionAndFailureAreIndependentFromProgress(t *testing.T) {
	store, watched, _, _ := newFeedFixture(t)
	ctx := t.Context()
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	if _, _, err := store.PutProgress(ctx, watched.ID, ProgressMutationRequest{
		PositionMS: 120_000, DurationMS: 6_000_000, PlayedAt: now, EventID: "progress-before-feedback",
	}); err != nil {
		t.Fatal(err)
	}
	wantProgress, err := store.PlaybackState(ctx, watched.ID)
	if err != nil {
		t.Fatal(err)
	}
	targetID := stableMediaID(defaultProviderID, ContentMovie, "movie-2")
	publishFixtureRecommendationSnapshot(t, store, targetID)
	if !feedContainsMedia(t, store, targetID) {
		t.Fatalf("fixture recommendation %s missing before feedback", targetID)
	}
	notInterested := interactionEvent("suppress-target", InteractionNotInterested, targetID, now.Add(time.Second))
	if result := recordInteraction(t, store, notInterested); !result.StateApplied {
		t.Fatalf("not interested result = %#v", result)
	}
	if feedContainsMedia(t, store, targetID) {
		t.Fatalf("suppressed recommendation %s remained in feed", targetID)
	}
	gotProgress, err := store.PlaybackState(ctx, watched.ID)
	if err != nil || !reflect.DeepEqual(gotProgress, wantProgress) {
		t.Fatalf("feedback changed progress: got=%#v want=%#v err=%v", gotProgress, wantProgress, err)
	}

	failure := interactionEvent("playback-failure", InteractionPlaybackFailure, targetID, now.Add(2*time.Second))
	failure.FailureCategory = "network"
	failure.FailureCode = "timeout"
	if result := recordInteraction(t, store, failure); !result.Stored || result.StateApplied {
		t.Fatalf("playback failure result = %#v", result)
	}
	var feedbackRows int
	if err := store.db.QueryRow(`
		SELECT COUNT(*) FROM recommendation_feedback WHERE source_event_id='playback-failure'
	`).Scan(&feedbackRows); err != nil || feedbackRows != 0 {
		t.Fatalf("failure feedback rows = %d err=%v", feedbackRows, err)
	}

	undo := interactionEvent("undo-suppression", InteractionUndoFeedback, "", now.Add(3*time.Second))
	undo.UndoEventID = notInterested.EventID
	if result := recordInteraction(t, store, undo); !result.StateApplied {
		t.Fatalf("undo suppression = %#v", result)
	}
	if !feedContainsMedia(t, store, targetID) {
		t.Fatalf("recommendation %s was not restored by undo", targetID)
	}
	gotProgress, err = store.PlaybackState(ctx, watched.ID)
	if err != nil || !reflect.DeepEqual(gotProgress, wantProgress) {
		t.Fatalf("undo changed progress: got=%#v want=%#v err=%v", gotProgress, wantProgress, err)
	}
}

func TestInteractionValidationBoundsAndSensitiveData(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC()
	valid := interactionEvent("valid", InteractionDetailsOpen, "media-1", now)
	tests := []struct {
		name  string
		event InteractionEvent
	}{
		{name: "targetless", event: interactionEvent("targetless", InteractionDetailsOpen, "", now)},
		{name: "old timestamp", event: interactionEvent("old", InteractionDetailsOpen, "media-1", now.Add(-maximumInteractionAge-time.Hour))},
		{name: "event control", event: func() InteractionEvent { event := valid; event.EventID = "bad\nevent"; return event }()},
		{name: "stream URL", event: func() InteractionEvent {
			event := valid
			event.MediaID = "http://host/live/user/pass/1.ts"
			return event
		}()},
		{name: "credential path", event: func() InteractionEvent { event := valid; event.MediaID = "live/user/pass/1"; return event }()},
		{name: "bearer", event: func() InteractionEvent { event := valid; event.MediaID = "Bearer-credential"; return event }()},
		{name: "oversize ID", event: func() InteractionEvent {
			event := valid
			event.MediaID = strings.Repeat("a", maximumInteractionIdentifier+1)
			return event
		}()},
		{name: "targetless failure", event: func() InteractionEvent {
			event := interactionEvent("failure", InteractionPlaybackFailure, "", now)
			event.FailureCategory = "network"
			return event
		}()},
		{name: "secret failure", event: func() InteractionEvent {
			event := interactionEvent("failure-secret", InteractionPlaybackFailure, "media-1", now)
			event.FailureCategory = "token"
			return event
		}()},
		{name: "invalid HTTP", event: func() InteractionEvent {
			event := interactionEvent("failure-http", InteractionPlaybackFailure, "media-1", now)
			event.FailureCategory = "http"
			status := 99
			event.FailureHTTPStatus = &status
			return event
		}()},
		{name: "progress without measurements", event: interactionEvent("progress", InteractionProgress, "media-1", now)},
		{name: "undo without target", event: interactionEvent("undo", InteractionUndoFeedback, "", now)},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
				ProfileID: defaultProfileID, Events: []InteractionEvent{test.event},
			}); !errors.Is(err, ErrInvalidInteraction) {
				t.Fatalf("validation error = %v", err)
			}
		})
	}

	tooMany := make([]InteractionEvent, maximumInteractionBatchSize+1)
	for index := range tooMany {
		tooMany[index] = interactionEvent("event-"+time.Unix(int64(index), 0).Format("150405"), InteractionDetailsOpen, "media-1", now)
	}
	if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: tooMany,
	}); !errors.Is(err, ErrInvalidInteraction) {
		t.Fatalf("batch bound error = %v", err)
	}
	var events int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events`).Scan(&events); err != nil || events != 0 {
		t.Fatalf("invalid requests stored %d events err=%v", events, err)
	}
}

func TestInteractionQueryPlansUseBoundedIndexes(t *testing.T) {
	store := newInteractionStore(t)
	tests := []struct {
		name      string
		query     string
		args      []any
		indexName string
	}{
		{
			name: "event retry",
			query: `EXPLAIN QUERY PLAN SELECT payload_hash, event_at FROM interaction_events
				WHERE profile_id=? AND event_id=?`,
			args: []any{defaultProfileID, "event-1"}, indexName: "sqlite_autoindex_interaction_events_1",
		},
		{
			name: "event model read",
			query: `EXPLAIN QUERY PLAN SELECT event_id FROM interaction_events
				WHERE profile_id=? AND event_type=? ORDER BY event_at DESC, event_id DESC LIMIT 100`,
			args: []any{defaultProfileID, InteractionQualifiedPlay}, indexName: "interaction_events_profile_type_time",
		},
		{
			name: "suppression read",
			query: `EXPLAIN QUERY PLAN SELECT subject_id, media_id, offer_id
				FROM recommendation_feedback INDEXED BY recommendation_feedback_profile_active
				WHERE profile_id=? AND active=1
					AND feedback_type IN ('NOT_INTERESTED', 'ALREADY_WATCHED')`,
			args: []any{defaultProfileID}, indexName: "recommendation_feedback_profile_active",
		},
		{
			name: "exposure dedupe",
			query: `EXPLAIN QUERY PLAN SELECT event_id FROM recommendation_exposures
				WHERE profile_id=? AND session_id=? AND delivery_id=? AND item_id=?`,
			args: []any{defaultProfileID, "session", "delivery", "item"}, indexName: "sqlite_autoindex_recommendation_exposures_1",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			plan := explainInteractionPlan(t, store.db, test.query, test.args...)
			if !strings.Contains(plan, test.indexName) {
				t.Fatalf("plan missed %s:\n%s", test.indexName, plan)
			}
			if strings.Contains(plan, "USE TEMP B-TREE") {
				t.Fatalf("plan spills to temp B-tree:\n%s", plan)
			}
		})
	}

	feedPlan := explainInteractionPlan(t, store.db, `
		EXPLAIN QUERY PLAN
		SELECT m.id
		FROM media m INDEXED BY media_provider_type_generation_category
		JOIN providers p ON p.id=m.provider_id
		WHERE m.provider_id=? AND m.type=? AND m.category_remote_id=?
			AND m.generation=p.generation AND m.hidden=0
			AND NOT EXISTS (
				SELECT 1
				FROM recommendation_feedback rf INDEXED BY recommendation_feedback_profile_active
				WHERE rf.profile_id=? AND rf.active=1
					AND rf.feedback_type IN ('NOT_INTERESTED', 'ALREADY_WATCHED')
					AND (rf.subject_id=m.id OR rf.media_id=m.id OR rf.offer_id=m.id)
			)
		ORDER BY (m.rating IS NULL), m.rating DESC, m.name COLLATE NOCASE, m.id
		LIMIT ?
	`, defaultProviderID, ContentMovie, "category", defaultProfileID, 30)
	for _, indexName := range []string{
		"media_provider_type_generation_category", "recommendation_feedback_profile_active",
	} {
		if !strings.Contains(feedPlan, indexName) {
			t.Fatalf("feed plan missed %s:\n%s", indexName, feedPlan)
		}
	}
}

func feedContainsMedia(t *testing.T, store *Store, mediaID string) bool {
	t.Helper()
	feed, err := store.Feed(t.Context(), feedOptions{Limit: 10, ProfileID: defaultProfileID})
	if err != nil {
		t.Fatal(err)
	}
	for _, section := range feed.Sections {
		for _, item := range section.Items {
			if item.MediaID == mediaID {
				return true
			}
		}
	}
	return false
}

func explainInteractionPlan(t *testing.T, db *sql.DB, query string, args ...any) string {
	t.Helper()
	rows, err := db.Query(query, args...)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var plan strings.Builder
	for rows.Next() {
		var id, parent, notUsed int
		var detail string
		if err := rows.Scan(&id, &parent, &notUsed, &detail); err != nil {
			t.Fatal(err)
		}
		plan.WriteString(detail)
		plan.WriteByte('\n')
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return plan.String()
}
