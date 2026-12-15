package main

import (
	"fmt"
	"reflect"
	"testing"
	"time"
)

// An account that finishes hundreds of comedy episodes and a few action
// movies, as production's main account does (about 24 times more episode
// signal than movie signal there; 100 times here).
func episodeHeavyTasteFixture(now time.Time) ([]RecommendationBehavior, map[string]RecommendationWorkFeatures) {
	sitcom := recommendationWork("sitcom", "Comedy")
	sitcom.MediaType = ContentSeries
	actionSeed := recommendationWork("action-seed", "Action")
	works := map[string]RecommendationWorkFeatures{sitcom.WorkID: sitcom, actionSeed.WorkID: actionSeed}
	behaviors := make([]RecommendationBehavior, 0, 606)
	for episode := range 600 {
		behaviors = append(behaviors, RecommendationBehavior{
			EventID: fmt.Sprintf("episode-%03d", episode), WorkID: sitcom.WorkID,
			EventType: CompletionEvent, OccurredAt: now.Add(-time.Duration(episode) * time.Hour),
		})
	}
	for viewing := range 6 {
		behaviors = append(behaviors, RecommendationBehavior{
			EventID: fmt.Sprintf("movie-%d", viewing), WorkID: actionSeed.WorkID,
			EventType: CompletionEvent, OccurredAt: now.Add(-time.Duration(viewing+1) * 24 * time.Hour),
		})
	}
	return behaviors, works
}

func withoutTypedTaste(profile TasteProfile) TasteProfile {
	profile.byType = nil
	return profile
}

func TestMovieTasteIsJudgedAgainstMovieHistoryInEpisodeHeavyAccount(t *testing.T) {
	now := recommendationTestNow()
	weights := DefaultRecommendationWeights()
	behaviors, works := episodeHeavyTasteFixture(now)
	actionMovie := recommendationWork("action-movie", "Action")
	comedyMovie := recommendationWork("comedy-movie", "Comedy")
	for _, work := range []RecommendationWorkFeatures{actionMovie, comedyMovie} {
		works[work.WorkID] = work
	}
	movies := []RecommendationWorkFeatures{actionMovie, comedyMovie}
	profile := BuildTasteProfile(behaviors, works, now, weights)
	rank := func(profile TasteProfile, row RecommendationRowKind) []RankedRecommendation {
		return RankRecommendationCandidates(profile, movies, works, now, weights,
			RankRecommendationOptions{RowKind: row, Limit: 10})
	}

	seedOf := func(ranked []RankedRecommendation, workID string) (string, bool) {
		for _, item := range ranked {
			if item.WorkID == workID {
				return item.ReasonParams["seed_work_id"], true
			}
		}
		return "", false
	}
	// Judged against the whole history, the action movie connected to the
	// watched action movie falls below the warm-affinity gate.
	if _, found := seedOf(rank(withoutTypedTaste(profile), RowBecauseYouWatched), actionMovie.WorkID); found {
		t.Fatal("whole-history baseline unexpectedly kept the action movie")
	}
	byw := rank(profile, RowBecauseYouWatched)
	if seed, found := seedOf(byw, actionMovie.WorkID); !found || seed != "action-seed" {
		t.Fatalf("because-watched movies = %#v, want the action movie from its action seed", byw)
	}
	if seed, found := seedOf(byw, comedyMovie.WorkID); !found || seed != "sitcom" {
		t.Fatalf("because-watched movies = %#v, want the comedy movie still explained by the series", byw)
	}
	genres := rank(profile, RowYourGenres)
	if len(genres) != 2 || genres[0].WorkID != actionMovie.WorkID {
		t.Fatalf("your-genres movies = %#v, want movie taste to lead", genres)
	}
}

func TestSeriesRankingIgnoresTheFewMoviesOfAnEpisodeHeavyAccount(t *testing.T) {
	now := recommendationTestNow()
	weights := DefaultRecommendationWeights()
	behaviors, works := episodeHeavyTasteFixture(now)
	var series []RecommendationWorkFeatures
	for _, genre := range []string{"Comedy", "Comedy / Crime", "Crime", "Drama"} {
		work := recommendationWork("series-"+genre, genre)
		work.MediaType = ContentSeries
		works[work.WorkID] = work
		series = append(series, work)
	}
	profile := BuildTasteProfile(behaviors, works, now, weights)
	// An action series owed its Your Genres slot only to the movies; series are
	// now judged by the series this account watches.
	actionSeries := recommendationWork("series-action", "Action")
	actionSeries.MediaType = ContentSeries
	works[actionSeries.WorkID] = actionSeries
	genreSlot := func(profile TasteProfile) bool {
		return len(RankRecommendationCandidates(profile, []RecommendationWorkFeatures{actionSeries}, works, now, weights,
			RankRecommendationOptions{RowKind: RowYourGenres, Limit: 10})) == 1
	}
	if !genreSlot(withoutTypedTaste(profile)) || genreSlot(profile) {
		t.Fatal("movie-only taste should no longer earn an action series a Your Genres slot")
	}
	for _, row := range []RecommendationRowKind{RowBecauseYouWatched, RowYourGenres, RowNewForYou, RowExplore} {
		options := RankRecommendationOptions{RowKind: row, Limit: 10}
		typed := RankRecommendationCandidates(profile, series, works, now, weights, options)
		whole := RankRecommendationCandidates(withoutTypedTaste(profile), series, works, now, weights, options)
		if len(typed) != len(whole) {
			t.Fatalf("%s: typed taste changed series eligibility: typed=%#v whole=%#v", row, typed, whole)
		}
		for index := range typed {
			if typed[index].WorkID != whole[index].WorkID || typed[index].ReasonCode != whole[index].ReasonCode {
				t.Fatalf("%s: typed taste reordered series: typed=%#v whole=%#v", row, typed, whole)
			}
		}
	}
}

func TestSingleTypeOrSparseTypeHistoryKeepsWholeHistoryTaste(t *testing.T) {
	now := recommendationTestNow()
	weights := DefaultRecommendationWeights()
	sitcom := recommendationWork("sitcom", "Comedy")
	sitcom.MediaType = ContentSeries
	comedySeries := recommendationWork("comedy-series", "Comedy")
	comedySeries.MediaType = ContentSeries
	comedyMovie := recommendationWork("comedy-movie", "Comedy")
	peeked := recommendationWork("peeked-movie", "Western")
	works := map[string]RecommendationWorkFeatures{
		sitcom.WorkID: sitcom, comedySeries.WorkID: comedySeries,
		comedyMovie.WorkID: comedyMovie, peeked.WorkID: peeked,
	}
	behaviors := []RecommendationBehavior{
		{EventID: "episode-1", WorkID: sitcom.WorkID, EventType: CompletionEvent, OccurredAt: now.Add(-time.Hour)},
		{EventID: "episode-2", WorkID: sitcom.WorkID, EventType: CompletionEvent, OccurredAt: now.Add(-2 * time.Hour)},
	}
	candidates := []RecommendationWorkFeatures{comedySeries, comedyMovie}
	for _, row := range []RecommendationRowKind{RowBecauseYouWatched, RowYourGenres, RowExplore} {
		options := RankRecommendationOptions{RowKind: row, Limit: 10}
		profile := BuildTasteProfile(behaviors, works, now, weights)
		typed := RankRecommendationCandidates(profile, candidates, works, now, weights, options)
		whole := RankRecommendationCandidates(withoutTypedTaste(profile), candidates, works, now, weights, options)
		if !reflect.DeepEqual(typed, whole) {
			t.Fatalf("%s: one-type history changed scores: typed=%#v whole=%#v", row, typed, whole)
		}
	}
	// A single Details peek is too little movie history to replace the
	// series taste that still makes a comedy movie a sensible pick.
	sparse := append(behaviors, RecommendationBehavior{
		EventID: "peek", WorkID: peeked.WorkID, EventType: DetailsOpen, OccurredAt: now,
	})
	profile := BuildTasteProfile(sparse, works, now, weights)
	ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{comedyMovie}, works, now, weights,
		RankRecommendationOptions{RowKind: RowYourGenres, Limit: 10})
	if len(ranked) != 1 {
		t.Fatalf("sparse movie history starved movie genre picks: %#v", ranked)
	}
}
