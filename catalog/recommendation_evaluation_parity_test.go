package main

import (
	"fmt"
	"math"
	"reflect"
	"slices"
	"testing"
	"time"
)

func evaluationEventsFromFixture(t *testing.T, store *Store, profile string, end time.Time) ([]RecommendationEvaluationEvent, RecommendationEvaluationHistoryLimits) {
	t.Helper()
	events, limits, err := store.loadEvaluationEvents(t.Context(), RecommendationStoreEvaluationRequest{
		ProfileID: profile, HoldoutStart: end.Add(-24 * time.Hour), EvaluationEnd: end, MaxBehaviors: 100,
	})
	if err != nil {
		t.Fatal(err)
	}
	return events, limits
}

func evaluationBehaviorIDs(history []RecommendationBehavior) []string {
	ids := make([]string, len(history))
	for i, event := range history {
		ids[i] = event.EventID
	}
	slices.Sort(ids)
	return ids
}

func TestStoreRecommendationEvaluationReplaysEpisodeAttemptsBeforeEachCutoff(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	publishFixtureRecommendationSnapshot(t, store, movie.ID, series.ID)
	base := time.Now().UTC().Add(-2 * time.Hour).Truncate(time.Millisecond)
	at := func(minute int) time.Time { return base.Add(time.Duration(minute) * time.Minute) }
	for i, ep := range episodes {
		_, _, err := store.PutProgress(t.Context(), ep.ID, ProgressMutationRequest{EventID: fmt.Sprintf("old-%d", i), PlayedAt: at(0), PositionMS: 120000, DurationMS: 240000})
		if err != nil {
			t.Fatal(err)
		}
	}
	for _, e := range []InteractionEvent{
		interactionEvent("open-1", InteractionDetailsOpen, episodes[0].ID, at(1)),
		interactionEvent("open-2", InteractionDetailsOpen, episodes[0].ID, at(2)),
		interactionEvent("search", InteractionSearchSelection, episodes[0].ID, at(2)),
	} {
		recordInteraction(t, store, e)
	}
	event := interactionEvent("watch", InteractionQualifiedPlay, episodes[0].ID, at(3))
	position, duration, engaged := int64(220000), int64(240000), int64(30000)
	event.PositionMS, event.DurationMS, event.EngagedMS = &position, &duration, &engaged
	recordInteraction(t, store, event)
	event.EventID, event.EventType, event.EventAt = "later-progress", InteractionProgress, at(4)
	engaged = 90000
	recordInteraction(t, store, event)
	event.EventID, event.EventType, event.EventAt = "other-device", InteractionQualifiedPlay, at(4)
	event.InstallationID = "phone"
	recordInteraction(t, store, event)
	// The final modern projection is a clear. Earlier cutoffs must still see
	// the dislike, and the second device was offline until minute six.
	recordInteraction(t, store, interactionEvent("verdict", InteractionNotMyThing, episodes[0].ID, at(5)))
	recordInteraction(t, store, interactionEvent("clear", InteractionClearRating, episodes[1].ID, at(7)))
	for _, q := range []string{"UPDATE playback_events SET received_at=played_at", "UPDATE interaction_events SET received_at=event_at"} {
		if _, err := store.db.Exec(q); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := store.db.Exec("UPDATE interaction_events SET received_at=? WHERE event_id='other-device'", at(6).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	events, limits := evaluationEventsFromFixture(t, store, defaultProfileID, at(8))
	if limits.truncated() {
		t.Fatal(limits)
	}
	history := func(cutoff time.Time) []RecommendationBehavior {
		return evaluationHistory(events, cutoff, &limits).behaviors
	}
	want := func(cutoff time.Time, ids ...string) {
		t.Helper()
		slices.Sort(ids)
		if got := evaluationBehaviorIDs(history(cutoff)); !slices.Equal(got, ids) {
			t.Fatalf("cutoff %v: got %v want %v", cutoff, got, ids)
		}
	}
	want(at(3), "legacy-progress:old-0", "legacy-progress:old-1", "open-2", "search")
	want(at(4), "watch", "legacy-progress:old-1", "open-2", "search")
	want(at(5), "later-progress", "legacy-progress:old-1", "open-2", "search")
	want(at(6), "later-progress", "legacy-progress:old-1", "open-2", "search", "verdict")
	want(at(7), "later-progress", "other-device", "legacy-progress:old-1", "open-2", "search", "verdict")
	var work string
	if err := store.db.QueryRow("SELECT work_id FROM catalog_offerings WHERE media_id=?", series.ID).Scan(&work); err != nil {
		t.Fatal(err)
	}
	for _, b := range history(at(5)) {
		if b.WorkID != work {
			t.Fatalf("wrong episode parent: %+v", b)
		}
		if b.EventID == "later-progress" && (b.EventType != QualifiedPlay || b.EngagedMS == nil || *b.EngagedMS != 90000 || b.PlaybackTarget != episodes[0].ID) {
			t.Fatalf("lost attempt: %+v", b)
		}
	}
	features := map[string]RecommendationWorkFeatures{work: recommendationWork(work, "Horror")}
	negative := BuildTasteProfile(history(at(7)), features, at(7), DefaultRecommendationWeights())
	if _, ok := negative.SuppressedWorkID[work]; !ok || negative.ShortTerm["genre:horror"] >= 0 || negative.SeedWeights[work] > 0 {
		t.Fatalf("negative verdict lost: %+v", negative)
	}
	cleared := BuildTasteProfile(history(at(8)), features, at(8), DefaultRecommendationWeights())
	if _, ok := cleared.SuppressedWorkID[work]; ok || cleared.ShortTerm["genre:horror"] <= 0 {
		t.Fatalf("clear did not restore implicit taste: %+v", cleared)
	}
	live, err := store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(evaluationBehaviorIDs(live), evaluationBehaviorIDs(history(at(8)))) {
		t.Fatalf("snapshot=%v replay=%v", live, history(at(8)))
	}
}

func TestStoreRecommendationEvaluationSharedCheckpointAtCutoffAndProfileScope(t *testing.T) {
	a, b := versionMedia("a", "Moon Mystery [720p]", 2024, nil), versionMedia("b", "Moon Mystery [4K]", 2024, nil)
	for _, m := range []*Media{&a, &b} {
		m.Type, m.CategoryRemoteID = ContentMovie, "movies"
		m.ID = stableMediaID(1, ContentMovie, m.RemoteID)
	}
	store := newVersionFixture(t, []Media{a, b})
	ctx := t.Context()
	now := time.Now().UTC().Truncate(time.Millisecond)
	for _, m := range []Media{a, b} {
		if _, err := store.IndexCatalogOffering(ctx, CatalogOfferingIndexInput{ProviderID: m.ProviderID, MediaID: m.ID, ObservedAt: now}); err != nil {
			t.Fatal(err)
		}
	}
	one, two := versionScope(t, store, "one"), versionScope(t, store, "two")
	first, remove := now.Add(-2*time.Hour), now.Add(-time.Hour)
	put := ProgressMutationRequest{EventID: "shared", PlayedAt: first, PositionMS: 120000, DurationMS: 240000}
	if _, _, err := store.AccountPutProgress(ctx, one, b.ID, put); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountPutProgress(ctx, two, a.ID, put); err != nil {
		t.Fatal(err)
	}
	put.EventID = "household"
	if _, _, err := store.PutProgress(ctx, a.ID, put); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountRemoveProgress(ctx, one, a.ID, RemoveProgressRequest{EventID: "remove", PlayedAt: remove}); err != nil {
		t.Fatal(err)
	}
	var copies int
	if err := store.db.QueryRow("SELECT COUNT(*) FROM account_playback_progress WHERE subject_id=? AND event_id='remove'", one.Subject).Scan(&copies); err != nil || copies != 2 {
		t.Fatalf("shared fixture: copies=%d err=%v", copies, err)
	}
	if _, err := store.db.Exec("UPDATE account_playback_events SET received_at=played_at"); err != nil {
		t.Fatal(err)
	}
	events, limits := evaluationEventsFromFixture(t, store, one.StorageProfileID, now.Add(time.Hour))
	if len(events) != 2 || limits.truncated() {
		t.Fatalf("unexpected input: %v %+v", evaluationBehaviorIDs(evaluationHistory(events, now, &limits).behaviors), limits)
	}
	before := evaluationHistory(events, remove, &limits).behaviors
	if len(before) != 1 || before[0].EventID != "account-progress:shared" || before[0].EngagedMS != nil {
		t.Fatalf("legacy watch before remove: %+v", before)
	}
	if got := evaluationHistory(events, remove.Add(time.Millisecond), &limits).behaviors; len(got) != 0 {
		t.Fatalf("remove left a sibling copy: %+v", got)
	}
	// An older extract can retain the copied projection after losing its
	// source ledger. Use it only after updated_at and count one logical watch.
	if _, err := store.db.Exec("DELETE FROM account_playback_events WHERE subject_id=?", two.Subject); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec("UPDATE account_playback_progress SET updated_at=? WHERE subject_id=?", remove.UnixMilli(), two.Subject); err != nil {
		t.Fatal(err)
	}
	// Two copies acquired the projection at different times on either side
	// of the split. Replay still has only one source.
	if _, err := store.db.Exec("UPDATE account_playback_progress SET updated_at=? WHERE subject_id=? AND media_id=?", now.UnixMilli(), two.Subject, b.ID); err != nil {
		t.Fatal(err)
	}
	events, limits, err := store.loadEvaluationEvents(ctx, RecommendationStoreEvaluationRequest{
		ProfileID: two.StorageProfileID, HoldoutStart: remove.Add(time.Minute), EvaluationEnd: now.Add(time.Hour), MaxBehaviors: 10,
	})
	if err != nil {
		t.Fatal(err)
	}
	if !limits.CheckpointWithoutLedger || len(events) != 1 {
		t.Fatalf("fallback input: %v %+v", events, limits)
	}
	if got := evaluationHistory(events, remove, &limits).behaviors; len(got) != 0 {
		t.Fatalf("projected future checkpoint: %+v", got)
	}
	if got := evaluationHistory(events, now, &limits).behaviors; len(got) != 1 || got[0].EventID != "account-progress:shared" {
		t.Fatalf("wrong fallback scope: %+v", got)
	}
}

func TestRecommendationEvaluationPreferenceArbitrationAndExactUndo(t *testing.T) {
	base := recommendationEvaluationTestTime()
	makeEvent := func(id string, kind RecommendationEventType, minute int, subject string) RecommendationEvaluationEvent {
		return RecommendationEvaluationEvent{RecommendationBehavior: RecommendationBehavior{EventID: id, EventType: kind, WorkID: "film", OccurredAt: base.Add(time.Duration(minute) * time.Minute)}, SubjectType: "MEDIA", SubjectID: subject}
	}
	events := []RecommendationEvaluationEvent{
		makeEvent("fav", FavoriteEvent, 0, "first"), makeEvent("hide", NotInterestedEvent, 1, "first"),
		makeEvent("like", LikedItEvent, 2, "second"), makeEvent("a-love", LovedItEvent, 3, "second"), makeEvent("z-clear", ClearRatingEvent, 3, "first"),
		makeEvent("hide-again", NotInterestedEvent, 4, "first"), makeEvent("stale-undo", UndoFeedbackEvent, 5, ""),
		makeEvent("undo", UndoFeedbackEvent, 6, ""), makeEvent("more", MoreLikeThisEvent, 7, "second"),
	}
	events[6].UndoEventID = "hide"
	events[7].UndoEventID = "hide-again"
	for _, tc := range []struct {
		minute int
		ids    []string
	}{
		{2, []string{"fav", "hide"}}, {3, []string{"fav", "like"}}, {4, []string{"fav"}},
		{6, []string{"fav", "hide-again"}}, {7, []string{"fav"}}, {8, []string{"fav", "more"}},
	} {
		var limits RecommendationEvaluationHistoryLimits
		h := evaluationHistory(events, base.Add(time.Duration(tc.minute)*time.Minute), &limits)
		if got := evaluationBehaviorIDs(h.behaviors); !slices.Equal(got, tc.ids) || limits.truncated() {
			t.Fatalf("minute %d: %v %+v", tc.minute, got, limits)
		}
	}
}

func TestStoreRecommendationEvaluationMatchesFrozenPublishedRows(t *testing.T) {
	for _, warm := range []bool{false, true} {
		t.Run(fmt.Sprintf("warm=%t", warm), func(t *testing.T) {
			fixture := newSnapshotFixture(t)
			var media []Media
			for i, genre := range []string{"Drama", "Drama", "Drama", "Drama", "Science Fiction", "Comedy", "Comedy", "Adventure", "Adventure", "Crime", "Thriller", "Science Fiction"} {
				remote := fmt.Sprintf("item-%02d", i)
				m := snapshotMovie(remote, fmt.Sprintf("Film number %d", i), genre, 2000+i, float64(6+i%4), fixture.now.Add(-time.Duration(i+1)*24*time.Hour))
				if i%2 != 0 {
					m.Type, m.RemoteID, m.Name, m.CategoryRemoteID = ContentSeries, "series-"+remote, fmt.Sprintf("Series number %d", i), "series"
				}
				media = append(media, m)
			}
			fixture.publishMedia(t, media)
			for i, m := range media {
				fixture.index(t, m.RemoteID, CatalogOfferingIndexInput{Genres: []string{m.Genre}, Popularity: float64(i+1) / 15})
			}
			cutoff := fixture.now.Add(time.Hour)
			if _, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
				ProfileID: defaultProfileID, ModelVersion: "frozen-b1", BuildKey: "yesterday", GeneratedAt: fixture.now.Add(-24 * time.Hour),
				Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Limit: 3}},
			}); err != nil {
				t.Fatal(err)
			}
			if warm {
				e := interactionEvent("training", InteractionLovedIt, fixture.offerByID[media[0].RemoteID].MediaID, fixture.now.Add(-time.Minute))
				recordInteraction(t, fixture.store, e)
			}
			prior, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
				ProfileID: defaultProfileID, ModelVersion: "frozen-b1", BuildKey: "earlier-today", GeneratedAt: fixture.now, AlgorithmSalt: "prior",
			})
			if err != nil {
				t.Fatal(err)
			}
			snapshot, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
				ProfileID: defaultProfileID, ModelVersion: "frozen-b1", BuildKey: "fixture", GeneratedAt: cutoff, AlgorithmSalt: "fixed",
			})
			if err != nil {
				t.Fatal(err)
			}
			// Publication uses the wall clock. Freeze completion times on this DB
			// copy so earlier builds really were visible at the simulated cutoff.
			if _, err := fixture.store.db.Exec("UPDATE recommendation_snapshots SET completed_at=generated_at"); err != nil {
				t.Fatal(err)
			}
			replay := evaluationStoreReplay{store: fixture.store, profileID: defaultProfileID, modelVersion: "frozen-b1"}
			catalog := newRecommendationCatalog(len(media))
			for _, m := range media {
				catalog.add(RecommendationWorkFeatures{WorkID: fixture.offerByID[m.RemoteID].WorkID, MediaType: m.Type}, nil, nil)
			}
			counts, previous, err := replay.snapshotContext(t.Context(), newRecommendationCatalogView(catalog), nil, cutoff)
			if err != nil || previous.SnapshotID != prior.SnapshotID || len(counts) != 3 {
				t.Fatalf("publication at cutoff leaked: previous=%s counts=%v err=%v", previous.SnapshotID, counts, err)
			}
			var published []string
			for _, row := range snapshot.Rows {
				if len(row.Items) < 2 || row.Kind == RowHiddenGems {
					t.Fatalf("unexpected default row: %v", row.Kind)
				}
				for _, item := range row.Items {
					published = append(published, item.CanonicalWorkID)
				}
			}
			if len(published) < 4 {
				t.Fatalf("fixture published only %v", published)
			}
			// Score each title against its actual rank using the store entry point.
			// Every label has the same timestamp, so adding the next label must
			// leave all earlier predictions and the candidate sample unchanged.
			sum := 0.0
			for i, id := range published {
				label := interactionEvent(fmt.Sprintf("target-%02d", i), InteractionLikedIt, "", cutoff)
				label.CanonicalWorkID = id
				recordInteraction(t, fixture.store, label)
				if _, err := fixture.store.db.Exec("UPDATE interaction_events SET received_at=event_at"); err != nil {
					t.Fatal(err)
				}
				report, err := fixture.store.EvaluateRecommendationModels(t.Context(), RecommendationStoreEvaluationRequest{
					FeatureSnapshotAt: fixture.now, HoldoutStart: cutoff, EvaluationEnd: cutoff.Add(time.Hour), K: len(published), MaxCandidates: 100, AlgorithmSalt: "fixed", ModelVersion: "frozen-b1",
				})
				if err != nil {
					t.Fatal(err)
				}
				sum += 1 / math.Log2(float64(i+2))
				got := recommendationEvaluationMetricsFor(t, report, EvaluationModelContent, EvaluationSegmentAll)
				if got.Hits != i+1 || math.Abs(got.NDCGAtK-sum/float64(i+1)) > 1e-10 || report.RetrievalMisses != 0 || report.BehaviorHistoryTruncated {
					t.Fatalf("published depth %d work %s: %+v", i+1, id, got)
				}
			}
		})
	}
}

func TestStoreRecommendationEvaluationMissedRetrievalStaysInDenominator(t *testing.T) {
	f := newSnapshotFixture(t)
	var items []Media
	for i := 0; i < 10; i++ {
		id := fmt.Sprintf("movie-%d", i)
		items = append(items, snapshotMovie(id, id, "Drama", 2000+i, float64(10-i), f.now.Add(-24*time.Hour)))
	}
	f.publishMedia(t, items)
	for i, m := range items {
		f.index(t, m.RemoteID, CatalogOfferingIndexInput{Popularity: float64(10-i) / 10})
	}
	last := f.offerByID[items[9].RemoteID]
	label := interactionEvent("holdout", InteractionLikedIt, last.MediaID, f.now.Add(time.Hour))
	recordInteraction(t, f.store, label)
	if _, err := f.store.db.Exec("UPDATE interaction_events SET received_at=event_at"); err != nil {
		t.Fatal(err)
	}
	report, err := f.store.EvaluateRecommendationModels(t.Context(), RecommendationStoreEvaluationRequest{FeatureSnapshotAt: f.now, HoldoutStart: f.now, EvaluationEnd: f.now.Add(2 * time.Hour), MaxCandidates: 2, K: 2})
	if err != nil {
		t.Fatal(err)
	}
	if report.RetrievalMisses != 1 || report.SkippedUnresolvedWork != 0 || report.SkippedUnavailableTarget != 0 || report.CandidateWorks != 2 {
		t.Fatalf("miss misclassified: %+v", report)
	}
	for _, m := range report.Models {
		got := recommendationEvaluationMetricsFor(t, report, m.Model, EvaluationSegmentAll)
		if got.Cases != 1 || got.RetrievalMisses != 1 || got.RankingMisses != 0 || got.Hits != 0 {
			t.Fatalf("%v: %+v", m.Model, got)
		}
	}
}

func TestRecommendationEvaluationSnapshotBoundsAndServeTimeHides(t *testing.T) {
	at := recommendationEvaluationTestTime()
	var events []RecommendationEvaluationEvent
	add := func(id, work string, kind RecommendationEventType) {
		events = append(events, RecommendationEvaluationEvent{RecommendationBehavior: RecommendationBehavior{EventID: id, WorkID: work, EventType: kind, OccurredAt: at.Add(time.Duration(len(events)) * time.Millisecond)}})
	}
	add("watched", "old", CompletionEvent)
	add("down", "hidden", NotMyThingEvent)
	for i := 0; i < snapshotInteractionLimit; i++ {
		add(fmt.Sprint("open", i), "peek", DetailsOpen)
	}
	for i := 0; i < snapshotFeedbackLimit; i++ {
		add(fmt.Sprint("like", i), fmt.Sprint("work", i), LikedItEvent)
	}
	var limits RecommendationEvaluationHistoryLimits
	h := evaluationHistory(events, at.Add(time.Hour), &limits)
	if !limits.SnapshotInteractions || !limits.SnapshotFeedback || !h.engagedOrHidden["old"] || !h.engagedOrHidden["hidden"] {
		t.Fatalf("limits=%+v exclusions=%v", limits, h.engagedOrHidden)
	}
	if len(h.behaviors) != snapshotInteractionLimit+snapshotFeedbackLimit {
		t.Fatal(len(h.behaviors))
	}
	for _, b := range h.behaviors {
		if b.EventID == "watched" || b.EventID == "down" {
			t.Fatal("unbounded taste")
		}
	}
}

// Editing copy labels or adding a second tracked work cannot improve the
// rank of its own target. A delivered copy of the same edition earns one hit.
func TestRecommendationEvaluationScoresSharedEditionsOnceAndUsesEngagedDepth(t *testing.T) {
	at := recommendationEvaluationTestTime()
	var works []RecommendationEvaluationWork
	for i, id := range []string{"primary", "second", "other", "seek"} {
		w := recommendationEvaluationWork(id, id, ContentMovie, "Drama", 1-float64(i)/5, 8, at.Add(-time.Hour), true)
		if i < 2 {
			w.Features.TMDBID = "1234"
		}
		works = append(works, w)
	}
	actual := int64(1)
	req := RecommendationEvaluationRequest{FeatureSnapshotAt: at, HoldoutStart: at, EvaluationEnd: at.Add(time.Hour), K: 3, MaxCandidates: 3, Works: works,
		Behaviors: []RecommendationBehavior{
			{EventID: "seek", WorkID: "seek", EventType: ProgressEvent, DurationMS: 100, PositionMS: 95, EngagedMS: &actual, OccurredAt: at},
			{EventID: "first-label", WorkID: "second", EventType: QualifiedPlay, OccurredAt: at.Add(time.Minute)},
			{EventID: "alias-label", WorkID: "primary", EventType: CompletionEvent, OccurredAt: at.Add(2 * time.Minute)},
		}}
	report, err := EvaluateRecommendationModels(req)
	if err != nil {
		t.Fatal(err)
	}
	if report.RelevantHoldoutEvents != 2 || report.EvaluatedCases != 1 || report.SkippedPreviouslyPositive != 1 {
		t.Fatalf("wrong labels: %+v", report)
	}
	for _, m := range report.Models {
		got := recommendationEvaluationMetricsFor(t, report, m.Model, EvaluationSegmentAll)
		if got.Hits != 1 || got.RecallAtK != 1 {
			t.Fatalf("%s: %+v", m.Model, got)
		}
	}
	before := report.Models
	slices.Reverse(req.Behaviors)
	slices.Reverse(req.Works)
	report, err = EvaluateRecommendationModels(req)
	if err != nil || !reflect.DeepEqual(report.Models, before) {
		t.Fatalf("permutation changed scores: %v", err)
	}
}

func TestStoreRecommendationEvaluationLaterArrivalsCannotEvictTraining(t *testing.T) {
	f := newSnapshotFixture(t)
	req := RecommendationStoreEvaluationRequest{ProfileID: defaultProfileID, HoldoutStart: f.now, EvaluationEnd: f.now.Add(time.Hour), MaxBehaviors: 1}
	insert := func(id string, at, receipt time.Time) {
		t.Helper()
		event := interactionEvent(id, InteractionLikedIt, "film-"+id, at)
		recordInteraction(t, f.store, event)
		if _, err := f.store.db.Exec("UPDATE interaction_events SET received_at=? WHERE event_id=?", receipt.UnixMilli(), id); err != nil {
			t.Fatal(err)
		}
	}
	insert("training", f.now.Add(-time.Hour), f.now.Add(-time.Hour))
	insert("label", f.now.Add(time.Minute), f.now.Add(time.Minute))
	first, limits, err := f.store.loadEvaluationEvents(t.Context(), req)
	if err != nil || limits.truncated() || len(first) != 2 {
		t.Fatalf("before overflow %+v %+v %v", first, limits, err)
	}
	insert("late", f.now.Add(-time.Minute), f.now.Add(2*time.Minute))
	insert("later", f.now.Add(3*time.Minute), f.now.Add(3*time.Minute))
	after, limits, err := f.store.loadEvaluationEvents(t.Context(), req)
	if err != nil || !limits.HoldoutBound || limits.LookbackBound || !reflect.DeepEqual(first, after) {
		t.Fatalf("after overflow %+v %+v %v", after, limits, err)
	}
}

func TestRecommendationEvaluationRichDepthTakesPrecedenceOverCheckpointLabel(t *testing.T) {
	at := recommendationEvaluationTestTime()
	w := recommendationEvaluationWork("movie", "Movie", ContentMovie, "Drama", 1, 8, at.Add(-time.Hour), true)
	actual := int64(1)
	rich := RecommendationEvaluationEvent{RecommendationBehavior: RecommendationBehavior{EventID: "rich", WorkID: "movie", PlaybackTarget: "media", OccurredAt: at, EventType: ProgressEvent, PositionMS: 99500, DurationMS: 100000, EngagedMS: &actual}}
	checkpoint := RecommendationEvaluationEvent{RecommendationBehavior: RecommendationBehavior{EventID: "checkpoint", WorkID: "movie", PlaybackTarget: "media", OccurredAt: at, EventType: ProgressEvent, PositionMS: 99500, DurationMS: 100000}, checkpoint: &evaluationCheckpoint{aliases: []string{"media"}}}
	req := RecommendationEvaluationRequest{Works: []RecommendationEvaluationWork{w}, FeatureSnapshotAt: at, HoldoutStart: at, EvaluationEnd: at.Add(time.Hour), K: 1, Events: []RecommendationEvaluationEvent{checkpoint, rich}}
	report, err := EvaluateRecommendationModels(req)
	if err != nil || report.RelevantHoldoutEvents != 0 {
		t.Fatalf("seek became a label: %+v %v", report, err)
	}
	req.Events[1].ReceivedAt = at.Add(time.Minute)
	report, err = EvaluateRecommendationModels(req)
	if err != nil || report.EvaluatedCases != 1 {
		t.Fatalf("later receipt masked older client: %+v %v", report, err)
	}
}

func TestStoreRecommendationEvaluationReportsMissingUndoSource(t *testing.T) {
	f := newSnapshotFixture(t)
	recordInteraction(t, f.store, interactionEvent("hidden", InteractionNotInterested, "film", f.now.Add(-time.Hour)))
	recordInteraction(t, f.store, interactionEvent("newer", InteractionDetailsOpen, "other", f.now.Add(-time.Minute)))
	undo := interactionEvent("undo", InteractionUndoFeedback, "", f.now.Add(time.Minute))
	undo.UndoEventID = "hidden"
	recordInteraction(t, f.store, undo)
	if _, err := f.store.db.Exec("UPDATE interaction_events SET received_at=event_at"); err != nil {
		t.Fatal(err)
	}
	events, limits, err := f.store.loadEvaluationEvents(t.Context(), RecommendationStoreEvaluationRequest{ProfileID: defaultProfileID, HoldoutStart: f.now, EvaluationEnd: f.now.Add(time.Hour), MaxBehaviors: 1})
	if err != nil {
		t.Fatal(err)
	}
	h := evaluationHistory(events, f.now.Add(time.Hour), &limits)
	if !limits.LookbackBound || !limits.MissingFeedbackSource || len(h.behaviors) != 0 {
		t.Fatalf("missing source %+v history=%+v", limits, h)
	}
}

func TestRecommendationEvaluationRetiredHistoryUsesMostRecentDistinctWorks(t *testing.T) {
	now := recommendationEvaluationTestTime()
	lookup := snapshotWorkLookup{catalog: newRecommendationCatalogView(newRecommendationCatalog(0)), history: map[string]RecommendationWorkFeatures{
		"outside-sample": {WorkID: "outside-sample", Active: true},
	}}
	h := evaluationHistoryState{behaviors: []RecommendationBehavior{{WorkID: "outside-sample", OccurredAt: now}}}
	for i := 0; i <= recommendationHistoryWorkLimit; i++ {
		h.behaviors = append(h.behaviors, RecommendationBehavior{WorkID: fmt.Sprint("retired-", i), OccurredAt: now.Add(time.Duration(i+1) * time.Minute)})
	}
	var limits RecommendationEvaluationHistoryLimits
	got := h.tasteBehaviors(lookup, &limits)
	if len(got) != recommendationHistoryWorkLimit+1 || !limits.RetiredWorks || got[0].WorkID != "outside-sample" || got[1].WorkID != "retired-1" {
		t.Fatalf("retained %d oldest=%v limits=%+v", len(got), got[:min(len(got), 2)], limits)
	}
}

func TestRecommendationEvaluationCutoffTieIncludesAvailableCopyAndWithholdsLateHistory(t *testing.T) {
	at := recommendationEvaluationTestTime()
	w := recommendationEvaluationWork("title", "Title", ContentMovie, "Drama", 1, 8, at.Add(-time.Hour), true)
	w.Features.TMDBID = "123"
	hidden := w
	hidden.Features.WorkID, hidden.Features.Hidden = "hidden-copy", true
	target := RecommendationEvaluationEvent{RecommendationBehavior: RecommendationBehavior{WorkID: "title", EventID: "b", OccurredAt: at, EventType: LikedItEvent}}
	hiddenLabel := target
	hiddenLabel.EventID, hiddenLabel.WorkID = "a", "hidden-copy"
	late := target
	late.EventID, late.OccurredAt, late.ReceivedAt = "late", at.Add(-time.Minute), at
	req := RecommendationEvaluationRequest{Works: []RecommendationEvaluationWork{w, hidden}, Events: []RecommendationEvaluationEvent{target, hiddenLabel, late}, FeatureSnapshotAt: at, HoldoutStart: at, EvaluationEnd: at.Add(time.Hour), K: 1}
	report, err := EvaluateRecommendationModels(req)
	if err != nil || report.EvaluatedCases != 1 || report.SkippedPreviouslyPositive != 0 || report.SkippedUnavailableTarget != 1 {
		t.Fatalf("cutoff report: %+v %v", report, err)
	}
	req.Events[2].ReceivedAt = at.Add(-time.Millisecond)
	report, err = EvaluateRecommendationModels(req)
	if err != nil || report.EvaluatedCases != 0 || report.SkippedPreviouslyPositive != 1 {
		t.Fatalf("known play: %+v %v", report, err)
	}
}
