package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"
)

func contextSample(now time.Time) contextEvent {
	return contextEvent{Type: "stage_dwell", EventID: fmt.Sprintf("%032x", 1), At: now.UTC(), Installation: fmt.Sprintf("%032x", 2), Session: fmt.Sprintf("%032x", 3), Journey: fmt.Sprintf("%032x", 4), Media: "1:movie:17", Surface: "home_stage", Dwell: "3_9s"}
}
func contextBatch(t *testing.T, generation int64, events ...contextEvent) string {
	t.Helper()
	b, err := json.Marshal(map[string]any{"schema_version": 1, "client_family": "tizen", "events": events, "generation": generation})
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}
func TestViewingContextAuthPrivacyAndGeneration(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	svc := NewService(Config{}, store)
	setAccountVerifierForTest(t, svc, catalogVerifierMap{"viewer": {Subject: "viewer"}})
	h := svc.Routes()
	const path = "/v1/me/viewing-context"
	req := func(method, url, body, profile string, want int) string {
		t.Helper()
		r := viewerRequest(h, method, url, body, "viewer", profile)
		if r.Code != want {
			t.Fatalf("%s %s: got %d want %d", method, url, r.Code, want)
		}
		return r.Body.String()
	}
	e := contextSample(time.Now())
	batch := contextBatch(t, 1, e)
	req("POST", path, batch, "", 404)
	before := viewerRequest(h, "GET", "/v1/me/home", "", "viewer", "")
	if strings.Contains(before.Body.String(), "viewing_context_version") {
		t.Fatal("legacy Home advertised capture")
	}
	if got := performAccountRequest(h, "GET", path, "", ""); got.Code != 401 {
		t.Fatal(got.Code)
	}
	svc.cfg.Recommendations.ViewingContext = true
	// A deployment starts with an empty process cache.
	svc.accountHomes = accountHomeCache{}
	after := viewerRequest(h, "GET", "/v1/me/home", "", "viewer", "")
	if after.Code != 200 || !strings.Contains(after.Body.String(), `"viewing_context_version":1`) || after.Header().Get("ETag") == before.Header().Get("ETag") {
		t.Fatal("Home capability/ETag")
	}
	var child, other ViewerProfile
	if err := json.Unmarshal([]byte(req("POST", "/v1/me/profiles", `{"name":"Kids","is_kids":true}`, "", 201)), &child); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal([]byte(req("POST", "/v1/me/profiles", `{"name":"Other"}`, "", 201)), &other); err != nil {
		t.Fatal(err)
	}
	req("GET", path, "", child.ID, 404)
	req("POST", path, batch, child.ID, 404)
	if strings.Contains(req("GET", "/v1/me/home", "", child.ID, 200), "viewing_context_version") {
		t.Fatal("kids Home advertised capture")
	}
	version := store.homeWrites.current(homeWriteKey{"viewer", defaultProfileID})
	req("POST", path, batch, "", 204)
	req("POST", path, batch, "", 204)
	e.Dwell = "10s_plus"
	req("POST", path, contextBatch(t, 1, e), "", 409)
	// Identical IDs on another viewer have an independent payload and lifetime.
	req("POST", path, contextBatch(t, 1, e), other.ID, 204)
	if version != store.homeWrites.current(homeWriteKey{"viewer", defaultProfileID}) {
		t.Fatal("context invalidated Home")
	}
	req("DELETE", path, "", "", 200)
	req("POST", path, batch, "", 409)
	req("PUT", path, `{"enabled":false,"generation":2}`, "", 200)
	req("POST", path, contextBatch(t, 3, e), "", 403)
	req("PUT", path, `{"enabled":true,"generation":1}`, "", 409)
	req("PUT", path, `{"enabled":true,"generation":3}`, "", 200)
	req("POST", path, batch, "", 409)
	var rows int
	if err := store.db.QueryRow("SELECT COUNT(*) FROM viewing_context_events WHERE profile_id=?", accountStorageProfileID("viewer", other.ID)).Scan(&rows); err != nil || rows != 1 {
		t.Fatal(rows, err)
	}
	req("POST", path, contextBatch(t, 4, e), "", 204)
	// Even after rollout is switched off an authenticated privacy request can purge.
	svc.cfg.Recommendations.ViewingContext = false
	req("PUT", path, `{"enabled":false,"generation":4}`, "", 200)
	if err := store.db.QueryRow("SELECT COUNT(*) FROM viewing_context_events").Scan(&rows); err != nil || rows != 1 {
		t.Fatal(rows, err)
	}
}
func TestViewingContextBoundsAndRetention(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	svc := NewService(Config{Recommendations: RecommendationConfig{ViewingContext: true}}, store)
	setAccountVerifierForTest(t, svc, catalogVerifierMap{"viewer": {Subject: "viewer"}})
	h := svc.Routes()
	now := time.Now().UTC()
	e := contextSample(now)
	batch := contextBatch(t, 1, e)
	post := func(body string, want int) {
		t.Helper()
		r := performAccountRequest(h, http.MethodPost, "/v1/me/viewing-context", body, "viewer")
		if r.Code != want {
			t.Errorf("unexpected status %d want %d", r.Code, want)
		}
	}
	for _, pair := range [][2]string{{"home_stage", "other"}, {"3_9s", "slow"}, {e.EventID, "name"}, {e.Media, "1:movie:name"}, {`"surface":`, `"query":"x","surface":`}, {`"surface":`, `"exit_kind":"back","surface":`}, {`"surface":`, `"surface":"details","surface":`}, {`"surface":`, `"display_rank":1001,"display_section_id":"home-explore","surface":`}, {`"generation":`, `"Generation":`}} {
		post(strings.Replace(batch, pair[0], pair[1], 1), 400)
	}
	post(contextBatch(t, 1), 400)
	post(contextBatch(t, 1, make([]contextEvent, contextBatchSize+1)...), 400)
	post(strings.Repeat(" ", contextBodyLimit)+batch, 413)
	for _, offset := range []time.Duration{-contextRetryWindow - time.Hour, 6 * time.Minute} {
		late := e
		late.At = now.Add(offset)
		post(contextBatch(t, 1, late), 400)
	}
	// Limits apply only to new IDs. If a batch would exceed one, nothing commits.
	events := []contextEvent{}
	for i := 0; i < contextHourlyLimit; i++ {
		v := e
		v.EventID = fmt.Sprintf("%032x", i)
		events = append(events, v)
		if len(events) == contextBatchSize {
			post(contextBatch(t, 1, events...), 204)
			events = nil
		}
	}
	if len(events) > 0 {
		post(contextBatch(t, 1, events...), 204)
	}
	post(batch, 204)
	e.EventID = fmt.Sprintf("%032x", contextHourlyLimit)
	post(contextBatch(t, 1, e), 429)
	// Erasure cannot reset the global write allowance on another device.
	deleteViewer := performAccountRequest(h, "DELETE", "/v1/me/viewing-context", "", "viewer")
	if deleteViewer.Code != 200 {
		t.Fatal(deleteViewer.Code)
	}
	post(contextBatch(t, 2, e), 429)
	profileID := accountStorageProfileID("viewer", defaultProfileID)
	if err := store.ingestContext(t.Context(), profileID, "main", profileID, 2, []contextEvent{e}, now.Add(time.Hour)); err != nil {
		t.Fatal(err)
	}
	total, err := store.pruneViewingContext(t.Context(), now.Add(contextRetention))
	if err != nil || total != 1 {
		t.Fatal(total, err)
	}
	profile := "bounded"
	_, err = store.db.Exec(`WITH RECURSIVE nums(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM nums WHERE i<?)
 INSERT INTO viewing_context_events(profile_id,catalog_namespace,catalog_profile_id,event_id,event_type,journey_id,session_id,installation_id,event_at,received_at,expires_at,payload_hash,payload)
 SELECT ?,'main','bounded',CAST(i AS TEXT),'stage_dwell','','','',0,0,?,'','' FROM nums`, contextProfileLimit, profile, now.Add(time.Hour).UnixMilli())
	if err != nil {
		t.Fatal(err)
	}
	if err := store.ingestContext(t.Context(), profile, "main", profile, 1, []contextEvent{e}, now); !errors.Is(err, errContextLimit) {
		t.Fatal(err)
	}
}
func TestContextAndStrongEventsCanArriveInEitherOrder(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	svc := NewService(Config{Recommendations: RecommendationConfig{ViewingContext: true}}, store)
	setAccountVerifierForTest(t, svc, catalogVerifierMap{"viewer": {Subject: "viewer"}})
	h := svc.Routes()
	for i, contextFirst := range []bool{true, false} {
		e := contextSample(time.Now())
		e.Type = "details_exit"
		e.Surface = "details"
		e.Dwell = "8s_plus"
		e.Exit = "back"
		e.EventID = fmt.Sprintf("%032x", 20+i)
		e.Interaction = fmt.Sprintf("%032x", 10+i)
		weak := func() {
			r := performAccountRequest(h, "POST", "/v1/me/viewing-context", contextBatch(t, 1, e), "viewer")
			if r.Code != 204 {
				t.Fatal(r.Code)
			}
		}
		strong := func() {
			body := fmt.Sprintf(`{"recommendation_events":[{"event_type":"details_open","event_id":%q,"media_id":%q,"event_at":%q,"session_id":%q,"installation_id":%q}]}`, e.Interaction, movie.ID, e.At.Format(time.RFC3339Nano), e.Session, e.Installation)
			r := performAccountRequest(h, "POST", "/v1/me/sync", body, "viewer")
			if r.Code != 200 {
				t.Fatal(r.Code)
			}
		}
		if contextFirst {
			weak()
			strong()
		} else {
			strong()
			weak()
		}
		var joined int
		err := store.db.QueryRow(`SELECT COUNT(*) FROM viewing_context_events c JOIN interaction_events i ON c.catalog_namespace='main' AND i.profile_id=c.catalog_profile_id AND i.installation_id=c.installation_id AND i.event_id=json_extract(c.payload,'$.interaction_event_id') WHERE c.event_id=?`, e.EventID).Scan(&joined)
		if err != nil || joined != 1 {
			t.Fatal(joined, err)
		}
	}
}

func TestViewingContextMigrationRoundTrip(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	// Run the actual PG migration text used in the SQLite fixture. An unrelated
	// durable table must retain its contents when only the new objects are removed.
	var before int
	if err := store.db.QueryRow("SELECT COUNT(*) FROM media").Scan(&before); err != nil || before == 0 {
		t.Fatal(err)
	}
	for _, direction := range []string{"down", "up"} {
		if _, err := store.db.Exec(sharedPostgresTestMigration("000048_viewing_context", direction)); err != nil {
			t.Fatal(direction, err)
		}
		var count int
		if err := store.db.QueryRow("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('viewing_context_preferences','viewing_context_events','viewing_context_expiry','viewing_context_journey','viewing_context_attempt')").Scan(&count); err != nil {
			t.Fatal(err)
		}
		if (direction == "down" && count != 0) || (direction == "up" && count != 5) {
			t.Fatal(direction, count)
		}
	}
	var after int
	if err := store.db.QueryRow("SELECT COUNT(*) FROM media").Scan(&after); err != nil || after != before {
		t.Fatal(after, err)
	}
}

func TestContextOptOutSpansManagedProviders(t *testing.T) {
	root, _, _, _ := newFeedFixture(t)
	var handlers []http.Handler
	for _, name := range []string{"tenant_one", "tenant_two"} {
		tenant, _, _, _ := newFeedFixture(t)
		svc := NewService(Config{Recommendations: RecommendationConfig{ViewingContext: true}}, tenant)
		svc.viewerProfileStore = root
		svc.contextNamespace = name
		setAccountVerifierForTest(t, svc, catalogVerifierMap{"viewer": {Subject: "viewer"}})
		handlers = append(handlers, svc.Routes())
	}
	call := func(catalog int, method, body string, want int) {
		t.Helper()
		r := performAccountRequest(handlers[catalog], method, "/v1/me/viewing-context", body, "viewer")
		if r.Code != want {
			t.Fatal(catalog, r.Code, want)
		}
	}
	e := contextSample(time.Now())
	batch := contextBatch(t, 1, e)
	call(0, "POST", batch, 204)
	call(1, "POST", batch, 409)
	e.EventID = fmt.Sprintf("%032x", 9)
	call(1, "POST", contextBatch(t, 1, e), 204)
	call(1, "PUT", `{"enabled":false,"generation":1}`, 200)
	call(0, "POST", batch, 403)
	var remaining int
	if err := root.db.QueryRow("SELECT COUNT(*) FROM viewing_context_events").Scan(&remaining); err != nil || remaining != 0 {
		t.Fatal(remaining, err)
	}
}

func TestViewingContextSevenVariants(t *testing.T) {
	now := time.Now()
	str := func(v any) string {
		b, err := json.Marshal(v)
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}
	for _, tc := range []struct {
		kind, surface string
		fields        map[string]any
	}{
		{"stage_dwell", "home_stage", map[string]any{"dwell_bucket": "10s_plus", "media_id": "1:movie:1", "display_section_id": "home-profile-PERSONALIZED", "display_rank": 0}},
		{"details_exit", "details", map[string]any{"dwell_bucket": "lt8s", "exit_kind": "related", "interaction_event_id": fmt.Sprintf("%032x", 8), "media_id": "1:series:7"}},
		{"attempt_end", "vod_player", map[string]any{"end_kind": "back", "start_kind": "resume", "engaged_ms": 10, "had_stall": false, "did_seek": true, "media_id": "1:movie:1"}},
		{"episode_transition", "vod_player", map[string]any{"from_media_id": "1:episode:1", "media_id": "1:episode:2", "previous_session_id": fmt.Sprintf("%032x", 5), "transition_kind": "auto_next"}},
		{"live_segment_end", "guide_preview", map[string]any{"engaged_bucket": "lt10s", "exit_kind": "expand", "segment_ordinal": 0, "media_id": "1:live:9"}},
		{"rail_pass", "home_rail", map[string]any{"display_section_id": "discover-because_you_watched", "visible_count": 3, "passed_count": 1}},
		{"search_outcome", "search", map[string]any{"outcome": "zero", "result_count_band": "0"}},
	} {
		e := contextSample(now)
		m := tc.fields
		for k, v := range map[string]any{"event_type": tc.kind, "surface": tc.surface, "event_id": e.EventID, "installation_id": e.Installation, "session_id": e.Session, "journey_id": e.Journey, "event_at": e.At} {
			m[k] = v
		}
		if _, err := parseContextEvent([]byte(str(m)), now); err != nil {
			t.Errorf("%s rejected: %v", tc.kind, err)
		}
		m["url"] = "private"
		if _, err := parseContextEvent([]byte(str(m)), now); err == nil {
			t.Errorf("unexpected field accepted by %s", tc.kind)
		}
	}
}
