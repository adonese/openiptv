package main

import (
	"errors"
	"math"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestRecommendationEvaluationChronologicalHoldoutPreventsFutureAndSameTimestampLeakage(t *testing.T) {
	holdout := recommendationEvaluationTestTime()
	end := holdout.Add(4 * time.Hour)
	works := []RecommendationEvaluationWork{
		recommendationEvaluationWork("seed", "Seed", ContentMovie, "Drama", .5, 8, holdout.Add(-100*24*time.Hour), true),
		recommendationEvaluationWork("target", "Target", ContentMovie, "Drama", .2, 8, holdout.Add(-80*24*time.Hour), true),
		recommendationEvaluationWork("decoy", "Decoy", ContentMovie, "Romance", .9, 9, holdout.Add(-70*24*time.Hour), true),
		// Published default rows need two titles. Give Because You Watched a
		// second, lower-rated match so the leakage assertion exercises that row.
		recommendationEvaluationWork("second-match", "Second Drama", ContentMovie, "Drama", .01, 2, holdout.Add(-500*24*time.Hour), true),
	}
	baseBehaviors := []RecommendationBehavior{
		{EventID: "train", WorkID: "seed", EventType: CompletionEvent, OccurredAt: holdout.Add(-time.Hour)},
		{EventID: "target", WorkID: "target", EventType: QualifiedPlay, OccurredAt: holdout.Add(time.Hour), PositionMS: 60, DurationMS: 100},
	}
	request := RecommendationEvaluationRequest{
		FeatureSnapshotAt: holdout,
		HoldoutStart:      holdout,
		EvaluationEnd:     end,
		K:                 1,
		MaxCases:          10,
		MaxCandidates:     10,
		AlgorithmSalt:     "chronology-v1",
		Works:             works,
		Behaviors:         baseBehaviors,
	}
	base, err := EvaluateRecommendationModels(request)
	if err != nil {
		t.Fatal(err)
	}

	request.Behaviors = append(append([]RecommendationBehavior(nil), baseBehaviors...),
		// Both suppressions would remove the target if the evaluator leaked
		// same-timestamp or future interactions into the training profile.
		RecommendationBehavior{EventID: "same-time-suppression", WorkID: "target", EventType: NotInterestedEvent, OccurredAt: holdout.Add(time.Hour)},
		RecommendationBehavior{EventID: "future-suppression", WorkID: "target", EventType: NotInterestedEvent, OccurredAt: holdout.Add(2 * time.Hour)},
	)
	withFuture, err := EvaluateRecommendationModels(request)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(base.Models, withFuture.Models) {
		t.Fatalf("future interaction changed earlier rankings:\nbase=%#v\nfuture=%#v", base.Models, withFuture.Models)
	}
	contentAll := recommendationEvaluationMetricsFor(t, base, EvaluationModelContent, EvaluationSegmentAll)
	if contentAll.Cases != 1 || contentAll.Hits != 1 || contentAll.RecallAtK != 1 || contentAll.NDCGAtK != 1 {
		t.Fatalf("content metrics=%#v", contentAll)
	}
}

func TestRecommendationEvaluationComparesRequestedBaselinesAndMetrics(t *testing.T) {
	holdout := recommendationEvaluationTestTime()
	request := RecommendationEvaluationRequest{
		FeatureSnapshotAt: holdout,
		HoldoutStart:      holdout,
		EvaluationEnd:     holdout.Add(2 * time.Hour),
		K:                 1,
		MaxCases:          10,
		MaxCandidates:     20,
		AlgorithmSalt:     "baseline-v1",
		Works: []RecommendationEvaluationWork{
			recommendationEvaluationWork("seed", "Seed Drama", ContentMovie, "Drama", .5, 8, holdout.Add(-100*24*time.Hour), true),
			recommendationEvaluationWork("target", "Zulu Target", ContentMovie, "Drama", .2, 8.5, holdout.Add(-90*24*time.Hour), false),
			recommendationEvaluationWork("alphabetical", "Alpha", ContentMovie, "Romance", .1, 6, holdout.Add(-80*24*time.Hour), true),
			recommendationEvaluationWork("popular", "Popular", ContentMovie, "Action", .8, 7, holdout.Add(-500*24*time.Hour), true),
			recommendationEvaluationWork("second-match", "Second Drama", ContentMovie, "Drama", .01, 2, holdout.Add(-500*24*time.Hour), true),
			recommendationEvaluationWork("recent", "Recent", ContentMovie, "Comedy", .4, 7, holdout.Add(-24*time.Hour), true),
		},
		Behaviors: []RecommendationBehavior{
			{EventID: "train", WorkID: "seed", EventType: CompletionEvent, OccurredAt: holdout.Add(-time.Hour)},
			{EventID: "label", WorkID: "target", EventType: QualifiedPlay, OccurredAt: holdout.Add(time.Hour), PositionMS: 50, DurationMS: 100},
		},
	}
	report, err := EvaluateRecommendationModels(request)
	if err != nil {
		t.Fatal(err)
	}
	wantModels := []RecommendationEvaluationModel{
		EvaluationModelContent,
		EvaluationModelAlphabetical,
		EvaluationModelPopular,
		EvaluationModelRecentPopular,
		EvaluationModelCategoryRating,
	}
	gotModels := make([]RecommendationEvaluationModel, len(report.Models))
	for index := range report.Models {
		gotModels[index] = report.Models[index].Model
		if len(report.Models[index].Segments) != len(recommendationEvaluationSegments) {
			t.Fatalf("model %s segment count=%d", report.Models[index].Model, len(report.Models[index].Segments))
		}
	}
	if !reflect.DeepEqual(gotModels, wantModels) {
		t.Fatalf("models=%#v want=%#v", gotModels, wantModels)
	}

	for _, model := range []RecommendationEvaluationModel{EvaluationModelContent, EvaluationModelCategoryRating} {
		metrics := recommendationEvaluationMetricsFor(t, report, model, EvaluationSegmentAll)
		if metrics.Hits != 1 || metrics.RecallAtK != 1 || metrics.NDCGAtK != 1 {
			t.Fatalf("%s metrics=%#v", model, metrics)
		}
	}
	for _, model := range []RecommendationEvaluationModel{
		EvaluationModelAlphabetical, EvaluationModelPopular, EvaluationModelRecentPopular,
	} {
		metrics := recommendationEvaluationMetricsFor(t, report, model, EvaluationSegmentAll)
		if metrics.Hits != 0 || metrics.RecallAtK != 0 || metrics.NDCGAtK != 0 {
			t.Fatalf("%s metrics=%#v", model, metrics)
		}
	}
	content := recommendationEvaluationMetricsFor(t, report, EvaluationModelContent, EvaluationSegmentAll)
	if content.Coverage != .2 || content.IntraListDiversity != 0 || content.Novelty != .8 || content.UnmatchedMetadataRate != 1 {
		t.Fatalf("content quality metrics=%#v", content)
	}
}

func TestRecommendationEvaluationSegmentsColdWarmMoviesAndSeriesDeterministically(t *testing.T) {
	holdout := recommendationEvaluationTestTime()
	request := RecommendationEvaluationRequest{
		FeatureSnapshotAt: holdout,
		HoldoutStart:      holdout,
		EvaluationEnd:     holdout.Add(3 * time.Hour),
		K:                 3,
		MaxCases:          10,
		MaxCandidates:     10,
		AlgorithmSalt:     "segments-v1",
		Works: []RecommendationEvaluationWork{
			recommendationEvaluationWork("series-target", "Series", ContentSeries, "Adventure", .5, 8, holdout.Add(-20*24*time.Hour), true),
			recommendationEvaluationWork("movie-target", "Movie", ContentMovie, "Adventure", .4, 8, holdout.Add(-15*24*time.Hour), true),
			recommendationEvaluationWork("decoy", "Decoy", ContentMovie, "Comedy", .8, 7, holdout.Add(-10*24*time.Hour), false),
		},
		Behaviors: []RecommendationBehavior{
			{EventID: "cold-series", WorkID: "series-target", EventType: QualifiedPlay, OccurredAt: holdout.Add(time.Hour), PositionMS: 30, DurationMS: 100},
			{EventID: "warm-movie", WorkID: "movie-target", EventType: QualifiedPlay, OccurredAt: holdout.Add(2 * time.Hour), PositionMS: 40, DurationMS: 100},
		},
	}
	first, err := EvaluateRecommendationModels(request)
	if err != nil {
		t.Fatal(err)
	}
	reversed := request
	reversed.Works = append([]RecommendationEvaluationWork(nil), request.Works...)
	slices.Reverse(reversed.Works)
	reversed.Behaviors = append([]RecommendationBehavior(nil), request.Behaviors...)
	slices.Reverse(reversed.Behaviors)
	second, err := EvaluateRecommendationModels(reversed)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(first, second) {
		t.Fatalf("input order changed evaluation:\nfirst=%#v\nsecond=%#v", first, second)
	}
	if first.EvaluatedCases != 2 {
		t.Fatalf("evaluated cases=%d", first.EvaluatedCases)
	}
	wantCases := map[RecommendationEvaluationSegment]int{
		EvaluationSegmentAll:        2,
		EvaluationSegmentCold:       1,
		EvaluationSegmentWarm:       1,
		EvaluationSegmentMovie:      1,
		EvaluationSegmentSeries:     1,
		EvaluationSegmentColdMovie:  0,
		EvaluationSegmentColdSeries: 1,
		EvaluationSegmentWarmMovie:  1,
		EvaluationSegmentWarmSeries: 0,
	}
	for segment, want := range wantCases {
		got := recommendationEvaluationMetricsFor(t, first, EvaluationModelContent, segment)
		if got.Cases != want {
			t.Fatalf("segment %s cases=%d want=%d", segment, got.Cases, want)
		}
		for name, value := range map[string]float64{
			"recall": got.RecallAtK, "ndcg": got.NDCGAtK, "coverage": got.Coverage,
			"diversity": got.IntraListDiversity, "novelty": got.Novelty,
			"unmatched": got.UnmatchedMetadataRate,
		} {
			if math.IsNaN(value) || math.IsInf(value, 0) || value < 0 || value > 1 {
				t.Fatalf("segment %s %s=%v", segment, name, value)
			}
		}
	}
}

func TestRecommendationEvaluationRelevanceExcludesExposureFailureAndWeakIntent(t *testing.T) {
	holdout := recommendationEvaluationTestTime()
	relevantTypes := []RecommendationEventType{
		QualifiedPlay, ProgressEvent, CompletionEvent, FavoriteEvent, MoreLikeThisEvent, AlreadyWatchedEvent,
	}
	ignoredTypes := []RecommendationEventType{
		RecommendationExposure, DetailsOpen, SearchSelection, PlaybackStart, PlaybackFailure, QuickExitEvent,
	}
	works := make([]RecommendationEvaluationWork, 0, len(relevantTypes)+len(ignoredTypes))
	behaviors := make([]RecommendationBehavior, 0, len(relevantTypes)+len(ignoredTypes))
	for index, eventType := range relevantTypes {
		workID := "positive-" + string(eventType)
		works = append(works, recommendationEvaluationWork(
			workID, workID, ContentMovie, "Drama", .5, 7, holdout.Add(-24*time.Hour), true,
		))
		behaviors = append(behaviors, RecommendationBehavior{
			EventID: workID, WorkID: workID, EventType: eventType,
			OccurredAt: holdout.Add(time.Duration(index+1) * time.Minute), PositionMS: 50, DurationMS: 100,
		})
	}
	for index, eventType := range ignoredTypes {
		workID := "ignored-" + string(eventType)
		works = append(works, recommendationEvaluationWork(
			workID, workID, ContentSeries, "Comedy", .5, 7, holdout.Add(-24*time.Hour), true,
		))
		behaviors = append(behaviors, RecommendationBehavior{
			EventID: workID, WorkID: workID, EventType: eventType,
			OccurredAt: holdout.Add(time.Duration(index+20) * time.Minute), PositionMS: 50, DurationMS: 100,
			PlaybackFailed: eventType == PlaybackFailure,
		})
	}
	works = append(works, recommendationEvaluationWork(
		"ignored-shallow-progress", "ignored-shallow-progress", ContentMovie,
		"Drama", .5, 7, holdout.Add(-24*time.Hour), true,
	))
	behaviors = append(behaviors, RecommendationBehavior{
		EventID: "ignored-shallow-progress", WorkID: "ignored-shallow-progress",
		EventType: ProgressEvent, OccurredAt: holdout.Add(40 * time.Minute),
		PositionMS: 1, DurationMS: 100,
	})
	report, err := EvaluateRecommendationModels(RecommendationEvaluationRequest{
		FeatureSnapshotAt: holdout,
		HoldoutStart:      holdout,
		EvaluationEnd:     holdout.Add(time.Hour),
		K:                 5,
		MaxCases:          20,
		MaxCandidates:     20,
		Works:             works,
		Behaviors:         behaviors,
	})
	if err != nil {
		t.Fatal(err)
	}
	if report.RelevantHoldoutEvents != len(relevantTypes) || report.EvaluatedCases != len(relevantTypes) {
		t.Fatalf("relevant=%d cases=%d report=%#v", report.RelevantHoldoutEvents, report.EvaluatedCases, report)
	}
}

func TestRecommendationEvaluationRejectsFutureFeatureSnapshotAndSkipsFutureTarget(t *testing.T) {
	holdout := recommendationEvaluationTestTime()
	work := recommendationEvaluationWork(
		"future", "Future", ContentMovie, "Drama", .5, 8, holdout.Add(2*time.Hour), true,
	)
	request := RecommendationEvaluationRequest{
		FeatureSnapshotAt: holdout.Add(time.Millisecond),
		HoldoutStart:      holdout,
		EvaluationEnd:     holdout.Add(3 * time.Hour),
		K:                 5,
		MaxCases:          10,
		MaxCandidates:     10,
		Works:             []RecommendationEvaluationWork{work},
		Behaviors: []RecommendationBehavior{{
			EventID: "future-target", WorkID: "future", EventType: QualifiedPlay,
			OccurredAt: holdout.Add(time.Hour),
		}},
	}
	if _, err := EvaluateRecommendationModels(request); !errors.Is(err, ErrInvalidRecommendationEvaluation) {
		t.Fatalf("error=%v", err)
	}
	request.FeatureSnapshotAt = holdout
	report, err := EvaluateRecommendationModels(request)
	if err != nil {
		t.Fatal(err)
	}
	if report.EvaluatedCases != 0 || report.SkippedUnavailableTarget != 1 {
		t.Fatalf("report=%#v", report)
	}
}

func TestRecommendationEvaluationCaseBoundKeepsMostRecentHoldout(t *testing.T) {
	holdout := recommendationEvaluationTestTime()
	works := make([]RecommendationEvaluationWork, 0, 3)
	behaviors := make([]RecommendationBehavior, 0, 3)
	for index, workID := range []string{"first", "second", "third"} {
		works = append(works, recommendationEvaluationWork(
			workID, workID, ContentMovie, "Drama", .5, 8, holdout.Add(-24*time.Hour), true,
		))
		behaviors = append(behaviors, RecommendationBehavior{
			EventID: workID, WorkID: workID, EventType: QualifiedPlay,
			OccurredAt: holdout.Add(time.Duration(index+1) * time.Hour), PositionMS: 50, DurationMS: 100,
		})
	}
	report, err := EvaluateRecommendationModels(RecommendationEvaluationRequest{
		FeatureSnapshotAt: holdout,
		HoldoutStart:      holdout,
		EvaluationEnd:     holdout.Add(4 * time.Hour),
		K:                 2,
		MaxCases:          1,
		MaxCandidates:     3,
		Works:             works,
		Behaviors:         behaviors,
	})
	if err != nil {
		t.Fatal(err)
	}
	if report.RelevantHoldoutEvents != 3 || report.CasesDroppedByBound != 2 || report.EvaluatedCases != 1 {
		t.Fatalf("report=%#v", report)
	}
	if got := recommendationEvaluationMetricsFor(t, report, EvaluationModelContent, EvaluationSegmentWarm); got.Cases != 1 {
		t.Fatalf("most recent case was not warm: %#v", got)
	}
}

func TestStoreRecommendationEvaluationIsBoundedAndReadOnly(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("seed", "Seed Drama", "Drama", 2020, 8, fixture.now.Add(-100*24*time.Hour)),
		snapshotMovie("target", "Target Drama", "Drama", 2022, 8.5, fixture.now.Add(-50*24*time.Hour)),
	})
	seed := fixture.index(t, "seed", CatalogOfferingIndexInput{Genres: []string{"Drama"}})
	target := fixture.index(t, "target", CatalogOfferingIndexInput{Genres: []string{"Drama"}})
	for _, event := range []struct {
		id        string
		workID    string
		eventType RecommendationEventType
		at        time.Time
	}{
		{id: "training-open", workID: seed.WorkID, eventType: DetailsOpen, at: fixture.now.Add(-2 * time.Hour)},
		{id: "training", workID: seed.WorkID, eventType: CompletionEvent, at: fixture.now.Add(-time.Hour)},
		{id: "holdout", workID: target.WorkID, eventType: QualifiedPlay, at: fixture.now.Add(time.Hour)},
	} {
		_, err := fixture.store.db.ExecContext(t.Context(), `
			INSERT INTO interaction_events(
				profile_id, event_id, installation_id, session_id, canonical_work_id,
				subject_type, subject_id, event_type, event_at, client_event_at,
				received_at, payload_hash, position_ms, duration_ms
			) VALUES('default', ?, 'evaluation-install', 'evaluation-session', ?,
				'WORK', ?, ?, ?, ?, ?, ?, 50, 100)
		`, event.id, event.workID, event.workID, event.eventType, event.at.UnixMilli(),
			event.at.UnixMilli(), event.at.UnixMilli(), strings.Repeat("a", 64))
		if err != nil {
			t.Fatal(err)
		}
	}
	before := recommendationEvaluationTableCounts(t, fixture.store)
	report, err := fixture.store.EvaluateRecommendationModels(t.Context(), RecommendationStoreEvaluationRequest{
		ProfileID:         defaultProfileID,
		FeatureSnapshotAt: fixture.now,
		HoldoutStart:      fixture.now,
		EvaluationEnd:     fixture.now.Add(2 * time.Hour),
		K:                 1,
		MaxCases:          10,
		MaxCandidates:     10,
		MaxBehaviors:      10,
		AlgorithmSalt:     "store-v1",
	})
	if err != nil {
		t.Fatal(err)
	}
	after := recommendationEvaluationTableCounts(t, fixture.store)
	if !reflect.DeepEqual(before, after) {
		t.Fatalf("evaluation mutated durable state: before=%#v after=%#v", before, after)
	}
	if report.EvaluatedCases != 1 || report.BehaviorHistoryTruncated {
		t.Fatalf("report=%#v", report)
	}
	content := recommendationEvaluationMetricsFor(t, report, EvaluationModelContent, EvaluationSegmentAll)
	// The sole remaining candidate was retrieved, but Home drops singleton rows.
	if content.Recommendations != 0 || content.RankingMisses != 1 || content.RetrievalMisses != 0 {
		t.Fatalf("content metrics=%#v", content)
	}
	truncated, err := fixture.store.EvaluateRecommendationModels(t.Context(), RecommendationStoreEvaluationRequest{
		ProfileID:         defaultProfileID,
		FeatureSnapshotAt: fixture.now,
		HoldoutStart:      fixture.now,
		EvaluationEnd:     fixture.now.Add(2 * time.Hour),
		K:                 1,
		MaxCases:          10,
		MaxCandidates:     10,
		MaxBehaviors:      1,
	})
	if err != nil {
		t.Fatal(err)
	}
	if !truncated.BehaviorHistoryTruncated || !truncated.HistoryLimits.LookbackBound || truncated.EvaluatedCases != 1 {
		t.Fatalf("truncated report=%#v", truncated)
	}
}

func recommendationEvaluationTableCounts(t *testing.T, store *Store) map[string]int64 {
	t.Helper()
	counts := make(map[string]int64)
	for _, table := range []string{
		"interaction_events", "workflow_jobs", "recommendation_snapshots",
		"recommendation_active_snapshots", "recommendation_profile_pipeline_state",
	} {
		var count int64
		if err := store.db.QueryRowContext(t.Context(), "SELECT COUNT(*) FROM "+table).Scan(&count); err != nil {
			t.Fatal(err)
		}
		counts[table] = count
	}
	return counts
}

func recommendationEvaluationTestTime() time.Time {
	return time.Date(2026, 8, 13, 12, 0, 0, 0, time.UTC)
}

func recommendationEvaluationWork(
	workID string,
	title string,
	mediaType string,
	genre string,
	popularity float64,
	rating float64,
	addedAt time.Time,
	metadataMatched bool,
) RecommendationEvaluationWork {
	return RecommendationEvaluationWork{
		Features: RecommendationWorkFeatures{
			WorkID:     workID,
			MediaType:  mediaType,
			Genres:     []string{genre},
			Popularity: popularity,
			Rating:     rating,
			AddedAt:    addedAt,
			Active:     true,
		},
		DisplayTitle:    title,
		MetadataMatched: metadataMatched,
	}
}

func recommendationEvaluationMetricsFor(
	t *testing.T,
	report RecommendationEvaluationReport,
	model RecommendationEvaluationModel,
	segment RecommendationEvaluationSegment,
) RecommendationEvaluationMetrics {
	t.Helper()
	for _, modelResult := range report.Models {
		if modelResult.Model != model {
			continue
		}
		for _, segmentResult := range modelResult.Segments {
			if segmentResult.Segment == segment {
				return segmentResult.Metrics
			}
		}
	}
	t.Fatalf("missing model=%s segment=%s", model, segment)
	return RecommendationEvaluationMetrics{}
}
