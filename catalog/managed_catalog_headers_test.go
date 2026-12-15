package main

import (
	"context"
	"encoding/json"
	"fmt"
	"maps"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestManagedCatalogSourceHeaderValidation(t *testing.T) {
	for _, test := range []struct {
		name  string
		extra map[string]string
	}{
		{"invalid name", map[string]string{"header.Bad Name": "value"}},
		{"empty name", map[string]string{"header.": "value"}},
		{"duplicate", map[string]string{"header.X-Device": "one", "header.x-device": "two"}},
		{"header injection", map[string]string{"header.Authorization": "value\r\nX-Evil: yes"}},
		{"header control", map[string]string{"header.Cookie": "value\x00"}},
		{"user agent injection", map[string]string{"user_agent": "\r\n"}},
		{"oversized", map[string]string{"header.Cookie": strings.Repeat("x", 8193)}},
	} {
		t.Run(test.name, func(t *testing.T) {
			if _, err := managedCatalogSourceHeaders(ManagedCatalogConfiguration{Extra: test.extra}); err != ErrManagedCatalogProviderInvalid {
				t.Fatalf("invalid headers accepted: %v", err)
			}
		})
	}
	for _, name := range []string{"Host", "Connection", "Proxy-Connection", "Keep-Alive", "Proxy-Authenticate", "Proxy-Authorization", "TE", "Trailer", "Transfer-Encoding", "Upgrade", "Content-Length", "X-OpenIPTV-Provider-ID", "x-openiptv-provider-revision", "Sec-Fetch-Site", "X-Forwarded-For"} {
		t.Run(name, func(t *testing.T) {
			if _, err := managedCatalogSourceHeaders(ManagedCatalogConfiguration{Extra: map[string]string{"header." + name: "value"}}); err != ErrManagedCatalogProviderInvalid {
				t.Fatalf("reserved header accepted: %v", err)
			}
		})
	}
	large := make(map[string]string)
	for index := range 16 {
		large[fmt.Sprintf("header.X-Custom-%02d", index)] = strings.Repeat("x", 2048)
	}
	if _, err := managedCatalogSourceHeaders(ManagedCatalogConfiguration{Extra: large}); err != ErrManagedCatalogProviderInvalid {
		t.Fatalf("aggregate header size accepted: %v", err)
	}
	large["header.X-Custom-00"] = "shorter"
	if _, err := managedCatalogSourceHeaders(ManagedCatalogConfiguration{Extra: large}); err != nil {
		t.Fatalf("bounded aggregate header size rejected: %v", err)
	}
	for _, test := range []struct {
		extra map[string]string
		want  string
	}{
		{nil, managedDefaultUserAgent},
		{map[string]string{"user_agent": "LivingRoom/1.0"}, "LivingRoom/1.0"},
		{map[string]string{"user_agent": "LivingRoom/1.0", "header.user-agent": "Custom/2.0"}, "Custom/2.0"},
		{map[string]string{"header.User-Agent": ""}, ""},
	} {
		headers, err := managedCatalogSourceHeaders(ManagedCatalogConfiguration{Extra: test.extra})
		if err != nil || headers["User-Agent"] != test.want {
			t.Fatalf("user agent=%q want=%q err=%v", headers["User-Agent"], test.want, err)
		}
	}
}

func TestManagedSourceHeadersStayAccountScopedAndOutOfDurableState(t *testing.T) {
	var callsMu sync.Mutex
	calls := make(map[string]map[string]int)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		subject := r.URL.Query().Get("username")
		if subject != "alice" && subject != "bob" {
			t.Error("unexpected upstream account")
			w.WriteHeader(http.StatusForbidden)
			return
		}
		for name, want := range managedHeaderFixture(subject) {
			if got := r.Header.Get(name); got != want {
				t.Errorf("%s upstream header %s=%q want=%q", subject, name, got, want)
			}
		}
		if r.Header.Get(managedCatalogProviderHeader) != "" || strings.Contains(r.Header.Get("Authorization"), "platform-") || r.Header.Get("X-Operator") != "" {
			t.Error("platform/operator headers reached upstream")
		}
		action := r.URL.Query().Get("action")
		callsMu.Lock()
		if calls[subject] == nil {
			calls[subject] = make(map[string]int)
		}
		calls[subject][action]++
		callsMu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/xmltv.php":
			w.Header().Set("Content-Type", "application/xml")
			_, _ = w.Write([]byte(`<tv></tv>`))
			return
		case action == "":
			// The sync preflight reads the subscription with the same headers.
			_, _ = w.Write([]byte(`{"user_info":{"auth":1,"status":"Active"},"server_info":{"timezone":"UTC"}}`))
			return
		}
		switch action {
		case "get_live_categories", "get_vod_categories", "get_series_categories":
			_, _ = w.Write([]byte(`[{"category_id":"shared","category_name":"General"}]`))
		case "get_live_streams", "get_vod_streams", "get_series":
			_, _ = w.Write([]byte(`[{"stream_id":"shared","series_id":"shared","name":"Shared ID","category_id":"shared","duration_secs":600}]`))
		case "get_vod_info":
			_, _ = w.Write([]byte(`{"info":{"plot":"Details"}}`))
		case "get_series_info":
			_, _ = w.Write([]byte(`{"episodes":{"1":[{"id":"shared","title":"Episode","episode_num":1}]}}`))
		default:
			t.Errorf("unexpected action %s", action)
			w.WriteHeader(http.StatusBadRequest)
		}
	}))
	defer upstream.Close()
	rootStore, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example", UserAgent: "operator-agent", managedSourceHeaders: map[string]string{"X-Operator": "private"}}, rootStore)
	root.accountVerifier = catalogVerifierMap{"platform-alice": {Subject: "alice"}, "platform-bob": {Subject: "bob"}}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	manager.fetch = func(_ context.Context, _, _, subject string) ([]ManagedCatalogProvider, error) {
		extra := map[string]string{"user_agent": subject + "-agent"}
		for name, value := range managedHeaderFixture(subject) {
			if name != "User-Agent" {
				extra["header."+name] = value
			}
		}
		return []ManagedCatalogProvider{{ID: testManagedRouterProviderID, Kind: "xtream", Revision: 1, Configuration: ManagedCatalogConfiguration{Endpoint: upstream.URL, Username: subject, Password: "password", Extra: extra}}}, nil
	}
	stores := make(map[string]*Store)
	manager.newRuntime = func(ctx context.Context, cfg Config, _ *Store, subject, _ string) (*TenantRuntime, error) {
		if cfg.UserAgent != "" || !maps.Equal(cfg.managedSourceHeaders, managedHeaderFixture(subject)) {
			t.Fatal("source headers were not isolated in runtime config")
		}
		store, _, _, _ := newFeedFixture(t)
		service := NewService(cfg, store)
		// The client must own a copy, even if its caller later changes a map.
		cfg.managedSourceHeaders["X-Device"] = "caller-mutated"
		if err := service.Sync(ctx, "source-header-test"); err != nil {
			t.Fatal(err)
		}
		if err := store.SetAccountCatalogAccess(ctx, subject, true); err != nil {
			t.Fatal(err)
		}
		scope, err := store.EnsureAccountScope(ctx, subject)
		if err != nil {
			t.Fatal(err)
		}
		if _, _, err := store.AccountPutProgress(ctx, scope, stableMediaID(1, ContentMovie, "shared"), ProgressMutationRequest{PositionMS: 60_000, DurationMS: 600_000, EventID: "progress", PlayedAt: time.Now().UTC()}); err != nil {
			t.Fatal(err)
		}
		stores[subject] = store
		return &TenantRuntime{Service: service, Handler: service.Routes(), cancel: func() {}}, nil
	}
	handler := manager.Handler()
	seriesID := stableMediaID(1, ContentSeries, "shared")
	movieID := stableMediaID(1, ContentMovie, "shared")
	episodeID := stableMediaID(1, MediaTypeEpisode, "shared")
	favoriteTime := time.Now().UTC().Format(time.RFC3339Nano)
	for _, subject := range []string{"alice", "bob", "alice"} {
		token := "platform-" + subject
		for _, path := range []string{
			"/v1/catalog", "/v1/media", "/v1/media/" + movieID, "/v1/media/" + seriesID,
			"/v1/media/" + seriesID + "/episodes", "/v1/media/" + seriesID + "/episodes/" + episodeID,
			"/v1/me/home", "/v1/me/continue-watching",
		} {
			response := performAccountRequest(handler, http.MethodGet, path, "", token)
			assertManagedPlaybackHeaders(t, response, subject, path)
		}
		favorite := fmt.Sprintf(`{"event_id":"favorite-%s","installation_id":"tv","session_id":"session","event_at":%q}`, subject, favoriteTime)
		response := performAccountRequest(handler, http.MethodPut, "/v1/me/favorites/"+movieID, favorite, token)
		assertManagedPlaybackHeaders(t, response, subject, "favorite mutation")
		response = performAccountRequest(handler, http.MethodGet, "/v1/me/favorites", "", token)
		assertManagedPlaybackHeaders(t, response, subject, "favorites")
	}
	for subject, store := range stores {
		for _, table := range []string{"media", "episodes"} {
			var count int
			if err := store.db.QueryRow(`SELECT COUNT(*) FROM ` + table + ` WHERE headers_json<>'{}' AND headers_json<>'' AND headers_json<>'null'`).Scan(&count); err != nil || count != 0 {
				t.Fatalf("%s persisted source headers in %s: count=%d err=%v", subject, table, count, err)
			}
		}
		for _, value := range managedHeaderFixture(subject) {
			var count int
			if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs WHERE input_json LIKE ?`, "%"+value+"%").Scan(&count); err != nil || count != 0 {
				t.Fatalf("%s persisted source headers in workflow payloads: count=%d err=%v", subject, count, err)
			}
		}
		callsMu.Lock()
		for _, action := range []string{"get_live_categories", "get_vod_categories", "get_series_categories", "get_live_streams", "get_vod_streams", "get_series", "get_vod_info", "get_series_info"} {
			if calls[subject][action] == 0 {
				t.Errorf("%s did not exercise %s headers", subject, action)
			}
		}
		callsMu.Unlock()
	}
}

func TestManagedPlaybackHeadersDoNotMutateSharedResponses(t *testing.T) {
	service := &Service{upstream: NewXtreamClient(Config{managedSourceHeaders: managedHeaderFixture("alice")})}
	empty := service.feedWithPlaybackHeaders(FeedResponse{Sections: []FeedSection{}})
	if empty.Sections == nil {
		t.Fatal("empty sections changed from [] to null")
	}
	empty = service.feedWithPlaybackHeaders(FeedResponse{Sections: []FeedSection{{Items: []FeedItem{}}}})
	if empty.Sections[0].Items == nil {
		t.Fatal("empty section items changed from [] to null")
	}
	media := &Media{Headers: map[string]string{"User-Agent": "previous-source"}}
	episode := &Episode{Headers: map[string]string{"User-Agent": "previous-source"}}
	feed := FeedResponse{Sections: []FeedSection{{Items: []FeedItem{{Media: media, ParentSeries: media, Episode: episode}}}}}
	var workers sync.WaitGroup
	for _, subject := range []string{"alice", "bob"} {
		workers.Add(1)
		go func() {
			defer workers.Done()
			s := &Service{upstream: NewXtreamClient(Config{managedSourceHeaders: managedHeaderFixture(subject)})}
			for range 20 {
				response := s.feedWithPlaybackHeaders(feed)
				item := response.Sections[0].Items[0]
				for _, headers := range []map[string]string{item.Media.Headers, item.ParentSeries.Headers, item.Episode.Headers} {
					if !maps.Equal(headers, managedHeaderFixture(subject)) {
						t.Error("shared response received another source's headers")
					}
					headers["Authorization"] = "mutated by consumer"
				}
			}
		}()
	}
	workers.Wait()
	if len(media.Headers) != 1 || len(episode.Headers) != 1 || media.Headers["User-Agent"] != "previous-source" || episode.Headers["User-Agent"] != "previous-source" {
		t.Fatal("response overlay mutated reusable catalog models")
	}
}

func managedHeaderFixture(subject string) map[string]string {
	return map[string]string{"User-Agent": subject + "-agent", "Authorization": "Bearer provider-" + subject, "Cookie": "provider-session=" + subject, "X-Device": subject + "-device"}
}

func assertManagedPlaybackHeaders(t *testing.T, response *httptest.ResponseRecorder, subject, path string) {
	t.Helper()
	if response.Code != http.StatusOK {
		t.Fatalf("%s %s status=%d body=%s", subject, path, response.Code, response.Body.String())
	}
	var payload any
	if err := json.Unmarshal(response.Body.Bytes(), &payload); err != nil {
		t.Fatal(err)
	}
	count := 0
	var visit func(any)
	visit = func(value any) {
		switch v := value.(type) {
		case map[string]any:
			if v["category_remote_id"] != nil || v["series_remote_id"] != nil {
				count++
				headers, ok := v["headers"].(map[string]any)
				want := managedHeaderFixture(subject)
				if !ok || len(headers) != len(want) {
					t.Fatalf("%s %s omitted playback headers", subject, path)
				}
				for name, expected := range want {
					if headers[name] != expected {
						t.Errorf("%s %s header %s=%v want=%s", subject, path, name, headers[name], expected)
					}
				}
			}
			for _, nested := range v {
				visit(nested)
			}
		case []any:
			for _, nested := range v {
				visit(nested)
			}
		}
	}
	visit(payload)
	if count == 0 {
		t.Fatalf("%s %s did not exercise a playable response", subject, path)
	}
}

func TestLegacyOwnerXtreamReuseRequiresMatchingSourceHeaders(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	if _, err := store.db.Exec(`INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at) VALUES('owner','default','default',1,1)`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO default_owner_migrations(migration_id,owner_subject,phase,source_digest,started_at,updated_at,completed_at) VALUES('owner','owner','COMPLETE','',1,1,1)`); err != nil {
		t.Fatal(err)
	}
	root := NewService(Config{UpstreamBaseURL: "https://provider.example", UpstreamUsername: "owner", UpstreamPassword: "private", UserAgent: managedDefaultUserAgent}, store)
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	provider := ManagedCatalogProvider{ID: testManagedRouterProviderID, Kind: "xtream", Revision: 1, Configuration: ManagedCatalogConfiguration{Endpoint: root.cfg.UpstreamBaseURL, Username: "owner", Password: "private"}}
	for _, test := range []struct {
		extra map[string]string
		match bool
	}{
		{nil, true},
		{map[string]string{"user_agent": managedDefaultUserAgent}, true},
		{map[string]string{"user_agent": "Changed-UA"}, false},
		{map[string]string{"header.Authorization": "Bearer source-private"}, false},
		{map[string]string{"header.user-agent": "Changed-UA"}, false},
	} {
		provider.Configuration.Extra = test.extra
		got, err := manager.legacyOwnerSource(t.Context(), "owner", provider.ID, []ManagedCatalogProvider{provider})
		if err != nil || got != test.match {
			t.Fatalf("legacy transport match=%t want=%t err=%v", got, test.match, err)
		}
	}
}
