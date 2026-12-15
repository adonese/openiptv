package main

import (
	"context"
	"slices"
	"strconv"
	"testing"
	"time"
)

// copyChoiceFixture publishes one title in several provider copies that share
// only a TMDB id, as production's unmatched copies do.
func copyChoiceFixture(t *testing.T, titles map[string]string, ratings map[string]float64) (*snapshotFixture, map[string]CatalogOfferingRecord) {
	t.Helper()
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	media := make([]Media, 0, len(titles))
	for id, title := range titles {
		media = append(media, snapshotMovie(id, title, "Comedy", 2024, ratings[id], fixture.now))
	}
	fixture.publishMedia(t, media)
	offers := make(map[string]CatalogOfferingRecord, len(titles))
	for id := range titles {
		offers[id] = fixture.index(t, id, CatalogOfferingIndexInput{Genres: []string{"Comedy"}, Popularity: 0.8})
	}
	return fixture, offers
}

func shareTMDBID(t *testing.T, fixture *snapshotFixture, tmdbID string, offers ...CatalogOfferingRecord) {
	t.Helper()
	for _, offer := range offers {
		if _, err := fixture.store.db.ExecContext(t.Context(), `
			INSERT INTO content_work_external_identities (work_id, source, external_id) VALUES (?, 'tmdb', ?)
		`, offer.WorkID, tmdbID); err != nil {
			t.Fatal(err)
		}
	}
}

func snapshotMediaIDs(snapshot MaterializedRecommendationSnapshot) []string {
	var ids []string
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			ids = append(ids, item.MediaID)
		}
	}
	return ids
}

// Without the viewer's own plays there is no evidence about copies: the
// ranked copy stays, however its label reads.
func TestRecommendedCopyStaysWithoutPlayEvidence(t *testing.T) {
	fixture, offers := copyChoiceFixture(t, map[string]string{
		"gr": "GR - Η Παράσταση (2024)", "de": "DE - Die Show (2024)", "4k": "4K-SC - The Show (2024)",
	}, map[string]float64{"gr": 9.5, "de": 7, "4k": 6})
	shareTMDBID(t, fixture, "500", offers["gr"], offers["de"], offers["4k"])
	snapshot := fixture.build(t, "no-evidence", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
	if got := snapshotMediaIDs(snapshot); len(got) != 1 || got[0] != offers["gr"].MediaID {
		t.Fatalf("shown copies = %v, want only the ranked copy %s", got, offers["gr"].MediaID)
	}
}

// A viewer who plays EN copies sees the EN copy, not a 4K dub or the
// Persian copy that ranked best.
func TestRecommendedTitleIsShownInTheSectionTheViewerPlays(t *testing.T) {
	fixture, offers := copyChoiceFixture(t, map[string]string{
		"played": "EN - Something Else (2024)",
		"ir":     "IR - The Show (2024) نمایش - دوبله", "4k-de": "4K-DE - Die Show (2024)", "en": "EN - The Show (2024)",
	}, map[string]float64{"played": 7, "ir": 9.5, "4k-de": 7, "en": 6})
	shareTMDBID(t, fixture, "500", offers["ir"], offers["4k-de"], offers["en"])
	duration, position, engaged := int64(7_200_000), int64(3_600_000), int64(3_600_000)
	event := interactionEvent("played-en", InteractionQualifiedPlay, offers["played"].MediaID, fixture.now.Add(-time.Hour))
	event.PositionMS, event.DurationMS, event.EngagedMS = &position, &duration, &engaged
	recordInteraction(t, fixture.store, event)

	snapshot := fixture.build(t, "played-section", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
	if got := snapshotMediaIDs(snapshot); len(got) != 1 || got[0] != offers["en"].MediaID {
		t.Fatalf("shown copies = %v, want only the EN copy %s", got, offers["en"].MediaID)
	}
}

func TestRecentPresentationCountsCoverEveryCopyOfATitle(t *testing.T) {
	catalog := newRecommendationCatalog(3)
	for _, work := range []RecommendationWorkFeatures{
		{WorkID: "shown", Title: "IR - The Show (2024)", MediaType: ContentMovie, TMDBID: "500"},
		{WorkID: "sibling", Title: "EN - Die Show (2024)", MediaType: ContentMovie, TMDBID: "500"},
		{WorkID: "other", Title: "EN - Other (2024)", MediaType: ContentMovie, TMDBID: "501"},
	} {
		catalog.add(work, nil, nil)
	}
	view := newRecommendationCatalogView(catalog)
	recent := map[string]int{"shown": 3}
	copies := newRecommendationTitleCopies(view, []int32{0, 1, 2}, recent, nil)
	copies.spreadRecentCounts(view, recent)
	if recent["sibling"] != 3 || recent["other"] != 0 {
		t.Fatalf("recent counts = %v", recent)
	}
}

func TestResolvedEditionCopyGroups(t *testing.T) {
	var works []RecommendationWorkFeatures
	for _, row := range []struct{ title, tmdb string }{
		{"The Movie", "0"}, {"La Película", "500"}, {"The Movie", "500"},
		{"Twin", "100"}, {"Twin", "101"}, {"Twin", ""}, {"Twin", "0"},
		{"Unknown", "0"}, {"Unknown", ""},
	} {
		works = append(works, RecommendationWorkFeatures{WorkID: strconv.Itoa(len(works)), Title: row.title,
			Year: 2024, TMDBID: row.tmdb, MediaType: ContentMovie, Active: true})
	}
	works[7].Year, works[8].Year = 0, 0
	catalog, pool, err := compileRecommendationCandidates(t.Context(), TasteProfile{}, works, false, newRecommendationFeatureCache(), nil)
	if err != nil {
		t.Fatal(err)
	}
	view := newRecommendationCatalogView(catalog)
	copies := newRecommendationTitleCopies(view, pool, nil, map[string]int{"EN": 1})
	for i, want := range [][]int32{{0, 1, 2}, {1, 0, 2}, {2, 0, 1}, {3}, {4}, {5, 6}, {6, 5}, {7}, {8}} {
		if got := copies.of(view, int32(i)); !slices.Equal(got, want) {
			t.Errorf("copies of %d = %v, want %v", i, got, want)
		}
	}
	// An overlay and a retired seed resolve against the same catalog aliases.
	overlay := works[7]
	overlay.Title, overlay.Year = works[0].Title, works[0].Year
	view.replace(7, overlay)
	history := works[0]
	history.WorkID = "retired"
	lookup := snapshotWorkLookup{catalog: view, history: map[string]RecommendationWorkFeatures{history.WorkID: history}}
	for _, workID := range []string{overlay.WorkID, history.WorkID} {
		if got := lookup.editionKey(workID); got == 0 || got != lookup.editionKey(works[1].WorkID) {
			t.Errorf("%s did not join the translated title", workID)
		}
	}
}

func TestRecommendationTMDBIDSourcePrecedence(t *testing.T) {
	fixture, offers := copyChoiceFixture(t, map[string]string{
		"a": "Alpha", "b": "Bravo", "c": "Charlie", "d": "Delta", "e": "Echo",
	}, nil)
	shareTMDBID(t, fixture, "0", offers["a"], offers["b"], offers["e"])
	shareTMDBID(t, fixture, "500", offers["a"])
	ctx, db := t.Context(), fixture.store.db
	for _, id := range []string{"a", "b", "c", "d"} {
		if _, err := db.ExecContext(ctx, "UPDATE content_identity_snapshots SET tmdb_id='501' WHERE media_id=?", offers[id].MediaID); err != nil {
			t.Fatal(err)
		}
	}
	// Two offers for C initially agree. A conflicting, missing or invalid
	// snapshot on either offer must then prevent the fallback.
	if _, err := db.ExecContext(ctx, "UPDATE catalog_offerings SET work_id=? WHERE media_id=?", offers["c"].WorkID, offers["d"].MediaID); err != nil {
		t.Fatal(err)
	}
	check := func(wantC string) {
		t.Helper()
		ids, err := loadRecommendationTMDBIDs(ctx, db, []string{offers["a"].WorkID, offers["b"].WorkID, offers["c"].WorkID, offers["e"].WorkID})
		if err != nil {
			t.Fatal(err)
		}
		for id, want := range map[string]string{"a": "500", "b": "501", "c": wantC, "e": ""} {
			if got := ids[offers[id].WorkID]; got != want {
				t.Errorf("%s id = %q, want %q", id, got, want)
			}
		}
	}
	check("501")
	for _, id := range []string{"502", "0", ""} {
		if _, err := db.ExecContext(ctx, "UPDATE content_identity_snapshots SET tmdb_id=? WHERE media_id=?", id, offers["d"].MediaID); err != nil {
			t.Fatal(err)
		}
		check("")
	}
}

func TestCopyChoiceUsesPlayedTargetAndParsedPrefix(t *testing.T) {
	for title, want := range map[string]string{"SC -True Fear": "SC", "4K -SC- Dune": "4K-SC", "Star Wars - A New Hope": ""} {
		if got := recommendationCopySection(title); got != want {
			t.Errorf("section of %q = %q, want %q", title, got, want)
		}
	}
	for _, target := range []string{"media", "offer", "episode", "missing media"} {
		t.Run(target, func(t *testing.T) {
			f := newSnapshotFixture(t)
			f.now = time.Now().UTC().Truncate(time.Millisecond)
			series := Media{ID: stableMediaID(f.provider.ID, ContentSeries, "series-1"), ProviderID: f.provider.ID,
				RemoteID: "series-1", Type: ContentSeries, Name: "4K -SC- Dune"}
			f.publishMedia(t, []Media{series, snapshotMovie("ranked", "DE - Die Show", "Crime", 2024, 9, f.now),
				snapshotMovie("copy", "4K-SC - The Show", "Comedy", 2024, 3, f.now)})
			played := f.index(t, series.RemoteID, CatalogOfferingIndexInput{})
			ranked := f.index(t, "ranked", CatalogOfferingIndexInput{})
			copy := f.index(t, "copy", CatalogOfferingIndexInput{})
			shareTMDBID(t, f, "500", ranked, copy)
			// A merged work can retain another offer's display title.
			if _, err := f.store.db.Exec("UPDATE content_works SET display_title='EN - Wrong Section' WHERE work_id=?", played.WorkID); err != nil {
				t.Fatal(err)
			}
			event := interactionEvent("played-target", InteractionCompletion, "", f.now.Add(-time.Minute))
			duration := int64(100_000)
			event.CanonicalWorkID, event.DurationMS = played.WorkID, &duration
			want := copy.MediaID
			switch target {
			case "media":
				event.MediaID = played.MediaID
			case "offer":
				event.OfferID = played.OfferID
			case "episode":
				ep := Episode{ID: stableMediaID(f.provider.ID, MediaTypeEpisode, "ep-1"), ProviderID: f.provider.ID, SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: 1, Name: "Pilot"}
				if err := f.store.CacheEpisodes(t.Context(), series, []Episode{ep}); err != nil {
					t.Fatal(err)
				}
				event.MediaID = ep.ID
			case "missing media":
				event.MediaID = "gone-media"
				if _, err := f.store.db.Exec("UPDATE content_works SET display_title='4K-SC - Wrong Section' WHERE work_id=?", played.WorkID); err != nil {
					t.Fatal(err)
				}
				want = ranked.MediaID
			}
			recordInteraction(t, f.store, event)
			snapshot := f.build(t, "copy-target", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
			if got := snapshotMediaIDs(snapshot); !slices.Equal(got, []string{want}) {
				t.Fatalf("shown %v, want %s", got, want)
			}
		})
	}
}

type copyChoiceTestReranker struct{ input aiRecommendationInput }

func (*copyChoiceTestReranker) Version() string { return "copy-choice-test" }
func (r *copyChoiceTestReranker) Rerank(_ context.Context, req RecommendationRerankRequest) ([]plannedSnapshotRow, error) {
	r.input, _ = buildAIRecommendationInput(req, 10)
	return req.Rows, nil
}

func TestCopySwapKeepsRankingEvidenceAndPublishesChosenOffer(t *testing.T) {
	f := newSnapshotFixture(t)
	f.now = time.Now().UTC().Truncate(time.Millisecond)
	f.publishMedia(t, []Media{snapshotMovie("seed", "EN - The Case", "Crime", 2024, 8, f.now),
		snapshotMovie("ranked", "DE - Die Show", "Crime", 2024, 9, f.now),
		snapshotMovie("copy", "EN - The Show", "Romance", 2024, 3, f.now)})
	seed := f.index(t, "seed", CatalogOfferingIndexInput{Genres: []string{"Crime"}})
	ranked := f.index(t, "ranked", CatalogOfferingIndexInput{Genres: []string{"Crime"}})
	chosen := f.index(t, "copy", CatalogOfferingIndexInput{Genres: []string{"Romance"}})
	shareTMDBID(t, f, "500", ranked, chosen)
	fact := recommendationMetadataTestFact(ranked.WorkID, MetadataGenres, `["Crime"]`, "test", 1, f.now.Add(-time.Hour), nil)
	if _, err := f.store.UpsertMetadataFacts(t.Context(), []MetadataFact{fact}); err != nil {
		t.Fatal(err)
	}
	duration := int64(100_000)
	event := interactionEvent("en-play", InteractionCompletion, seed.MediaID, f.now.Add(-time.Minute))
	event.DurationMS = &duration
	recordInteraction(t, f.store, event)
	reranker := &copyChoiceTestReranker{}
	snapshot, err := f.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ModelVersion: "copy-choice-test", GeneratedAt: f.now, Reranker: reranker, Rows: []RecommendationSnapshotRowSpec{{Kind: RowBecauseYouWatched, Limit: 10}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(reranker.input.Rows) != 1 || len(reranker.input.Rows[0].Candidates) != 1 || len(snapshot.Rows) != 1 || len(snapshot.Rows[0].Items) != 1 {
		t.Fatalf("AI rows %v, published rows %v", reranker.input.Rows, snapshot.Rows)
	}
	ai := reranker.input.Rows[0].Candidates[0]
	if ai.WorkID != ranked.WorkID || !slices.Equal(ai.Genres, []string{"crime"}) || ai.Rating != 9 {
		t.Errorf("AI candidate lost ranked copy: %+v", ai)
	}
	item := snapshot.Rows[0].Items[0]
	if item.CanonicalWorkID != chosen.WorkID || item.OfferID != chosen.OfferID || item.MediaID != chosen.MediaID || item.ProviderID != chosen.ProviderID {
		t.Errorf("published tuple %+v, want %+v", item, chosen)
	}
	if item.ReasonCode != ai.LocalReason || item.ReasonParams["seed_work_id"] != seed.WorkID || roundRecommendationAIValue(item.Score) != ai.LocalScore ||
		item.Discovery == nil || item.Discovery.Rating != 9 || !slices.Equal(item.Discovery.Genres, []string{"crime"}) || !slices.Contains(item.Discovery.Attributions, fact.Attribution) {
		t.Errorf("published item lost ranking evidence: %+v, discovery %+v", item, item.Discovery)
	}
}

func TestCopyIndexSkippedWithoutPresentationOrSectionEvidence(t *testing.T) {
	catalog := newRecommendationCatalog(2)
	for _, id := range []string{"ranked", "sibling"} {
		catalog.add(RecommendationWorkFeatures{WorkID: id, MediaType: ContentMovie, TMDBID: "500"}, nil, nil)
	}
	view := newRecommendationCatalogView(catalog)
	pool := []int32{0, 1}
	for _, tc := range []struct {
		name          string
		recent, plays map[string]int
		want          []int32
	}{
		{"cold", nil, nil, []int32{1}},
		{"previously shown", map[string]int{"ranked": 1}, nil, []int32{1, 0}},
		{"played section", nil, map[string]int{"EN": 1}, []int32{1, 0}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			copies := newRecommendationTitleCopies(view, pool, tc.recent, tc.plays)
			if tc.name == "cold" && (copies.keys != nil || copies.indexes != nil) {
				t.Fatal("allocated a copy index for a cold profile")
			}
			if got := copies.of(view, 1); !slices.Equal(got, tc.want) {
				t.Errorf("siblings = %v, want %v", got, tc.want)
			}
		})
	}
}
