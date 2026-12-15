package main

import (
	"context"
	"fmt"
	"math/rand"
	"reflect"
	"testing"
	"time"
)

// randomRecommendationCatalog builds a catalog with the shapes production
// data has: composite and shared genres, namespaced provider tags, cast
// overlaps, missing ratings and dates, duplicate ids, hidden and locked works.
func randomRecommendationCatalog(random *rand.Rand, size int, now time.Time) []RecommendationWorkFeatures {
	genres := []string{"Drama", "Comedy", "Crime / Drama", "Action", "Thriller", "Science Fiction",
		"Family", "Animation", "Documentary", "Romance", "Horror", "Mystery", "War & Politics"}
	tags := []string{"heist", "space", "small town", "revenge", "coming of age", "language:ar",
		"quality:4k", "subtitle:en", "service:netflix", "region:tr", "based on novel"}
	pick := func(values []string, count int) []string {
		result := make([]string, 0, count)
		for range count {
			result = append(result, values[random.Intn(len(values))])
		}
		return result
	}
	works := make([]RecommendationWorkFeatures, 0, size)
	for index := range size {
		work := RecommendationWorkFeatures{
			WorkID:     fmt.Sprintf("work-%04d", index),
			Title:      fmt.Sprintf("Title %d", index),
			MediaType:  []string{ContentMovie, ContentSeries}[random.Intn(2)],
			Genres:     pick(genres, random.Intn(4)),
			Tags:       pick(tags, random.Intn(4)),
			Cast:       pick([]string{"Amina", "Basil", "Chen", "Dalia", "Emre", "Fatima", "Goran"}, random.Intn(4)),
			Directors:  pick([]string{"Director A", "Director B", "Director C"}, random.Intn(2)),
			Creators:   pick([]string{"Creator A", "Creator B"}, random.Intn(2)),
			Language:   []string{"", "en", "ar", "tr", "ko"}[random.Intn(5)],
			Country:    []string{"", "US", "EG", "TR", "KR"}[random.Intn(5)],
			Year:       []int{0, 1994, 2012, 2019, now.Year() - 3, now.Year() - 1, now.Year()}[random.Intn(7)],
			Rating:     []float64{0, 4.5, 5, 6.2, 7, 7.5, 8.1, 9.3}[random.Intn(8)],
			Popularity: []float64{0, 0.1, 0.35, 0.4, 0.65, 0.8, 1}[random.Intn(7)],
			Active:     random.Intn(20) != 0,
			Hidden:     random.Intn(25) == 0,
			Locked:     random.Intn(10) == 0,
			Editorial:  random.Intn(15) == 0,
		}
		if random.Intn(5) == 0 {
			work.Franchise = []string{"Galaxy Saga", "Night Files"}[random.Intn(2)]
		}
		if random.Intn(6) == 0 {
			work.Collection = []string{"Collection One", "Collection Two"}[random.Intn(2)]
		}
		if random.Intn(3) != 0 {
			work.AddedAt = now.Add(-time.Duration(random.Intn(400*24)) * time.Hour)
		}
		works = append(works, work)
		if random.Intn(30) == 0 {
			duplicate := work
			duplicate.Rating = 9.9
			works = append(works, duplicate)
		}
	}
	return works
}

func randomRecommendationBehaviors(random *rand.Rand, works []RecommendationWorkFeatures, now time.Time) []RecommendationBehavior {
	types := []RecommendationEventType{
		QualifiedPlay, CompletionEvent, ProgressEvent, FavoriteEvent, MoreLikeThisEvent, LovedItEvent,
		LikedItEvent, NotMyThingEvent, NotInterestedEvent, DetailsOpen, SearchSelection, QuickExitEvent,
		AlreadyWatchedEvent, UndoFeedbackEvent, ClearRatingEvent,
	}
	count := random.Intn(60)
	behaviors := make([]RecommendationBehavior, 0, count)
	for index := range count {
		engaged := int64(random.Intn(6_000_000))
		behaviors = append(behaviors, RecommendationBehavior{
			EventID:    fmt.Sprintf("event-%03d", index),
			WorkID:     works[random.Intn(len(works))].WorkID,
			EventType:  types[random.Intn(len(types))],
			OccurredAt: now.Add(-time.Duration(random.Intn(200*24)) * time.Hour),
			PositionMS: int64(random.Intn(6_000_000)), DurationMS: 6_000_000, EngagedMS: &engaged,
			RepeatWatch: random.Intn(8) == 0,
		})
	}
	return behaviors
}

// The engine must return exactly what scoring and diversifying every
// candidate would: same works, order, scores, reasons and contributions.
func TestRankEngineMatchesExhaustiveRanker(t *testing.T) {
	now := recommendationTestNow()
	rows := []RecommendationRowKind{
		RowBecauseYouWatched, RowYourGenres, RowNewForYou, RowHiddenGems, RowExplore, RowDiversePopular,
	}
	nonEmpty := map[RecommendationRowKind]int{}
	defer func() { t.Logf("non-empty results per row over 120 trials: %v", nonEmpty) }()
	for trial := range 120 {
		random := rand.New(rand.NewSource(int64(trial)))
		catalog := randomRecommendationCatalog(random, 40+random.Intn(400), now)
		workByID := make(map[string]RecommendationWorkFeatures, len(catalog))
		for _, work := range catalog {
			if _, found := workByID[work.WorkID]; !found {
				workByID[work.WorkID] = work
			}
		}
		profile := BuildTasteProfile(randomRecommendationBehaviors(random, catalog, now), workByID, now, DefaultRecommendationWeights())
		profile.RecentRecommendations = map[string]int{}
		for range random.Intn(20) {
			profile.RecentRecommendations[catalog[random.Intn(len(catalog))].WorkID] = 1 + random.Intn(6)
		}
		weights := DefaultRecommendationWeights()
		switch trial % 5 {
		case 1:
			weights.DiversityPenalty = 0
		case 2:
			weights.DiversityPenalty = 4
		case 3:
			weights.DiversityPenalty = -0.5
		}
		for _, row := range rows {
			options := RankRecommendationOptions{
				RowKind: row, Limit: 1 + random.Intn(100), IncludeLocked: random.Intn(2) == 0,
				AlgorithmSalt: fmt.Sprintf("salt-%d", trial),
			}
			want, err := oracleRankRecommendationCandidates(
				context.Background(), profile, catalog, workByID, now, weights, options, newRecommendationFeatureCache(), nil,
			)
			if err != nil {
				t.Fatal(err)
			}
			got, err := rankRecommendationCandidatesContext(
				context.Background(), profile, catalog, workByID, now, weights, options, newRecommendationFeatureCache(), nil,
			)
			if err != nil {
				t.Fatal(err)
			}
			if len(want) > 0 {
				nonEmpty[row]++
			}
			if !reflect.DeepEqual(got, want) {
				t.Fatalf("trial %d row %s limit %d: engine differs from exhaustive ranking\n got=%v\nwant=%v",
					trial, row, options.Limit, rankedIDs(got), rankedIDs(want))
			}
		}
	}
}

func rankedIDs(ranked []RankedRecommendation) []string {
	ids := make([]string, len(ranked))
	for index, item := range ranked {
		ids[index] = fmt.Sprintf("%s(%.4f)", item.WorkID, item.Score)
	}
	return ids
}

// At catalog scale the engine diversifies among the best-scoring playable
// candidates. Candidates it finds unplayable are replaced by the next best,
// so the result equals scoring every playable candidate, keeping the best
// recommendationRankShortlist, and diversifying those.
func TestRankEngineShortlistsTheBestPlayableCandidates(t *testing.T) {
	for _, sizes := range []struct{ shortlist, limit int }{{recommendationRankShortlist, 100}, {40, 25}} {
		t.Run(fmt.Sprintf("shortlist-%d", sizes.shortlist), func(t *testing.T) {
			defaultShortlist := recommendationRankShortlist
			recommendationRankShortlist, oracleShortlist = sizes.shortlist, sizes.shortlist
			defer func() { recommendationRankShortlist, oracleShortlist = defaultShortlist, 0 }()
			testRankEngineShortlist(t, sizes.limit)
		})
	}
}

func testRankEngineShortlist(t *testing.T, limit int) {
	now := recommendationTestNow()
	rows := []RecommendationRowKind{
		RowBecauseYouWatched, RowYourGenres, RowNewForYou, RowHiddenGems, RowExplore, RowDiversePopular,
	}
	for trial := range 4 {
		random := rand.New(rand.NewSource(int64(1000 + trial)))
		catalog := randomRecommendationCatalog(random, 3000, now)
		workByID := make(map[string]RecommendationWorkFeatures, len(catalog))
		for _, work := range catalog {
			if _, found := workByID[work.WorkID]; !found {
				workByID[work.WorkID] = work
			}
		}
		profile := BuildTasteProfile(randomRecommendationBehaviors(random, catalog, now), workByID, now, DefaultRecommendationWeights())
		unplayable := make(map[string]bool)
		playable := make([]RecommendationWorkFeatures, 0, len(catalog))
		for _, work := range catalog {
			if _, decided := unplayable[work.WorkID]; !decided {
				unplayable[work.WorkID] = random.Intn(4) == 0
			}
			if !unplayable[work.WorkID] {
				playable = append(playable, work)
			}
		}
		for _, row := range rows {
			options := RankRecommendationOptions{
				RowKind: row, Limit: limit, IncludeLocked: true, AlgorithmSalt: fmt.Sprintf("shortlist-%d", trial),
			}
			want, err := oracleRankRecommendationCandidates(
				context.Background(), profile, playable, workByID, now, DefaultRecommendationWeights(), options,
				newRecommendationFeatureCache(), nil,
			)
			if err != nil {
				t.Fatal(err)
			}
			featureCache := newRecommendationFeatureCache()
			compiled, pool, err := compileRecommendationCandidates(context.Background(), profile, catalog, true, featureCache, nil)
			if err != nil {
				t.Fatal(err)
			}
			session := newRecommendationRankSession(newRecommendationCatalogView(compiled), profile, now, DefaultRecommendationWeights(), nil)
			session.seedSource = func(workID string) (RecommendationWorkFeatures, bool) {
				work, found := workByID[workID]
				return work, found
			}
			session.seedSignature = func(work RecommendationWorkFeatures) recommendationFeatureSignature {
				return featureCache.seed(work, nil)
			}
			checked := 0
			session.prepare = func(_ context.Context, indexes []int32) ([]bool, error) {
				checked += len(indexes)
				result := make([]bool, len(indexes))
				for position, index := range indexes {
					result[position] = !unplayable[compiled.works[index].workID]
				}
				return result, nil
			}
			got, err := session.rank(context.Background(), pool, options)
			if err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(got, want) {
				t.Fatalf("trial %d row %s: engine differs from the shortlisted exhaustive ranking\n got=%v\nwant=%v",
					trial, row, rankedIDs(got), rankedIDs(want))
			}
			if checked > len(pool)/2+recommendationRankShortlist {
				t.Fatalf("trial %d row %s checked playability of %d of %d works; only the shortlist needs it",
					trial, row, checked, len(pool))
			}
		}
	}
}
