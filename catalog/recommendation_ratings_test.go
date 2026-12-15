package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestAccountSyncRatingHTTPContractAndRetry(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "ratings-A"}, "token-b": {Subject: "ratings-B"},
	})
	handler := service.Routes()
	now := time.Now().UTC().Add(-time.Minute)
	events := make([]AccountSyncInteractionEvent, 0, 4)
	for index, kind := range []InteractionEventType{InteractionLovedIt, InteractionLikedIt, InteractionNotMyThing, InteractionClearRating} {
		events = append(events, AccountSyncInteractionEvent{
			EventID: "sync-" + string(kind), InstallationID: "install", SessionID: "session",
			MediaID: movie.ID, EventType: kind, EventAt: now.Add(time.Duration(index) * time.Second),
		})
	}
	payload, err := json.Marshal(AccountSyncBatchRequest{RecommendationEvents: events})
	if err != nil {
		t.Fatal(err)
	}
	for _, token := range []string{"token-a", "token-b"} {
		for attempt := 0; attempt < 2; attempt++ {
			response := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", string(payload), token)
			if response.Code != http.StatusOK {
				t.Fatalf("rating HTTP status=%d: %s", response.Code, response.Body.String())
			}
			var receipt AccountSyncBatchResponse
			if err := json.Unmarshal(response.Body.Bytes(), &receipt); err != nil {
				t.Fatal(err)
			}
			if len(receipt.Results) != 4 {
				t.Fatalf("incomplete receipt: %+v", receipt)
			}
			for _, result := range receipt.Results {
				if !result.Accepted || result.AlreadyAccepted != (attempt > 0) {
					t.Fatalf("unexpected durable receipt on attempt %d: %+v", attempt, result)
				}
			}
		}
	}
	// No worker ran, yet both accounts have their own durable state and jobs.
	var ratings, effects int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM recommendation_ratings WHERE rating='clear_rating'`).Scan(&ratings); err != nil || ratings != 2 {
		t.Fatalf("account rating scope count=%d: %v", ratings, err)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_effects WHERE dirty_applied_at IS NULL`).Scan(&effects); err != nil || effects != 8 {
		t.Fatalf("receipt depended on worker or retry duplicated jobs: %d: %v", effects, err)
	}
	invalid := strings.ReplaceAll(string(payload), "sync-", "invalid-")
	invalid = strings.Replace(invalid, `"event_type":"liked_it"`, `"event_type":"invented_rating"`, 1)
	response := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", invalid, "token-a")
	if response.Code != http.StatusBadRequest {
		t.Fatalf("invalid rating batch accepted: %d %s", response.Code, response.Body.String())
	}
	var invalidCount int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events WHERE event_id LIKE 'invalid-%'`).Scan(&invalidCount); err != nil || invalidCount != 0 {
		t.Fatalf("invalid batch partially committed: %d, %v", invalidCount, err)
	}
	response = performAccountRequest(handler, http.MethodPost, "/v1/me/sync", string(payload), "")
	if response.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated rating accepted: %d", response.Code)
	}
}

// The TV says where a rating came from (Details, the pause screen, the end of a
// title). The surface is stored on the event, is part of its idempotency, and is
// accepted only for content ratings and only from the known surfaces.
func TestAccountSyncRatingSurfaceIsStoredAndValidated(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "surface-A"}})
	handler := service.Routes()
	now := time.Now().UTC().Add(-time.Minute)
	post := func(events ...AccountSyncInteractionEvent) (int, AccountSyncBatchResponse, string) {
		t.Helper()
		payload, err := json.Marshal(AccountSyncBatchRequest{RecommendationEvents: events})
		if err != nil {
			t.Fatal(err)
		}
		response := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", string(payload), "token-a")
		var receipt AccountSyncBatchResponse
		if response.Code == http.StatusOK {
			if err := json.Unmarshal(response.Body.Bytes(), &receipt); err != nil {
				t.Fatal(err)
			}
		}
		return response.Code, receipt, response.Body.String()
	}
	rating := func(id string, kind InteractionEventType, at time.Time, surface string) AccountSyncInteractionEvent {
		return AccountSyncInteractionEvent{EventID: id, InstallationID: "install", SessionID: "session",
			MediaID: movie.ID, EventType: kind, EventAt: at, Surface: surface}
	}
	paused := rating("pause-loved", InteractionLovedIt, now, "player_pause")
	ended := rating("end-liked", InteractionLikedIt, now.Add(time.Second), "player_end")
	plain := rating("plain-cleared", InteractionClearRating, now.Add(2*time.Second), "")
	for attempt := 0; attempt < 2; attempt++ {
		code, receipt, body := post(paused, ended, plain)
		if code != http.StatusOK || len(receipt.Results) != 3 {
			t.Fatalf("attempt %d: status=%d %s", attempt, code, body)
		}
		for _, result := range receipt.Results {
			if !result.Accepted || result.AlreadyAccepted != (attempt > 0) {
				t.Fatalf("attempt %d receipt: %+v", attempt, result)
			}
		}
	}
	rows, err := store.db.Query(`SELECT event_id, surface FROM interaction_events ORDER BY event_id`)
	if err != nil {
		t.Fatal(err)
	}
	stored := map[string]string{}
	for rows.Next() {
		var id, surface string
		if err := rows.Scan(&id, &surface); err != nil {
			t.Fatal(err)
		}
		stored[id] = surface
	}
	if err := rows.Close(); err != nil {
		t.Fatal(err)
	}
	if want := map[string]string{"pause-loved": "player_pause", "end-liked": "player_end", "plain-cleared": ""}; len(stored) != 3 ||
		stored["pause-loved"] != want["pause-loved"] || stored["end-liked"] != want["end-liked"] || stored["plain-cleared"] != "" {
		t.Fatalf("stored surfaces = %v", stored)
	}
	// The surface never changes what the rating does: the latest verdict still wins.
	var latest string
	if err := store.db.QueryRow(`SELECT rating FROM recommendation_ratings`).Scan(&latest); err != nil || latest != "clear_rating" {
		t.Fatalf("rating projection = %q, %v", latest, err)
	}
	// Reusing an event ID with another surface is a conflict, not a silent rewrite.
	moved := paused
	moved.Surface = "details"
	if code, _, body := post(moved); code != http.StatusConflict {
		t.Fatalf("changed surface on retry: status=%d %s", code, body)
	}
	opened := AccountSyncInteractionEvent{EventID: "opened", InstallationID: "install", SessionID: "session",
		MediaID: movie.ID, EventType: InteractionDetailsOpen, EventAt: now, Surface: "details"}
	for name, event := range map[string]AccountSyncInteractionEvent{
		"unknown surface":    rating("invented", InteractionLovedIt, now, "home_stage"),
		"surface on a view":  opened,
		"surface with space": rating("spaced", InteractionLovedIt, now, "player pause"),
	} {
		if code, _, body := post(event); code != http.StatusBadRequest {
			t.Fatalf("%s accepted: status=%d %s", name, code, body)
		}
	}
	var count int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events`).Scan(&count); err != nil || count != 3 {
		t.Fatalf("invalid surfaces stored events: %d, %v", count, err)
	}
}

func TestContentRatingsAreLatestWinsDurableAndProfileScoped(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC().Add(-time.Minute)
	loved := interactionEvent("rating-b", InteractionLovedIt, "movie", now.Add(time.Second))
	if !recordInteraction(t, store, loved).StateApplied {
		t.Fatal("new rating did not apply")
	}
	if !recordInteraction(t, store, loved).Duplicate {
		t.Fatal("rating retry was not idempotent")
	}
	old := interactionEvent("rating-a", InteractionNotMyThing, "movie", now)
	if recordInteraction(t, store, old).StateApplied {
		t.Fatal("delayed older dislike replaced a newer love")
	}
	clear := interactionEvent("rating-c", InteractionClearRating, "movie", loved.EventAt)
	if !recordInteraction(t, store, clear).StateApplied {
		t.Fatal("same-time event ID tie breaker did not clear")
	}
	if recordInteraction(t, store, interactionEvent("rating-aa", InteractionLikedIt, "movie", now)).StateApplied {
		t.Fatal("delayed like replaced the clear tombstone")
	}
	feedback, err := loadEffectiveRecommendationFeedback(t.Context(), store.db, defaultProfileID, 0)
	if err != nil || len(feedback) != 0 {
		t.Fatalf("clear resurrected a preference: %#v, %v", feedback, err)
	}
	var rating string
	if err := store.db.QueryRow(`SELECT rating FROM recommendation_ratings WHERE profile_id=?`, defaultProfileID).Scan(&rating); err != nil || rating != "clear_rating" {
		t.Fatalf("clear tombstone = %q, %v", rating, err)
	}
	other, err := store.EnsureAccountScope(t.Context(), "another-viewer")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.AccountRecordInteractionBatch(t.Context(), other, InteractionBatchRequest{Events: []InteractionEvent{old}}); err != nil {
		t.Fatal(err)
	}
	feedback, err = loadEffectiveRecommendationFeedback(t.Context(), store.db, other.StorageProfileID, 0)
	if err != nil || len(feedback) != 1 || feedback[0].EventType != NotMyThingEvent {
		t.Fatalf("another profile did not retain independent taste: %#v, %v", feedback, err)
	}
	var effects int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_effects WHERE profile_id=?`, defaultProfileID).Scan(&effects); err != nil || effects != 2 {
		t.Fatalf("duplicate or stale ratings queued effects: %d, %v", effects, err)
	}
}

func TestRatingsImmediatelySuppressAndSupersedeLegacyFeedback(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	publishFixtureRecommendationSnapshot(t, store, movie.ID, series.ID)
	var workID string
	if err := store.db.QueryRow(`SELECT work_id FROM catalog_offerings WHERE media_id=?`, movie.ID).Scan(&workID); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Add(-time.Minute)
	recordInteraction(t, store, interactionEvent("legacy-dislike", InteractionNotInterested, movie.ID, now))
	recordInteraction(t, store, interactionEvent("rating-loved", InteractionLovedIt, movie.ID, now.Add(time.Second)))
	assertSuppressed := func(want bool) {
		t.Helper()
		suppressed, err := loadSuppressedRecommendationSubjects(t.Context(), store.db, defaultProfileID)
		if err != nil {
			t.Fatal(err)
		}
		_, got := suppressed[workID]
		if got != want {
			t.Fatalf("immediate suppression=%t, want %t", got, want)
		}
	}
	assertSuppressed(false)
	// A canonical event and a media-only event address the same preference.
	dislike := interactionEvent("rating-dislike", InteractionNotMyThing, "", now.Add(2*time.Second))
	dislike.CanonicalWorkID = workID
	recordInteraction(t, store, dislike)
	assertSuppressed(true)
	behaviors, err := store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil || len(behaviors) != 1 || behaviors[0].EventType != NotMyThingEvent {
		t.Fatalf("stale explicit feedback contaminated taste: %#v, %v", behaviors, err)
	}
	recordInteraction(t, store, interactionEvent("rating-clear", InteractionClearRating, movie.ID, now.Add(3*time.Second)))
	assertSuppressed(false)
	// Legacy clients remain effective if their explicit action is genuinely newer.
	recordInteraction(t, store, interactionEvent("legacy-new-dislike", InteractionNotInterested, movie.ID, now.Add(4*time.Second)))
	assertSuppressed(true)
	recordInteraction(t, store, interactionEvent("rating-new-like", InteractionLikedIt, movie.ID, now.Add(5*time.Second)))
	assertSuppressed(false)
}

func TestEpisodeRatingsAndControlsApplyToTheirSeries(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	snapshot := publishFixtureRecommendationSnapshot(t, store, movie.ID, series.ID)
	var seriesWork string
	if err := store.db.QueryRow(`SELECT work_id FROM catalog_offerings WHERE media_id=?`, series.ID).Scan(&seriesWork); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Add(-time.Minute)
	served := func() []string {
		t.Helper()
		sections, err := buildMaterializedRecommendationFeed(t.Context(), store.db,
			feedOptions{ProfileID: defaultProfileID, Limit: 30}, nil, snapshot)
		if err != nil {
			t.Fatal(err)
		}
		var mediaIDs []string
		for _, section := range sections {
			for _, item := range section.Items {
				mediaIDs = append(mediaIDs, item.MediaID)
			}
		}
		return mediaIDs
	}
	// The snapshot builder reads the same effective preferences.
	assertPreferences := func(want ...RecommendationEventType) {
		t.Helper()
		feedback, err := loadEffectiveRecommendationFeedback(t.Context(), store.db, defaultProfileID, 0)
		if err != nil {
			t.Fatal(err)
		}
		got := make([]RecommendationEventType, 0, len(feedback))
		for _, item := range feedback {
			if item.WorkID != seriesWork {
				t.Fatalf("episode preference resolved to work %q, want series %s: %#v", item.WorkID, seriesWork, item)
			}
			got = append(got, item.EventType)
		}
		if strings.Join(eventTypeStrings(got), ",") != strings.Join(eventTypeStrings(want), ",") {
			t.Fatalf("effective preferences = %v, want %v", got, want)
		}
	}
	assertSeriesServed := func(want bool) {
		t.Helper()
		got := served()
		found := false
		for _, mediaID := range got {
			found = found || mediaID == series.ID
		}
		if found != want || len(got) == 0 || got[0] != movie.ID {
			t.Fatalf("served %v, want series served=%t", got, want)
		}
	}
	assertSeriesServed(true)

	// A rating given while watching an episode is stored for the series work,
	// so a later rating of the series itself replaces it.
	recordInteraction(t, store, interactionEvent("episode-dislike", InteractionNotMyThing, episodes[0].ID, now))
	var subjectType, subjectID string
	if err := store.db.QueryRow(`SELECT subject_type, subject_id FROM recommendation_ratings WHERE profile_id=?`,
		defaultProfileID).Scan(&subjectType, &subjectID); err != nil || subjectType != interactionSubjectWork || subjectID != seriesWork {
		t.Fatalf("episode rating subject = %s:%s err=%v, want WORK:%s", subjectType, subjectID, err, seriesWork)
	}
	assertPreferences(NotMyThingEvent)
	assertSeriesServed(false)
	recordInteraction(t, store, interactionEvent("series-loved", InteractionLovedIt, series.ID, now.Add(time.Second)))
	var ratings int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM recommendation_ratings WHERE profile_id=?`, defaultProfileID).Scan(&ratings); err != nil || ratings != 1 {
		t.Fatalf("episode and series ratings were stored apart: %d %v", ratings, err)
	}
	assertPreferences(LovedItEvent)
	assertSeriesServed(true)

	// Legacy controls keep their episode subject (so undo still finds them) and
	// resolve to the series when read.
	notInterested := interactionEvent("episode-not-interested", InteractionNotInterested, episodes[1].ID, now.Add(2*time.Second))
	recordInteraction(t, store, notInterested)
	assertPreferences(NotInterestedEvent)
	assertSeriesServed(false)
	undo := interactionEvent("undo-episode-not-interested", InteractionUndoFeedback, "", now.Add(3*time.Second))
	undo.UndoEventID = notInterested.EventID
	if result := recordInteraction(t, store, undo); !result.StateApplied {
		t.Fatalf("undo = %#v", result)
	}
	assertPreferences(LovedItEvent)
	assertSeriesServed(true)

	recordInteraction(t, store, interactionEvent("episode-already-watched", InteractionAlreadyWatched, episodes[0].ID, now.Add(4*time.Second)))
	assertPreferences(LovedItEvent, AlreadyWatchedEvent)
	assertSeriesServed(false)
}

func eventTypeStrings(values []RecommendationEventType) []string {
	result := make([]string, 0, len(values))
	for _, value := range values {
		result = append(result, string(value))
	}
	return result
}

func TestRatingAndWorkflowCommitAtomically(t *testing.T) {
	store := newInteractionStore(t)
	if _, err := store.db.Exec(`CREATE TRIGGER reject_rating_job BEFORE INSERT ON workflow_jobs
		WHEN NEW.source='interaction' BEGIN SELECT RAISE(ABORT, 'blocked'); END`); err != nil {
		t.Fatal(err)
	}
	_, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{Events: []InteractionEvent{
		interactionEvent("atomic-rating", InteractionLovedIt, "movie", time.Now().UTC()),
	}})
	if err == nil {
		t.Fatal("rating acknowledged without its durable workflow")
	}
	for _, table := range []string{"interaction_events", "recommendation_ratings", "interaction_effects"} {
		var count int
		if err := store.db.QueryRow("SELECT COUNT(*) FROM " + table).Scan(&count); err != nil || count != 0 {
			t.Fatalf("failed transaction leaked %s: %d, %v", table, count, err)
		}
	}
}

func TestOrdinaryEpisodeWatchUsesSeriesIdentityAndActualEngagement(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	publishFixtureRecommendationSnapshot(t, store, movie.ID, series.ID)
	var seriesWork string
	if err := store.db.QueryRow(`SELECT work_id FROM catalog_offerings WHERE media_id=?`, series.ID).Scan(&seriesWork); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Add(-time.Minute)
	duration, position, engaged := int64(1200000), int64(1100000), int64(45000)
	event := interactionEvent("episode-qualified", InteractionQualifiedPlay, episodes[0].ID, now)
	event.PositionMS, event.DurationMS, event.EngagedMS = &position, &duration, &engaged
	recordInteraction(t, store, event)
	event.EventID, event.EventType, event.EventAt = "episode-progress", InteractionProgress, now.Add(time.Second)
	engagedLater := int64(60000)
	event.EngagedMS = &engagedLater
	recordInteraction(t, store, event)
	behaviors, err := store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil || len(behaviors) != 1 {
		t.Fatalf("ordinary episode watch was lost or counted twice: %#v, %v", behaviors, err)
	}
	if behaviors[0].WorkID != seriesWork || behaviors[0].EngagedMS == nil || *behaviors[0].EngagedMS != engagedLater {
		t.Fatalf("episode did not train parent series with actual watch time: %#v", behaviors[0])
	}
	if strength := recommendationBehaviorStrength(behaviors[0]); strength >= 1 {
		t.Fatalf("seeking near end masqueraded as full engagement: %f", strength)
	}
}

func TestPlaybackAggregationPreservesAttemptsEpisodesAndDevices(t *testing.T) {
	now := time.Now().UTC()
	firstMS, laterMS := int64(30000), int64(90000)
	base := RecommendationBehavior{WorkID: "series", InstallationID: "device", SessionID: "attempt-1",
		PlaybackTarget: "episode-1", EventID: "a", EventType: QualifiedPlay,
		OccurredAt: now, EngagedMS: &firstMS, DurationMS: 100000}
	later := base
	later.EventID, later.EventType, later.OccurredAt, later.EngagedMS = "b", CompletionEvent, now.Add(time.Second), &laterMS
	repeat, episode, device := base, base, base
	repeat.SessionID, episode.PlaybackTarget, device.InstallationID = "attempt-2", "episode-2", "another-device"
	got := collapseRecommendationBehaviors([]RecommendationBehavior{later, base, repeat, episode, device})
	if len(got) != 4 || got[0].EventType != CompletionEvent || *got[0].EngagedMS != laterMS {
		t.Fatalf("cumulative watch aggregation = %#v", got)
	}
	if recommendationBehaviorStrength(RecommendationBehavior{EventType: LovedItEvent}) <= recommendationBehaviorStrength(RecommendationBehavior{EventType: LikedItEvent}) {
		t.Fatal("love must be stronger than like")
	}
	seed := recommendationWork("series", "Horror")
	for _, kind := range []RecommendationEventType{LovedItEvent, LikedItEvent} {
		profile := BuildTasteProfile([]RecommendationBehavior{{WorkID: seed.WorkID, EventType: kind, OccurredAt: now}},
			map[string]RecommendationWorkFeatures{seed.WorkID: seed}, now, DefaultRecommendationWeights())
		if profile.SeedWeights[seed.WorkID] <= 0 {
			t.Fatalf("%s must seed similarity and AI positive title summaries", kind)
		}
	}
	profile := BuildTasteProfile([]RecommendationBehavior{{WorkID: seed.WorkID, EventType: NotMyThingEvent, OccurredAt: now}},
		map[string]RecommendationWorkFeatures{seed.WorkID: seed}, now, DefaultRecommendationWeights())
	if _, suppressed := profile.SuppressedWorkID[seed.WorkID]; !suppressed || profile.ShortTerm["genre:horror"] >= 0 {
		t.Fatalf("Not My Thing did not suppress and train negative taste: %#v", profile)
	}
}

func TestNewEpisodeTelemetryPreservesHistoricalSiblingEpisodes(t *testing.T) {
	for _, account := range []bool{false, true} {
		t.Run(map[bool]string{false: "legacy", true: "account"}[account], func(t *testing.T) {
			store, movie, series, episodes := newFeedFixture(t)
			publishFixtureRecommendationSnapshot(t, store, movie.ID, series.ID)
			profileID := defaultProfileID
			var scope AccountScope
			if account {
				var err error
				scope, err = store.EnsureAccountScope(t.Context(), "historical-viewer")
				if err != nil {
					t.Fatal(err)
				}
				profileID = scope.StorageProfileID
			}
			now := time.Now().UTC().Add(-time.Minute)
			for _, episode := range episodes[:2] {
				request := ProgressMutationRequest{EventID: "history-" + episode.ID,
					PositionMS: 1200000, DurationMS: 1200000, Completed: true, PlayedAt: now.Add(-time.Hour)}
				var err error
				if account {
					_, _, err = store.AccountPutProgress(t.Context(), scope, episode.ID, request)
				} else {
					_, _, err = store.PutProgress(t.Context(), episode.ID, request)
				}
				if err != nil {
					t.Fatal(err)
				}
			}
			duration, engaged := int64(1200000), int64(60000)
			event := interactionEvent("new-episode-watch", InteractionQualifiedPlay, episodes[0].ID, now)
			event.DurationMS, event.EngagedMS = &duration, &engaged
			if _, err := store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{ProfileID: profileID, Events: []InteractionEvent{event}}); err != nil {
				t.Fatal(err)
			}
			behaviors, err := store.loadRecommendationBehaviors(t.Context(), profileID)
			if err != nil || len(behaviors) != 2 {
				t.Fatalf("new episode telemetry erased sibling history: %#v, %v", behaviors, err)
			}
			foundHistory := false
			for _, behavior := range behaviors {
				if strings.HasSuffix(behavior.EventID, "history-"+episodes[1].ID) {
					foundHistory = behavior.EventType == CompletionEvent
				}
				if strings.HasSuffix(behavior.EventID, "history-"+episodes[0].ID) {
					t.Fatal("matching episode checkpoint counted twice")
				}
			}
			if !foundHistory {
				t.Fatal("historical sibling completion was lost")
			}
			// Fill the bounded recent-event window with later detail events. The
			// older rich episode event is now outside it, so both durable historical
			// episode completions must remain available to the taste builder.
			_, err = store.db.Exec(`
				WITH RECURSIVE sequence(value) AS (
					SELECT 1 UNION ALL SELECT value+1 FROM sequence WHERE value<5000
				)
				INSERT INTO interaction_events(profile_id, event_id, installation_id, session_id,
					media_id, subject_type, subject_id, event_type, event_at, client_event_at, received_at, payload_hash)
				SELECT ?, 'recent-details-' || value, 'install', 'session', ?, 'MEDIA', ?,
					'details_open', ?, ?, ?, ? FROM sequence
			`, profileID, movie.ID, movie.ID, now.Add(time.Second).UnixMilli(),
				now.Add(time.Second).UnixMilli(), now.Add(time.Second).UnixMilli(), strings.Repeat("a", 64))
			if err != nil {
				t.Fatal(err)
			}
			behaviors, err = store.loadRecommendationBehaviors(t.Context(), profileID)
			if err != nil {
				t.Fatal(err)
			}
			foundHistories := 0
			for _, behavior := range behaviors {
				if strings.Contains(behavior.EventID, "progress:history-") && behavior.EventType == CompletionEvent {
					foundHistories++
				}
			}
			if foundHistories != 2 {
				t.Fatalf("bounded telemetry window erased durable history: %#v", behaviors)
			}
		})
	}
}
