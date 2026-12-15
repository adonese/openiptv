package main

import (
	"testing"
	"time"
)

// Shared progress copies one viewing to every provider edition under the same
// event ID. Taste history must count that viewing once, or a title's weight
// grows with the number of editions the provider carries.
func TestRecommendationHistoryCountsAViewingOncePerEvent(t *testing.T) {
	a, b := versionMedia("a", "Moon Mystery [720p]", 2024, nil), versionMedia("b", "Moon Mystery [4K]", 2024, nil)
	for _, media := range []*Media{&a, &b} {
		media.Type, media.CategoryRemoteID = ContentMovie, "movies"
		media.ID = stableMediaID(1, ContentMovie, media.RemoteID)
	}
	store := newVersionFixture(t, []Media{a, b})
	for _, media := range []Media{a, b} {
		if _, err := store.IndexCatalogOffering(t.Context(), CatalogOfferingIndexInput{
			ProviderID: media.ProviderID, MediaID: media.ID, ObservedAt: time.Now().UTC(),
		}); err != nil {
			t.Fatal(err)
		}
	}
	scope := versionScope(t, store, "owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, b.ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	var copies int
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM account_playback_progress
		WHERE subject_id=? AND profile_id=? AND event_id='watch'`, scope.Subject, scope.ProfileID).Scan(&copies); err != nil {
		t.Fatal(err)
	}
	if copies != 2 {
		t.Fatalf("fixture expected the viewing on both editions, got %d rows", copies)
	}
	behaviors, err := store.loadRecommendationBehaviors(t.Context(), scope.StorageProfileID)
	if err != nil {
		t.Fatal(err)
	}
	viewings := 0
	for _, behavior := range behaviors {
		if behavior.EventID == "account-progress:watch" {
			viewings++
		}
	}
	if viewings != 1 {
		t.Fatalf("one viewing on two editions produced %d taste signals: %+v", viewings, behaviors)
	}
}
