package webapp

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"sync/atomic"
	"testing"
)

func TestTVFormsUseAccountCatalogAndProtectSubmission(t *testing.T) {
	const movie = "1:movie:9"
	var online atomic.Bool
	online.Store(true)
	var commands atomic.Int32
	var key string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/me/devices", "/v1/me/devices/den/commands":
			if r.Header.Get("Authorization") != "Bearer account-access-secret" || r.Header.Get("X-OpenIPTV-Provider-ID") != "source" || r.Header.Get("X-OpenIPTV-Profile-ID") != "child" {
				t.Errorf("missing viewer binding on %s", r.URL.Path)
			}
			if r.Method == "GET" {
				if !online.Load() {
					w.Write([]byte(`{"devices":[]}`))
					return
				}
				w.Write([]byte(`{"devices":[{"installation_id":"den","name":"Family TV","capabilities":["play","search"]}]}`))
				return
			}
			commands.Add(1)
			var body map[string]any
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil || r.Header.Get("Idempotency-Key") != key {
				t.Errorf("unexpected TV request %v, %v", body, err)
			}
			if body["type"] == "play" && (len(body) != 3 || body["media_id"] != movie || body["position_ms"] != float64(45000)) || body["type"] == "search" && (len(body) != 2 || body["query"] != "العائلة") {
				t.Errorf("payload %v", body)
			}
			w.WriteHeader(202)
		case "/v1/me/progress/" + movie:
			w.Write([]byte(`{"media_id":"1:movie:9","position_ms":45000}`))
		case "/v1/media/" + movie:
			w.Write([]byte(`{"id":"1:movie:9","type":"MOVIE","name":"Film","active":true,"stream_url":"https://private.invalid/credentials"}`))
		default:
			w.Write([]byte(`{"items":[]}`))
		}
	}))
	defer upstream.Close()
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	session.CatalogProviderID = "source"
	session.ViewerProfileID = "child"
	if err := server.sessions.Update(t.Context(), session); err != nil {
		t.Fatal(err)
	}
	keyPattern := regexp.MustCompile(`name="key" value="([^"]+)"`)
	for _, tc := range []struct{ page, label, action, field, value string }{
		{"/media/" + movie, "Play on TV", "play", "media_id", movie},
		{"/search", "Type on TV", "search", "query", "العائلة"},
	} {
		resp := hiddenPageRequest(server, &session, tc.page, false)
		html := resp.Body.String()
		if resp.Code != 200 || !strings.Contains(html, tc.label) || !strings.Contains(html, "Family TV") || strings.Contains(html, "private.invalid") || strings.Contains(html, session.AccessToken) {
			t.Fatalf("TV form missing or leaking upstream data on %s, status %d", tc.page, resp.Code)
		}
		match := keyPattern.FindStringSubmatch(html)
		if len(match) != 2 || !isUUIDV4(match[1]) {
			t.Fatal("missing idempotency key")
		}
		key = match[1]
		post := func(csrf string) *httptest.ResponseRecorder {
			form := url.Values{"csrf": {csrf}, "key": {key}, "device": {"den"}, "type": {tc.action}, tc.field: {tc.value}}
			if tc.action == "play" {
				if !strings.Contains(html, `name="position_ms" value="45000"`) {
					t.Fatal("remote form missing resume position")
				}
				form.Set("position_ms", "45000")
			}
			req := httptest.NewRequest("POST", "http://web.test/actions/tv", strings.NewReader(form.Encode()))
			req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
			addAuthenticatedCookie(req, server, session.ID)
			w := httptest.NewRecorder()
			server.Handler().ServeHTTP(w, req)
			return w
		}
		before := commands.Load()
		if w := post("bad"); w.Code != 403 || commands.Load() != before {
			t.Fatal("CSRF failure forwarded a command")
		}
		if w := post(session.CSRF); w.Code != 303 || w.Header().Get("Location") != tc.page+"?tv=queued" || commands.Load() != before+1 {
			t.Fatalf("send %s: %d %s", tc.page, w.Code, w.Body.String())
		}
	}
	online.Store(false)
	for _, page := range []string{"/media/" + movie, "/search"} {
		resp := hiddenPageRequest(server, &session, page, false)
		if resp.Code != 200 || strings.Contains(resp.Body.String(), `action="/actions/tv"`) {
			t.Fatal("offline device form on", page)
		}
	}
}
