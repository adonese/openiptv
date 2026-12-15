package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"testing"
	"time"
)

func TestAccountContinueWatchingDoesNotDependOnRecommendationItemPayloads(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	scope := versionScope(t, store, "continuation-reader")
	now := time.Now().UTC().Truncate(time.Millisecond)
	recommendedID := stableMediaID(defaultProviderID, ContentMovie, "movie-2")
	offer, err := store.IndexCatalogOffering(t.Context(), CatalogOfferingIndexInput{
		ProviderID: defaultProviderID, MediaID: recommendedID, Popularity: 1, ObservedAt: now,
	})
	if err != nil {
		t.Fatal(err)
	}
	markSnapshotTestOfferingIndexed(t, store, offer)
	snapshot, err := store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ProfileID: scope.StorageProfileID, ModelVersion: "continuation-read-v1", BuildKey: "continuation-read",
		GeneratedAt: now, ExpiresAt: now.Add(time.Hour),
		Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 10}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(snapshot.Rows) != 1 || len(snapshot.Rows[0].Items) != 1 {
		t.Fatalf("fixture has no independent recommendation item: %+v", snapshot.Rows)
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, movie.ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 6_000_000, PlayedAt: now.Add(-time.Minute), EventID: "continuation-read-progress",
	}); err != nil {
		t.Fatal(err)
	}
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"viewer": {Subject: scope.Subject}})
	handler := service.Routes()
	reference, err := store.AccountFeed(t.Context(), scope, feedOptions{Limit: 30})
	if err != nil {
		t.Fatal(err)
	}
	if len(reference.Sections) < 2 || reference.SnapshotID != snapshot.SnapshotID {
		t.Fatalf("fixture lacks a full recommendation feed: %+v", reference)
	}
	fullReads := &countedProgressReads{sqlQueryer: store.db}
	fullSnapshot, err := loadActiveRecommendationSnapshot(t.Context(), fullReads, scope.StorageProfileID, now)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := buildMaterializedRecommendationFeed(t.Context(), fullReads, feedOptions{
		Limit: 30, ProfileID: scope.StorageProfileID, AccountScope: &scope,
	}, reference.Sections[0].Items, fullSnapshot); err != nil {
		t.Fatal(err)
	}
	headerReads := &countedProgressReads{sqlQueryer: store.db}
	header, err := loadActiveRecommendationSnapshotHeader(t.Context(), headerReads, scope.StorageProfileID, now)
	if err != nil {
		t.Fatal(err)
	}
	if header.SnapshotID != snapshot.SnapshotID || len(header.Rows) != 0 || headerReads.count != 1 || fullReads.count <= headerReads.count {
		t.Fatalf("continuation metadata read expanded to item hydration: header reads=%d full reads=%d header=%+v",
			headerReads.count, fullReads.count, header)
	}
	t.Logf("recommendation-related reads for the continuation fixture: %d full-snapshot/hydration statements -> %d header statement",
		fullReads.count, headerReads.count)
	reference = service.feedWithPlaybackHeaders(reference)
	want, err := json.Marshal(accountFeedResponse(reference, reference.Sections[:1]))
	if err != nil {
		t.Fatal(err)
	}
	want = append(want, '\n')
	load := func() []byte {
		t.Helper()
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/continue-watching", "", "viewer")
		if response.Code != http.StatusOK {
			t.Fatalf("continue-watching status=%d body=%s", response.Code, response.Body.String())
		}
		assertPrivateNoStore(t, response)
		assertNoProfileIDInAccountWire(t, response.Body.String())
		return response.Body.Bytes()
	}
	if got := load(); !bytes.Equal(got, want) {
		t.Fatalf("continuation endpoint changed its full-feed projection\nwant=%s\ngot=%s", want, got)
	}
	// Valid JSON with the wrong shape is a local recommendation payload fault.
	// Continue watching returns neither this item nor its reason parameters.
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE recommendation_snapshot_items SET reason_params_json='[]' WHERE snapshot_id=?
	`, snapshot.SnapshotID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.LoadActiveRecommendationSnapshot(t.Context(), scope.StorageProfileID, now); err == nil {
		t.Fatal("recommendation payload fault did not reach the full snapshot reader")
	}
	if got := load(); !bytes.Equal(got, want) {
		t.Fatalf("unrelated recommendation payload changed continue-watching\nwant=%s\ngot=%s", want, got)
	}
}
