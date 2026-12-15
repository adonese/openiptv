package main

import (
	"context"
	"encoding/json"
	"errors"
	"gopkg.in/yaml.v3"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
)

func streamObservationFixture(now time.Time) StreamObservation {
	latency := int64(150)
	return StreamObservation{
		EventID: "00000000-0000-0000-0000-000000000001", SessionID: "00000000-0000-0000-0000-000000000002",
		RequestID: "00000000-0000-0000-0000-000000000003", InstallationID: "00000000-0000-0000-0000-000000000004",
		ProviderID: "1", ProviderName: "Provider A", MediaID: "movie:1", Title: "Example", ContentType: "MOVIE",
		PlaybackKind: "playback", NetworkType: "ethernet", RequestKind: "media",
		StreamURL:   "https://provider.example/movie/user/private-password/1.mp4?token=private-token",
		RequestURL:  "https://provider.example/movie/user/private-password/1.mp4?token=private-token",
		ResolvedURL: "https://edge.example:8443/movie.mp4?token=private-token",
		ObservedAt:  now.UnixMilli(), DurationMS: 1000, TTFBMS: &latency, BytesRead: 1000000, ReadDurationUS: 500000,
		HTTPStatus: 200, Outcome: "completed", AppVersion: "1.0-test",
	}
}

func TestStreamObservationsReplayConflictAndAtomicity(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "observer-a")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	event := streamObservationFixture(now)
	batch := streamObservationBatch{SchemaVersion: 1, Observations: []StreamObservation{event}}
	for range 2 {
		ids, err := store.RecordStreamObservations(t.Context(), scope, batch, now)
		if err != nil || len(ids) != 1 || ids[0] != event.EventID {
			t.Fatalf("ids=%v err=%v", ids, err)
		}
	}
	var count int
	if err := store.db.QueryRow("SELECT COUNT(*) FROM stream_observations").Scan(&count); err != nil || count != 1 {
		t.Fatalf("count=%d err=%v", count, err)
	}
	second := event
	second.EventID = "00000000-0000-0000-0000-000000000005"
	changed := event
	changed.BytesRead++
	_, err = store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{second, changed}}, now)
	if !errors.Is(err, errStreamObservationConflict) {
		t.Fatalf("conflict error=%v", err)
	}
	if err := store.db.QueryRow("SELECT COUNT(*) FROM stream_observations").Scan(&count); err != nil || count != 1 {
		t.Fatalf("partial batch was committed: %d %v", count, err)
	}
	other, err := store.EnsureAccountScope(t.Context(), "observer-b")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.RecordStreamObservations(t.Context(), other, batch, now); err != nil {
		t.Fatal(err)
	}
}

func TestStreamObservationsAPIHistoryAndPrivateSummaries(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{AdminUsername: "admin", AdminPassword: "test-admin"}, store)
	service.accountVerifier = catalogVerifierMap{"token-a": {Subject: "observer-a"}, "token-b": {Subject: "observer-b"}}
	handler := service.Routes()
	target := "/v1/me/stream-observations"
	event := streamObservationFixture(time.Now().UTC().Add(-time.Minute))
	raw, _ := json.Marshal(streamObservationBatch{1, []StreamObservation{event}})
	unauthorized := performAccountRequest(handler, http.MethodPost, target, string(raw), "")
	if unauthorized.Code != 401 {
		t.Fatalf("unauthorized=%d", unauthorized.Code)
	}
	assertPrivateNoStore(t, unauthorized)
	for range 2 {
		response := performAccountRequest(handler, http.MethodPost, target, string(raw), "token-a")
		if response.Code != 200 {
			t.Fatalf("post=%d %s", response.Code, response.Body.String())
		}
		assertPrivateNoStore(t, response)
	}
	history := performAccountRequest(handler, http.MethodGet, target, "", "token-a")
	if history.Code != 200 || strings.Contains(history.Body.String(), "private-password") || strings.Contains(history.Body.String(), "private-token") || !strings.Contains(history.Body.String(), "16000000") {
		t.Fatalf("history=%d %s", history.Code, history.Body.String())
	}
	other := performAccountRequest(handler, http.MethodGet, target, "", "token-b")
	if other.Code != 200 || strings.Contains(other.Body.String(), event.EventID) {
		t.Fatalf("account leak=%d %s", other.Code, other.Body.String())
	}
	response := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodGet, "/admin/stream-observations/summary?group_by=upstream", nil)
	request.SetBasicAuth("admin", "test-admin")
	handler.ServeHTTP(response, request)
	if response.Code != 200 || !strings.Contains(response.Body.String(), "https://edge.example:8443") || !strings.Contains(response.Body.String(), `"requests":1`) || !strings.Contains(response.Body.String(), `"avg_ttfb_ms":150`) {
		t.Fatalf("summary=%d %s", response.Code, response.Body.String())
	}
	for _, secret := range []string{"private-password", "private-token", "observer-a", event.InstallationID} {
		if strings.Contains(response.Body.String(), secret) {
			t.Fatalf("summary leaked %s", secret)
		}
	}
	assertPrivateNoStore(t, response)
	noAdmin := httptest.NewRecorder()
	handler.ServeHTTP(noAdmin, httptest.NewRequest(http.MethodGet, "/admin/stream-observations/summary", nil))
	if noAdmin.Code != 401 {
		t.Fatalf("admin auth=%d", noAdmin.Code)
	}
	assertPrivateNoStore(t, noAdmin)
	// JSON parser failures must not echo arbitrary credential-bearing keys.
	invalid := performAccountRequest(handler, http.MethodPost, target, `{"private-token":1}`, "token-a")
	if invalid.Code != 400 || strings.Contains(invalid.Body.String(), "private-token") {
		t.Fatalf("invalid=%d %s", invalid.Code, invalid.Body.String())
	}
}

func TestStreamObservationValidationAndHistoryPagination(t *testing.T) {
	now := time.Now().UTC()
	valid := streamObservationFixture(now)
	for name, mutate := range map[string]func(*StreamObservation){
		"negative bytes":       func(o *StreamObservation) { o.BytesRead = -1 },
		"old timestamp":        func(o *StreamObservation) { o.ObservedAt = now.Add(-91 * 24 * time.Hour).UnixMilli() },
		"future timestamp":     func(o *StreamObservation) { o.ObservedAt = now.Add(time.Hour).UnixMilli() },
		"invalid URL":          func(o *StreamObservation) { o.RequestURL = "file:///private" },
		"unsafe provider":      func(o *StreamObservation) { o.ProviderName = "name\nsecret" },
		"missing error":        func(o *StreamObservation) { o.Outcome = "error" },
		"unexpected error":     func(o *StreamObservation) { o.ErrorCode = "HTTP" },
		"missing request kind": func(o *StreamObservation) { o.RequestKind = "" },
	} {
		t.Run(name, func(t *testing.T) {
			changed := valid
			mutate(&changed)
			if changed.validate(now) {
				t.Fatal("invalid observation accepted")
			}
		})
	}
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "observer-a")
	if err != nil {
		t.Fatal(err)
	}
	first := valid
	second := valid
	second.EventID = "00000000-0000-0000-0000-000000000005"
	if _, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{first, second}}, now); err != nil {
		t.Fatal(err)
	}
	service := NewService(Config{}, store)
	service.accountVerifier = catalogVerifierMap{"token-a": {Subject: "observer-a"}}
	page := performAccountRequest(service.Routes(), http.MethodGet, "/v1/me/stream-observations?limit=1", "", "token-a")
	var decoded struct {
		Observations []StreamObservation `json:"observations"`
		Next         string              `json:"next_after"`
		Since        int64               `json:"since"`
		Until        int64               `json:"until"`
	}
	if err := json.Unmarshal(page.Body.Bytes(), &decoded); err != nil || len(decoded.Observations) != 1 || decoded.Next == "" {
		t.Fatalf("page=%s err=%v", page.Body.String(), err)
	}
	next := performAccountRequest(service.Routes(), http.MethodGet, "/v1/me/stream-observations?limit=1&after="+decoded.Next, "", "token-a")
	if next.Code != 200 || !strings.Contains(next.Body.String(), second.EventID) || strings.Contains(next.Body.String(), first.EventID) {
		t.Fatalf("next=%d %s", next.Code, next.Body.String())
	}
}

func TestStreamObservationOpenAPIFieldsMatchWireRecord(t *testing.T) {
	var document map[string]any
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatal(err)
	}
	schemas := document["components"].(map[string]any)["schemas"].(map[string]any)
	properties := schemas["StreamObservation"].(map[string]any)["properties"].(map[string]any)
	record := reflect.TypeOf(StreamObservation{})
	if len(properties) != record.NumField() {
		t.Fatalf("schema fields=%d wire=%d", len(properties), record.NumField())
	}
	for index := 0; index < record.NumField(); index++ {
		key := record.Field(index).Tag.Get("json")
		if _, ok := properties[key]; !ok {
			t.Fatalf("wire field %s missing from OpenAPI", key)
		}
	}
}

func TestManagedRouterKeepsTelemetryInRootWithoutSelectingProvider(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example"}, store)
	root.accountVerifier = catalogVerifierMap{"observer": {Subject: "observer"}}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	manager.fetch = func(_ context.Context, _, _, _ string) ([]ManagedCatalogProvider, error) {
		t.Fatal("telemetry must not fetch provider configuration")
		return nil, nil
	}
	now := time.Now().UTC()
	raw, _ := json.Marshal(streamObservationBatch{1, []StreamObservation{streamObservationFixture(now)}})
	post := performAccountRequest(manager.Handler(), http.MethodPost, "/v1/me/stream-observations", string(raw), "observer")
	if post.Code != 200 {
		t.Fatalf("telemetry=%d %s", post.Code, post.Body.String())
	}
	get := performAccountRequest(manager.Handler(), http.MethodGet, "/v1/me/stream-observations", "", "observer")
	if get.Code != 200 || strings.Contains(get.Body.String(), "private-password") {
		t.Fatalf("history=%d %s", get.Code, get.Body.String())
	}
	granted, err := store.AccountHasCatalogAccess(t.Context(), "observer")
	if err != nil || granted {
		t.Fatalf("telemetry granted catalog access: %v %v", granted, err)
	}
}
