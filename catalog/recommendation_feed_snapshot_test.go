package main

import (
	"context"
	"encoding/json"
	"fmt"
	"reflect"
	"sort"
	"strings"
	"testing"
	"time"
)

func TestFeedServesMaterializedSnapshotContractWithoutRequestTimeRanking(t *testing.T) {
	fixture := newSnapshotFixture(t)
	// Feed staleness is evaluated against the serving clock. Keep this contract
	// fixture current instead of coupling it to the fixed ranking-test epoch.
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	fixture.publishMedia(t, []Media{
		snapshotMovie("snapshot-feed", "Snapshot Feed", "Drama", 2024, 8.7, fixture.now.Add(-time.Hour)),
	})
	offer := fixture.index(t, "snapshot-feed", CatalogOfferingIndexInput{
		Genres: []string{"Drama"}, Popularity: 0.8,
	})
	wantSnapshot := fixture.build(t, "feed-contract",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Diverse Popular Picks", Limit: 10},
	)

	feed, err := fixture.store.Feed(t.Context(), feedOptions{
		ProfileID: defaultProfileID, Limit: 10,
	})
	if err != nil {
		t.Fatal(err)
	}
	if feed.SnapshotID != wantSnapshot.SnapshotID || feed.FeedRevision != "1" ||
		feed.AlgorithmVersion != wantSnapshot.ModelVersion || feed.ExpiresAt == nil ||
		!feed.ExpiresAt.Equal(wantSnapshot.ExpiresAt) || feed.Stale ||
		!feed.GeneratedAt.Equal(wantSnapshot.GeneratedAt) {
		t.Fatalf("feed snapshot header = %#v, want %#v", feed, wantSnapshot)
	}
	if len(feed.Sections) != 2 || feed.Sections[0].ID != FeedSectionContinuation ||
		feed.Sections[1].ID != "diverse_popular" {
		t.Fatalf("feed section order = %#v", feed.Sections)
	}
	if len(feed.Sections[1].Items) != 1 {
		t.Fatalf("recommendation items = %#v", feed.Sections[1].Items)
	}
	item := feed.Sections[1].Items[0]
	if item.ID != wantSnapshot.Rows[0].Items[0].ItemID || item.DeliveryID == "" ||
		item.CanonicalWorkID != offer.WorkID || item.OfferID != offer.OfferID ||
		item.MediaID != offer.MediaID || item.SnapshotID != wantSnapshot.SnapshotID ||
		item.AlgorithmVersion != wantSnapshot.ModelVersion || item.RowIndex == nil || *item.RowIndex != 0 ||
		item.Rank == nil || *item.Rank != 0 || item.ReasonCode != string(ReasonDiversePopular) ||
		item.Media == nil || item.Media.ID != offer.MediaID || item.ContinuationType != "START" {
		t.Fatalf("materialized feed item = %#v", item)
	}
	if item.Discovery == nil || item.Discovery.Genres == nil || item.Discovery.Attributions == nil {
		t.Fatalf("discovery arrays must be present and non-null: %#v", item.Discovery)
	}
	wantActions := strings.Join(recommendationAllowedActions(), ",")
	if strings.Join(item.AllowedActions, ",") != wantActions {
		t.Fatalf("allowed actions = %#v, want %s", item.AllowedActions, wantActions)
	}
	encoded, err := json.Marshal(feed)
	if err != nil {
		t.Fatal(err)
	}
	for _, field := range []string{
		`"snapshot_id"`, `"feed_revision"`, `"algorithm_version"`, `"expires_at"`,
		`"canonical_work_id"`, `"offer_id"`, `"delivery_id"`, `"row_index"`,
		`"reason_code"`, `"reason_parameters"`, `"allowed_actions"`,
	} {
		if !strings.Contains(string(encoded), field) {
			t.Errorf("feed JSON misses %s: %s", field, encoded)
		}
	}
}

func TestFeedRetainsOnlySourceStableDirtyMappingsDuringAlgorithmBackfill(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	fixture.publishMedia(t, []Media{
		snapshotMovie("algorithm-backfill", "Algorithm Backfill", "Drama", 2025, 8.4, fixture.now),
	})
	offer := fixture.index(t, "algorithm-backfill", CatalogOfferingIndexInput{
		Genres: []string{"Drama"}, Popularity: 0.8,
	})
	fixture.build(t, "algorithm-backfill",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE recommendation_catalog_index_state
		SET state='DIRTY', indexed_generation=indexed_generation+100
		WHERE provider_id=? AND media_id=?
	`, offer.ProviderID, offer.MediaID); err != nil {
		t.Fatal(err)
	}

	loadItems := func() []FeedItem {
		sections, err := buildMaterializedRecommendationFeed(
			t.Context(), fixture.store.db, feedOptions{ProfileID: defaultProfileID, Limit: 10}, nil,
			mustLoadActiveSnapshot(t, fixture.store, fixture.now),
		)
		if err != nil {
			t.Fatal(err)
		}
		var items []FeedItem
		for _, section := range sections {
			items = append(items, section.Items...)
		}
		return items
	}
	items := loadItems()
	if len(items) != 1 || items[0].OfferID != offer.OfferID {
		t.Fatalf("source-stable algorithm backfill hid offering: %#v", items)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		UPDATE recommendation_catalog_index_state SET observed_source_hash=?
		WHERE provider_id=? AND media_id=?
	`, strings.Repeat("f", 64), offer.ProviderID, offer.MediaID); err != nil {
		t.Fatal(err)
	}
	if items := loadItems(); len(items) != 0 {
		t.Fatalf("source-changed dirty mapping remained visible: %#v", items)
	}
}

func TestMaterializedFeedContentTypeScope(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	movie := snapshotMovie("scoped-movie", "Scoped Movie", "Drama", 2025, 8.6, fixture.now)
	series := snapshotMovie("series-scoped", "Scoped Series", "Drama", 2025, 8.4, fixture.now)
	series.Type = ContentSeries
	series.DurationMS = nil
	fixture.publishMedia(t, []Media{movie, series})
	movieOffer := fixture.index(t, movie.RemoteID, CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.9})
	seriesOffer := fixture.index(t, series.RemoteID, CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.8})
	fixture.build(t, "scoped-feed",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	snapshot := mustLoadActiveSnapshot(t, fixture.store, fixture.now)

	for _, test := range []struct {
		contentType string
		wantOffer   CatalogOfferingRecord
	}{
		{contentType: ContentMovie, wantOffer: movieOffer},
		{contentType: ContentSeries, wantOffer: seriesOffer},
	} {
		sections, err := buildMaterializedRecommendationFeed(
			t.Context(),
			fixture.store.db,
			feedOptions{ProfileID: defaultProfileID, Limit: 10, ContentType: test.contentType},
			nil,
			snapshot,
		)
		if err != nil {
			t.Fatal(err)
		}
		var items []FeedItem
		for _, section := range sections {
			items = append(items, section.Items...)
		}
		if len(items) != 1 || items[0].OfferID != test.wantOffer.OfferID ||
			items[0].Media == nil || items[0].Media.Type != test.contentType {
			t.Fatalf("content_type=%s recommendations = %#v", test.contentType, items)
		}
	}
}

func TestMaterializedFeedReconcilesFeedbackVisibilityAndContinuation(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("suppressed", "Suppressed", "Drama", 2024, 9, fixture.now),
		snapshotMovie("continued", "Continued", "Comedy", 2024, 8.5, fixture.now),
		snapshotMovie("locked-after-build", "Locked", "Mystery", 2024, 8, fixture.now),
		snapshotMovie("visible", "Visible", "Documentary", 2024, 7.5, fixture.now),
	})
	suppressed := fixture.index(t, "suppressed", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.9})
	continued := fixture.index(t, "continued", CatalogOfferingIndexInput{Genres: []string{"Comedy"}, Popularity: 0.8})
	locked := fixture.index(t, "locked-after-build", CatalogOfferingIndexInput{Genres: []string{"Mystery"}, Popularity: 0.7})
	visible := fixture.index(t, "visible", CatalogOfferingIndexInput{Genres: []string{"Documentary"}, Popularity: 0.6})
	fixture.build(t, "serve-reconcile",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)

	event := interactionEvent("feed-suppression", InteractionNotInterested, suppressed.MediaID, fixture.now.Add(time.Minute))
	event.CanonicalWorkID = suppressed.WorkID
	if _, err := fixture.store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{event},
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `UPDATE media SET locked=1 WHERE id=?`, locked.MediaID); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		INSERT INTO stream_checks(media_id, status, error, checked_at, consecutive_failures)
		VALUES(?, 'error', 'one transient failure', ?, 1)
		ON CONFLICT(media_id) DO UPDATE SET status='error', error=excluded.error,
			checked_at=excluded.checked_at, consecutive_failures=1
	`, visible.MediaID, fixture.now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	sections, err := buildMaterializedRecommendationFeed(
		t.Context(), fixture.store.db, feedOptions{ProfileID: defaultProfileID, Limit: 10},
		[]FeedItem{{MediaID: continued.MediaID, Media: &Media{ID: continued.MediaID}}},
		mustLoadActiveSnapshot(t, fixture.store, fixture.now),
	)
	if err != nil {
		t.Fatal(err)
	}
	var items []FeedItem
	for _, section := range sections {
		items = append(items, section.Items...)
	}
	if len(items) != 1 || items[0].CanonicalWorkID != visible.WorkID {
		t.Fatalf("reconciled recommendations = %#v", items)
	}
	for _, excluded := range []string{suppressed.WorkID, continued.WorkID, locked.WorkID} {
		for _, item := range items {
			if item.CanonicalWorkID == excluded {
				t.Fatalf("excluded work %s survived reconciliation: %#v", excluded, item)
			}
		}
	}
}

func TestFeedWithoutMaterializedSnapshotServesContinuationOnly(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, _, err := store.PutProgress(t.Context(), movie.ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 7_200_000, PlayedAt: now,
		EventID: "legacy-safe-reason",
	}); err != nil {
		t.Fatal(err)
	}
	feed, err := store.Feed(t.Context(), feedOptions{ProfileID: defaultProfileID, Limit: 20})
	if err != nil {
		t.Fatal(err)
	}
	if feed.SnapshotID != "" {
		t.Fatalf("snapshot-pending feed unexpectedly has snapshot metadata: %#v", feed)
	}
	if len(feed.Sections) != 1 || feed.Sections[0].ID != FeedSectionContinuation || len(feed.Sections[0].Items) != 1 {
		t.Fatalf("snapshot-pending feed did not preserve continuation: %#v", feed.Sections)
	}
	if feed.Sections[0].Items[0].Media == nil || feed.Sections[0].Items[0].Media.ID != movie.ID {
		t.Fatalf("continuation target = %#v", feed.Sections[0].Items[0])
	}
}

func TestMaterializedFeedDropsOfferThatBecameUnhealthyWithoutReshuffling(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	fixture.publishMedia(t, []Media{
		snapshotMovie("healthy-first", "Healthy First", "Drama", 2024, 9, fixture.now),
		snapshotMovie("failing", "Failing Copy", "Comedy", 2024, 8.5, fixture.now),
		snapshotMovie("healthy-last", "Healthy Last", "Documentary", 2024, 8, fixture.now),
	})
	fixture.index(t, "healthy-first", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.9})
	failing := fixture.index(t, "failing", CatalogOfferingIndexInput{Genres: []string{"Comedy"}, Popularity: 0.8})
	fixture.index(t, "healthy-last", CatalogOfferingIndexInput{Genres: []string{"Documentary"}, Popularity: 0.7})
	fixture.build(t, "serve-health",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	snapshot := mustLoadActiveSnapshot(t, fixture.store, fixture.now)
	account, err := fixture.store.EnsureAccountScope(t.Context(), "health-viewer")
	if err != nil {
		t.Fatal(err)
	}
	household := feedOptions{ProfileID: defaultProfileID, Limit: 10}
	personal := feedOptions{ProfileID: account.StorageProfileID, AccountScope: &account, Limit: 10}

	summary := func(items []FeedItem) []string {
		result := make([]string, 0, len(items))
		for _, item := range items {
			result = append(result, fmt.Sprintf("%s@%d", item.OfferID, *item.Rank))
		}
		return result
	}
	all := make([]FeedItem, 0, 3)
	healthy := make([]FeedItem, 0, 2)
	for _, item := range snapshot.Rows[0].Items {
		rank := item.Rank
		served := FeedItem{OfferID: item.OfferID, Rank: &rank}
		all = append(all, served)
		if item.OfferID != failing.OfferID {
			healthy = append(healthy, served)
		}
	}
	if len(all) != 3 {
		t.Fatalf("snapshot items = %#v", snapshot.Rows[0].Items)
	}
	assertServed := func(name string, options feedOptions, want []FeedItem) {
		t.Helper()
		sections, err := buildMaterializedRecommendationFeed(t.Context(), fixture.store.db, options, nil, snapshot)
		if err != nil {
			t.Fatal(err)
		}
		var items []FeedItem
		for _, section := range sections {
			items = append(items, section.Items...)
		}
		// Ineligible items disappear; the survivors keep their stored order and rank.
		if got, wanted := summary(items), summary(want); !reflect.DeepEqual(got, wanted) {
			t.Fatalf("%s served %v, want %v", name, got, wanted)
		}
	}
	exec := func(query string, arguments ...any) {
		t.Helper()
		if _, err := fixture.store.db.ExecContext(t.Context(), query, arguments...); err != nil {
			t.Fatal(err)
		}
	}
	assertServed("household before failures", household, all)
	assertServed("account before failures", personal, all)

	// Repeated recent playback failures shared by the household hide the offer
	// there. An account judges health only by its own playback outcomes.
	failedAt := time.Now().UTC().Add(-time.Minute).UnixMilli()
	exec(`UPDATE catalog_offerings SET consecutive_playback_failures=2, last_playback_failure_at=? WHERE offer_id=?`,
		failedAt, failing.OfferID)
	assertServed("household after shared failures", household, healthy)
	assertServed("account after another viewer's failures", personal, all)
	exec(`UPDATE catalog_offerings SET consecutive_playback_failures=0, last_playback_failure_at=NULL WHERE offer_id=?`,
		failing.OfferID)

	exec(`INSERT INTO profile_offer_health(profile_id, offer_id, last_success_at, last_failure_at, consecutive_failures, updated_at)
		VALUES(?, ?, NULL, ?, 2, ?)`, account.StorageProfileID, failing.OfferID, failedAt, failedAt)
	assertServed("account after its own failures", personal, healthy)
	assertServed("household after an account's failures", household, all)
	exec(`DELETE FROM profile_offer_health`)

	// A stream probe that keeps failing hides the offer for every viewer, and a
	// recovered probe restores it: health is a recent, recoverable signal.
	exec(`INSERT INTO stream_checks(media_id, status, error, checked_at, consecutive_failures)
		VALUES(?, 'error', 'unreachable', ?, 3)`, failing.MediaID, failedAt)
	assertServed("household after probe failures", household, healthy)
	assertServed("account after probe failures", personal, healthy)
	exec(`UPDATE stream_checks SET status='ok', error='', consecutive_failures=0 WHERE media_id=?`, failing.MediaID)
	assertServed("household after probe recovery", household, all)
}

func TestMaterializedFeedAppliesAlreadyWatchedToEveryEditionOfTheWork(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	fixture.publishMedia(t, []Media{
		snapshotMovie("signal-hd", "The Signal", "Drama", 2024, 8, fixture.now),
		snapshotMovie("signal-4k", "The Signal 4K", "Drama", 2024, 8.1, fixture.now),
		snapshotMovie("other", "Other Picture", "Comedy", 2024, 7, fixture.now),
	})
	identity := []ExternalIdentity{{Source: "tmdb", ID: "700"}}
	hd := fixture.index(t, "signal-hd", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.9, ExternalIDs: identity})
	fourK := fixture.index(t, "signal-4k", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.9, ExternalIDs: identity})
	other := fixture.index(t, "other", CatalogOfferingIndexInput{Genres: []string{"Comedy"}, Popularity: 0.5})
	if hd.WorkID != fourK.WorkID {
		t.Fatalf("editions were not merged: %s %s", hd.WorkID, fourK.WorkID)
	}
	snapshot := fixture.build(t, "already-watched-editions",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	// Mark the edition the snapshot did not choose, by media id alone, as a
	// details or search screen does.
	unserved := hd.MediaID
	for _, item := range snapshot.Rows[0].Items {
		if item.MediaID == hd.MediaID {
			unserved = fourK.MediaID
		}
	}
	served := func() []string {
		t.Helper()
		sections, err := buildMaterializedRecommendationFeed(t.Context(), fixture.store.db,
			feedOptions{ProfileID: defaultProfileID, Limit: 10}, nil, mustLoadActiveSnapshot(t, fixture.store, fixture.now))
		if err != nil {
			t.Fatal(err)
		}
		var works []string
		for _, section := range sections {
			for _, item := range section.Items {
				works = append(works, item.CanonicalWorkID)
			}
		}
		sort.Strings(works)
		return works
	}
	both := []string{hd.WorkID, other.WorkID}
	sort.Strings(both)
	if got := served(); !reflect.DeepEqual(got, both) {
		t.Fatalf("initial works = %v, want %v", got, both)
	}
	watched := interactionEvent("already-watched-other-edition", InteractionAlreadyWatched, unserved, fixture.now.Add(time.Second))
	recordInteraction(t, fixture.store, watched)
	if got := served(); !reflect.DeepEqual(got, []string{other.WorkID}) {
		t.Fatalf("works after Already Watched on another edition = %v, want only %s", got, other.WorkID)
	}
	undo := interactionEvent("undo-already-watched", InteractionUndoFeedback, "", fixture.now.Add(2*time.Second))
	undo.UndoEventID = watched.EventID
	if result := recordInteraction(t, fixture.store, undo); !result.StateApplied {
		t.Fatalf("undo = %#v", result)
	}
	if got := served(); !reflect.DeepEqual(got, both) {
		t.Fatalf("works after undoing Already Watched = %v, want %v", got, both)
	}
}

func TestMaterializedFeedRejectsStaleOfferingTupleAfterStableMediaIDReappears(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("reappearing", "Original Identity", "Drama", 2020, 8, fixture.now),
	})
	original := fixture.index(t, "reappearing", CatalogOfferingIndexInput{})
	fixture.build(t, "stale-offering-tuple",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	if _, err := fixture.store.db.ExecContext(t.Context(), `DELETE FROM catalog_offerings WHERE offer_id=?`, original.OfferID); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		INSERT INTO content_works(
			work_id, media_type, display_title, normalized_title,
			match_algorithm_version, created_at, updated_at
		) VALUES('replacement-work', 'MOVIE', 'Replacement Identity',
			'replacement identity', 'test-rematch', ?, ?)
	`, fixture.now.UnixMilli(), fixture.now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		INSERT INTO catalog_offerings(
			offer_id, work_id, provider_id, media_id, match_method, match_algorithm_version,
			match_confidence, created_at, updated_at
		) VALUES('replacement-offer', ?, ?, ?, 'TEST_REASSIGNMENT', 'test-rematch', 1, ?, ?)
	`, "replacement-work", original.ProviderID, original.MediaID,
		fixture.now.UnixMilli(), fixture.now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	feed, err := fixture.store.Feed(t.Context(), feedOptions{ProfileID: defaultProfileID, Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	for _, section := range feed.Sections {
		for _, item := range section.Items {
			if item.ID == original.OfferID || item.MediaID == original.MediaID {
				t.Fatalf("stale snapshot offering tuple was served: %#v", item)
			}
		}
	}
}

func TestRecommendationIdentityReviewQuarantinesOfferingFromStableAndNightlySnapshots(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("identity-review", "Original Identity", "Drama", 2020, 8, fixture.now),
		snapshotMovie("identity-control", "Control Identity", "Drama", 2021, 7, fixture.now),
	})
	pipeline, err := NewRecommendationPipeline(fixture.store, RecommendationPipelineConfig{
		IndexBatchSize: 2, CandidateLimit: 100, Now: func() time.Time { return fixture.now },
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, pipeline)
	oldSnapshot := mustLoadActiveSnapshot(t, fixture.store, fixture.now)
	if len(oldSnapshot.Rows) == 0 || len(oldSnapshot.Rows[0].Items) == 0 {
		t.Fatalf("initial indexed snapshot = %#v", oldSnapshot)
	}
	var original MaterializedRecommendationItem
	targetMediaID := stableMediaID(defaultProviderID, ContentMovie, "identity-review")
	for _, row := range oldSnapshot.Rows {
		for _, item := range row.Items {
			if item.MediaID == targetMediaID {
				original = item
			}
		}
	}
	if original.MediaID == "" {
		t.Fatalf("target recommendation missing from initial snapshot: %#v", oldSnapshot)
	}

	// Publishing the same provider identity updates the media row in place. The
	// old offering survives, but the changed title/year must put its canonical
	// assignment into review instead of hydrating the replacement as the old work.
	fixture.publishMedia(t, []Media{
		snapshotMovie("identity-review", "Unrelated Replacement", "Horror", 1994, 9, fixture.now.Add(time.Minute)),
		snapshotMovie("identity-control", "Control Identity", "Drama", 2021, 7, fixture.now.Add(time.Minute)),
	})
	if _, _, err := pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, pipeline)

	var state, workID, offerID string
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT state, work_id, offer_id
		FROM recommendation_catalog_index_state
		WHERE provider_id=? AND media_id=?
	`, original.ProviderID, original.MediaID).Scan(&state, &workID, &offerID); err != nil {
		t.Fatal(err)
	}
	if state != "REVIEW_REQUIRED" || workID != original.CanonicalWorkID || offerID != original.OfferID {
		t.Fatalf("identity review state=%q work=%q offer=%q original=%#v", state, workID, offerID, original)
	}

	newSnapshot := mustLoadActiveSnapshot(t, fixture.store, fixture.now)
	if newSnapshot.SnapshotID != oldSnapshot.SnapshotID {
		t.Fatalf("same-day catalog change rotated stable snapshot: old=%s new=%s", oldSnapshot.SnapshotID, newSnapshot.SnapshotID)
	}
	sections, err := buildMaterializedRecommendationFeed(
		t.Context(), fixture.store.db, feedOptions{ProfileID: defaultProfileID, Limit: 10},
		nil, oldSnapshot,
	)
	if err != nil {
		t.Fatal(err)
	}
	for _, section := range sections {
		for _, item := range section.Items {
			if item.OfferID == original.OfferID || item.MediaID == original.MediaID {
				t.Fatalf("old snapshot served quarantined offering: %#v", item)
			}
		}
	}

	fixture.now = fixture.now.UTC().Truncate(recommendationRefreshBucket).Add(recommendationRefreshBucket)
	if _, _, err := pipeline.EnqueueCurrentCatalog(t.Context()); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, fixture.store, pipeline)
	newSnapshot = mustLoadActiveSnapshot(t, fixture.store, fixture.now)
	if newSnapshot.SnapshotID == oldSnapshot.SnapshotID || snapshotContainsOffer(newSnapshot, original.OfferID) {
		t.Fatalf("nightly snapshot retained quarantined offering: old=%s new=%#v", oldSnapshot.SnapshotID, newSnapshot)
	}
}

func TestFeedReconciliationFailurePreservesClientLastGoodSnapshotSignal(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("reconcile-failure", "Last Good", "Drama", 2024, 8.2, fixture.now),
	})
	fixture.index(t, "reconcile-failure", CatalogOfferingIndexInput{Popularity: 0.8})
	fixture.build(t, "reconcile-failure",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	if _, err := fixture.store.db.ExecContext(t.Context(), `DROP TABLE recommendation_feedback`); err != nil {
		t.Fatal(err)
	}

	feed, err := fixture.store.Feed(t.Context(), feedOptions{ProfileID: defaultProfileID, Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	if feed.SnapshotID != "" || feed.FeedRevision != "" || feed.AlgorithmVersion != "" || feed.ExpiresAt != nil {
		t.Fatalf("failed reconciliation advertised an empty complete snapshot: %#v", feed)
	}
	if len(feed.Sections) != 1 || feed.Sections[0].ID != FeedSectionContinuation {
		t.Fatalf("failed reconciliation feed sections = %#v", feed.Sections)
	}
}

func TestMaterializedFeedHydrationPlansAvoidCatalogSorts(t *testing.T) {
	fixture := newSnapshotFixture(t)
	mediaQuery, mediaArgs := snapshotMediaIDQuery(`
		SELECT `+mediaSelectColumns+`
		FROM media m
		JOIN providers p ON p.id=m.provider_id AND m.generation=p.generation
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
		WHERE m.id IN (`, []string{"media-one", "media-two"})
	visibilityQuery, visibilityArgs := snapshotMediaIDQuery(`
		SELECT m.id, m.hidden, m.locked, COALESCE(c.hidden, 0), COALESCE(c.locked, 0)
		FROM media m
		JOIN providers p ON p.id=m.provider_id AND m.generation=p.generation
		LEFT JOIN categories c
			ON c.provider_id=m.provider_id AND c.type=m.type
			AND c.remote_id=m.category_remote_id AND c.generation=p.generation
		WHERE m.id IN (`, []string{"media-one", "media-two"})
	workQuery, workArgs := snapshotMediaIDQuery(`
		SELECT work_id FROM catalog_offerings WHERE media_id IN (`, []string{"media-one", "media-two"})
	offeringQuery, offeringArgs := currentSnapshotOfferingsQuery(defaultProfileID, []string{"media-one", "media-two"}, false)
	personalOfferingQuery, personalOfferingArgs := currentSnapshotOfferingsQuery("acct_viewer", []string{"media-one", "media-two"}, true)
	tests := []struct {
		name      string
		query     string
		args      []any
		mustIndex string
	}{
		{name: "current media", query: mediaQuery, args: mediaArgs},
		{name: "visibility", query: visibilityQuery, args: visibilityArgs},
		{name: "continuation work", query: workQuery, args: workArgs},
		{name: "current offering tuple", query: offeringQuery, args: offeringArgs},
		{name: "current offering tuple with personal health", query: personalOfferingQuery, args: personalOfferingArgs},
		{
			name: "card metadata facts",
			query: `SELECT work_id, field, source, value_json, confidence, observed_at
				FROM metadata_facts
				WHERE work_id IN (?, ?) AND field IN ('plot', 'genres')`,
			args: []any{"work-one", "work-two"}, mustIndex: "metadata_facts_work_resolution",
		},
		{
			name: "active suppressions",
			query: `SELECT subject_id, canonical_work_id, offer_id, media_id
				FROM recommendation_feedback INDEXED BY recommendation_feedback_profile_active
				WHERE profile_id=? AND active=1
					AND feedback_type IN ('NOT_INTERESTED', 'ALREADY_WATCHED')`,
			args:      []any{defaultProfileID},
			mustIndex: "recommendation_feedback_profile_active",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			plan := snapshotQueryPlan(t, fixture.store.db, test.query, test.args...)
			if strings.Contains(plan, "USE TEMP B-TREE") {
				t.Fatalf("feed hydration uses a temporary catalog sort:\n%s", plan)
			}
			if test.mustIndex != "" && !strings.Contains(plan, test.mustIndex) {
				t.Fatalf("feed hydration missed %q:\n%s", test.mustIndex, plan)
			}
			if (test.name == "current media" || test.name == "visibility") &&
				strings.Contains(plan, "SCAN m") {
				t.Fatalf("feed hydration scans the media catalog:\n%s", plan)
			}
		})
	}
}

func mustLoadActiveSnapshot(t *testing.T, store *Store, now time.Time) MaterializedRecommendationSnapshot {
	t.Helper()
	snapshot, err := store.LoadActiveRecommendationSnapshot(context.Background(), defaultProfileID, now)
	if err != nil {
		t.Fatal(err)
	}
	return snapshot
}

func TestFeedSuppressesOtherCopyUntilUndoOrNewVerdict(t *testing.T) {
	fixture, offers := copyChoiceFixture(t, map[string]string{"shown": "The Show", "other": "Die Show"}, map[string]float64{"shown": 9, "other": 5})
	shareTMDBID(t, fixture, "500", offers["shown"], offers["other"])
	snapshot := fixture.build(t, "before-feedback", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
	assertShown := func(want bool) {
		t.Helper()
		sections, err := buildMaterializedRecommendationFeed(t.Context(), fixture.store.db, feedOptions{ProfileID: defaultProfileID, Limit: 10}, nil, snapshot)
		if err != nil {
			t.Fatal(err)
		}
		var ids []string
		for _, section := range sections {
			for _, item := range section.Items {
				ids = append(ids, item.MediaID)
			}
		}
		if want && (len(ids) != 1 || ids[0] != offers["shown"].MediaID) || !want && len(ids) != 0 {
			t.Fatalf("served %v, want shown copy visible=%t", ids, want)
		}
	}
	assertShown(true)
	now := fixture.now.Add(-time.Minute)
	send := func(kind InteractionEventType, undo string) string {
		now = now.Add(time.Second)
		event := interactionEvent("copy-"+string(kind)+undo, kind, offers["other"].MediaID, now)
		event.UndoEventID = undo
		recordInteraction(t, fixture.store, event)
		return event.EventID
	}
	rejected := send(InteractionNotInterested, "")
	assertShown(false)
	send(InteractionUndoFeedback, rejected)
	assertShown(true)
	send(InteractionNotMyThing, "")
	assertShown(false)
	send(InteractionLikedIt, "")
	assertShown(true)
	watched := send(InteractionAlreadyWatched, "")
	assertShown(false)
	send(InteractionUndoFeedback, watched)
	assertShown(true)
}
