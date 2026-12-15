package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func interactionRequestBody(t *testing.T, event InteractionEvent) string {
	t.Helper()
	payload, err := json.Marshal(InteractionBatchRequest{
		ProfileID: defaultProfileID,
		Events:    []InteractionEvent{event},
	})
	if err != nil {
		t.Fatal(err)
	}
	return string(payload)
}

func TestInteractionRouteAuthIdempotencyConflictAndNoStore(t *testing.T) {
	store := newInteractionStore(t)
	handler := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store).Routes()
	event := interactionEvent(
		"api-event-1", InteractionDetailsOpen, "media-1",
		time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond),
	)
	body := interactionRequestBody(t, event)

	unauthorized := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodPost, "/v1/interactions", strings.NewReader(body))
	request.Header.Set("Content-Type", "application/json")
	handler.ServeHTTP(unauthorized, request)
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized = %d: %s", unauthorized.Code, unauthorized.Body.String())
	}
	assertPrivateNoStore(t, unauthorized)

	first := httptest.NewRecorder()
	handler.ServeHTTP(first, authenticatedRequest(http.MethodPost, "/v1/interactions", body))
	if first.Code != http.StatusOK {
		t.Fatalf("first = %d: %s", first.Code, first.Body.String())
	}
	assertPrivateNoStore(t, first)
	var response InteractionBatchResponse
	if err := json.NewDecoder(first.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if response.ProfileID != defaultProfileID || len(response.Results) != 1 ||
		!response.Results[0].Stored || response.Results[0].Duplicate {
		t.Fatalf("first response = %#v", response)
	}

	retry := httptest.NewRecorder()
	handler.ServeHTTP(retry, authenticatedRequest(http.MethodPost, "/v1/interactions", body))
	if retry.Code != http.StatusOK {
		t.Fatalf("retry = %d: %s", retry.Code, retry.Body.String())
	}
	if err := json.NewDecoder(retry.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if response.Results[0].Stored || !response.Results[0].Duplicate {
		t.Fatalf("retry response = %#v", response)
	}

	event.MediaID = "media-2"
	conflict := httptest.NewRecorder()
	handler.ServeHTTP(conflict, authenticatedRequest(
		http.MethodPost, "/v1/interactions", interactionRequestBody(t, event),
	))
	if conflict.Code != http.StatusConflict {
		t.Fatalf("conflict = %d: %s", conflict.Code, conflict.Body.String())
	}
	assertPrivateNoStore(t, conflict)
}

func TestInteractionRouteStrictJSONContentTypeProfileAndBodyLimit(t *testing.T) {
	store := newInteractionStore(t)
	if _, err := store.db.Exec(`
		INSERT INTO profiles(id, name, created_at, updated_at) VALUES('other', 'Other', 1, 1)
	`); err != nil {
		t.Fatal(err)
	}
	handler := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store).Routes()
	event := interactionEvent("strict-1", InteractionDetailsOpen, "media-1", time.Now().UTC())
	validBody := interactionRequestBody(t, event)

	tests := []struct {
		name        string
		body        string
		contentType string
		status      int
	}{
		{
			name: "missing content type", body: validBody,
			status: http.StatusUnsupportedMediaType,
		},
		{
			name: "wrong content type", body: validBody, contentType: "text/plain",
			status: http.StatusUnsupportedMediaType,
		},
		{
			name:        "missing profile",
			body:        strings.Replace(validBody, `"profile_id":"default",`, "", 1),
			contentType: "application/json", status: http.StatusBadRequest,
		},
		{
			name:        "other profile",
			body:        strings.Replace(validBody, `"profile_id":"default"`, `"profile_id":"other"`, 1),
			contentType: "application/json", status: http.StatusBadRequest,
		},
		{
			name:        "unknown field",
			body:        strings.TrimSuffix(validBody, "}") + `,"stream_url":"https://user:pass@host/live/1"}`,
			contentType: "application/json", status: http.StatusBadRequest,
		},
		{
			name: "multiple values", body: validBody + `{}`,
			contentType: "application/json", status: http.StatusBadRequest,
		},
		{
			name: "oversize trailing bytes", body: validBody + strings.Repeat(" ", (128<<10)+1),
			contentType: "application/json", status: http.StatusRequestEntityTooLarge,
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			request := httptest.NewRequest(http.MethodPost, "/v1/interactions", strings.NewReader(test.body))
			request.SetBasicAuth("household", "read-secret")
			if test.contentType != "" {
				request.Header.Set("Content-Type", test.contentType)
			}
			recorder := httptest.NewRecorder()
			handler.ServeHTTP(recorder, request)
			if recorder.Code != test.status {
				t.Fatalf("status = %d, want %d: %s", recorder.Code, test.status, recorder.Body.String())
			}
			assertPrivateNoStore(t, recorder)
		})
	}

	accepted := httptest.NewRequest(http.MethodPost, "/v1/interactions", strings.NewReader(validBody))
	accepted.SetBasicAuth("household", "read-secret")
	accepted.Header.Set("Content-Type", "application/json; charset=utf-8")
	acceptedResponse := httptest.NewRecorder()
	handler.ServeHTTP(acceptedResponse, accepted)
	if acceptedResponse.Code != http.StatusOK {
		t.Fatalf("JSON media type with charset = %d: %s", acceptedResponse.Code, acceptedResponse.Body.String())
	}
}

func TestInteractionRouteValidationUndoAndSensitivePayloadStatuses(t *testing.T) {
	store := newInteractionStore(t)
	handler := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store).Routes()
	now := time.Now().UTC()

	unknownUndo := interactionEvent("undo-missing", InteractionUndoFeedback, "", now)
	unknownUndo.UndoEventID = "missing-feedback-event"
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, authenticatedRequest(
		http.MethodPost, "/v1/interactions", interactionRequestBody(t, unknownUndo),
	))
	if response.Code != http.StatusUnprocessableEntity {
		t.Fatalf("unknown undo = %d: %s", response.Code, response.Body.String())
	}
	var stored int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events WHERE event_id='undo-missing'`).Scan(&stored); err != nil || stored != 0 {
		t.Fatalf("failed undo stored rows = %d err=%v", stored, err)
	}

	sensitive := interactionEvent("sensitive-url", InteractionPlaybackFailure, "http://host/live/user/pass/1.ts", now)
	sensitive.FailureCategory = "network"
	response = httptest.NewRecorder()
	handler.ServeHTTP(response, authenticatedRequest(
		http.MethodPost, "/v1/interactions", interactionRequestBody(t, sensitive),
	))
	if response.Code != http.StatusBadRequest {
		t.Fatalf("sensitive URL = %d: %s", response.Code, response.Body.String())
	}
	if strings.Contains(response.Body.String(), "user") || strings.Contains(response.Body.String(), "pass") {
		t.Fatalf("sensitive response echoed credential: %s", response.Body.String())
	}
}

func TestFeedOnlyAcceptsExplicitDefaultProfile(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	handler := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store).Routes()
	for _, target := range []string{"/v1/feed", "/v1/feed?profile_id=default"} {
		recorder := httptest.NewRecorder()
		handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet, target, ""))
		if recorder.Code != http.StatusOK {
			t.Fatalf("%s = %d: %s", target, recorder.Code, recorder.Body.String())
		}
		var response FeedResponse
		if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
			t.Fatal(err)
		}
		if response.ProfileID != defaultProfileID {
			t.Fatalf("%s profile = %q", target, response.ProfileID)
		}
	}
	for _, target := range []string{
		"/v1/feed?profile_id=", "/v1/feed?profile_id=other",
		"/v1/feed?profile_id=default&profile_id=default",
	} {
		recorder := httptest.NewRecorder()
		handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet, target, ""))
		if recorder.Code != http.StatusBadRequest {
			t.Fatalf("%s = %d: %s", target, recorder.Code, recorder.Body.String())
		}
	}
}

func TestStatusExposesInteractionCountsWithoutPayloads(t *testing.T) {
	store := newInteractionStore(t)
	event := interactionEvent("status-event", InteractionNotInterested, "media-1", time.Now().UTC())
	recordInteraction(t, store, event)
	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/status", ""))
	if recorder.Code != http.StatusOK {
		t.Fatalf("status = %d: %s", recorder.Code, recorder.Body.String())
	}
	var response StatusResponse
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	want := map[string]int64{
		"profiles": 1, "events": 1, "exposures": 0,
		"active_feedback": 1, "active_suppressions": 1,
	}
	for key, count := range want {
		if response.InteractionCounts[key] != count {
			t.Fatalf("interaction_counts[%s] = %d, want %d: %#v", key, response.InteractionCounts[key], count, response.InteractionCounts)
		}
	}
	for _, forbidden := range []string{"status-event", "media-1", "payload_hash", "installation-1"} {
		if strings.Contains(recorder.Body.String(), forbidden) {
			t.Fatalf("status exposed interaction data %q: %s", forbidden, recorder.Body.String())
		}
	}
}

func TestInteractionRouteRejectsAdminOnlyCredentials(t *testing.T) {
	store := newInteractionStore(t)
	handler := NewService(Config{
		ReadUsername: "household", ReadPassword: "read-secret",
		AdminUsername: "operator", AdminPassword: "admin-secret",
		LegacyPersonalization: LegacyPersonalizationConfig{Enabled: true},
	}, store).Routes()
	event := interactionEvent("admin-isolation", InteractionDetailsOpen, "media-1", time.Now().UTC())
	request := httptest.NewRequest(
		http.MethodPost, "/v1/interactions", strings.NewReader(interactionRequestBody(t, event)),
	)
	request.Header.Set("Content-Type", "application/json")
	request.SetBasicAuth("operator", "admin-secret")
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusUnauthorized {
		t.Fatalf("admin credential accessed interaction route: %d %s", recorder.Code, recorder.Body.String())
	}
	assertPrivateNoStore(t, recorder)
}

func TestOpenAPIDocumentsExactInteractionContract(t *testing.T) {
	spec := string(openAPISpec)
	for _, required := range []string{
		"/v1/interactions:",
		"InteractionBatchRequest:",
		"InteractionBatchResponse:",
		"maxItems: 50",
		"model_version:",
		"media_id:",
		"item_id:",
		"undo_event_id:",
		"failure_http_status:",
		"state_applied:",
		"interaction_counts:",
		`"413":`,
		`"415":`,
		`"503":`,
		"Retry-After:",
	} {
		if !strings.Contains(spec, required) {
			t.Fatalf("OpenAPI is missing %q", required)
		}
	}
}
