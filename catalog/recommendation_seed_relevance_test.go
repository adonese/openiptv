package main

import (
	"math"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestBecauseYouWatchedRejectsContextOnlyConnections(t *testing.T) {
	for _, connection := range []string{
		"language", "country", "era", "combined",
		"tag-LANGUAGE:EN", "tag-REGION:US", "tag-SUBTITLE:CC",
		"tag-QUALITY:4K", "tag-SERVICE:NF", "tag-SOURCE:DUB",
	} {
		t.Run(connection, func(t *testing.T) {
			now := recommendationTestNow()
			seed := recommendationWork("seed-crime", "Crime")
			unrelated := recommendationWork("unrelated-romance", "Romance")
			if connection == "language" || connection == "combined" {
				seed.Language, unrelated.Language = "en", "en"
			}
			if connection == "country" || connection == "combined" {
				seed.Country, unrelated.Country = "US", "US"
			}
			if connection == "era" || connection == "combined" {
				seed.Year, unrelated.Year = 2024, 2021
			}
			if tag, found := strings.CutPrefix(connection, "tag-"); found {
				seed.Tags, unrelated.Tags = []string{tag}, []string{strings.ToLower(tag)}
			}
			works := map[string]RecommendationWorkFeatures{seed.WorkID: seed, unrelated.WorkID: unrelated}
			profile := BuildTasteProfile([]RecommendationBehavior{{
				WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
			}}, works, now, DefaultRecommendationWeights())
			ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{unrelated}, works, now,
				DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowBecauseYouWatched, Limit: 10})
			if len(ranked) != 0 {
				t.Fatalf("%s alone produced a because-watched explanation: %#v", connection, ranked)
			}
		})
	}
}

func TestBecauseYouWatchedRetainsContentConnections(t *testing.T) {
	for _, connection := range []string{"genre", "cast", "director", "creator", "franchise", "collection", "tag", "plain-language-keyword"} {
		t.Run(connection, func(t *testing.T) {
			now := recommendationTestNow()
			seed := recommendationWork("seed", "Crime")
			target := recommendationWork("target", "Drama")
			switch connection {
			case "genre":
				target.Genres = []string{"Crime / Drama"}
			case "cast":
				seed.Cast, target.Cast = []string{"Shared Actor"}, []string{"shared actor"}
			case "director":
				seed.Directors, target.Directors = []string{"Shared Director"}, []string{"shared director"}
			case "creator":
				seed.Creators, target.Creators = []string{"Shared Creator"}, []string{"shared creator"}
			case "franchise":
				seed.Franchise, target.Franchise = "Shared Franchise", "shared franchise"
			case "collection":
				seed.Collection, target.Collection = "Shared Collection", "shared collection"
			case "tag":
				seed.Tags, target.Tags = []string{"Space Travel"}, []string{"space travel"}
			case "plain-language-keyword":
				seed.Tags, target.Tags = []string{"Language"}, []string{"language"}
			}
			works := map[string]RecommendationWorkFeatures{seed.WorkID: seed, target.WorkID: target}
			profile := BuildTasteProfile([]RecommendationBehavior{{
				WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
			}}, works, now, DefaultRecommendationWeights())
			ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{target}, works, now,
				DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowBecauseYouWatched, Limit: 10})
			if len(ranked) != 1 || ranked[0].ReasonParams["seed_work_id"] != seed.WorkID {
				t.Fatalf("lost %s content connection: %#v", connection, ranked)
			}
		})
	}
}

func TestBecauseYouWatchedChoosesConnectedSeedBeforeContextSimilarity(t *testing.T) {
	now := recommendationTestNow()
	contextSeed := recommendationWork("context-seed", "Romance")
	contextSeed.Language, contextSeed.Country, contextSeed.Year = "en", "US", 2024
	contextSeed.Tags = []string{"QUALITY:4K", "SERVICE:NF"}
	contentSeed := recommendationWork("content-seed", "Crime")
	target := recommendationWork("target", "Crime")
	target.Language, target.Country, target.Year = "en", "US", 2021
	target.Tags = []string{"QUALITY:4K", "SERVICE:NF"}
	other := target
	other.WorkID = "other-target"
	works := map[string]RecommendationWorkFeatures{
		contextSeed.WorkID: contextSeed, contentSeed.WorkID: contentSeed,
		target.WorkID: target, other.WorkID: other,
	}
	behaviors := []RecommendationBehavior{
		{EventID: "context", WorkID: contextSeed.WorkID, EventType: LovedItEvent, OccurredAt: now},
		{EventID: "content", WorkID: contentSeed.WorkID, EventType: LikedItEvent, OccurredAt: now},
	}
	candidates := []RecommendationWorkFeatures{target, other}
	rank := func() []RankedRecommendation {
		profile := BuildTasteProfile(behaviors, works, now, DefaultRecommendationWeights())
		return RankRecommendationCandidates(profile, candidates, works, now, DefaultRecommendationWeights(),
			RankRecommendationOptions{RowKind: RowBecauseYouWatched, Limit: 10})
	}
	first := rank()
	if len(first) != 2 {
		t.Fatalf("connected titles were lost: %#v", first)
	}
	for _, item := range first {
		if item.ReasonParams["seed_work_id"] != contentSeed.WorkID {
			t.Fatalf("context-only seed masked the real content connection: %#v", item)
		}
		if !hasPositiveContribution(item.Contributions, "language") || !hasPositiveContribution(item.Contributions, "tag") {
			t.Fatalf("ordinary metadata affinity was removed from scoring: %#v", item.Contributions)
		}
	}
	slices.Reverse(behaviors)
	slices.Reverse(candidates)
	if second := rank(); !reflect.DeepEqual(first, second) {
		t.Fatalf("input order changed ranking: first=%#v second=%#v", first, second)
	}
}

func TestContextOnlyMatchesRemainAvailableToDiscoveryRowsAndCannotReachAIAsWatchedPicks(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Crime")
	seed.Language, seed.Country, seed.Year = "en", "US", 2024
	works := map[string]RecommendationWorkFeatures{seed.WorkID: seed}
	offers := make(map[string]snapshotOffer)
	var candidates []RecommendationWorkFeatures
	for _, kind := range []string{ContentMovie, ContentSeries} {
		for _, genre := range []string{"Crime", "Romance"} {
			work := recommendationWork(kind+"-"+genre, genre)
			work.Title, work.MediaType = work.WorkID, kind
			work.Language, work.Country, work.Year = "en", "US", 2021
			works[work.WorkID] = work
			candidates = append(candidates, work)
			offers[work.WorkID] = snapshotOffer{WorkID: work.WorkID, OfferID: "offer-" + work.WorkID}
		}
	}
	profile := BuildTasteProfile([]RecommendationBehavior{{
		WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
	}}, works, now, DefaultRecommendationWeights())
	rows, err := planRecommendationSnapshotRows(t.Context(), RecommendationSnapshotBuildRequest{
		GeneratedAt: now, Weights: DefaultRecommendationWeights(),
		Rows: []RecommendationSnapshotRowSpec{
			{Kind: RowBecauseYouWatched, Limit: 4}, {Kind: RowExplore, Limit: 4},
		},
	}, profile, candidates, works, offers)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 || len(rows[0].Items) != 2 || len(rows[1].Items) != 2 {
		t.Fatalf("context matching consumed discovery slots or starved a media type: %#v", rows)
	}
	for _, item := range rows[0].Items {
		if item.Features.Genres[0] != "Crime" {
			t.Fatalf("unrelated title claimed by personalized row: %#v", item)
		}
	}
	_, allowed := buildAIRecommendationInput(RecommendationRerankRequest{
		Profile: profile, Weights: DefaultRecommendationWeights(), Rows: rows, WorkByID: works,
	}, 100)
	for _, item := range rows[1].Items {
		if item.Features.Genres[0] != "Romance" {
			t.Fatalf("unexpected discovery title: %#v", item)
		}
		if _, found := allowed[RowBecauseYouWatched][item.Ranked.WorkID]; found {
			t.Fatalf("AI could restore an unrelated because-watched pick: %s", item.Ranked.WorkID)
		}
		if _, found := allowed[RowExplore][item.Ranked.WorkID]; !found {
			t.Fatalf("unrelated title lost its valid discovery eligibility: %s", item.Ranked.WorkID)
		}
	}
}

// A shared provider label (AR-SUBS), language, country and decade connect two
// copies, not two stories. Because You Watched ranks a title that shares the
// seed's genres above one that shares only one genre plus those labels.
func TestBecauseYouWatchedComparesSeedsByContentAlone(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Comedy")
	seed.Genres = []string{"Comedy", "Drama"}
	seed.Tags, seed.Language, seed.Country, seed.Year = []string{"SUBTITLE:AR"}, "en", "US", 2022
	labelTwin := recommendationWork("label-twin", "Comedy")
	labelTwin.Genres = []string{"Comedy", "Animation"}
	labelTwin.Tags, labelTwin.Language, labelTwin.Country, labelTwin.Year = []string{"SUBTITLE:AR"}, "en", "US", 2022
	storyMatch := recommendationWork("story-match", "Comedy")
	storyMatch.Genres = []string{"Comedy", "Drama"}
	storyMatch.Language, storyMatch.Country, storyMatch.Year = "fr", "FR", 2010
	works := map[string]RecommendationWorkFeatures{seed.WorkID: seed, labelTwin.WorkID: labelTwin, storyMatch.WorkID: storyMatch}
	profile := BuildTasteProfile([]RecommendationBehavior{{
		WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
	}}, works, now, DefaultRecommendationWeights())
	ranked := RankRecommendationCandidates(profile, []RecommendationWorkFeatures{labelTwin, storyMatch}, works, now,
		DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: RowBecauseYouWatched, Limit: 10})
	if len(ranked) != 2 || ranked[0].WorkID != storyMatch.WorkID {
		t.Fatalf("ranked = %#v, want the story match first", ranked)
	}
	for _, item := range ranked {
		want := 1.0
		if item.WorkID == labelTwin.WorkID {
			want = 1.0 / 3 // comedy shared, of comedy, drama and animation
		}
		found := false
		for _, contribution := range item.Contributions {
			if contribution.Feature == "seed_similarity" {
				found = true
				if math.Abs(contribution.Affinity-want) > 1e-9 {
					t.Fatalf("%s seed similarity = %v, want %v", item.WorkID, contribution.Affinity, want)
				}
			}
		}
		if !found {
			t.Fatalf("%s has no seed similarity: %#v", item.WorkID, item.Contributions)
		}
	}
}
