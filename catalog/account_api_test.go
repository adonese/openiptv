package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

type catalogVerifierMap map[string]catalogAccessClaims

func (v catalogVerifierMap) Verify(_ context.Context, token string) (catalogAccessClaims, error) {
	claims, ok := v[token]
	if !ok {
		return catalogAccessClaims{}, errors.New("invalid token")
	}
	return claims, nil
}

func TestAccountRoutesIsolateTwoSubjectsAndOmitProfileID(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "account-A"},
		"token-b": {Subject: "account-B"},
	})
	handler := service.Routes()
	playedAt := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	putBody := fmt.Sprintf(`{"position_ms":120000,"duration_ms":6000000,"completed":false,"played_at":%q,"event_id":"shared-event"}`, playedAt.Format(time.RFC3339Nano))

	putA := performAccountRequest(handler, http.MethodPut, "/v1/me/progress/"+movie.ID, putBody, "token-a")
	if putA.Code != http.StatusOK {
		t.Fatalf("account A put status=%d body=%s", putA.Code, putA.Body.String())
	}
	assertNoProfileIDInAccountWire(t, putA.Body.String())

	getA := performAccountRequest(handler, http.MethodGet, "/v1/me/progress/"+movie.ID, "", "token-a")
	if getA.Code != http.StatusOK || !strings.Contains(getA.Body.String(), `"position_ms":120000`) {
		t.Fatalf("account A exact progress status=%d body=%s", getA.Code, getA.Body.String())
	}
	getB := performAccountRequest(handler, http.MethodGet, "/v1/me/progress/"+movie.ID, "", "token-b")
	if getB.Code != http.StatusNotFound {
		t.Fatalf("account B exact progress status=%d body=%s", getB.Code, getB.Body.String())
	}

	listB := performAccountRequest(handler, http.MethodGet, "/v1/me/progress", "", "token-b")
	if listB.Code != http.StatusOK || strings.Contains(listB.Body.String(), movie.ID) {
		t.Fatalf("account B observed account A progress status=%d body=%s", listB.Code, listB.Body.String())
	}
	assertNoProfileIDInAccountWire(t, listB.Body.String())

	putBBody := fmt.Sprintf(`{"position_ms":240000,"duration_ms":6000000,"completed":false,"played_at":%q,"event_id":"shared-event"}`, playedAt.Add(time.Second).Format(time.RFC3339Nano))
	putB := performAccountRequest(handler, http.MethodPut, "/v1/me/progress/"+movie.ID, putBBody, "token-b")
	if putB.Code != http.StatusOK {
		t.Fatalf("account B same event ID put status=%d body=%s", putB.Code, putB.Body.String())
	}
	var scopedEvents int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE event_id='shared-event'`).Scan(&scopedEvents); err != nil || scopedEvents != 2 {
		t.Fatalf("scoped events=%d err=%v", scopedEvents, err)
	}

	listA := performAccountRequest(handler, http.MethodGet, "/v1/me/progress?limit=10", "", "token-a")
	if listA.Code != http.StatusOK || !strings.Contains(listA.Body.String(), `"position_ms":120000`) {
		t.Fatalf("account A list status=%d body=%s", listA.Code, listA.Body.String())
	}
	listB = performAccountRequest(handler, http.MethodGet, "/v1/me/progress?limit=10", "", "token-b")
	if listB.Code != http.StatusOK || !strings.Contains(listB.Body.String(), `"position_ms":240000`) {
		t.Fatalf("account B list status=%d body=%s", listB.Code, listB.Body.String())
	}

	for _, response := range []*httptest.ResponseRecorder{putA, putB, getA, getB, listA, listB} {
		assertPrivateNoStore(t, response)
		assertNoProfileIDInAccountWire(t, response.Body.String())
	}

	profileQuery := performAccountRequest(handler, http.MethodGet, "/v1/me/progress?profile_id=default", "", "token-a")
	if profileQuery.Code != http.StatusBadRequest {
		t.Fatalf("profile query status=%d body=%s", profileQuery.Code, profileQuery.Body.String())
	}
}

func TestAccountProgressListPaginatesWithoutDuplicates(t *testing.T) {
	store, movie, _, episodes := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "account-A"}})
	handler := service.Routes()
	playedAt := time.Date(2026, 8, 21, 7, 0, 0, 0, time.UTC)
	mediaIDs := []string{movie.ID, episodes[0].ID, episodes[1].ID}
	for index, mediaID := range mediaIDs {
		body := fmt.Sprintf(
			`{"position_ms":%d,"duration_ms":2400000,"completed":false,"played_at":%q,"event_id":%q}`,
			60_000*(index+1), playedAt.Add(time.Duration(index)*time.Minute).Format(time.RFC3339Nano),
			fmt.Sprintf("page-event-%d", index),
		)
		response := performAccountRequest(handler, http.MethodPut, "/v1/me/progress/"+mediaID, body, "token-a")
		if response.Code != http.StatusOK {
			t.Fatalf("put %d status=%d body=%s", index, response.Code, response.Body.String())
		}
	}

	firstResponse := performAccountRequest(handler, http.MethodGet, "/v1/me/progress?limit=2", "", "token-a")
	if firstResponse.Code != http.StatusOK {
		t.Fatalf("first page status=%d body=%s", firstResponse.Code, firstResponse.Body.String())
	}
	var first ListResponse[PlaybackState]
	if err := json.Unmarshal(firstResponse.Body.Bytes(), &first); err != nil {
		t.Fatal(err)
	}
	if len(first.Items) != 2 || first.NextCursor == "" {
		t.Fatalf("first page=%+v", first)
	}
	secondResponse := performAccountRequest(handler, http.MethodGet,
		"/v1/me/progress?limit=2&cursor="+url.QueryEscape(first.NextCursor), "", "token-a")
	if secondResponse.Code != http.StatusOK {
		t.Fatalf("second page status=%d body=%s", secondResponse.Code, secondResponse.Body.String())
	}
	var second ListResponse[PlaybackState]
	if err := json.Unmarshal(secondResponse.Body.Bytes(), &second); err != nil {
		t.Fatal(err)
	}
	if len(second.Items) != 1 || second.NextCursor != "" {
		t.Fatalf("second page=%+v", second)
	}
	seen := make(map[string]bool, len(mediaIDs))
	for _, state := range append(first.Items, second.Items...) {
		if seen[state.MediaID] {
			t.Fatalf("duplicate media across pages: %s", state.MediaID)
		}
		seen[state.MediaID] = true
	}
	for _, mediaID := range mediaIDs {
		if !seen[mediaID] {
			t.Fatalf("missing media across pages: %s", mediaID)
		}
	}
	assertPrivateNoStore(t, firstResponse)
	assertPrivateNoStore(t, secondResponse)
	assertNoProfileIDInAccountWire(t, firstResponse.Body.String())
	assertNoProfileIDInAccountWire(t, secondResponse.Body.String())

	for _, target := range []string{
		"/v1/me/progress?cursor=invalid",
		"/v1/me/progress?cursor=pc1.e30&cursor=pc1.e30",
	} {
		response := performAccountRequest(handler, http.MethodGet, target, "", "token-a")
		if response.Code != http.StatusBadRequest {
			t.Fatalf("invalid cursor target=%q status=%d body=%s", target, response.Code, response.Body.String())
		}
	}
}

func TestAccountContinueWatchingPromotesCompletedEpisode(t *testing.T) {
	store, _, _, episodes := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "account-A"}})
	handler := service.Routes()
	playedAt := time.Date(2026, 8, 21, 7, 0, 0, 0, time.UTC)
	body := fmt.Sprintf(
		`{"position_ms":2300000,"duration_ms":2400000,"completed":true,"played_at":%q,"event_id":"episode-complete"}`,
		playedAt.Format(time.RFC3339Nano),
	)
	put := performAccountRequest(handler, http.MethodPut, "/v1/me/progress/"+episodes[0].ID, body, "token-a")
	if put.Code != http.StatusOK {
		t.Fatalf("put status=%d body=%s", put.Code, put.Body.String())
	}
	response := performAccountRequest(handler, http.MethodGet, "/v1/me/continue-watching", "", "token-a")
	if response.Code != http.StatusOK {
		t.Fatalf("continue-watching status=%d body=%s", response.Code, response.Body.String())
	}
	var feed AccountFeedResponse
	if err := json.Unmarshal(response.Body.Bytes(), &feed); err != nil {
		t.Fatal(err)
	}
	if len(feed.Sections) != 1 || len(feed.Sections[0].Items) != 1 ||
		feed.Sections[0].Items[0].ContinuationType != ContinuationTypeNext ||
		feed.Sections[0].Items[0].Episode == nil ||
		feed.Sections[0].Items[0].Episode.ID != episodes[1].ID {
		t.Fatalf("continue-watching feed=%+v", feed)
	}
}

func TestAccountInteractionsAndFavoritesRejectClientProfileAndRemainScoped(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "account-A"},
		"token-b": {Subject: "account-B"},
	})
	handler := service.Routes()
	eventAt := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond).Format(time.RFC3339Nano)

	for name, body := range map[string]string{
		"top-level null": fmt.Sprintf(`{"profile_id":null,"events":[{"event_id":"e1","installation_id":"i1","session_id":"s1","media_id":%q,"event_type":"details_open","event_at":%q}]}`, movie.ID, eventAt),
		"nested empty":   fmt.Sprintf(`{"events":[{"event_id":"e1","profile_id":"","installation_id":"i1","session_id":"s1","media_id":%q,"event_type":"details_open","event_at":%q}]}`, movie.ID, eventAt),
	} {
		t.Run(name, func(t *testing.T) {
			response := performAccountRequest(handler, http.MethodPost, "/v1/me/interactions", body, "token-a")
			if response.Code != http.StatusBadRequest {
				t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
			}
		})
	}

	interactionBody := fmt.Sprintf(`{"events":[{"event_id":"interaction-a","installation_id":"install-a","session_id":"session-a","media_id":%q,"event_type":"details_open","event_at":%q}]}`, movie.ID, eventAt)
	interaction := performAccountRequest(handler, http.MethodPost, "/v1/me/interactions", interactionBody, "token-a")
	if interaction.Code != http.StatusOK {
		t.Fatalf("interaction status=%d body=%s", interaction.Code, interaction.Body.String())
	}
	assertNoProfileIDInAccountWire(t, interaction.Body.String())

	favoriteBody := fmt.Sprintf(`{"event_id":"favorite-a","installation_id":"install-a","session_id":"session-a","event_at":%q}`, eventAt)
	favorite := performAccountRequest(handler, http.MethodPut, "/v1/me/favorites/"+movie.ID, favoriteBody, "token-a")
	if favorite.Code != http.StatusOK {
		t.Fatalf("favorite status=%d body=%s", favorite.Code, favorite.Body.String())
	}
	assertNoProfileIDInAccountWire(t, favorite.Body.String())

	favoritesA := performAccountRequest(handler, http.MethodGet, "/v1/me/favorites", "", "token-a")
	if favoritesA.Code != http.StatusOK || !strings.Contains(favoritesA.Body.String(), movie.ID) {
		t.Fatalf("account A favorites status=%d body=%s", favoritesA.Code, favoritesA.Body.String())
	}
	favoritesB := performAccountRequest(handler, http.MethodGet, "/v1/me/favorites", "", "token-b")
	if favoritesB.Code != http.StatusOK || strings.Contains(favoritesB.Body.String(), movie.ID) {
		t.Fatalf("account B favorites status=%d body=%s", favoritesB.Code, favoritesB.Body.String())
	}
	assertNoProfileIDInAccountWire(t, favoritesA.Body.String())
	assertNoProfileIDInAccountWire(t, favoritesB.Body.String())
}

func TestAccountBearerMatrixAndLegacyBasicBoundary(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(withLegacyPersonalizationForTest(Config{}), store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"valid": {Subject: "account-A"}})
	handler := service.Routes()

	tests := []struct {
		name   string
		token  string
		status int
	}{
		{name: "missing", status: http.StatusUnauthorized},
		{name: "unknown", token: "unknown", status: http.StatusUnauthorized},
		{name: "valid", token: "valid", status: http.StatusOK},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			response := performAccountRequest(handler, http.MethodGet, "/v1/me/progress", "", test.token)
			if response.Code != test.status {
				t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
			}
			assertPrivateNoStore(t, response)
		})
	}

	bearerLegacy := performAccountRequest(handler, http.MethodGet, "/v1/feed", "", "valid")
	if bearerLegacy.Code != http.StatusUnauthorized {
		t.Fatalf("bearer fell back to legacy status=%d body=%s", bearerLegacy.Code, bearerLegacy.Body.String())
	}
	basicRequest := httptest.NewRequest(http.MethodGet, "/v1/feed", nil)
	basicRequest.SetBasicAuth("household", "read-secret")
	basicLegacy := httptest.NewRecorder()
	handler.ServeHTTP(basicLegacy, basicRequest)
	if basicLegacy.Code != http.StatusOK {
		t.Fatalf("explicit legacy Basic status=%d body=%s", basicLegacy.Code, basicLegacy.Body.String())
	}
	if _, err := store.db.Exec(`
		INSERT INTO default_owner_migrations(
			migration_id,owner_subject,phase,source_progress_count,source_event_count,
			source_digest,started_at,updated_at
		) VALUES('exclusive-owner','legacy-test-owner','COMPLETE',0,0,?,1,1)
	`, strings.Repeat("0", 64)); err != nil {
		t.Fatal(err)
	}
	blockedLegacy := httptest.NewRecorder()
	handler.ServeHTTP(blockedLegacy, basicRequest.Clone(context.Background()))
	if blockedLegacy.Code != http.StatusUnauthorized {
		t.Fatalf("claimed default profile remained Basic-readable status=%d body=%s", blockedLegacy.Code, blockedLegacy.Body.String())
	}
}

func TestAccountProgressRecommendationSignalsAreProfileIsolated(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	if _, err := store.IndexCatalogOffering(t.Context(), CatalogOfferingIndexInput{
		ProviderID: defaultProviderID, MediaID: movie.ID, ObservedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	scopeA, err := store.EnsureAccountScope(t.Context(), "account-A")
	if err != nil {
		t.Fatal(err)
	}
	scopeB, err := store.EnsureAccountScope(t.Context(), "account-B")
	if err != nil {
		t.Fatal(err)
	}
	playedAt := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	for _, mutation := range []struct {
		scope    AccountScope
		position int64
	}{
		{scope: scopeA, position: 60_000},
		{scope: scopeB, position: 180_000},
	} {
		if _, _, err := store.AccountPutProgress(t.Context(), mutation.scope, movie.ID, ProgressMutationRequest{
			PositionMS: mutation.position, DurationMS: 6_000_000, PlayedAt: playedAt,
			EventID: "same-client-event",
		}); err != nil {
			t.Fatal(err)
		}
	}
	behaviorsA, err := store.loadRecommendationBehaviors(t.Context(), scopeA.StorageProfileID)
	if err != nil {
		t.Fatal(err)
	}
	behaviorsB, err := store.loadRecommendationBehaviors(t.Context(), scopeB.StorageProfileID)
	if err != nil {
		t.Fatal(err)
	}
	if len(behaviorsA) != 1 || behaviorsA[0].PositionMS != 60_000 ||
		len(behaviorsB) != 1 || behaviorsB[0].PositionMS != 180_000 {
		t.Fatalf("isolated behaviors A=%+v B=%+v", behaviorsA, behaviorsB)
	}
}

func TestClaimedDefaultOwnerRecommendationsUsePostCutoverAccountProgress(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	if _, err := store.IndexCatalogOffering(t.Context(), CatalogOfferingIndexInput{
		ProviderID: defaultProviderID, MediaID: movie.ID, ObservedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	owner := "migrated-account-owner"
	if _, err := store.RunDefaultOwnerMigration(t.Context(), DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "recommendation-owner-claim",
		OwnerSubject: owner, ServiceStoppedConfirmed: true,
	}); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(t.Context(), owner)
	if err != nil || scope.StorageProfileID != defaultProfileID {
		t.Fatalf("claimed scope=%+v err=%v", scope, err)
	}
	playedAt := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	if _, _, err = store.AccountPutProgress(t.Context(), scope, movie.ID, ProgressMutationRequest{
		PositionMS: 90_000, DurationMS: 6_000_000, PlayedAt: playedAt,
		EventID: "post-cutover-progress",
	}); err != nil {
		t.Fatal(err)
	}
	behaviors, err := store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil {
		t.Fatal(err)
	}
	if len(behaviors) != 1 || behaviors[0].EventID != "account-progress:post-cutover-progress" || behaviors[0].PositionMS != 90_000 {
		t.Fatalf("claimed owner recommendation behaviors=%+v", behaviors)
	}
}

func performAccountRequest(handler http.Handler, method, target, body, token string) *httptest.ResponseRecorder {
	request := httptest.NewRequest(method, target, strings.NewReader(body))
	if token != "" {
		request.Header.Set("Authorization", "Bearer "+token)
	}
	if body != "" {
		request.Header.Set("Content-Type", "application/json")
	}
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	return response
}

func assertNoProfileIDInAccountWire(t *testing.T, body string) {
	t.Helper()
	var decoded any
	if err := json.Unmarshal([]byte(body), &decoded); err != nil {
		t.Fatalf("invalid JSON body %q: %v", body, err)
	}
	if strings.Contains(body, `"profile_id"`) {
		t.Fatalf("authenticated wire leaked profile_id: %s", body)
	}
}
