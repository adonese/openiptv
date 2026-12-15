package main

import (
	"fmt"
	"testing"
	"time"
)

func TestFeedImmediatelyExcludesCompletedPlaybackWithoutSnapshotRebuild(t *testing.T) {
	for _, account := range []bool{false, true} {
		t.Run(map[bool]string{false: "household", true: "account"}[account], func(t *testing.T) {
			store, movie, series, episodes := newFeedFixture(t)
			snapshot := publishFixtureRecommendationSnapshot(t, store, movie.ID, series.ID)
			options := feedOptions{ProfileID: defaultProfileID, Limit: 30}
			if account {
				scope, err := store.EnsureAccountScope(t.Context(), "viewer")
				if err != nil {
					t.Fatal(err)
				}
				options.ProfileID, options.AccountScope = scope.StorageProfileID, &scope
			}
			read := func(options feedOptions) int {
				t.Helper()
				sections, err := buildMaterializedRecommendationFeed(t.Context(), store.db, options, nil, snapshot)
				if err != nil {
					t.Fatal(err)
				}
				count := 0
				for _, section := range sections {
					if section.Semantic == nil {
						count += len(section.Items)
					}
				}
				return count
			}
			if got := read(options); got != 2 {
				t.Fatalf("initial recommendations = %d", got)
			}
			for index, id := range []string{movie.ID, episodes[0].ID} {
				request := ProgressMutationRequest{
					PositionMS: 6_000_000, DurationMS: 6_000_000, Completed: true,
					PlayedAt: time.Now().UTC(), EventID: "completed-" + id,
				}
				var err error
				if account {
					_, _, err = store.AccountPutProgress(t.Context(), *options.AccountScope, id, request)
				} else {
					_, _, err = store.PutProgress(t.Context(), id, request)
				}
				if err != nil {
					t.Fatal(err)
				}
				if got := read(options); got != 1-index {
					t.Fatalf("recommendations after completion = %d, want %d", got, 1-index)
				}
			}
			other, err := store.EnsureAccountScope(t.Context(), "other-viewer")
			if err != nil {
				t.Fatal(err)
			}
			if got := read(feedOptions{ProfileID: other.StorageProfileID, AccountScope: &other, Limit: 30}); got != 2 {
				t.Fatalf("another account lost its recommendations: %d", got)
			}
		})
	}
}

func TestFeedExcludesSeriesAfterAnEpisodeCompletionEvent(t *testing.T) {
	for _, account := range []bool{false, true} {
		t.Run(map[bool]string{false: "household", true: "account"}[account], func(t *testing.T) {
			store, movie, series, episodes := newFeedFixture(t)
			snapshot := publishFixtureRecommendationSnapshot(t, store, movie.ID, series.ID)
			options := feedOptions{ProfileID: defaultProfileID, Limit: 30}
			if account {
				scope, err := store.EnsureAccountScope(t.Context(), "episode-viewer")
				if err != nil {
					t.Fatal(err)
				}
				options.ProfileID, options.AccountScope = scope.StorageProfileID, &scope
			}
			served := func() []string {
				t.Helper()
				sections, err := buildMaterializedRecommendationFeed(t.Context(), store.db, options, nil, snapshot)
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
			if got := served(); len(got) != 2 {
				t.Fatalf("initial recommendations = %v", got)
			}
			// Only the watch event arrived: no playback progress names the
			// series, and the event carries the episode id alone.
			duration := int64(2_400_000)
			event := interactionEvent("episode-completion", InteractionCompletion, episodes[0].ID, time.Now().UTC().Add(-time.Minute))
			event.PositionMS, event.DurationMS = &duration, &duration
			var err error
			if account {
				event.ProfileID = ""
				_, err = store.AccountRecordInteractionBatch(t.Context(), *options.AccountScope, InteractionBatchRequest{
					Events: []InteractionEvent{event},
				})
			} else {
				_, err = store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
					ProfileID: defaultProfileID, Events: []InteractionEvent{event},
				})
			}
			if err != nil {
				t.Fatal(err)
			}
			if got := served(); len(got) != 1 || got[0] != movie.ID {
				t.Fatalf("recommendations after a completed episode = %v, want only %s", got, movie.ID)
			}
		})
	}
}

func TestSnapshotDiscoveryRowsDoNotStarveBehindEarlierRows(t *testing.T) {
	works := make(map[string]RecommendationWorkFeatures)
	offers := make(map[string]snapshotOffer)
	var candidates []RecommendationWorkFeatures
	for i := 0; i < 320; i++ {
		id := fmt.Sprintf("candidate-%03d", i)
		work := recommendationWork(id, "Drama")
		work.Title = id
		work.Year = 2026
		candidates = append(candidates, work)
		works[id] = work
		offers[id] = snapshotOffer{}
	}
	rows, err := planRecommendationSnapshotRows(t.Context(), RecommendationSnapshotBuildRequest{
		GeneratedAt: recommendationTestNow(), Rows: []RecommendationSnapshotRowSpec{
			{Kind: RowDiversePopular, Limit: 100},
			{Kind: RowExplore, Limit: 100},
			{Kind: RowNewForYou, Limit: 100},
		},
	}, TasteProfile{}, candidates, works, offers)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 3 {
		t.Fatalf("discovery shelves starved: %d rows", len(rows))
	}
	seen := make(map[string]bool)
	for _, row := range rows {
		if len(row.Items) != 100 {
			t.Fatalf("%s has %d items, want 100", row.Spec.Kind, len(row.Items))
		}
		for _, item := range row.Items {
			if seen[item.Ranked.WorkID] {
				t.Fatal("work repeated across shelves")
			}
			seen[item.Ranked.WorkID] = true
		}
	}
}

func TestPreviouslyRecommendedWorksGiveWayToEquallyRelevantAlternatives(t *testing.T) {
	first, second := recommendationWork("one", "Drama"), recommendationWork("two", "Drama")
	options := RankRecommendationOptions{RowKind: RowExplore, Limit: 2, AlgorithmSalt: "rotation"}
	rank := func(profile TasteProfile) []RankedRecommendation {
		return RankRecommendationCandidates(profile, []RecommendationWorkFeatures{first, second}, nil,
			recommendationTestNow(), DefaultRecommendationWeights(), options)
	}
	original := rank(TasteProfile{})
	repeated := original[0].WorkID
	rotated := rank(TasteProfile{RecentRecommendations: map[string]int{repeated: 5}})
	if len(rotated) != 2 || rotated[0].WorkID == repeated {
		t.Fatalf("stale pick did not give way: %#v", rotated)
	}
}

func TestSharedSnapshotKeepsMoviesVisibleWithStrongerSeriesTaste(t *testing.T) {
	for _, movieCount := range []int{100, 20} {
		t.Run(fmt.Sprintf("movies-%d", movieCount), func(t *testing.T) {
			seed := recommendationWork("seed", "Comedy")
			seed.MediaType, seed.Cast = ContentSeries, []string{"seed performer"}
			works := map[string]RecommendationWorkFeatures{seed.WorkID: seed}
			offers := make(map[string]snapshotOffer)
			var candidates []RecommendationWorkFeatures
			for _, kind := range []string{ContentSeries, ContentMovie} {
				count := 200
				if kind == ContentMovie {
					count = movieCount
				}
				for i := 0; i < count; i++ {
					id := fmt.Sprintf("%s-%03d", kind, i)
					work := recommendationWork(id, "Comedy")
					work.Title, work.MediaType, work.Year = id, kind, 2026
					if kind == ContentSeries {
						work.Cast = seed.Cast
					}
					candidates = append(candidates, work)
					works[id], offers[id] = work, snapshotOffer{}
				}
			}
			profile := BuildTasteProfile([]RecommendationBehavior{{WorkID: seed.WorkID, EventType: FavoriteEvent,
				OccurredAt: recommendationTestNow()}}, works, recommendationTestNow(), DefaultRecommendationWeights())
			rows, err := planRecommendationSnapshotRows(t.Context(), RecommendationSnapshotBuildRequest{
				GeneratedAt: recommendationTestNow(), Rows: []RecommendationSnapshotRowSpec{{Kind: RowYourGenres, Limit: 100}},
			}, profile, candidates, works, offers)
			if err != nil {
				t.Fatal(err)
			}
			if len(rows) != 1 || len(rows[0].Items) != 100 {
				t.Fatalf("shared shelf did not fill: %#v", rows)
			}
			movies := 0
			for _, item := range rows[0].Items {
				if item.Features.MediaType == ContentMovie {
					movies++
				}
			}
			if movies != min(movieCount, 50) {
				t.Fatalf("movie view has %d picks, want %d", movies, min(movieCount, 50))
			}
		})
	}
}

func TestRecommendationEditionSignatureHandlesCompositeEditionMarkers(t *testing.T) {
	work := RecommendationWorkFeatures{MediaType: ContentSeries, Title: "Example (2026)", Year: 2026}
	want := recommendationEditionSignature(work)
	// A section label written in capitals is a provider label even when the
	// vocabulary tables do not know it (provider-title-v5).
	for _, title := range []string{
		"AR-AS-D - Example (2026)", "AR-AS-S - Example (2026)", "4K-IN - Example (2026)", "ACT-S - Example (2026)",
	} {
		work.Title = title
		if got := recommendationEditionSignature(work); got != want {
			t.Fatalf("edition was not recognized: %q", title)
		}
	}
	for _, title := range []string{"Act-S - Example (2026)", "S - Example (2026)"} {
		work.Title = title
		if recommendationEditionSignature(work) == want {
			t.Fatalf("ambiguous title was collapsed: %q", title)
		}
	}
}

func TestRecommendationModelUpgradeRebuildsWithinPublishedDay(t *testing.T) {
	fixture := newRecommendationPipelineFixture(t, "model-upgrade.db", 2, 5)
	fixture.pipeline.modelVersion = recommendationPipelineModelVersion + "~previous"
	if _, _, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	previous, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	fixture.pipeline.modelVersion = recommendationPipelineModelVersion
	if _, inserted, err := fixture.pipeline.EnqueueCurrentCatalog(t.Context()); err != nil || !inserted {
		t.Fatalf("model upgrade not enqueued: inserted=%v err=%v", inserted, err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, fixture.pipeline)
	current, err := fixture.store.LoadActiveRecommendationSnapshot(t.Context(), defaultProfileID, *fixture.now)
	if err != nil || current.SnapshotID == previous.SnapshotID || current.ModelVersion != recommendationPipelineModelVersion {
		t.Fatalf("model upgrade was not published: version=%s err=%v", current.ModelVersion, err)
	}
}

func TestWatchedProviderEditionIsExcludedFromNextSnapshot(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("watched", "EN - Example (2024) (US)", "Drama", 2024, 8, fixture.now),
		snapshotMovie("edition", "4K - Example (2024)", "Drama", 2024, 9, fixture.now),
		snapshotMovie("remake", "Example (1990)", "Drama", 1990, 8, fixture.now),
	})
	for _, id := range []string{"watched", "edition", "remake"} {
		fixture.index(t, id, CatalogOfferingIndexInput{})
	}
	_, _, err := fixture.store.PutProgress(t.Context(), stableMediaID(defaultProviderID, ContentMovie, "watched"), ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 100_000, Completed: true,
		PlayedAt: fixture.now, EventID: "finished-original",
	})
	if err != nil {
		t.Fatal(err)
	}
	snapshot := fixture.build(t, "after-watching", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			if item.MediaID != stableMediaID(defaultProviderID, ContentMovie, "remake") {
				t.Fatalf("watched edition recommended again: %s", item.MediaID)
			}
		}
	}
	if len(snapshot.Rows) != 1 || len(snapshot.Rows[0].Items) != 1 {
		t.Fatalf("distinct remake must remain discoverable: %#v", snapshot.Rows)
	}
}

// Provider copies of one title are usually separate works, under titles in
// different languages; only enrichment's TMDB id ties them together. Watching
// one copy must retire the others, and a snapshot shows the title once.
func TestTranslatedProviderCopiesAreOneTitleByTMDBID(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	fixture.publishMedia(t, []Media{
		snapshotMovie("al", "AL - The Sheep Detectives (2026)", "Comedy", 2026, 7, fixture.now),
		snapshotMovie("es", "ES - Las ovejas detectives (2026)", "Comedy", 2026, 7, fixture.now),
		snapshotMovie("pl", "PL - Sprawiedliwość owiec (2026)", "Comedy", 2026, 7, fixture.now),
		snapshotMovie("other", "EN - Other Picture (2026)", "Comedy", 2026, 7, fixture.now),
	})
	copies := make(map[string]CatalogOfferingRecord)
	for _, id := range []string{"al", "es", "pl", "other"} {
		copies[id] = fixture.index(t, id, CatalogOfferingIndexInput{Genres: []string{"Comedy"}, Popularity: 0.8})
	}
	for _, id := range []string{"al", "es", "pl"} {
		if _, err := fixture.store.db.ExecContext(t.Context(), `
			INSERT INTO content_work_external_identities (work_id, source, external_id) VALUES (?, 'tmdb', '1301421')
		`, copies[id].WorkID); err != nil {
			t.Fatal(err)
		}
	}
	if copies["al"].WorkID == copies["es"].WorkID || copies["es"].WorkID == copies["pl"].WorkID {
		t.Fatalf("fixture copies were merged into one work: %#v", copies)
	}
	isCopy := map[string]bool{copies["al"].WorkID: true, copies["es"].WorkID: true, copies["pl"].WorkID: true}

	snapshot := fixture.build(t, "before-watching", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
	var shownCopy string
	copiesShown := 0
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			if isCopy[item.CanonicalWorkID] {
				copiesShown++
				shownCopy = item.CanonicalWorkID
			}
		}
	}
	if copiesShown != 1 {
		t.Fatalf("snapshot shows %d copies of one title, want 1: %#v", copiesShown, snapshot.Rows)
	}

	// Play a copy the snapshot did not show; its title shares no words with
	// the shown one, so only the TMDB id connects them.
	watched := "al"
	for _, id := range []string{"al", "es", "pl"} {
		if copies[id].WorkID != shownCopy {
			watched = id
			break
		}
	}
	if _, _, err := fixture.store.PutProgress(t.Context(), copies[watched].MediaID, ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 100_000, Completed: true,
		PlayedAt: fixture.now, EventID: "finished-a-copy",
	}); err != nil {
		t.Fatal(err)
	}
	sections, err := buildMaterializedRecommendationFeed(t.Context(), fixture.store.db,
		feedOptions{ProfileID: defaultProfileID, Limit: 10}, nil, mustLoadActiveSnapshot(t, fixture.store, fixture.now))
	if err != nil {
		t.Fatal(err)
	}
	for _, section := range sections {
		for _, item := range section.Items {
			if isCopy[item.CanonicalWorkID] {
				t.Fatalf("served feed kept a copy of the watched title: %s", item.CanonicalWorkID)
			}
		}
	}

	rebuilt := fixture.build(t, "after-watching", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
	others := 0
	for _, row := range rebuilt.Rows {
		for _, item := range row.Items {
			if isCopy[item.CanonicalWorkID] {
				t.Fatalf("rebuilt snapshot recommends a copy of the watched title: %s", item.CanonicalWorkID)
			}
			others++
		}
	}
	if others != 1 {
		t.Fatalf("the unrelated title must remain: %#v", rebuilt.Rows)
	}
}

func TestSeedCollapseHonorsSiblingVerdictAndVisibility(t *testing.T) {
	catalog := newRecommendationCatalog(4)
	for _, copy := range []struct {
		id, tmdb string
		locked   bool
	}{
		{"rejected", "500", false}, {"finished", "500", false},
		{"locked", "501", true}, {"visible", "501", false},
	} {
		catalog.add(RecommendationWorkFeatures{WorkID: copy.id, MediaType: ContentMovie, TMDBID: copy.tmdb}, nil,
			[]recommendationCatalogVisibility{{unlocked: !copy.locked, locked: copy.locked}})
	}
	catalog.finalizeEditionKeys()
	lookup := snapshotWorkLookup{catalog: newRecommendationCatalogView(catalog), history: map[string]RecommendationWorkFeatures{
		"retired": {WorkID: "retired", MediaType: ContentMovie, TMDBID: "501", Hidden: true},
	}}
	for _, includeLocked := range []bool{false, true} {
		lookup.request.IncludeLocked = includeLocked
		profile := TasteProfile{SeedWeights: map[string]float64{"finished": 4, "visible": 1, "locked": 2, "retired": 3},
			SuppressedWorkID: map[string]struct{}{"rejected": {}}}
		lookup.collapseSeedEditions(profile)
		want := "visible"
		if includeLocked {
			want = "locked"
		}
		if len(profile.SeedWeights) != 1 || profile.SeedWeights[want] == 0 {
			t.Errorf("includeLocked=%t kept %v, want only %s", includeLocked, profile.SeedWeights, want)
		}
	}
}
