package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func viewerRequest(handler http.Handler, method, path, body, token, profile string) *httptest.ResponseRecorder {
	request := httptest.NewRequest(method, path, strings.NewReader(body))
	request.Header.Set("Authorization", "Bearer "+token)
	if body != "" {
		request.Header.Set("Content-Type", "application/json")
	}
	if profile != "" {
		request.Header.Set(viewerProfileHeader, profile)
	}
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	return response
}

func TestViewerProfilesIsolateHistoryAndRejectForeignOrDeletedSelectors(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"alice": {Subject: "alice"}, "bob": {Subject: "bob"}})
	handler := service.Routes()
	created := viewerRequest(handler, "POST", "/v1/me/profiles", `{"name":"Kids","is_kids":true}`, "alice", "")
	if created.Code != 201 {
		t.Fatalf("create: %d %s", created.Code, created.Body.String())
	}
	var kids ViewerProfile
	if err := json.Unmarshal(created.Body.Bytes(), &kids); err != nil {
		t.Fatal(err)
	}
	if !kids.IsKids || kids.IsDefault || !validViewerProfileID(kids.ID) {
		t.Fatalf("profile: %+v", kids)
	}
	played := time.Now().UTC().Add(-time.Minute).Format(time.RFC3339Nano)
	progress := fmt.Sprintf(`{"position_ms":120000,"duration_ms":6000000,"completed":false,"played_at":%q,"event_id":"same-event"}`, played)
	response := viewerRequest(handler, "PUT", "/v1/me/progress/"+movie.ID, progress, "alice", "")
	if response.Code != 200 {
		t.Fatalf("main progress: %d %s", response.Code, response.Body.String())
	}
	response = viewerRequest(handler, "GET", "/v1/me/progress", "", "alice", kids.ID)
	if response.Code != 200 || strings.Contains(response.Body.String(), movie.ID) {
		t.Fatalf("child inherited progress: %s", response.Body.String())
	}
	response = viewerRequest(handler, "PUT", "/v1/me/progress/"+movie.ID, progress, "alice", kids.ID)
	if response.Code != 200 {
		t.Fatalf("child event should be independent: %d %s", response.Code, response.Body.String())
	}
	var events int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE event_id='same-event'`).Scan(&events); err != nil || events != 2 {
		t.Fatalf("profile scoped events=%d err=%v", events, err)
	}
	for _, route := range []string{"/v1/me/progress", "/v1/me/recommendations", "/v1/me/home", "/v1/me/favorites", "/v1/me/search/suggestions"} {
		response = viewerRequest(handler, "GET", route, "", "bob", kids.ID)
		if response.Code != 404 || !strings.Contains(response.Body.String(), "profile_not_found") {
			t.Fatalf("foreign profile %s: %d %s", route, response.Code, response.Body.String())
		}
	}
	response = viewerRequest(handler, "GET", "/v1/me/profiles", "", "bob", "")
	if response.Code != 200 || strings.Contains(response.Body.String(), kids.ID) {
		t.Fatalf("foreign profile list: %s", response.Body.String())
	}
	response = viewerRequest(handler, "PATCH", "/v1/me/profiles/"+kids.ID, `{"name":"Children"}`, "alice", "")
	if response.Code != 200 || !strings.Contains(response.Body.String(), `"name":"Children"`) {
		t.Fatalf("rename: %s", response.Body.String())
	}
	response = viewerRequest(handler, "PATCH", "/v1/me/profiles/"+kids.ID, `{"name":"Children","is_kids":false}`, "alice", "")
	if response.Code != 400 {
		t.Fatalf("policy must be immutable: %d", response.Code)
	}
	response = viewerRequest(handler, "DELETE", "/v1/me/profiles/default", "", "alice", "")
	if response.Code != 409 {
		t.Fatalf("primary delete: %d", response.Code)
	}
	response = viewerRequest(handler, "DELETE", "/v1/me/profiles/"+kids.ID, "", "alice", "")
	if response.Code != 204 {
		t.Fatalf("delete: %d %s", response.Code, response.Body.String())
	}
	response = viewerRequest(handler, "GET", "/v1/me/progress", "", "alice", kids.ID)
	if response.Code != 404 {
		t.Fatalf("deleted profile restored: %d %s", response.Code, response.Body.String())
	}
	response = viewerRequest(handler, "GET", "/v1/me/progress", "", "alice", "")
	if response.Code != 200 || !strings.Contains(response.Body.String(), movie.ID) {
		t.Fatalf("main history lost: %s", response.Body.String())
	}
}

func TestViewerProfilesAreAccountWideAcrossManagedProviderStores(t *testing.T) {
	rootStore, _, _, _ := newFeedFixture(t)
	root := NewService(Config{}, rootStore)
	root.accountVerifier = catalogVerifierMap{"alice": {Subject: "alice"}}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	response := viewerRequest(manager.Handler(), "POST", "/v1/me/profiles", `{"name":"Kids","is_kids":true}`, "alice", "")
	if response.Code != 201 {
		t.Fatalf("profiles must not require a provider: %d %s", response.Code, response.Body.String())
	}
	var profile ViewerProfile
	if err := json.Unmarshal(response.Body.Bytes(), &profile); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		tenantStore, _, _, _ := newFeedFixture(t)
		tenant := NewService(Config{}, tenantStore)
		setAccountVerifierForTest(t, tenant, catalogVerifierMap{"alice": {Subject: "alice"}})
		tenant.viewerProfileStore = rootStore
		response := viewerRequest(tenant.Routes(), "GET", "/v1/me/progress", "", "alice", profile.ID)
		if response.Code != 200 {
			t.Fatalf("provider %d rejected shared viewer: %d %s", i, response.Code, response.Body.String())
		}
		kids, err := viewerProfileIsKids(t.Context(), tenantStore.db, accountStorageProfileID("alice", profile.ID))
		if err != nil || !kids {
			t.Fatalf("provider %d lost policy: %v %v", i, kids, err)
		}
		if i == 1 {
			if err := rootStore.DeleteViewerProfile(t.Context(), "alice", profile.ID); err != nil {
				t.Fatal(err)
			}
			response = viewerRequest(tenant.Routes(), "GET", "/v1/me/progress", "", "alice", profile.ID)
			if response.Code != 404 {
				t.Fatalf("provider revived deleted account viewer: %d", response.Code)
			}
		}
	}
}

func TestViewerRecommendationsColdStartAndKidsPolicy(t *testing.T) {
	fixture := newSnapshotFixture(t)
	media := []Media{
		snapshotMovie("family1", "Forest Friends", "Family, Animation", 2025, 8, fixture.now),
		snapshotMovie("family2", "Ocean Adventure", "Family", 2025, 7.8, fixture.now),
		snapshotMovie("family3", "Sunny School", "Kids", 2025, 7.5, fixture.now),
		snapshotMovie("horror", "Midnight House", "Horror", 2025, 9, fixture.now),
		snapshotMovie("adult-animation", "After Midnight", "Animation", 2025, 9, fixture.now),
		snapshotMovie("ambiguous", "Scary Family", "Family, Horror", 2025, 9, fixture.now),
	}
	fixture.publishMedia(t, media)
	for _, item := range media {
		fixture.index(t, item.RemoteID, CatalogOfferingIndexInput{Genres: splitProviderFeatureList(item.Genre), Popularity: 0.9})
	}
	main, err := fixture.store.EnsureAccountScope(t.Context(), "household")
	if err != nil {
		t.Fatal(err)
	}
	horror := fixture.offerByID["horror"]
	_, _, err = fixture.store.AccountPutProgress(t.Context(), main, horror.MediaID, ProgressMutationRequest{
		PositionMS: 1500000, DurationMS: 1800000, Completed: true, PlayedAt: time.Now().UTC(), EventID: "main-history",
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, kids := range []bool{false, true} {
		profile, err := fixture.store.CreateViewerProfile(t.Context(), "household", "New viewer", kids)
		if err != nil {
			t.Fatal(err)
		}
		scope, err := fixture.store.ensureViewerScope(t.Context(), "household", profile)
		if err != nil {
			t.Fatal(err)
		}
		behaviors, err := fixture.store.loadRecommendationBehaviors(t.Context(), scope.StorageProfileID)
		if err != nil || len(behaviors) != 0 {
			t.Fatalf("inherited parent taste: %v %v", behaviors, err)
		}
		feed, err := fixture.store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentMovie, Limit: 30, IncludeLocked: true})
		if err != nil {
			t.Fatal(err)
		}
		count := 0
		for _, section := range feed.Sections {
			if section.ID == FeedSectionContinuation && len(section.Items) != 0 {
				t.Fatal("new viewer inherited continuation")
			}
			for _, item := range section.Items {
				count++
				if item.ReasonCode == string(ReasonBecauseYouWatched) {
					t.Fatal("cold viewer received fabricated watch reason")
				}
				if kids && (item.Media == nil || !kidsRecommendationEligible(RecommendationWorkFeatures{Genres: splitProviderFeatureList(item.Media.Genre)})) {
					t.Fatalf("kids received adult/unknown work: %+v", item)
				}
			}
		}
		if count < 2 || feed.SnapshotID == "" {
			t.Fatalf("no initial heuristic picks: count=%d snapshot=%s", count, feed.SnapshotID)
		}
		// The kids policy continues to apply after their own history warms up.
		if kids {
			_, _, err := fixture.store.AccountPutProgress(t.Context(), scope, horror.MediaID, ProgressMutationRequest{
				PositionMS: 1500000, DurationMS: 1800000, Completed: true, PlayedAt: time.Now().UTC(), EventID: "out-of-policy-play",
			})
			if err != nil {
				t.Fatal(err)
			}
			snapshot, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
				ProfileID: scope.StorageProfileID, ModelVersion: "kids-test", BuildKey: "after-play", GeneratedAt: time.Now(), IncludeLocked: true,
			})
			if err != nil {
				t.Fatal(err)
			}
			for _, row := range snapshot.Rows {
				for _, item := range row.Items {
					if item.Discovery == nil || !kidsRecommendationEligible(RecommendationWorkFeatures{Genres: item.Discovery.Genres}) {
						t.Fatalf("kids policy lost after feedback: %+v", item)
					}
				}
			}
		}
	}
}

func TestKidsViewerPagesRecommendationsWhateverIncludeLockedSays(t *testing.T) {
	fixture := newSnapshotFixture(t)
	media := []Media{
		snapshotMovie("family1", "Forest Friends", "Family", 2025, 8, fixture.now),
		snapshotMovie("family2", "Ocean Adventure", "Family", 2025, 7.9, fixture.now),
		snapshotMovie("family3", "Sunny School", "Kids", 2025, 7.8, fixture.now),
		snapshotMovie("family4", "Moon Picnic", "Family", 2025, 7.7, fixture.now),
	}
	locked := snapshotMovie("family-locked", "Locked Lullaby", "Family", 2025, 9, fixture.now)
	locked.Locked = true
	fixture.publishMedia(t, append(append([]Media{}, media...), locked))
	for _, item := range append(append([]Media{}, media...), locked) {
		fixture.index(t, item.RemoteID, CatalogOfferingIndexInput{Genres: splitProviderFeatureList(item.Genre), Popularity: 0.9})
	}
	if _, err := fixture.store.EnsureAccountScope(t.Context(), "household"); err != nil {
		t.Fatal(err)
	}
	pages := func(scope AccountScope, includeLocked bool, first string) ([]string, error) {
		t.Helper()
		cursorValue := first
		var offers []string
		for page := 0; page < 10; page++ {
			cursor, err := parseRecommendationCursor(cursorValue)
			if err != nil {
				t.Fatal(err)
			}
			feed, err := fixture.store.AccountFeed(t.Context(), scope, feedOptions{
				Limit: 1, IncludeLocked: includeLocked, RecommendationCursor: cursor,
			})
			if err != nil {
				return offers, err
			}
			cursorValue = ""
			for _, section := range feed.Sections {
				if section.ID == FeedSectionContinuation {
					continue
				}
				for _, item := range section.Items {
					offers = append(offers, item.OfferID)
				}
				if section.NextCursor != "" {
					cursorValue = section.NextCursor
				}
			}
			if cursorValue == "" {
				return offers, nil
			}
		}
		t.Fatal("recommendation paging did not end")
		return nil, nil
	}
	for _, kids := range []bool{false, true} {
		profile, err := fixture.store.CreateViewerProfile(t.Context(), "household", "Viewer", kids)
		if err != nil {
			t.Fatal(err)
		}
		scope, err := fixture.store.ensureViewerScope(t.Context(), "household", profile)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
			ProfileID: scope.StorageProfileID, ModelVersion: "kids-paging", BuildKey: "paging",
			GeneratedAt: time.Now(), ExpiresAt: time.Now().Add(time.Hour), IncludeLocked: true,
			Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 10}},
		}); err != nil {
			t.Fatal(err)
		}
		// Home prewarms with include_locked=true; every later page must follow.
		offers, err := pages(scope, true, "")
		if err != nil {
			t.Fatalf("kids=%v paging with include_locked=true: %v", kids, err)
		}
		seen := make(map[string]bool, len(offers))
		for _, offer := range offers {
			if seen[offer] {
				t.Fatalf("kids=%v repeated %s across pages: %v", kids, offer, offers)
			}
			seen[offer] = true
		}
		lockedOffer := fixture.offerByID["family-locked"].OfferID
		if want := len(media) + map[bool]int{false: 1, true: 0}[kids]; len(offers) != want || (kids && seen[lockedOffer]) {
			t.Fatalf("kids=%v paged offers = %v, want %d (locked %s for adults only)", kids, offers, want, lockedOffer)
		}
		if kids {
			continue
		}
		// For an adult, include_locked still decides what a cursor continues.
		first, err := fixture.store.AccountFeed(t.Context(), scope, feedOptions{Limit: 1, IncludeLocked: true})
		if err != nil {
			t.Fatal(err)
		}
		var next string
		for _, section := range first.Sections {
			if section.NextCursor != "" {
				next = section.NextCursor
			}
		}
		var stale *StaleRecommendationCursorError
		if _, err := pages(scope, false, next); !errors.As(err, &stale) {
			t.Fatalf("adult include_locked=true cursor reused without locked content: %v", err)
		}
	}
}

func TestNewViewerFirstReadDoesNotWaitForItsPicks(t *testing.T) {
	fixture := newSnapshotFixture(t)
	media := []Media{
		snapshotMovie("pick1", "First Pick", "Drama", 2025, 8, fixture.now),
		snapshotMovie("pick2", "Second Pick", "Comedy", 2025, 7.8, fixture.now),
		snapshotMovie("pick3", "Third Pick", "Drama", 2025, 7.5, fixture.now),
	}
	fixture.publishMedia(t, media)
	for _, item := range media {
		fixture.index(t, item.RemoteID, CatalogOfferingIndexInput{Genres: splitProviderFeatureList(item.Genre), Popularity: 0.9})
	}
	if _, err := fixture.store.EnsureAccountScope(t.Context(), "household"); err != nil {
		t.Fatal(err)
	}
	profile, err := fixture.store.CreateViewerProfile(t.Context(), "household", "New viewer", false)
	if err != nil {
		t.Fatal(err)
	}
	scope, err := fixture.store.ensureViewerScope(t.Context(), "household", profile)
	if err != nil {
		t.Fatal(err)
	}
	previous := viewerRecommendationReadWait
	viewerRecommendationReadWait = 0
	t.Cleanup(func() { viewerRecommendationReadWait = previous })

	// The switch's first read never waits for the build; the build carries on alone.
	if _, err := fixture.store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentMovie, Limit: 30}); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(20 * time.Second)
	for {
		if _, err := loadActiveRecommendationSnapshotHeader(t.Context(), fixture.store.db, scope.StorageProfileID, time.Now()); err == nil {
			break
		} else if !errors.Is(err, ErrRecommendationSnapshotNotFound) {
			t.Fatal(err)
		}
		if time.Now().After(deadline) {
			t.Fatal("the detached first build never published")
		}
		time.Sleep(20 * time.Millisecond)
	}
	feed, err := fixture.store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentMovie, Limit: 30})
	if err != nil {
		t.Fatal(err)
	}
	if feed.SnapshotID == "" {
		t.Fatal("the next read did not use the detached build")
	}
}
