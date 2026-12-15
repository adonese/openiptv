package webapp

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

func TestPlaybackPreferencesScopedAndSemantic(t *testing.T) {
	var mu sync.Mutex
	var writes []map[string]any
	const id = "1:episode:123"
	const path = "/actions/preferences/" + id
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer account-access-secret" {
			t.Error("missing account token")
		}
		w.Header().Set("Content-Type", "application/json")
		if r.Method == http.MethodGet && r.URL.Path == "/v1/me/vod-preferences/"+id {
			fmt.Fprintf(w, `{"media_id":%q,"rating":"loved_it","audio":{"language":"ar","channels":6,"commentary":true,"index":32,"event_id":"private-event"},
				"series_subtitle":{"selection":{"kind":"EMBEDDED","embedded":{"language":"en","track_id":"avplay:text:9"}},"delay_ms":3456}}`, id)
			return
		}
		if r.Method == http.MethodPut {
			var data map[string]any
			if err := json.NewDecoder(r.Body).Decode(&data); err != nil {
				t.Error(err)
			}
			data["path"] = r.URL.Path
			mu.Lock()
			writes = append(writes, data)
			mu.Unlock()
			w.WriteHeader(http.StatusNoContent)
			return
		}
		http.NotFound(w, r)
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	expired := hiddenPageRequest(server, nil, path, false)
	if expired.Code != http.StatusUnauthorized || !strings.Contains(expired.Header().Get("Cache-Control"), "no-store") ||
		strings.Contains(expired.Header().Get("Content-Type"), "text/html") {
		t.Fatalf("missing session returned %d %q", expired.Code, expired.Header().Get("Content-Type"))
	}
	res := hiddenPageRequest(server, &session, path, false)
	body := res.Body.String()
	if res.Code != 200 || !strings.Contains(res.Header().Get("Cache-Control"), "no-store") ||
		!strings.Contains(body, `"language":"ar"`) || !strings.Contains(body, `"subtitle":"en"`) || !strings.Contains(body, `"rating":"loved_it"`) ||
		strings.Contains(body, "index") || strings.Contains(body, "private-event") || strings.Contains(body, "avplay") || strings.Contains(body, "3456") {
		t.Fatalf("read %d %s", res.Code, body)
	}
	res = hiddenPageRequest(server, &session, path+"?fields=rating", false)
	if strings.TrimSpace(res.Body.String()) != `{"rating":"loved_it"}` {
		t.Fatalf("rating %s", res.Body.String())
	}
	post := func(body, csrf string, status int) {
		t.Helper()
		req := httptest.NewRequest(http.MethodPost, "http://web.test"+path, strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-CSRF-Token", csrf)
		addAuthenticatedCookie(req, server, session.ID)
		out := httptest.NewRecorder()
		server.Handler().ServeHTTP(out, req)
		if out.Code != status {
			t.Fatalf("save %s = %d %s", body, out.Code, out.Body.String())
		}
	}
	post(`{"kind":"audio","language":"ar"}`, "", 403)
	for _, invalid := range []string{`{"kind":"audio","language":"ar","index":4}`, `{"kind":"audio","language":"off"}`, `{"kind":"subtitle","language":"und"}`,
		`{"kind":"audio","language":"ar","channels":99}`, `{"kind":"subtitle","language":"en"}{}`, `{"kind":"audio","language":"es","profile_id":"other"}`} {
		post(invalid, session.CSRF, 400)
	}
	post(`{"kind":"audio","language":"ar","description":true,"channels":6}`, session.CSRF, 204)
	post(`{"kind":"subtitle","language":"en"}`, session.CSRF, 204)
	post(`{"kind":"subtitle","language":"off"}`, session.CSRF, 204)
	mu.Lock()
	defer mu.Unlock()
	if len(writes) != 3 {
		t.Fatalf("writes %v", writes)
	}
	if writes[0]["path"] != "/v1/me/vod-preferences/"+id+"/audio" || writes[0]["language"] != "ar" || writes[0]["channels"] != float64(6) || writes[0]["description"] != true {
		t.Errorf("audio %+v", writes[0])
	}
	for i, row := range writes {
		if row["changed_at"] == nil || row["event_id"] == nil || row["profile_id"] != nil {
			t.Errorf("mutation %v", row)
		}
		if i > 0 && row["path"] != "/v1/me/subtitle-preferences/"+id {
			t.Errorf("subtitle path %v", row)
		}
	}
	if writes[1]["selection"].(map[string]any)["embedded"].(map[string]any)["language"] != "en" || writes[2]["selection"].(map[string]any)["kind"] != "OFF" {
		t.Fatalf("captions %v", writes)
	}
}
