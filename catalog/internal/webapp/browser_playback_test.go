package webapp

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"testing"
)

func TestBrowserPlaybackAuthorizesSourcesWithoutServingMedia(t *testing.T) {
	const provider = "https://video.example"
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer account-access-secret" {
			t.Error("source lookup was not bound to the viewer")
			http.Error(w, "", http.StatusForbidden)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		media := Media{ID: "movie", ProviderID: 17, Type: ContentMovie, Active: true, StreamURL: provider + "/private/movie.mp4"}
		switch r.URL.Path {
		case "/v1/media/movie":
		case "/v1/media/live", "/v1/media/explicit":
			media.ID, media.Type, media.ContainerExtension = "live", ContentLive, "ts"
			media.StreamURL = "http://video.example:80/live/u%2Fx/secret/1.ts"
			if strings.HasSuffix(r.URL.Path, "/explicit") {
				media.ID = "explicit"
				media.Metadata = map[string]string{"xtream:direct_source": media.StreamURL}
			}
		case "/v1/media/series":
			media.ID, media.Type, media.StreamURL = "series", ContentSeries, ""
		case "/v1/media/series/episodes/child":
			_ = json.NewEncoder(w).Encode(Episode{ID: "child", SeriesID: "series", ProviderID: 17, StreamURL: provider + "/private/episode.mp4"})
			return
		case "/v1/media/headers":
			media.Headers = map[string]string{"Authorization": "provider-secret"}
		case "/v1/media/hidden":
			media.Hidden = true
		default:
			_, _ = w.Write([]byte(`{"items":[]}`))
			return
		}
		_ = json.NewEncoder(w).Encode(media)
	}))
	defer upstream.Close()
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	var logs bytes.Buffer
	server.logger = slog.New(slog.NewJSONHandler(&logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	resolve := func(path, csrf string, signedIn bool) *httptest.ResponseRecorder {
		r := httptest.NewRequest(http.MethodPost, "http://web.test/watch/"+path, nil)
		if signedIn {
			addAuthenticatedCookie(r, server, session.ID)
		}
		r.Header.Set("X-CSRF-Token", csrf)
		w := httptest.NewRecorder()
		server.Handler().ServeHTTP(w, r)
		if w.Header().Get("Cache-Control") != "private, no-store" {
			t.Error("playback response may be cached")
		}
		return w
	}
	for _, tc := range []struct{ path, url string }{
		{"movie/source", provider + "/private/movie.mp4"},
		{"child/source?series=series", provider + "/private/episode.mp4"},
	} {
		w := resolve(tc.path, session.CSRF, true)
		var result browserSource
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &result) != nil || result.URL != tc.url || result.Delivery != "direct" {
			t.Errorf("%s produced wrong playback source/status (%d)", tc.path, w.Code)
		}
	}
	for _, tc := range []struct{ id, suffix string }{
		{"live", ".m3u8"}, {"explicit", ".ts"},
	} {
		page := hiddenPageRequest(server, &session, "/watch/"+tc.id, false)
		body := page.Body.String()
		match := regexp.MustCompile(`href="(/open/[A-Za-z0-9_-]+)"`).FindStringSubmatch(body)
		if strings.Contains(page.Header().Get("Content-Security-Policy"), "upgrade-insecure-requests") || len(match) != 2 || !strings.Contains(body, "unencrypted HTTP") || !strings.Contains(body, "browser history") || !strings.Contains(body, `rel="noopener noreferrer"`) ||
			strings.Contains(body, "video.example") || strings.Contains(body, "data-source-endpoint") || strings.Contains(body, "player.js") {
			t.Fatalf("HTTP player page exposed an invalid entry point (%d)", page.Code)
		}
		navigate := func(mode, user string, signed bool) *httptest.ResponseRecorder {
			r := httptest.NewRequest(http.MethodGet, "http://web.test"+match[1], nil)
			r.Header.Set("Sec-Fetch-Mode", mode)
			r.Header.Set("Sec-Fetch-Dest", "document")
			r.Header.Set("Sec-Fetch-User", user)
			if signed {
				addAuthenticatedCookie(r, server, session.ID)
			}
			w := httptest.NewRecorder()
			server.Handler().ServeHTTP(w, r)
			return w
		}
		w := navigate("navigate", "?1", true)
		want := "http://video.example:80/live/u%2Fx/secret/1" + tc.suffix
		if w.Code != 303 || w.Header().Get("Location") != want || w.Body.Len() != 0 || w.Header().Get("Cache-Control") != "private, no-store" || w.Header().Get("Referrer-Policy") != "no-referrer" {
			t.Errorf("%s failed native navigation (%d)", tc.id, w.Code)
		}
		observed := logs.String() + server.metrics.prometheus()
		if strings.Contains(observed, match[1]) || strings.Contains(observed, "/u%2Fx/secret") || !strings.Contains(observed, "/open/{ticket}") || !strings.Contains(observed, "/watch/{id}/source") {
			t.Error("playback observability exposed raw paths or lost route labels")
		}
		if w := navigate("cors", "?1", true); w.Code != 403 || w.Header().Get("Location") != "" {
			t.Error("XHR followed native handle")
		}
		if w := navigate("navigate", "", true); w.Code != 403 || w.Header().Get("Location") != "" {
			t.Error("speculative request followed native handle")
		}
		if w := navigate("navigate", "?1", false); w.Code != 401 || w.Header().Get("Location") != "" {
			t.Error("signed-out navigation followed native handle")
		}
	}
	for _, tc := range []struct {
		path, csrf string
		signedIn   bool
		status     int
	}{
		{"movie/source", session.CSRF, false, 401}, {"movie/source", "other", true, 403},
		{"live/source", session.CSRF, true, 409}, {"headers/source", session.CSRF, true, 422}, {"hidden/source", session.CSRF, true, 404},
	} {
		w := resolve(tc.path, tc.csrf, tc.signedIn)
		if w.Code != tc.status || strings.Contains(w.Body.String(), provider) || strings.Contains(w.Body.String(), "provider-secret") {
			t.Errorf("%s wrong error response (%d)", tc.path, w.Code)
		}
	}
	page := hiddenPageRequest(server, &session, "/watch/movie", false)
	if page.Code != 200 || !strings.Contains(page.Body.String(), `data-source-endpoint="/watch/movie/source"`) ||
		strings.Contains(page.Body.String(), provider) || strings.Contains(page.Body.String(), "/stream/") ||
		!strings.Contains(page.Header().Get("Content-Security-Policy"), "upgrade-insecure-requests") {
		t.Error("player document did not isolate its source and media policy")
	}
	boosted := hiddenPageRequest(server, &session, "/watch/movie", true)
	if boosted.Code != 204 || boosted.Header().Get("HX-Redirect") != "/watch/movie" {
		t.Error("boosted player did not request a fresh document")
	}
	browse := hiddenPageRequest(server, &session, "/media/movie", false)
	if strings.Contains(browse.Header().Get("Content-Security-Policy"), "connect-src 'self' https:") {
		t.Error("browse received player policy")
	}
	legacy := hiddenPageRequest(server, &session, "/stream/previous-ticket", false)
	if legacy.Code != http.StatusNotFound {
		t.Errorf("legacy stream route returned %d", legacy.Code)
	}
}

func TestDirectCatalogSourceUsesPublicDestinations(t *testing.T) {
	for _, host := range []string{"localhost", "intranet.local", "127.0.0.1", "192.168.0.1", "100.64.0.1", "[::1]", "internal.home.arpa", "singlehost"} {
		if _, err := directCatalogSource(Media{Type: ContentMovie, StreamURL: "https://" + host + "/video.mp4"}, nil); err == nil {
			t.Errorf("accepted local host %s", host)
		}
	}
}
