package main

import (
	"testing"
	"time"
)

func TestCatalogRotationPreservesHistoricalSnapshotAndServesOnlyCurrentOffers(t *testing.T) {
	fixture := newSnapshotFixture(t)
	keepMedia := snapshotMovie("rotation-keep", "Still Available", "Drama", 2025, 8.4, fixture.now.Add(-time.Hour))
	removedMedia := snapshotMovie("rotation-removed", "Gone Upstream", "Comedy", 2024, 8.1, fixture.now.Add(-2*time.Hour))
	fixture.publishMedia(t, []Media{keepMedia, removedMedia})
	keepOffer := fixture.index(t, keepMedia.RemoteID, CatalogOfferingIndexInput{
		Genres: []string{"Drama"}, Popularity: 0.9,
	})
	removedOffer := fixture.index(t, removedMedia.RemoteID, CatalogOfferingIndexInput{
		Genres: []string{"Comedy"}, Popularity: 0.8,
	})
	snapshot := fixture.build(t, "before-catalog-rotation",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	if !snapshotContainsOffer(snapshot, keepOffer.OfferID) || !snapshotContainsOffer(snapshot, removedOffer.OfferID) {
		t.Fatalf("fixture snapshot does not contain both offers: %#v", snapshot)
	}

	// Publishing the next complete generation deletes the missing media row and
	// cascades its live offering. Historical delivery data must not block this
	// catalog transaction or disappear with the offer.
	fixture.publishMedia(t, []Media{keepMedia})
	var liveRemovedOffers int
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM catalog_offerings WHERE offer_id=?
	`, removedOffer.OfferID).Scan(&liveRemovedOffers); err != nil {
		t.Fatal(err)
	}
	if liveRemovedOffers != 0 {
		t.Fatalf("removed live offering count=%d, want 0", liveRemovedOffers)
	}
	var historicalItems int
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM recommendation_snapshot_items WHERE snapshot_id=?
	`, snapshot.SnapshotID).Scan(&historicalItems); err != nil {
		t.Fatal(err)
	}
	if historicalItems != 2 {
		t.Fatalf("historical snapshot item count=%d, want 2", historicalItems)
	}

	feed, err := fixture.store.Feed(t.Context(), feedOptions{ProfileID: defaultProfileID, Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	var recommendationItems []FeedItem
	for _, section := range feed.Sections {
		if section.ID != FeedSectionContinuation {
			recommendationItems = append(recommendationItems, section.Items...)
		}
	}
	if len(recommendationItems) != 1 || recommendationItems[0].OfferID != keepOffer.OfferID {
		t.Fatalf("recommendations after catalog rotation = %#v", recommendationItems)
	}
	if violations := foreignKeyViolationCount(t, fixture.store); violations != 0 {
		t.Fatalf("foreign-key violations after catalog rotation=%d", violations)
	}

}

func foreignKeyViolationCount(t *testing.T, store *Store) int {
	t.Helper()
	rows, err := store.db.QueryContext(t.Context(), `PRAGMA foreign_key_check`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	count := 0
	for rows.Next() {
		count++
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return count
}
