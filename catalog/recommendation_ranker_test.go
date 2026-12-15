package main

import (
	"context"
	"errors"
	"fmt"
	"math"
	"reflect"
	"testing"
	"time"
)

func TestTasteProfileNormalizesEngagementByDuration(t *testing.T) {
	now := recommendationTestNow()
	work := recommendationWork("seed", "Drama")
	workByID := map[string]RecommendationWorkFeatures{work.WorkID: work}
	short := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "short", WorkID: work.WorkID, EventType: QualifiedPlay,
		OccurredAt: now, PositionMS: 30 * 60_000, DurationMS: 60 * 60_000,
	}}, workByID, now, DefaultRecommendationWeights())
	long := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "long", WorkID: work.WorkID, EventType: QualifiedPlay,
		OccurredAt: now, PositionMS: 120 * 60_000, DurationMS: 240 * 60_000,
	}}, workByID, now, DefaultRecommendationWeights())

	shortAffinity := normalizedProfileAffinity(short.ShortTerm["genre:drama"], short.shortNormalizer)
	longAffinity := normalizedProfileAffinity(long.ShortTerm["genre:drama"], long.shortNormalizer)
	if shortAffinity != longAffinity {
		t.Fatalf("normalized affinity short=%f long=%f", shortAffinity, longAffinity)
	}
}

func TestTasteProfileSplitsSlashDelimitedProviderGenres(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Crime / Drama")
	profile := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "completed", WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
	}}, map[string]RecommendationWorkFeatures{seed.WorkID: seed}, now, DefaultRecommendationWeights())
	if profile.ShortTerm["genre:crime"] <= 0 || profile.ShortTerm["genre:drama"] <= 0 {
		t.Fatalf("slash-delimited genre did not produce atomic taste features: %#v", profile.ShortTerm)
	}
	if profile.ShortTerm["genre:crime / drama"] != 0 {
		t.Fatalf("composite provider genre remained a literal taste feature: %#v", profile.ShortTerm)
	}
}

func TestTasteSignalsDoNotTurnFailureExposureOrFocusIntoDislike(t *testing.T) {
	now := recommendationTestNow()
	work := recommendationWork("seed", "Drama")
	workByID := map[string]RecommendationWorkFeatures{work.WorkID: work}
	ignored := BuildTasteProfile([]RecommendationBehavior{
		{EventID: "exposure", WorkID: work.WorkID, EventType: RecommendationExposure, OccurredAt: now},
		{EventID: "failure", WorkID: work.WorkID, EventType: PlaybackFailure, OccurredAt: now},
		{EventID: "failed-exit", WorkID: work.WorkID, EventType: QuickExitEvent, OccurredAt: now, PlaybackFailed: true},
	}, workByID, now, DefaultRecommendationWeights())
	if ignored.Warm() || ignored.ShortTerm["genre:drama"] != 0 {
		t.Fatalf("ignored signals changed taste: %#v", ignored)
	}

	quickExit := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "healthy-quick-exit", WorkID: work.WorkID, EventType: QuickExitEvent, OccurredAt: now,
	}}, workByID, now, DefaultRecommendationWeights())
	if quickExit.ShortTerm["genre:drama"] >= 0 {
		t.Fatalf("healthy quick exit did not remain a weak negative: %#v", quickExit.ShortTerm)
	}
}

func TestDetailsAndSearchShapeWeakAffinityWithoutBecomingWatchedSeeds(t *testing.T) {
	now := recommendationTestNow()
	work := recommendationWork("opened", "Drama")
	workByID := map[string]RecommendationWorkFeatures{work.WorkID: work}
	profile := BuildTasteProfile([]RecommendationBehavior{
		{EventID: "details", WorkID: work.WorkID, EventType: DetailsOpen, OccurredAt: now},
		{EventID: "search", WorkID: work.WorkID, EventType: SearchSelection, OccurredAt: now},
	}, workByID, now, DefaultRecommendationWeights())
	if !profile.Warm() || profile.ShortTerm["genre:drama"] <= 0 {
		t.Fatalf("weak intent did not influence affinity: %#v", profile)
	}
	if len(profile.SeedWeights) != 0 {
		t.Fatalf("weak intent became because-watched seeds: %#v", profile.SeedWeights)
	}
	if _, watched := profile.WatchedWorkID[work.WorkID]; watched {
		t.Fatalf("weak intent marked work watched: %#v", profile.WatchedWorkID)
	}
}

func TestShortAndLongTasteProfilesApplyDifferentRecencyDecay(t *testing.T) {
	now := recommendationTestNow()
	recent := recommendationWork("recent", "Science Fiction")
	old := recommendationWork("old", "Romance")
	works := map[string]RecommendationWorkFeatures{recent.WorkID: recent, old.WorkID: old}
	profile := BuildTasteProfile([]RecommendationBehavior{
		{EventID: "recent", WorkID: recent.WorkID, EventType: CompletionEvent, OccurredAt: now.Add(-24 * time.Hour)},
		{EventID: "old", WorkID: old.WorkID, EventType: CompletionEvent, OccurredAt: now.Add(-120 * 24 * time.Hour)},
	}, works, now, DefaultRecommendationWeights())
	if profile.ShortTerm["genre:science fiction"] <= profile.ShortTerm["genre:romance"]*100 {
		t.Fatalf("short-term decay did not strongly prefer recent taste: %#v", profile.ShortTerm)
	}
	if profile.LongTerm["genre:romance"] <= profile.ShortTerm["genre:romance"] {
		t.Fatalf("long-term taste did not retain old signal: short=%f long=%f",
			profile.ShortTerm["genre:romance"], profile.LongTerm["genre:romance"])
	}
}

func TestWarmRankingUsesHistoryAndStructuredReasonInsteadOfAlphabeticalOrder(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed-space", "Science Fiction")
	seed.Cast = []string{"Amina Example"}
	works := map[string]RecommendationWorkFeatures{seed.WorkID: seed}
	profile := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "complete", WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now.Add(-time.Hour),
	}}, works, now, DefaultRecommendationWeights())
	zSpace := recommendationWork("z-space", "Science Fiction")
	zSpace.Cast = []string{"Amina Example"}
	aRomance := recommendationWork("a-romance", "Romance")
	works[zSpace.WorkID] = zSpace
	works[aRomance.WorkID] = aRomance

	ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{aRomance, zSpace}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{
			RowKind: RowBecauseYouWatched, Limit: 10, AlgorithmSalt: "ranker-v1",
		})
	if len(ranked) != 1 || ranked[0].WorkID != zSpace.WorkID {
		t.Fatalf("history-influenced rank = %#v", ranked)
	}
	if ranked[0].ReasonCode != ReasonBecauseYouWatched || ranked[0].ReasonParams["seed_work_id"] != seed.WorkID {
		t.Fatalf("structured reason = %#v", ranked[0])
	}
	if _, leakedTitle := ranked[0].ReasonParams["seed_title"]; leakedTitle {
		t.Fatalf("reason leaked a seed title: %#v", ranked[0].ReasonParams)
	}
	if len(ranked[0].Contributions) == 0 || ranked[0].Contributions[0].Contribution <= 0 {
		t.Fatalf("scoring explanation = %#v", ranked[0].Contributions)
	}
}

func TestLockedSeedCannotAppearInBecauseYouWatchedReason(t *testing.T) {
	now := recommendationTestNow()
	lockedSeed := recommendationWork("locked-seed", "Drama")
	lockedSeed.Locked = true
	candidate := recommendationWork("candidate", "Drama")
	works := map[string]RecommendationWorkFeatures{lockedSeed.WorkID: lockedSeed, candidate.WorkID: candidate}
	profile := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "locked-watch", WorkID: lockedSeed.WorkID, EventType: CompletionEvent, OccurredAt: now,
	}}, works, now, DefaultRecommendationWeights())

	ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{candidate}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowBecauseYouWatched, Limit: 10})
	if len(ranked) != 0 {
		t.Fatalf("locked seed produced a because-watched card: %#v", ranked)
	}
}

func TestNotInterestedUndoAndAlreadyWatchedAreDeterministic(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Drama")
	hidden := recommendationWork("hide-me", "Drama")
	watched := recommendationWork("watched", "Drama")
	works := map[string]RecommendationWorkFeatures{
		seed.WorkID: seed, hidden.WorkID: hidden, watched.WorkID: watched,
	}
	profile := BuildTasteProfile([]RecommendationBehavior{
		{EventID: "seed", WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now.Add(-time.Hour)},
		{EventID: "hide", WorkID: hidden.WorkID, EventType: NotInterestedEvent, OccurredAt: now},
		{EventID: "watched", WorkID: watched.WorkID, EventType: AlreadyWatchedEvent, OccurredAt: now},
	}, works, now, DefaultRecommendationWeights())
	ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{hidden, watched}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowYourGenres, Limit: 10})
	if len(ranked) != 0 {
		t.Fatalf("suppressed/watched works were returned: %#v", ranked)
	}

	profile = BuildTasteProfile([]RecommendationBehavior{
		{EventID: "seed", WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now.Add(-time.Hour)},
		{EventID: "hide", WorkID: hidden.WorkID, EventType: NotInterestedEvent, OccurredAt: now},
		{EventID: "undo", WorkID: hidden.WorkID, EventType: UndoFeedbackEvent, OccurredAt: now},
	}, works, now, DefaultRecommendationWeights())
	ranked = RankRecommendationCandidates(profile, []RecommendationWorkFeatures{hidden}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowYourGenres, Limit: 10})
	if len(ranked) != 1 || ranked[0].WorkID != hidden.WorkID {
		t.Fatalf("undo did not restore eligibility: %#v", ranked)
	}
}

func TestColdStartIsStableDiverseAndTruthfullyLabeled(t *testing.T) {
	now := recommendationTestNow()
	candidates := []RecommendationWorkFeatures{
		recommendationWork("z-drama-one", "Drama"),
		recommendationWork("y-drama-two", "Drama"),
		recommendationWork("x-comedy", "Comedy"),
		recommendationWork("w-documentary", "Documentary"),
	}
	for index := range candidates {
		candidates[index].Rating = 8.2 - float64(index)*0.05
		candidates[index].Popularity = 0.9 - float64(index)*0.02
	}
	options := RankRecommendationOptions{RowKind: RowDiversePopular, Limit: 3, AlgorithmSalt: "cold-v1"}
	first := RankRecommendationCandidates(TasteProfile{}, candidates, nil, now, DefaultRecommendationWeights(), options)
	second := RankRecommendationCandidates(TasteProfile{}, candidates, nil, now, DefaultRecommendationWeights(), options)
	if !reflect.DeepEqual(first, second) {
		t.Fatalf("cold start reshuffled: first=%#v second=%#v", first, second)
	}
	if len(first) != 3 {
		t.Fatalf("cold start size = %d: %#v", len(first), first)
	}
	genres := make(map[string]struct{})
	byID := make(map[string]RecommendationWorkFeatures)
	for _, work := range candidates {
		byID[work.WorkID] = work
	}
	for _, item := range first {
		if item.ReasonCode != ReasonDiversePopular {
			t.Fatalf("cold item mislabeled as personalized: %#v", item)
		}
		genres[byID[item.WorkID].Genres[0]] = struct{}{}
	}
	if len(genres) < 2 {
		t.Fatalf("cold start lacked genre diversity: %#v", first)
	}
}

func TestDiversityRerankerAvoidsNearIdenticalShelf(t *testing.T) {
	now := recommendationTestNow()
	scifiSeed := recommendationWork("seed-scifi", "Science Fiction")
	actionSeed := recommendationWork("seed-action", "Action")
	works := map[string]RecommendationWorkFeatures{scifiSeed.WorkID: scifiSeed, actionSeed.WorkID: actionSeed}
	profile := BuildTasteProfile([]RecommendationBehavior{
		{EventID: "scifi", WorkID: scifiSeed.WorkID, EventType: CompletionEvent, OccurredAt: now},
		{EventID: "action", WorkID: actionSeed.WorkID, EventType: QualifiedPlay, OccurredAt: now, PositionMS: 40, DurationMS: 100},
	}, works, now, DefaultRecommendationWeights())
	candidates := []RecommendationWorkFeatures{
		recommendationWork("scifi-one", "Science Fiction"),
		recommendationWork("scifi-two", "Science Fiction"),
		recommendationWork("action-one", "Action"),
	}
	for index := range candidates {
		works[candidates[index].WorkID] = candidates[index]
	}
	weights := DefaultRecommendationWeights()
	weights.DiversityPenalty = 4
	ranked := RankRecommendationCandidates(profile, candidates, works, now, weights,
		RankRecommendationOptions{RowKind: RowYourGenres, Limit: 2, AlgorithmSalt: "diverse-v1"})
	if len(ranked) != 2 {
		t.Fatalf("diverse rank = %#v", ranked)
	}
	firstGenre := works[ranked[0].WorkID].Genres[0]
	secondGenre := works[ranked[1].WorkID].Genres[0]
	if firstGenre == secondGenre {
		t.Fatalf("near-identical candidates filled the shelf: %#v", ranked)
	}
}

func TestOptimizedDiversityMatchesFixedLegacyOutput(t *testing.T) {
	works := []RecommendationWorkFeatures{
		recommendationWork("space-one", "Science Fiction"),
		recommendationWork("space-two", "Science Fiction"),
		recommendationWork("action", "Action"),
		recommendationWork("documentary", "Documentary"),
		recommendationWork("comedy", "Comedy"),
		recommendationWork("drama", "Drama"),
	}
	works[0].Tags, works[1].Tags = []string{"space", "future"}, []string{"space", "future"}
	works[0].Cast, works[1].Cast = []string{"Amina Example"}, []string{"Amina Example"}
	scores := []float64{10, 9.95, 9.8, 9.7, 9.6, 9.5}
	scored := make([]scoredRecommendation, len(works))
	for index, work := range works {
		scored[index] = scoredRecommendation{
			RankedRecommendation: RankedRecommendation{WorkID: work.WorkID, Score: scores[index]},
			work:                 work,
			signature:            buildRecommendationFeatureSignature(work, nil),
		}
	}

	want := legacyDiversifyRecommendationsForTest(scored, 5, 2)
	diagnostics := &recommendationRankDiagnostics{}
	got, err := diversifyRecommendationsContext(context.Background(), scored, RankRecommendationOptions{Limit: 5}, 2, diagnostics)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(rankedWorkIDs(got), rankedWorkIDs(want)) {
		t.Fatalf("optimized diversity output = %v, legacy = %v", rankedWorkIDs(got), rankedWorkIDs(want))
	}
	fixed := []string{"space-one", "action", "documentary", "comedy", "drama"}
	if !reflect.DeepEqual(rankedWorkIDs(got), fixed) {
		t.Fatalf("fixed diversity output = %v, want %v", rankedWorkIDs(got), fixed)
	}
	for left := range works {
		for right := range works {
			legacy := legacyRecommendationSimilarityForTest(works[left], works[right])
			optimized := recommendationSignatureSimilarity(scored[left].signature, scored[right].signature)
			if optimized != legacy {
				t.Fatalf("similarity %s/%s = %.17g, legacy %.17g", works[left].WorkID, works[right].WorkID, optimized, legacy)
			}
		}
	}
}

func TestContextRankerPreservesPureWrapperAndCancelsCooperatively(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Science Fiction")
	seed.Tags = []string{"space", "future"}
	works := map[string]RecommendationWorkFeatures{seed.WorkID: seed}
	profile := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "complete", WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
	}}, works, now, DefaultRecommendationWeights())
	candidates := make([]RecommendationWorkFeatures, 300)
	for index := range candidates {
		candidate := recommendationWork(fmt.Sprintf("candidate-%03d", index), fmt.Sprintf("genre-%02d", index%20))
		if index%3 == 0 {
			candidate.Genres = []string{"Science Fiction", candidate.Genres[0]}
			candidate.Tags = []string{"space", fmt.Sprintf("tag-%02d", index%11)}
		}
		candidate.Rating = 6 + float64(index%30)/10
		candidate.Popularity = float64(index%100) / 100
		candidates[index] = candidate
		works[candidate.WorkID] = candidate
	}
	options := RankRecommendationOptions{RowKind: RowYourGenres, Limit: 30, AlgorithmSalt: "context-equivalence"}
	pure := RankRecommendationCandidates(profile, candidates, works, now, DefaultRecommendationWeights(), options)
	contextual, err := RankRecommendationCandidatesContext(context.Background(), profile, candidates, works, now, DefaultRecommendationWeights(), options)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(contextual, pure) {
		t.Fatalf("context rank changed pure output:\ncontext=%#v\npure=%#v", contextual, pure)
	}

	preCanceled, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := RankRecommendationCandidatesContext(preCanceled, profile, candidates, works, now, DefaultRecommendationWeights(), options); !errors.Is(err, context.Canceled) {
		t.Fatalf("pre-canceled rank error = %v", err)
	}

	midflight, cancel := context.WithCancel(context.Background())
	diagnostics := &recommendationRankDiagnostics{}
	diagnostics.onSimilarityComparison = func(comparisons int) {
		if comparisons == 128 {
			cancel()
		}
	}
	_, err = rankRecommendationCandidatesContext(
		midflight, TasteProfile{}, candidates, nil, now, DefaultRecommendationWeights(),
		RankRecommendationOptions{RowKind: RowDiversePopular, Limit: 100, AlgorithmSalt: "cancel-midflight"},
		newRecommendationFeatureCache(), diagnostics,
	)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("mid-flight rank error = %v", err)
	}
	if diagnostics.SimilarityComparisons != 128 {
		t.Fatalf("rank continued after cancellation: comparisons=%d", diagnostics.SimilarityComparisons)
	}
}

func TestRankerScaleKeepsFeatureBuildsAndDiversityComparisonsBounded(t *testing.T) {
	const (
		candidateCount = 5000
		limit          = 100
	)
	candidates := make([]RecommendationWorkFeatures, candidateCount)
	for index := range candidates {
		candidate := recommendationWork(fmt.Sprintf("scale-%04d", index), fmt.Sprintf("genre-%02d", index%50))
		candidate.Tags = []string{fmt.Sprintf("tag-%02d", index%73), fmt.Sprintf("mood-%02d", index%17)}
		candidate.Cast = []string{fmt.Sprintf("cast-%03d", index%211)}
		candidate.Rating = 6 + float64(index%40)/10
		candidate.Popularity = float64(index%100) / 100
		candidates[index] = candidate
	}
	diagnostics := &recommendationRankDiagnostics{}
	ranked, err := rankRecommendationCandidatesContext(
		context.Background(), TasteProfile{}, candidates, nil, recommendationTestNow(), DefaultRecommendationWeights(),
		RankRecommendationOptions{RowKind: RowDiversePopular, Limit: limit, AlgorithmSalt: "scale-bound"},
		newRecommendationFeatureCache(), diagnostics,
	)
	if err != nil {
		t.Fatal(err)
	}
	if len(ranked) != limit {
		t.Fatalf("scale rank returned %d items, want %d", len(ranked), limit)
	}
	if diagnostics.FeatureSignatureBuilds != candidateCount {
		t.Fatalf("feature signatures built %d times, want one per candidate (%d)", diagnostics.FeatureSignatureBuilds, candidateCount)
	}
	// The incremental reranker performs at most one comparison per remaining
	// candidate for each selected item after the first. The previous nested
	// rescan would perform roughly limit/2 times as many comparisons.
	maximumComparisons := candidateCount * (limit - 1)
	if diagnostics.SimilarityComparisons > maximumComparisons {
		t.Fatalf("similarity comparisons = %d, want <= %d", diagnostics.SimilarityComparisons, maximumComparisons)
	}
}

func TestNewAndHiddenRowsApplyTruthfulEligibility(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Drama")
	works := map[string]RecommendationWorkFeatures{seed.WorkID: seed}
	profile := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "seed", WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
	}}, works, now, DefaultRecommendationWeights())
	newWork := recommendationWork("new", "Drama")
	newWork.AddedAt = now.Add(-7 * 24 * time.Hour)
	recentRelease := recommendationWork("recent-release", "Documentary")
	recentRelease.Year = now.Year() - 2
	recentRelease.AddedAt = now.Add(-3 * 365 * 24 * time.Hour)
	oldWork := recommendationWork("old", "Drama")
	oldWork.Year = now.Year() - 12
	oldWork.AddedAt = now
	hiddenGem := recommendationWork("gem", "Drama")
	hiddenGem.Rating = 8.3
	hiddenGem.Popularity = 0.2
	blockbuster := recommendationWork("blockbuster", "Drama")
	blockbuster.Rating = 8.3
	blockbuster.Popularity = 0.95
	for _, work := range []RecommendationWorkFeatures{newWork, recentRelease, oldWork, hiddenGem, blockbuster} {
		works[work.WorkID] = work
	}
	newRanked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{oldWork, newWork, recentRelease}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowNewForYou, Limit: 10})
	if len(newRanked) != 2 {
		t.Fatalf("new-for-you eligibility = %#v", newRanked)
	}
	modernIDs := map[string]bool{}
	for _, ranked := range newRanked {
		modernIDs[ranked.WorkID] = true
		if ranked.ReasonCode != ReasonNewForYou {
			t.Fatalf("modern reason = %q", ranked.ReasonCode)
		}
	}
	if !modernIDs[newWork.WorkID] || !modernIDs[recentRelease.WorkID] || modernIDs[oldWork.WorkID] {
		t.Fatalf("modern membership = %#v", modernIDs)
	}
	hiddenRanked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{blockbuster, hiddenGem}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowHiddenGems, Limit: 10})
	if len(hiddenRanked) != 1 || hiddenRanked[0].WorkID != hiddenGem.WorkID || hiddenRanked[0].ReasonCode != ReasonHiddenGem {
		t.Fatalf("hidden-gem eligibility = %#v", hiddenRanked)
	}
}

func TestInferredRecommendationLocalesFollowCatalogSignalsInsteadOfAFixedShelfList(t *testing.T) {
	tests := []struct {
		name         string
		work         RecommendationWorkFeatures
		wantLanguage string
		wantCountry  string
	}{
		{name: "arbitrary explicit country", work: RecommendationWorkFeatures{Country: "za"}, wantCountry: "ZA"},
		{name: "dynamic region tag", work: RecommendationWorkFeatures{Tags: []string{"REGION:CL"}}, wantCountry: "CL"},
		{name: "provider region prefix", work: RecommendationWorkFeatures{Title: "ZA - Tsotsi"}, wantCountry: "ZA"},
		{name: "provider language prefix", work: RecommendationWorkFeatures{Title: "KO - Parasite"}, wantLanguage: "ko"},
		{name: "subtitle language is not a country", work: RecommendationWorkFeatures{Title: "AR-SUBS - Theeb"}, wantLanguage: "ar"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			language, country := inferredRecommendationLocales(test.work)
			if language != test.wantLanguage || country != test.wantCountry {
				t.Fatalf("locales = %q/%q, want %q/%q", language, country, test.wantLanguage, test.wantCountry)
			}
		})
	}
}

func TestRecommendationRankingRetainsProviderLocaleHints(t *testing.T) {
	for _, work := range []RecommendationWorkFeatures{
		{Tags: []string{"REGION:GR"}},
		{Title: "GR - Localized Film"},
	} {
		found := false
		for _, feature := range recommendationFeatures(work) {
			if feature.Key == "country:gr" {
				found = true
			}
		}
		if !found || recommendationLocaleGroupKey(work) != "country:GR" || work.Country != "" {
			t.Fatalf("provider locale ranking hint lost or promoted to explicit country: %#v", work)
		}
	}
}

func TestOfferHealthUsesRecencyConsecutiveFailuresAndPlaybackResults(t *testing.T) {
	now := recommendationTestNow()
	base := RecommendationOfferHealth{Active: true}
	if !RecommendationOfferEligible(base, false, now) {
		t.Fatal("healthy active offer was excluded")
	}
	oneFailure := base
	oneFailure.ProbeStatus = "error"
	oneFailure.ConsecutiveProbeFailures = 1
	oneFailure.ProbeCheckedAt = now
	if !RecommendationOfferEligible(oneFailure, false, now) {
		t.Fatal("single failed probe permanently excluded offer")
	}
	recentFailures := oneFailure
	recentFailures.ConsecutiveProbeFailures = 3
	if RecommendationOfferEligible(recentFailures, false, now) {
		t.Fatal("consecutive recent failures did not temporarily exclude offer")
	}
	staleFailures := recentFailures
	staleFailures.ProbeCheckedAt = now.Add(-24 * time.Hour)
	if !RecommendationOfferEligible(staleFailures, false, now) {
		t.Fatal("stale health result remained a permanent exclusion")
	}
	recovered := recentFailures
	recovered.LastPlaybackSuccessAt = now.Add(time.Second)
	if !RecommendationOfferEligible(recovered, false, now) {
		t.Fatal("newer playback success did not recover offer")
	}
	playbackFailures := base
	playbackFailures.ConsecutivePlaybackFailures = 2
	playbackFailures.LastPlaybackFailureAt = now
	if RecommendationOfferEligible(playbackFailures, false, now) {
		t.Fatal("repeated recent playback failures did not affect offer selection")
	}
	sameMillisecondFailure := playbackFailures
	sameMillisecondFailure.LastPlaybackSuccessAt = now
	if RecommendationOfferEligible(sameMillisecondFailure, false, now) {
		t.Fatal("same-millisecond later failures were incorrectly treated as recovered")
	}
	sameMillisecondRecovery := sameMillisecondFailure
	sameMillisecondRecovery.ConsecutivePlaybackFailures = 0
	if !RecommendationOfferEligible(sameMillisecondRecovery, false, now) {
		t.Fatal("folded same-millisecond recovery count did not restore eligibility")
	}
	locked := base
	locked.Locked = true
	if RecommendationOfferEligible(locked, false, now) || !RecommendationOfferEligible(locked, true, now) {
		t.Fatal("locked eligibility ignored include_locked")
	}
}

func recommendationTestNow() time.Time {
	return time.Date(2026, 8, 13, 12, 0, 0, 0, time.UTC)
}

func recommendationWork(id, genre string) RecommendationWorkFeatures {
	return RecommendationWorkFeatures{
		WorkID: id, MediaType: ContentMovie, Genres: []string{genre},
		Rating: 7.5, Popularity: 0.5, AddedAt: recommendationTestNow().Add(-90 * 24 * time.Hour),
		Active: true,
	}
}

func legacyDiversifyRecommendationsForTest(candidates []scoredRecommendation, limit int, penalty float64) []scoredRecommendation {
	if len(candidates) <= 1 || limit <= 1 {
		return append([]scoredRecommendation(nil), candidates[:min(len(candidates), limit)]...)
	}
	remaining := append([]scoredRecommendation(nil), candidates...)
	selected := make([]scoredRecommendation, 0, min(limit, len(remaining)))
	for len(remaining) > 0 && len(selected) < limit {
		bestIndex := 0
		bestAdjusted := math.Inf(-1)
		for index, candidate := range remaining {
			maxSimilarity := 0.0
			for _, prior := range selected {
				maxSimilarity = math.Max(maxSimilarity, legacyRecommendationSimilarityForTest(candidate.work, prior.work))
			}
			adjusted := candidate.Score - penalty*maxSimilarity
			if adjusted > bestAdjusted || (adjusted == bestAdjusted && candidate.WorkID < remaining[bestIndex].WorkID) {
				bestIndex = index
				bestAdjusted = adjusted
			}
		}
		selected = append(selected, remaining[bestIndex])
		remaining = append(remaining[:bestIndex], remaining[bestIndex+1:]...)
	}
	return selected
}

func legacyRecommendationSimilarityForTest(left, right RecommendationWorkFeatures) float64 {
	leftFeatures := recommendationFeatures(left)
	rightFeatures := recommendationFeatures(right)
	if len(leftFeatures) == 0 || len(rightFeatures) == 0 {
		return 0
	}
	leftSet := make(map[string]float64, len(leftFeatures))
	union := 0.0
	for _, feature := range leftFeatures {
		weight := recommendationSimilarityWeight(feature.Kind)
		leftSet[feature.Key] = weight
		union += weight
	}
	intersection := 0.0
	for _, feature := range rightFeatures {
		weight := recommendationSimilarityWeight(feature.Kind)
		if leftWeight, found := leftSet[feature.Key]; found {
			intersection += math.Min(leftWeight, weight)
		} else {
			union += weight
		}
	}
	if union <= 0 {
		return 0
	}
	return clamp01(intersection / union)
}

func rankedWorkIDs(ranked []scoredRecommendation) []string {
	result := make([]string, len(ranked))
	for index := range ranked {
		result[index] = ranked[index].WorkID
	}
	return result
}

// Rating a watched title "Not my thing" is the viewer's verdict on it. It must
// not keep explaining recommendations, and having watched it must not outweigh
// the dislike in the genre taste.
func TestNotMyThingAfterWatchingNeitherSeedsNorTeachesTaste(t *testing.T) {
	now := recommendationTestNow()
	disliked := recommendationWork("disliked", "Horror")
	liked := recommendationWork("liked", "Comedy")
	similar := recommendationWork("similar", "Horror")
	works := map[string]RecommendationWorkFeatures{disliked.WorkID: disliked, liked.WorkID: liked, similar.WorkID: similar}
	engaged := int64(7_200_000)
	watch := func(id, workID string, at time.Time) RecommendationBehavior {
		return RecommendationBehavior{
			EventID: id, WorkID: workID, EventType: CompletionEvent, OccurredAt: at,
			DurationMS: engaged, EngagedMS: &engaged,
		}
	}
	profile := BuildTasteProfile([]RecommendationBehavior{
		watch("liked", liked.WorkID, now.Add(-72*time.Hour)),
		watch("disliked", disliked.WorkID, now.Add(-48*time.Hour)),
		{EventID: "verdict", WorkID: disliked.WorkID, EventType: NotMyThingEvent, OccurredAt: now.Add(-24 * time.Hour)},
	}, works, now, DefaultRecommendationWeights())
	if weight, seeded := profile.SeedWeights[disliked.WorkID]; seeded {
		t.Fatalf("a disliked title remained a seed with weight %.3f", weight)
	}
	if affinity := profile.featureAffinity("genre:horror", ContentMovie, DefaultRecommendationWeights()); affinity >= 0 {
		t.Fatalf("watching outweighed Not my thing: horror affinity %.3f", affinity)
	}
	ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{similar}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowBecauseYouWatched, Limit: 10})
	for _, item := range ranked {
		if item.ReasonParams["seed_work_id"] == disliked.WorkID {
			t.Fatalf("a recommendation was explained by a disliked title: %#v", item)
		}
	}

	// Changing the verdict to Loved It lets the viewing count again.
	loved := BuildTasteProfile([]RecommendationBehavior{
		watch("disliked", disliked.WorkID, now.Add(-48*time.Hour)),
		{EventID: "verdict", WorkID: disliked.WorkID, EventType: LovedItEvent, OccurredAt: now.Add(-24 * time.Hour)},
	}, works, now, DefaultRecommendationWeights())
	if loved.SeedWeights[disliked.WorkID] <= 0 {
		t.Fatal("a loved title is not a seed")
	}
}
