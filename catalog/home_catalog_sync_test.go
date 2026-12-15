package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestAccountHomeCombinesFeedAndHonorsAccountScopedETag(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "account-A")
	if err != nil {
		t.Fatal(err)
	}
	recommendedID := stableMediaID(defaultProviderID, ContentMovie, "movie-2")
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(), `UPDATE media SET added_at=? WHERE id=?`, now.UnixMilli(), recommendedID); err != nil {
		t.Fatal(err)
	}
	offer, err := store.IndexCatalogOffering(t.Context(), CatalogOfferingIndexInput{
		ProviderID: defaultProviderID, MediaID: recommendedID, Popularity: 1, ObservedAt: now,
	})
	if err != nil {
		t.Fatal(err)
	}
	markSnapshotTestOfferingIndexed(t, store, offer)
	if _, err := store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ProfileID: scope.StorageProfileID, ModelVersion: "home-test-v1", BuildKey: "home-test",
		GeneratedAt: now, ExpiresAt: now.Add(time.Hour),
		Rows:        []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "For you", Limit: 10}},
		ProviderIDs: []int64{defaultProviderID},
	}); err != nil {
		t.Fatal(err)
	}
	playedAt := now.Add(-time.Minute)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, movie.ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 6_000_000, PlayedAt: playedAt, EventID: "home-progress",
	}); err != nil {
		t.Fatal(err)
	}

	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "account-A"},
		"token-b": {Subject: "account-B"},
	})
	handler := service.Routes()
	first := performAccountRequest(handler, http.MethodGet, "/v1/me/home", "", "token-a")
	if first.Code != http.StatusOK {
		t.Fatalf("home status=%d body=%s", first.Code, first.Body.String())
	}
	var home AccountHomeResponse
	if err := json.Unmarshal(first.Body.Bytes(), &home); err != nil {
		t.Fatal(err)
	}
	if home.SnapshotID == "" || home.FeedRevision == "" || home.CatalogGeneration != 1 ||
		home.GeneratedAt.IsZero() || home.ExpiresAt.IsZero() || len(home.Sections) < 3 ||
		home.Sections[0].ID != FeedSectionPersonalized ||
		home.Sections[1].ID != FeedSectionContinuation || len(home.Sections[0].Items) != 2 {
		t.Fatalf("home response=%+v", home)
	}
	etag := first.Header().Get("ETag")
	if etag == "" || first.Header().Get("Cache-Control") != "private, max-age=0, must-revalidate" {
		t.Fatalf("home cache headers=%v", first.Header())
	}
	if first.Header().Get(requestIDHeader) == "" || first.Header().Get("Server-Timing") == "" {
		t.Fatalf("diagnostic headers=%v", first.Header())
	}

	conditionalRequest := httptest.NewRequest(http.MethodGet, "/v1/me/home", nil)
	conditionalRequest.Header.Set("Authorization", "Bearer token-a")
	conditionalRequest.Header.Set("If-None-Match", "W/"+etag)
	conditional := httptest.NewRecorder()
	handler.ServeHTTP(conditional, conditionalRequest)
	if conditional.Code != http.StatusNotModified || conditional.Body.Len() != 0 ||
		conditional.Header().Get("ETag") != etag || conditional.Header().Get("X-OpenIPTV-Home-Cache") != "HIT" {
		t.Fatalf("conditional response=%d headers=%v body=%q", conditional.Code, conditional.Header(), conditional.Body.String())
	}

	otherAccount := performAccountRequest(handler, http.MethodGet, "/v1/me/home", "", "token-b")
	if otherAccount.Code != http.StatusOK || otherAccount.Header().Get("ETag") == etag {
		t.Fatalf("other account status=%d etag=%q", otherAccount.Code, otherAccount.Header().Get("ETag"))
	}

	updatedAt := playedAt.Add(time.Minute)
	progressBody := fmt.Sprintf(`{"position_ms":120000,"duration_ms":6000000,"completed":false,"played_at":%q,"event_id":"home-progress-2"}`, updatedAt.Format(time.RFC3339Nano))
	mutation := performAccountRequest(handler, http.MethodPut, "/v1/me/progress/"+movie.ID, progressBody, "token-a")
	if mutation.Code != http.StatusOK {
		t.Fatalf("progress status=%d body=%s", mutation.Code, mutation.Body.String())
	}
	changedRequest := httptest.NewRequest(http.MethodGet, "/v1/me/home", nil)
	changedRequest.Header.Set("Authorization", "Bearer token-a")
	changedRequest.Header.Set("If-None-Match", etag)
	changed := httptest.NewRecorder()
	handler.ServeHTTP(changed, changedRequest)
	if changed.Code != http.StatusOK || changed.Header().Get("ETag") == etag {
		t.Fatalf("changed response=%d etag=%q body=%s", changed.Code, changed.Header().Get("ETag"), changed.Body.String())
	}
	feedback := fmt.Sprintf(`{"events":[{"event_id":"home-hide","installation_id":"tv","session_id":"home","media_id":%q,"event_type":"not_interested","event_at":%q}]}`, recommendedID, now.Format(time.RFC3339Nano))
	suppressed := performAccountRequest(handler, http.MethodPost, "/v1/me/interactions", feedback, "token-a")
	if suppressed.Code != http.StatusOK {
		t.Fatalf("feedback status=%d body=%s", suppressed.Code, suppressed.Body.String())
	}
	for attempt := 0; attempt < 2; attempt++ {
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/home", "", "token-a")
		if response.Code != http.StatusOK || strings.Contains(response.Body.String(), recommendedID) {
			t.Fatalf("suppressed item returned on attempt %d: %d %s", attempt, response.Code, response.Body.String())
		}
		if attempt == 1 && response.Header().Get("X-OpenIPTV-Home-Cache") != "HIT" {
			t.Fatal("suppression result was not cached")
		}
	}
	removeBody := fmt.Sprintf(`{"played_at":%q,"event_id":"home-remove"}`, now.Add(time.Second).Format(time.RFC3339Nano))
	removed := performAccountRequest(handler, http.MethodDelete, "/v1/me/progress/"+movie.ID, removeBody, "token-a")
	if removed.Code != http.StatusOK {
		t.Fatalf("remove status=%d body=%s", removed.Code, removed.Body.String())
	}
	response := performAccountRequest(handler, http.MethodGet, "/v1/me/home", "", "token-a")
	if response.Code != http.StatusOK || strings.Contains(response.Body.String(), movie.ID) {
		t.Fatalf("removed continuation returned: %d %s", response.Code, response.Body.String())
	}
}

func TestAccountHomeRebuiltAfterQuietWritesIsAHitShowingThem(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "account-A"}})
	handler := service.Routes()
	if first := performAccountRequest(handler, http.MethodGet, "/v1/me/home", "", "token-a"); first.Code != http.StatusOK {
		t.Fatalf("home status=%d body=%s", first.Code, first.Body.String())
	}
	requested := service.accountHomes.order.Front().Value.(*accountHomeCacheEntry).key
	scope := AccountScope{Subject: requested.Subject, ProfileID: requested.ProfileID, StorageProfileID: requested.StorageProfileID}
	progress := fmt.Sprintf(`{"position_ms":120000,"duration_ms":6000000,"completed":false,"played_at":%q,"event_id":"quiet-progress"}`,
		time.Now().UTC().Format(time.RFC3339Nano))
	if mutation := performAccountRequest(handler, http.MethodPut, "/v1/me/progress/"+movie.ID, progress, "token-a"); mutation.Code != http.StatusOK {
		t.Fatalf("progress status=%d body=%s", mutation.Code, mutation.Body.String())
	}
	// Stand in for the timer: the write is already a quiet minute old.
	service.accountHomes.deferRefresh(homeWriteKey{scope.Subject, scope.ProfileID}, time.Now().Add(-time.Second))
	service.refreshAccountHomesIfQuiet(scope)
	response := performAccountRequest(handler, http.MethodGet, "/v1/me/home", "", "token-a")
	if response.Code != http.StatusOK || response.Header().Get("X-OpenIPTV-Home-Cache") != "HIT" ||
		!strings.Contains(response.Body.String(), `"position_ms":120000`) {
		t.Fatalf("home after quiet refresh=%d cache=%q body=%s", response.Code,
			response.Header().Get("X-OpenIPTV-Home-Cache"), response.Body.String())
	}
}

func TestAccountHomeBuildCancelledUnderAWaitingClientAnswers503(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "account-A"}})
	started, closed := make(chan struct{}), make(chan struct{})
	var once sync.Once
	store.progressReconcileStartedForTest = func() {
		once.Do(func() { close(started) })
		<-closed // hold the detached build until the group is closed
	}
	result := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		result <- performAccountRequest(service.Routes(), http.MethodGet, "/v1/me/home", "", "token-a")
	}()
	select {
	case <-started:
	case <-time.After(10 * time.Second):
		t.Fatal("Home build did not start")
	}
	service.accountHomeCalls.Close() // as at shutdown; the client is still waiting
	close(closed)
	response := <-result
	if response.Code != http.StatusServiceUnavailable || response.Header().Get("Retry-After") != "1" {
		t.Fatalf("cancelled build answered %d retry=%q body=%q", response.Code,
			response.Header().Get("Retry-After"), response.Body.String())
	}
}

func TestAccountHomeFallbackMetadataAndETagScopeAreStable(t *testing.T) {
	now := time.Date(2026, 8, 22, 8, 7, 30, 0, time.UTC)
	home := accountHomeResponse(FeedResponse{
		GeneratedAt:       now.Add(-time.Hour),
		CatalogGeneration: 7,
	}, now)
	if got, want := home.ExpiresAt, time.Date(2026, 8, 22, 8, 10, 0, 0, time.UTC); !got.Equal(want) {
		t.Fatalf("fallback expires_at=%s want=%s", got, want)
	}
	if home.Sections == nil {
		t.Fatal("home sections must encode as an empty array, not null")
	}
	payload, err := json.Marshal(home)
	if err != nil {
		t.Fatal(err)
	}
	first := accountRepresentationETag(AccountScope{Subject: "account-A", ProfileID: "default"}, payload)
	if repeated := accountRepresentationETag(AccountScope{Subject: "account-A", ProfileID: "default"}, payload); repeated != first {
		t.Fatalf("identical account representation ETag changed: %q != %q", repeated, first)
	}
	if other := accountRepresentationETag(AccountScope{Subject: "account-B", ProfileID: "default"}, payload); other == first {
		t.Fatal("identical representations for different accounts shared an ETag")
	}
}

func TestPersonalizedHomeRailKeepsOnlyRecentHighQualitySnapshotPicks(t *testing.T) {
	now := time.Date(2026, 8, 23, 9, 0, 0, 0, time.UTC)
	recent := now.Add(-30 * 24 * time.Hour)
	old := now.Add(-366 * 24 * time.Hour)
	sections := []FeedSection{
		{ID: FeedSectionContinuation, Title: "Continue watching", Items: []FeedItem{{
			MediaID: "continued", CanonicalWorkID: "continued-work",
		}}},
		{ID: strings.ToLower(string(RowNewForYou)), Title: "New for you", Items: []FeedItem{
			{MediaID: "low", CanonicalWorkID: "low-work", Discovery: &RecommendationDiscoveryMetadata{
				MediaType: ContentMovie, Genres: []string{}, Rating: 4, Popularity: 0.1, AddedAt: &recent, Attributions: []string{},
			}},
			{MediaID: "old", CanonicalWorkID: "old-work", Discovery: &RecommendationDiscoveryMetadata{
				MediaType: ContentMovie, Genres: []string{}, Rating: 9, Popularity: 1, AddedAt: &old, Attributions: []string{},
			}},
			{MediaID: "fresh", CanonicalWorkID: "fresh-work", Discovery: &RecommendationDiscoveryMetadata{
				MediaType: ContentMovie, Genres: []string{}, Rating: 7.5, Popularity: 0.5, AddedAt: &recent, Attributions: []string{},
			}},
		}},
	}
	result := personalizedHomeSections(sections, now)
	if len(result) != 3 || result[0].ID != FeedSectionPersonalized || len(result[0].Items) != 2 ||
		result[0].Items[0].CanonicalWorkID != "continued-work" ||
		result[0].Items[1].CanonicalWorkID != "fresh-work" ||
		result[0].Items[1].SourceSectionID != strings.ToLower(string(RowNewForYou)) {
		t.Fatalf("personalized home sections=%#v", result)
	}
}

func TestCatalogBootstrapSharesGenerationWithBoundMediaCursor(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{ReadToken: "read-token"}, store)
	handler := service.Routes()
	request := httptest.NewRequest(http.MethodGet, "/v1/catalog?type=MOVIE&limit=2", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("catalog status=%d body=%s", response.Code, response.Body.String())
	}
	var snapshot CatalogSnapshotResponse
	if err := json.Unmarshal(response.Body.Bytes(), &snapshot); err != nil {
		t.Fatal(err)
	}
	if snapshot.CatalogGeneration != 1 || len(snapshot.Categories) != 1 ||
		len(snapshot.Media.Items) != 2 || snapshot.Media.NextCursor == "" ||
		snapshot.Media.CatalogGeneration == nil || *snapshot.Media.CatalogGeneration != snapshot.CatalogGeneration {
		t.Fatalf("catalog snapshot=%+v", snapshot)
	}
	if category := snapshot.Categories[0]; category.Prefix != "" || category.Description != category.Name {
		t.Fatalf("catalog category name parts=%+v", category)
	}
	cursor, err := parseMediaCursor(snapshot.Media.NextCursor)
	if err != nil || cursor.generation == nil || *cursor.generation != snapshot.CatalogGeneration {
		t.Fatalf("bound cursor=%+v err=%v", cursor, err)
	}

	nextTarget := "/v1/media?type=MOVIE&limit=2&cursor=" + url.QueryEscape(snapshot.Media.NextCursor)
	next := httptest.NewRequest(http.MethodGet, nextTarget, nil)
	next.Header.Set("Authorization", "Bearer read-token")
	nextResponse := httptest.NewRecorder()
	handler.ServeHTTP(nextResponse, next)
	if nextResponse.Code != http.StatusOK {
		t.Fatalf("next page status=%d body=%s", nextResponse.Code, nextResponse.Body.String())
	}

	stale := httptest.NewRequest(http.MethodGet, "/v1/categories?catalog_generation=999", nil)
	stale.Header.Set("Authorization", "Bearer read-token")
	staleResponse := httptest.NewRecorder()
	handler.ServeHTTP(staleResponse, stale)
	if staleResponse.Code != http.StatusConflict ||
		!strings.Contains(staleResponse.Body.String(), `"code":"stale_catalog_generation"`) {
		t.Fatalf("stale generation status=%d body=%s", staleResponse.Code, staleResponse.Body.String())
	}
}

func TestAccountSyncAcceptsMixedBatchAndReportsReplays(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "account-A"}})
	handler := service.Routes()
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	body := fmt.Sprintf(`{
		"progress":[{"event_id":"sync-progress","media_id":%q,"operation":"UPSERT","position_ms":90000,"duration_ms":6000000,"completed":false,"played_at":%q}],
		"favorites":[{"event_id":"sync-favorite","media_id":%q,"operation":"ADD","installation_id":"install-a","session_id":"session-a","event_at":%q}],
		"subtitle_preferences":[{"event_id":"sync-subtitle","media_id":%q,"operation":"UPSERT","selection":{"kind":"EMBEDDED","embedded":{"language":"en"}},"delay_ms":0,"changed_at":%q}],
		"recommendation_events":[{"event_id":"sync-recommendation","installation_id":"install-a","session_id":"session-a","media_id":%q,"event_type":"details_open","event_at":%q}]
	}`, movie.ID, now.Format(time.RFC3339Nano), movie.ID, now.Format(time.RFC3339Nano),
		series.ID, now.Format(time.RFC3339Nano), movie.ID, now.Format(time.RFC3339Nano))

	first := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", body, "token-a")
	if first.Code != http.StatusOK {
		t.Fatalf("first sync status=%d body=%s", first.Code, first.Body.String())
	}
	var firstResult AccountSyncBatchResponse
	if err := json.Unmarshal(first.Body.Bytes(), &firstResult); err != nil {
		t.Fatal(err)
	}
	if len(firstResult.Results) != 4 {
		t.Fatalf("first results=%+v", firstResult.Results)
	}
	for _, result := range firstResult.Results {
		if !result.Accepted || result.AlreadyAccepted {
			t.Fatalf("first result=%+v", result)
		}
	}

	replay := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", body, "token-a")
	if replay.Code != http.StatusOK {
		t.Fatalf("replay sync status=%d body=%s", replay.Code, replay.Body.String())
	}
	var replayResult AccountSyncBatchResponse
	if err := json.Unmarshal(replay.Body.Bytes(), &replayResult); err != nil {
		t.Fatal(err)
	}
	for _, result := range replayResult.Results {
		if !result.Accepted || !result.AlreadyAccepted {
			t.Fatalf("replay result=%+v", result)
		}
	}
	var ledgerCount int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_sync_events`).Scan(&ledgerCount); err != nil || ledgerCount != 4 {
		t.Fatalf("sync ledger count=%d err=%v", ledgerCount, err)
	}

	conflictingBody := strings.Replace(body, `"position_ms":90000`, `"position_ms":91000`, 1)
	conflict := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", conflictingBody, "token-a")
	if conflict.Code != http.StatusConflict || !strings.Contains(conflict.Body.String(), `"code":"event_id_conflict"`) {
		t.Fatalf("conflict status=%d body=%s", conflict.Code, conflict.Body.String())
	}
}

func TestAccountSyncPreflightsWholeBatchBeforeWriting(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "account-A"}})
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond).Format(time.RFC3339Nano)
	body := fmt.Sprintf(`{
		"progress":[{"event_id":"preflight-progress","media_id":%q,"operation":"UPSERT","position_ms":1000,"duration_ms":60000,"completed":false,"played_at":%q}],
		"recommendation_events":[{"event_id":"preflight-invalid","profile_id":"forbidden","installation_id":"install-a","session_id":"session-a","media_id":%q,"event_type":"details_open","event_at":%q}]
	}`, movie.ID, now, movie.ID, now)
	response := performAccountRequest(service.Routes(), http.MethodPost, "/v1/me/sync", body, "token-a")
	if response.Code != http.StatusBadRequest || !strings.Contains(response.Body.String(), `"code":"invalid_request"`) {
		t.Fatalf("preflight status=%d body=%s", response.Code, response.Body.String())
	}
	var ledgerCount, progressCount int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_sync_events`).Scan(&ledgerCount); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE event_id='preflight-progress'`).Scan(&progressCount); err != nil {
		t.Fatal(err)
	}
	if ledgerCount != 0 || progressCount != 0 {
		t.Fatalf("invalid batch wrote ledger=%d progress_events=%d", ledgerCount, progressCount)
	}
}
