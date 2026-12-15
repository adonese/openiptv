package main

import (
	"fmt"
	"slices"
	"testing"
)

func TestRankExploreMissingPopularityIsNeutral(t *testing.T) {
	weights := RecommendationWeights{Novelty: 1}
	var candidates []RecommendationWorkFeatures
	for id, popularity := range map[string]float64{"unknown": 0, "little-known": 0.1, "middle": 0.5, "popular": 0.9} {
		work := recommendationWork(id, "Drama")
		work.Popularity = popularity
		candidates = append(candidates, work)
	}
	ranked := RankRecommendationCandidates(TasteProfile{}, candidates, nil, recommendationTestNow(), weights,
		RankRecommendationOptions{RowKind: RowExplore, Limit: 4})
	if len(ranked) != 4 || ranked[0].WorkID != "little-known" || ranked[1].Score != ranked[2].Score || ranked[3].WorkID != "popular" {
		t.Fatalf("missing popularity should tie with the midpoint: %v", rankedIDs(ranked))
	}
}

func TestRankExploreShrinksProviderRating(t *testing.T) {
	provider := recommendationWork("provider-ten", "Drama")
	provider.Rating, provider.Popularity = 10, 0
	backed := recommendationWork("backed-seven", "Drama")
	backed.Rating = 7
	ranked := RankRecommendationCandidates(TasteProfile{}, []RecommendationWorkFeatures{provider, backed}, nil,
		recommendationTestNow(), RecommendationWeights{Quality: 1}, RankRecommendationOptions{RowKind: RowExplore, Limit: 2})
	if len(ranked) != 2 || ranked[0].WorkID != backed.WorkID || ranked[1].Score <= 0.5 {
		t.Fatalf("expected a backed seven to beat a discounted provider ten: %v", rankedIDs(ranked))
	}
}

func TestRankExploreFavorsUnfamiliarGenres(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Comedy / Drama")
	works := map[string]RecommendationWorkFeatures{seed.WorkID: seed}
	weights := DefaultRecommendationWeights()
	profile := BuildTasteProfile([]RecommendationBehavior{{WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now}}, works, now, weights)
	familiar := recommendationWork("familiar", "Comedy / Drama")
	outside := recommendationWork("outside", "Western")
	ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{familiar, outside}, works, now, weights,
		RankRecommendationOptions{RowKind: RowExplore, Limit: 2})
	if len(ranked) != 2 || ranked[0].WorkID != outside.WorkID {
		t.Fatalf("equally credible titles should favor an unfamiliar genre: %v", rankedIDs(ranked))
	}
}

func TestRankYourGenresRotatesPositiveGenres(t *testing.T) {
	for _, mediaType := range []string{ContentMovie, ContentSeries} {
		t.Run(mediaType, func(t *testing.T) {
			now := recommendationTestNow()
			works := map[string]RecommendationWorkFeatures{}
			var behaviors []RecommendationBehavior
			var candidates []RecommendationWorkFeatures
			for _, group := range []struct {
				genre, label     string
				viewings, titles int
			}{
				{"Comedy", "Comedy", 20, 20},
				{"Crime", "Crime", 4, 4},
				{"Mystery", "Comedy / Mystery", 2, 4},
			} {
				seed := recommendationWork("seed-"+group.genre, group.genre)
				seed.MediaType = mediaType
				works[seed.WorkID] = seed
				for range group.viewings {
					behaviors = append(behaviors, RecommendationBehavior{WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now})
				}
				for i := range group.titles {
					work := recommendationWork(fmt.Sprintf("%s-%d", group.genre, i), group.label)
					work.MediaType = mediaType
					works[work.WorkID] = work
					candidates = append(candidates, work)
				}
			}
			profile := BuildTasteProfile(behaviors, works, now, DefaultRecommendationWeights())
			ranked := RankRecommendationCandidates(profile, candidates, works, now, DefaultRecommendationWeights(),
				RankRecommendationOptions{RowKind: RowYourGenres, Limit: 20})
			if len(ranked) != 20 {
				t.Fatalf("returned %d titles, want 20", len(ranked))
			}
			counts := map[string]int{}
			for _, item := range ranked[:12] {
				genre := item.ReasonParams["genre"]
				counts[genre]++
				if !slices.ContainsFunc(recommendationFeatures(works[item.WorkID]), func(f normalizedFeature) bool {
					return f.Kind == "genre" && f.Value == genre
				}) {
					t.Fatalf("%s does not have its explanation genre %q", item.WorkID, genre)
				}
			}
			// All four mystery titles can also earn a comedy slot.
			if len(counts) != 3 || counts["comedy"] > 5 || counts["crime"] != 4 || counts["mystery"] < 3 {
				t.Fatalf("first screen explanations = %v, want the three positive genres in rotation", counts)
			}
		})
	}
}

func TestRankAroundTheWorldLeadsWithKnownOrigins(t *testing.T) {
	var works []RecommendationWorkFeatures
	for _, item := range []struct {
		id, country string
		rating      float64
	}{
		{"region-only", "", 10},
		{"us-best", "United States", 9.5}, {"us-next", "US", 9},
		{"fr-best", "France", 8}, {"fr-next", "FR", 7},
		{"kr", "KR", 6}, {"ineligible", "EG", 4},
	} {
		work := recommendationWork(item.id, "Drama")
		work.Country, work.Rating, work.Popularity = item.country, item.rating, 0
		if item.id == "region-only" {
			work.Tags = []string{"REGION:MX"}
		}
		works = append(works, work)
	}
	// Exercise the compact production index, including a freshly resolved origin.
	catalog := newRecommendationCatalog(len(works))
	var pool []int32
	var updated RecommendationWorkFeatures
	for _, work := range works {
		if work.WorkID == "kr" {
			updated = work
			work.Country = ""
		}
		pool = append(pool, catalog.add(work, recommendationFeatures(work), nil))
	}
	view := newRecommendationCatalogView(catalog)
	view.replace(catalog.byID[updated.WorkID], updated)
	weights := RecommendationWeights{Quality: 1, DiversityPenalty: 1}
	session := newRecommendationRankSession(view, TasteProfile{}, recommendationTestNow(), weights, nil)
	for _, limit := range []int{1, 6} {
		options := RankRecommendationOptions{RowKind: RowDiversePopular, Limit: limit}
		indexed, err := session.rank(t.Context(), pool, options)
		if err != nil {
			t.Fatal(err)
		}
		direct := RankRecommendationCandidates(TasteProfile{}, works, nil, recommendationTestNow(), weights, options)
		for _, ranked := range [][]RankedRecommendation{indexed, direct} {
			var ids []string
			for _, item := range ranked {
				ids = append(ids, item.WorkID)
			}
			want := []string{"us-best", "fr-best", "kr", "region-only", "us-next", "fr-next"}
			if !slices.Equal(ids, want[:limit]) {
				t.Errorf("limit %d: got %v, want %v", limit, ids, want[:limit])
			}
		}
	}
}
