package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"fmt"
	"sync/atomic"
	"testing"
	"time"
)

// Only Because You Watched names a seed, so no other row compares seeds.
func TestOnlyBecauseYouWatchedSearchesSeeds(t *testing.T) {
	now := recommendationTestNow()
	seed := recommendationWork("seed", "Drama")
	works := map[string]RecommendationWorkFeatures{seed.WorkID: seed}
	profile := BuildTasteProfile([]RecommendationBehavior{{
		EventID: "watched", WorkID: seed.WorkID, EventType: CompletionEvent, OccurredAt: now,
	}}, works, now, DefaultRecommendationWeights())
	candidates := make([]RecommendationWorkFeatures, 40)
	for index := range candidates {
		candidates[index] = recommendationWork(fmt.Sprintf("candidate-%02d", index), "Drama")
		works[candidates[index].WorkID] = candidates[index]
	}
	for _, row := range []RecommendationRowKind{RowYourGenres, RowNewForYou, RowExplore, RowDiversePopular} {
		diagnostics := &recommendationRankDiagnostics{}
		if _, err := rankRecommendationCandidatesContext(context.Background(), profile, candidates, works, now,
			DefaultRecommendationWeights(), RankRecommendationOptions{RowKind: row, Limit: 1},
			newRecommendationFeatureCache(), diagnostics); err != nil {
			t.Fatal(err)
		}
		if diagnostics.FeatureSignatureBuilds != len(candidates) {
			t.Fatalf("%s built %d signatures; a seed was prepared for a row that never names one", row, diagnostics.FeatureSignatureBuilds)
		}
	}
}

// Every offered work is a candidate. An unrated, unpopular title that only a
// shared director connects to what the viewer watched is still found, however
// small the old sampling limit would have been.
func TestSnapshotRanksTheWholeCatalogNotASample(t *testing.T) {
	fixture := newSnapshotFixture(t)
	added := fixture.now.Add(-400 * 24 * time.Hour)
	seed := snapshotMovie("movie-seed", "Dust Road", "Western", 2016, 7.5, added)
	seed.Director = "Rare Director"
	obscure := snapshotMovie("movie-obscure", "Quiet Ridge", "Western", 0, 0, added)
	obscure.Director, obscure.Year, obscure.Rating = "Rare Director", nil, nil
	media := []Media{seed, obscure}
	for index := range 300 {
		popular := snapshotMovie(fmt.Sprintf("movie-popular-%03d", index), fmt.Sprintf("Popular %03d", index), "Comedy", 2025, 9.5, fixture.now)
		media = append(media, popular)
	}
	fixture.publishMedia(t, media)
	offers := make(map[string]CatalogOfferingRecord, len(media))
	for _, item := range media {
		popularity := 0.0
		if item.RemoteID != obscure.RemoteID {
			popularity = 0.9
		}
		offers[item.RemoteID] = fixture.index(t, item.RemoteID, CatalogOfferingIndexInput{Popularity: popularity})
	}
	insertSnapshotCompletion(t, fixture, offers[seed.RemoteID], "seed-watched", fixture.now.Add(-24*time.Hour))

	snapshot, err := fixture.store.BuildRecommendationSnapshot(context.Background(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v1", BuildKey: "whole-catalog",
		GeneratedAt: fixture.now, ExpiresAt: fixture.now.Add(6 * time.Hour), CandidateLimit: 20,
		Rows: []RecommendationSnapshotRowSpec{{Kind: RowBecauseYouWatched, Title: "Because You Watched", Limit: 10}},
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			if item.OfferID == offers[obscure.RemoteID].OfferID {
				if item.ReasonParams["seed_work_id"] != offers[seed.RemoteID].WorkID {
					t.Fatalf("the obscure title is not explained by the movie it shares a director with: %#v", item)
				}
				return
			}
		}
	}
	t.Fatalf("a title outside the old candidate sample was never ranked: %#v", snapshot.Rows)
}

// A work indexed after the catalog index was built is ranked by the next
// build, which waits for a rebuild rather than using the outdated index.
func TestSnapshotRanksWorksIndexedAfterTheCatalogIndexWasBuilt(t *testing.T) {
	fixture := newSnapshotFixture(t)
	added := fixture.now.Add(-10 * 24 * time.Hour)
	first := snapshotMovie("movie-first", "First Light", "Drama", 2024, 8, added)
	later := snapshotMovie("movie-later", "Later Light", "Drama", 2024, 8, added)
	fixture.publishMedia(t, []Media{first, later})
	firstOffer := fixture.index(t, first.RemoteID, CatalogOfferingIndexInput{Popularity: 0.5})
	row := RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Popular", Limit: 10}
	before := fixture.build(t, "before", row)
	if count := snapshotItemCount(before); count != 1 {
		t.Fatalf("first build ranked %d works, want the one indexed work", count)
	}
	laterOffer := fixture.index(t, later.RemoteID, CatalogOfferingIndexInput{Popularity: 0.5})
	after := fixture.build(t, "after", row)
	found := map[string]bool{}
	for _, row := range after.Rows {
		for _, item := range row.Items {
			found[item.OfferID] = true
		}
	}
	if !found[firstOffer.OfferID] || !found[laterOffer.OfferID] {
		t.Fatalf("a newly indexed work was not ranked: %#v", after.Rows)
	}
}

func snapshotItemCount(snapshot MaterializedRecommendationSnapshot) int {
	count := 0
	for _, row := range snapshot.Rows {
		count += len(row.Items)
	}
	return count
}

func insertSnapshotCompletion(t *testing.T, fixture *snapshotFixture, offer CatalogOfferingRecord, eventID string, at time.Time) {
	t.Helper()
	position, duration := int64(7_000_000), int64(7_200_000)
	normalized, err := normalizeInteraction(InteractionEvent{
		EventID: eventID, InstallationID: "installation-1", SessionID: eventID + "-session",
		CanonicalWorkID: offer.WorkID, OfferID: offer.OfferID, MediaID: offer.MediaID,
		EventType: InteractionCompletion, EventAt: at, PositionMS: &position, DurationMS: &duration,
	}, defaultProfileID, fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if err := withSQLTransaction(context.Background(), fixture.store.db, func(tx *sql.Tx) error {
		_, err := insertInteraction(context.Background(), tx, normalized, fixture.now)
		return err
	}); err != nil {
		t.Fatal(err)
	}
}

// An outdated index keeps serving builds that may use it while a newer one
// builds; builds that need a current catalog wait. Logged feature changes are
// overlaid until an index that read them replaces the current one.
func TestCatalogIndexRefreshesInTheBackgroundAndTracksChanges(t *testing.T) {
	store := newInteractionStore(t)
	var builds atomic.Int32
	release := make(chan struct{}, 4)
	store.recommendationCatalogIndex.loadForTest = func(ctx context.Context, _ string) (*recommendationCatalog, error) {
		number := builds.Add(1)
		if number > 1 {
			select {
			case <-release:
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		catalog := newRecommendationCatalog(1)
		catalog.add(RecommendationWorkFeatures{WorkID: fmt.Sprintf("build-%d", number), MediaType: ContentMovie}, nil, nil)
		return catalog, nil
	}
	ctx := context.Background()
	first, _, err := store.recommendationCatalogIndexFor(ctx, true)
	if err != nil || first.works[0].workID != "build-1" {
		t.Fatalf("first index = %v, %v", first, err)
	}

	store.noteRecommendationCatalogChange([]string{"changed-before-rebuild"}, nil)
	store.invalidateRecommendationCatalogIndex()
	stale, changes, err := store.recommendationCatalogIndexFor(ctx, false)
	if err != nil || stale != first {
		t.Fatalf("a build that accepts an older index waited for the rebuild: %v", err)
	}
	if len(changes.workIDs) != 1 || changes.workIDs[0] != "changed-before-rebuild" {
		t.Fatalf("changes after the index = %#v", changes)
	}
	// This change lands while the rebuild runs, after it started reading.
	store.noteRecommendationCatalogChange(nil, []string{"changed-during-rebuild"})

	waited := make(chan *recommendationCatalog, 1)
	go func() {
		catalog, _, err := store.recommendationCatalogIndexFor(ctx, true)
		if err != nil {
			t.Error(err)
		}
		waited <- catalog
	}()
	select {
	case catalog := <-waited:
		t.Fatalf("a build that needs the current catalog did not wait: %v", catalog.works[0].workID)
	case <-time.After(50 * time.Millisecond):
	}
	release <- struct{}{}
	current := <-waited
	if current.works[0].workID != "build-2" {
		t.Fatalf("current index = %s, want the rebuild", current.works[0].workID)
	}
	_, remaining, err := store.recommendationCatalogIndexFor(ctx, true)
	if err != nil {
		t.Fatal(err)
	}
	if len(remaining.workIDs) != 0 || len(remaining.mediaIDs) != 1 || remaining.mediaIDs[0] != "changed-during-rebuild" {
		t.Fatalf("after the rebuild, changes = %#v; want only the change it may have missed", remaining)
	}
	if count := builds.Load(); count != 2 {
		t.Fatalf("index builds = %d, want 2", count)
	}
}

// Works that have left the catalog still shape taste, the most recently used
// first: a large, older history cannot crowd out last night's viewing.
func TestRecommendationHistoryWorksPreferRecentViewing(t *testing.T) {
	store := newInteractionStore(t)
	now := time.Now().UTC().Truncate(time.Millisecond)
	insertWork := func(workID string) {
		t.Helper()
		if _, err := store.db.ExecContext(t.Context(), `
			INSERT INTO content_works(work_id, media_type, display_title, normalized_title,
				match_algorithm_version, created_at, updated_at)
			VALUES(?, 'MOVIE', ?, ?, 'test', 0, 0)`, workID, workID, workID); err != nil {
			t.Fatal(err)
		}
	}
	insertEvent := func(eventID, workID, eventType string, at time.Time) {
		t.Helper()
		hash := sha256.Sum256([]byte(eventID))
		if _, err := store.db.ExecContext(t.Context(), `
			INSERT INTO interaction_events(
				profile_id, event_id, installation_id, session_id, canonical_work_id, offer_id,
				media_id, subject_type, subject_id, item_id, delivery_id, snapshot_id,
				model_version, section_id, row_index, rank, event_type, event_at, client_event_at,
				received_at, payload_hash, position_ms, duration_ms, engaged_ms, failure_category,
				failure_code, failure_http_status, undo_event_id
			) VALUES(?, ?, 'installation', ?, ?, '', '', 'WORK', ?, '', '', '', '', '', NULL, NULL,
				?, ?, ?, ?, ?, 3600000, 3600000, 3600000, '', '', NULL, '')
		`, defaultProfileID, eventID, eventID+"-session", workID, workID, eventType,
			at.UnixMilli(), at.UnixMilli(), at.UnixMilli(), hex.EncodeToString(hash[:])); err != nil {
			t.Fatal(err)
		}
	}
	yearAgo := now.Add(-365 * 24 * time.Hour)
	for index := range recommendationHistoryWorkLimit + 1 {
		workID := fmt.Sprintf("work-old-%04d", index)
		eventID := fmt.Sprintf("favorite-%04d", index)
		insertWork(workID)
		insertEvent(eventID, workID, "favorite", yearAgo)
		if _, err := store.db.ExecContext(t.Context(), `
			INSERT INTO recommendation_feedback(
				profile_id, subject_type, subject_id, feedback_type, active, canonical_work_id,
				offer_id, media_id, event_at, source_event_id, updated_at, revision
			) VALUES(?, 'WORK', ?, 'FAVORITE', 1, ?, '', '', ?, ?, ?, 1)
		`, defaultProfileID, workID, workID, yearAgo.UnixMilli(), eventID, yearAgo.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	insertWork("work-last-night")
	insertEvent("watched-last-night", "work-last-night", "qualified_play", now.Add(-12*time.Hour))

	behaviors, err := store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil {
		t.Fatal(err)
	}
	history, err := store.loadRecommendationHistoryWorks(
		t.Context(), newRecommendationCatalogView(newRecommendationCatalog(0)), behaviors, now,
	)
	if err != nil {
		t.Fatal(err)
	}
	if _, found := history["work-last-night"]; !found {
		t.Fatalf("last night's viewing was crowded out by %d older history works", len(history))
	}
	if len(history) != recommendationHistoryWorkLimit {
		t.Fatalf("history works = %d, want the limit %d", len(history), recommendationHistoryWorkLimit)
	}
}
