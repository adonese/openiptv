package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestStreamObservationHistoryRejectsMalformedQueriesWithCursor(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	service.accountVerifier = catalogVerifierMap{"token-a": {Subject: "observer-a"}}
	event := streamObservationFixture(time.Now().UTC().Add(-time.Minute))
	body, _ := json.Marshal(streamObservationBatch{1, []StreamObservation{event}})
	handler := service.Routes()
	response := performAccountRequest(handler, http.MethodPost, "/v1/me/stream-observations", string(body), "token-a")
	if response.Code != http.StatusOK {
		t.Fatal(response.Code)
	}
	cursor := "1:00000000-0000-0000-0000-000000000000"
	for _, query := range []string{
		"limit=0&after=" + cursor,
		"limit=-1&after=" + cursor,
		"limit=garbage&after=" + cursor,
		"limit=501&after=" + cursor,
		"limit=1&limit=2&after=" + cursor,
		"after=" + cursor + "&after=" + cursor,
		"after=-1:00000000-0000-0000-0000-000000000000",
	} {
		t.Run(query, func(t *testing.T) {
			response := performAccountRequest(handler, http.MethodGet, "/v1/me/stream-observations?"+query, "", "token-a")
			if response.Code != http.StatusBadRequest {
				t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
			}
		})
	}
}

func TestStreamObservationDoesNotAcceptURLControlCharacters(t *testing.T) {
	now := time.Now().UTC()
	for _, suffix := range []string{"\x00", "\x01", "\x7f"} {
		event := streamObservationFixture(now)
		event.RequestURL += suffix
		if event.validate(now) {
			t.Fatalf("accepted control suffix %q", suffix)
		}
	}
	event := streamObservationFixture(now)
	event.Title = strings.Repeat("ق", 1025)
	if event.validate(now) {
		t.Fatal("expected UTF-8 byte limit")
	}
}

func TestStreamObservationSummarySeparatesProviderIdentities(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "observer-a")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	first := streamObservationFixture(now.Add(-time.Minute))
	second := first
	second.EventID = "00000000-0000-0000-0000-000000000009"
	second.ProviderID = "different-provider"
	if _, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{first, second}}, now); err != nil {
		t.Fatal(err)
	}
	service := NewService(Config{AdminUsername: "admin", AdminPassword: "test-admin"}, store)
	request := httptest.NewRequest(http.MethodGet, "/admin/stream-observations/summary?group_by=provider", nil)
	request.SetBasicAuth("admin", "test-admin")
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, request)
	var decoded struct {
		Items []struct {
			Group        string `json:"group"`
			ProviderName string `json:"provider_name"`
			Samples      int64  `json:"samples"`
		} `json:"items"`
	}
	if err := json.Unmarshal(response.Body.Bytes(), &decoded); err != nil {
		t.Fatal(err)
	}
	if response.Code != http.StatusOK || len(decoded.Items) != 2 {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	for _, item := range decoded.Items {
		if item.ProviderName != first.ProviderName || item.Samples != 1 {
			t.Fatalf("item=%+v", item)
		}
	}
}
