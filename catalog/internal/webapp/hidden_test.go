package webapp

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func newHiddenAccountTestServer(t *testing.T, upstreamURL string) (*Server, Session) {
	t.Helper()
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = false
	server.api.catalogBase = upstreamURL
	server.api.readToken = "catalog-read-secret"
	id, err := randomToken(32)
	if err != nil {
		t.Fatal(err)
	}
	session := Session{
		ID: id, Subject: "hidden-viewer", Name: "Viewer", AccessToken: "account-access-secret",
		CSRF: "hidden-csrf", ExpiresAt: time.Now().Add(time.Hour), TokenExpiresAt: time.Now().Add(time.Hour),
	}
	if err := server.sessions.Create(t.Context(), session); err != nil {
		t.Fatal(err)
	}
	return server, session
}

func hiddenPageRequest(server *Server, session *Session, target string, htmx bool) *httptest.ResponseRecorder {
	request := httptest.NewRequest(http.MethodGet, "http://web.test"+target, nil)
	if session != nil {
		addAuthenticatedCookie(request, server, session.ID)
	}
	if htmx {
		request.Header.Set("HX-Request", "true")
	}
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	return response
}

func TestHiddenChannelsPageIsBoundedAndManagementOnly(t *testing.T) {
	var listRequests, mediaRequests, activeMetadata, maximumMetadata atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/v1/me/hidden-channels" {
			listRequests.Add(1)
			if r.URL.Query().Get("limit") != strconv.Itoa(hiddenManagementPageSize) {
				t.Errorf("hidden collection limit = %q", r.URL.Query().Get("limit"))
			}
			if r.Header.Get("Authorization") != "Bearer account-access-secret" {
				t.Errorf("hidden collection did not use account authorization")
			}
			items := make([]HiddenChannel, hiddenManagementPageSize)
			for index := range items {
				items[index] = HiddenChannel{MediaID: fmt.Sprintf("opaque:live:%02d", index), Hidden: true}
			}
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: items, NextCursor: "hc1.next-page"})
			return
		}
		if strings.HasPrefix(r.URL.Path, "/v1/media/") {
			mediaRequests.Add(1)
			active := activeMetadata.Add(1)
			defer activeMetadata.Add(-1)
			for previous := maximumMetadata.Load(); active > previous && !maximumMetadata.CompareAndSwap(previous, active); previous = maximumMetadata.Load() {
			}
			time.Sleep(3 * time.Millisecond)
			id := strings.TrimPrefix(r.URL.Path, "/v1/media/")
			if r.Header.Get("Authorization") != "Bearer account-access-secret" {
				t.Errorf("metadata did not use account authorization")
			}
			_ = json.NewEncoder(w).Encode(Media{
				ID: id, Type: ContentLive, Name: "Safe title " + id, Active: false, Locked: true, Hidden: true,
				StreamURL: "https://provider.invalid/private-user/private-password/stream.ts",
				LogoURL:   "https://provider.invalid/private-artwork", Plot: "private-plot-marker",
				Headers: map[string]string{"Authorization": "Bearer provider-secret-marker"},
			})
			return
		}
		http.NotFound(w, r)
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	response := hiddenPageRequest(server, &session, "/hidden-channels", false)
	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	body := response.Body.String()
	if got := strings.Count(body, "<article>"); got != hiddenManagementPageSize {
		t.Fatalf("visible rows = %d, want %d", got, hiddenManagementPageSize)
	}
	if listRequests.Load() != 1 || mediaRequests.Load() != hiddenManagementPageSize {
		t.Fatalf("upstream requests: collection=%d metadata=%d", listRequests.Load(), mediaRequests.Load())
	}
	if got := maximumMetadata.Load(); got > hiddenMetadataConcurrency {
		t.Fatalf("metadata concurrency = %d, maximum is %d", got, hiddenMetadataConcurrency)
	}
	for _, forbidden := range []string{
		"private-user", "private-password", "private-artwork", "private-plot-marker", "provider-secret-marker",
		"account-access-secret", "catalog-read-secret", `href="/watch/`, `href="/media/`, `/image/`,
	} {
		if strings.Contains(body, forbidden) {
			t.Errorf("management page leaked %q", forbidden)
		}
	}
	for _, required := range []string{
		`action="/actions/hide/opaque:live:00"`, `hx-post="/actions/hide/opaque:live:00"`,
		`hx-target="closest article"`, `hx-swap="outerHTML"`, `name="action" value="remove"`,
		`name="csrf" value="hidden-csrf"`, `href="/hidden-channels?cursor=hc1.next-page"`,
		"Safe title opaque:live:00",
	} {
		if !strings.Contains(body, required) {
			t.Errorf("management page lacks %q", required)
		}
	}
	if response.Header().Get("Cache-Control") != "private, no-store" {
		t.Errorf("Cache-Control = %q", response.Header().Get("Cache-Control"))
	}
}

func TestHiddenChannelsFiltersTombstonesWithoutRefillAndKeepsNextPage(t *testing.T) {
	var requests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.URL.Path != "/v1/me/hidden-channels" || r.URL.Query().Get("cursor") != "hc1.current-page" {
			t.Errorf("unexpected upstream request %s", r.URL.RequestURI())
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(HiddenChannelPage{
			Items: []HiddenChannel{{MediaID: "opaque:live:restored", Hidden: false}}, NextCursor: "hc1.older-page",
		})
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	response := hiddenPageRequest(server, &session, "/hidden-channels?cursor=hc1.current-page", true)
	body := response.Body.String()
	if response.Code != http.StatusOK || !strings.HasPrefix(body, "<title>") {
		t.Fatalf("HTMX response = %d %s", response.Code, body)
	}
	if requests.Load() != 1 || strings.Contains(body, "<article>") {
		t.Fatalf("tombstone page made %d requests or rendered a tombstone: %s", requests.Load(), body)
	}
	if !strings.Contains(body, "No hidden channels on this page") || !strings.Contains(body, "cursor=hc1.older-page") {
		t.Fatalf("empty page lost its continuation: %s", body)
	}
}

func TestHiddenChannelsUnavailableMetadataStillAllowsClearingHiddenState(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/v1/me/hidden-channels" {
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: []HiddenChannel{
				{MediaID: "opaque:live:gone", Hidden: true},
				{MediaID: "opaque:live:wrong-type", Hidden: true},
			}})
			return
		}
		if strings.HasSuffix(r.URL.Path, "wrong-type") {
			_ = json.NewEncoder(w).Encode(Media{ID: "opaque:live:wrong-type", Type: ContentMovie, Name: "restricted-movie-title"})
			return
		}
		http.NotFound(w, r)
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	response := hiddenPageRequest(server, &session, "/hidden-channels", false)
	body := response.Body.String()
	if response.Code != http.StatusOK || strings.Count(body, "<h2>Unavailable channel</h2>") != 2 {
		t.Fatalf("unavailable metadata response = %d %s", response.Code, body)
	}
	if strings.Contains(body, "restricted-movie-title") || strings.Count(body, `name="action" value="remove"`) != 2 {
		t.Fatalf("unavailable entries leaked details or lost restore actions: %s", body)
	}
}

func TestHiddenChannelsRejectsOversizedPageAndInvalidCursor(t *testing.T) {
	var requests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests.Add(1)
		w.Header().Set("Content-Type", "application/json")
		items := make([]HiddenChannel, hiddenManagementPageSize+1)
		for index := range items {
			items[index] = HiddenChannel{MediaID: fmt.Sprintf("opaque:live:%d", index), Hidden: true}
		}
		_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: items})
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	for _, query := range []string{"?cursor=one&cursor=two", "?cursor=" + strings.Repeat("a", maximumHiddenCursorLength+1)} {
		response := hiddenPageRequest(server, &session, "/hidden-channels"+query, false)
		if response.Code != http.StatusBadRequest {
			t.Errorf("invalid cursor status = %d", response.Code)
		}
	}
	if requests.Load() != 0 {
		t.Fatalf("invalid cursor reached upstream %d times", requests.Load())
	}
	response := hiddenPageRequest(server, &session, "/hidden-channels", false)
	if response.Code != http.StatusBadGateway || strings.Contains(response.Body.String(), "<article>") {
		t.Fatalf("oversized upstream page = %d %s", response.Code, response.Body.String())
	}
	if requests.Load() != 1 {
		t.Fatalf("oversized page triggered metadata requests: %d total", requests.Load())
	}
}

func TestHiddenChannelsRequiresAccountAndPreviewHasNoActions(t *testing.T) {
	var upstreamRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		upstreamRequests.Add(1)
		w.WriteHeader(http.StatusInternalServerError)
	}))
	t.Cleanup(upstream.Close)
	server, _ := newHiddenAccountTestServer(t, upstream.URL)

	unauthenticated := hiddenPageRequest(server, nil, "/hidden-channels", true)
	if unauthenticated.Code != http.StatusUnauthorized || unauthenticated.Header().Get("HX-Redirect") == "" {
		t.Fatalf("unauthenticated response = %d, redirect=%q", unauthenticated.Code, unauthenticated.Header().Get("HX-Redirect"))
	}
	for _, preview := range []string{"demo", "catalog"} {
		server.config.Demo = preview == "demo"
		server.config.CatalogPreview = preview == "catalog"
		response := hiddenPageRequest(server, nil, "/hidden-channels", false)
		body := response.Body.String()
		if response.Code != http.StatusOK || !strings.Contains(body, "unavailable in this preview") {
			t.Errorf("%s preview response = %d %s", preview, response.Code, body)
		}
		if strings.Contains(body, `name="action"`) || strings.Contains(body, "/actions/hide/") {
			t.Errorf("%s preview rendered mutation controls", preview)
		}
	}
	if upstreamRequests.Load() != 0 {
		t.Fatalf("unauthenticated/preview pages made %d upstream requests", upstreamRequests.Load())
	}
}

func TestHiddenUnhideUsesExistingMutationAndInvalidatesAccountCache(t *testing.T) {
	var mutations atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mutations.Add(1)
		if r.Method != http.MethodDelete || r.URL.Path != "/v1/me/hidden-channels/opaque:live:one" {
			t.Errorf("mutation = %s %s", r.Method, r.URL.Path)
		}
		if r.Header.Get("Authorization") != "Bearer account-access-secret" {
			t.Errorf("unhide used incorrect authorization")
		}
		var body map[string]any
		err := json.NewDecoder(r.Body).Decode(&body)
		eventID, _ := body["event_id"].(string)
		changedAt, _ := body["changed_at"].(string)
		if err != nil || eventID == "" || changedAt == "" {
			t.Errorf("unhide mutation body = %#v, err=%v", body, err)
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	server.hiddenCache[session.ID] = cachedHidden{items: map[string]bool{"opaque:live:one": true}, expiresAt: time.Now().Add(time.Minute)}

	for _, csrf := range []string{"wrong-csrf", session.CSRF} {
		form := url.Values{"csrf": {csrf}, "action": {"remove"}}
		request := httptest.NewRequest(http.MethodPost, "http://web.test/actions/hide/opaque:live:one", strings.NewReader(form.Encode()))
		request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		request.Header.Set("HX-Request", "true")
		addAuthenticatedCookie(request, server, session.ID)
		response := httptest.NewRecorder()
		server.Handler().ServeHTTP(response, request)
		if csrf != session.CSRF {
			if response.Code != http.StatusForbidden || mutations.Load() != 0 {
				t.Fatalf("invalid CSRF response=%d mutations=%d", response.Code, mutations.Load())
			}
			if _, exists := server.hiddenCache[session.ID]; !exists {
				t.Fatal("invalid CSRF invalidated account cache")
			}
			continue
		}
		if response.Code != http.StatusOK || response.Body.Len() != 0 || mutations.Load() != 1 {
			t.Fatalf("valid unhide response=%d bytes=%d mutations=%d", response.Code, response.Body.Len(), mutations.Load())
		}
		if _, exists := server.hiddenCache[session.ID]; exists {
			t.Fatal("successful unhide did not invalidate the account hidden cache")
		}
	}

	form := url.Values{"csrf": {session.CSRF}, "action": {"remove"}}
	request := httptest.NewRequest(http.MethodPost, "http://web.test/actions/hide/opaque:live:one", strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("Referer", "http://web.test/hidden-channels")
	addAuthenticatedCookie(request, server, session.ID)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusSeeOther || response.Header().Get("Location") != "/hidden-channels" {
		t.Fatalf("plain form fallback = %d %q", response.Code, response.Header().Get("Location"))
	}
}

func TestHideAddRejectsUnavailableOrNonLiveMediaBeforeMutation(t *testing.T) {
	var mutations atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodGet && strings.HasPrefix(r.URL.Path, "/v1/media/"):
			id := strings.TrimPrefix(r.URL.Path, "/v1/media/")
			media := Media{ID: id, Type: ContentLive, Name: id, Active: true}
			switch id {
			case "locked":
				media.Locked = true
			case "hidden":
				media.Hidden = true
			case "movie":
				media.Type = ContentMovie
			case "inactive":
				media.Active = false
			}
			_ = json.NewEncoder(w).Encode(media)
		case r.Method == http.MethodGet && r.URL.Path == "/v1/me/hidden-channels":
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{})
		case r.Method == http.MethodPut && strings.HasPrefix(r.URL.Path, "/v1/me/hidden-channels/"):
			mutations.Add(1)
			w.WriteHeader(http.StatusNoContent)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	hide := func(id, action string) *httptest.ResponseRecorder {
		t.Helper()
		form := url.Values{"csrf": {session.CSRF}, "action": {action}}
		request := httptest.NewRequest(http.MethodPost, "http://web.test/actions/hide/"+id, strings.NewReader(form.Encode()))
		request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		request.Header.Set("HX-Request", "true")
		addAuthenticatedCookie(request, server, session.ID)
		response := httptest.NewRecorder()
		server.Handler().ServeHTTP(response, request)
		return response
	}

	for _, id := range []string{"locked", "hidden", "movie", "inactive"} {
		if response := hide(id, "add"); response.Code != http.StatusNotFound {
			t.Fatalf("hide %s status=%d body=%s", id, response.Code, response.Body.String())
		}
	}
	if response := hide("visible", "bogus"); response.Code != http.StatusBadRequest {
		t.Fatalf("invalid action status=%d body=%s", response.Code, response.Body.String())
	}
	if mutations.Load() != 0 {
		t.Fatalf("unavailable media reached mutation endpoint %d time(s)", mutations.Load())
	}
	if response := hide("visible", "add"); response.Code != http.StatusOK || mutations.Load() != 1 {
		t.Fatalf("visible live hide status=%d mutations=%d body=%s", response.Code, mutations.Load(), response.Body.String())
	}
}

func TestHiddenManagementTitleIsBoundedAndDropsControlCharacters(t *testing.T) {
	if got := hiddenManagementTitle("  News\n\x00 channel  "); got != "News channel" {
		t.Fatalf("sanitized title = %q", got)
	}
	title := hiddenManagementTitle(strings.Repeat("界", 10_000))
	if got := len([]rune(title)); got != 180 || !strings.HasSuffix(title, "…") {
		t.Fatalf("bounded title runes=%d suffix=%q", got, title[len(title)-3:])
	}
}

func TestHiddenSetCannotRepopulateCacheAcrossMutationEpoch(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	var requests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/me/hidden-channels" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		if requests.Add(1) == 1 {
			once.Do(func() { close(started) })
			<-release
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{})
			return
		}
		_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: []HiddenChannel{{MediaID: "opaque:live:newly-hidden", Hidden: true}}})
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	type result struct {
		items map[string]bool
		err   error
	}
	resultReady := make(chan result, 1)
	go func() {
		items, err := server.hiddenSet(context.Background(), &session)
		resultReady <- result{items: items, err: err}
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("initial hidden-channel read did not start")
	}

	// This is the cache-linearization step performed only after a successful
	// account mutation. The in-flight older projection must not survive it.
	server.hiddenMu.Lock()
	server.hiddenEpoch[session.ID]++
	delete(server.hiddenCache, session.ID)
	server.hiddenMu.Unlock()
	close(release)

	select {
	case result := <-resultReady:
		if result.err != nil {
			t.Fatalf("hiddenSet() error = %v", result.err)
		}
		if !result.items["opaque:live:newly-hidden"] {
			t.Fatalf("hiddenSet() returned stale projection: %#v", result.items)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("hiddenSet() did not retry after the mutation")
	}
	if requests.Load() != 2 {
		t.Fatalf("hidden projection requests = %d, want one stale read and one retry", requests.Load())
	}
	if cached, ok := server.cachedBoolSet(server.hiddenCache, session.ID); !ok || !cached["opaque:live:newly-hidden"] {
		t.Fatalf("cache contains stale projection: %#v, ok=%v", cached, ok)
	}
}

func TestHiddenMutationDoesNotInvalidateAnotherSessionsInflightLoad(t *testing.T) {
	var requests atomic.Int32
	var once sync.Once
	started := make(chan struct{})
	release := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/me/hidden-channels" {
			http.NotFound(w, r)
			return
		}
		requests.Add(1)
		once.Do(func() { close(started) })
		<-release
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: []HiddenChannel{{MediaID: "live-for-b", Hidden: true}}})
	}))
	t.Cleanup(upstream.Close)
	server, sessionB := newHiddenAccountTestServer(t, upstream.URL)
	sessionAID := "independent-session-a"

	type result struct {
		items map[string]bool
		err   error
	}
	resultReady := make(chan result, 1)
	go func() {
		items, err := server.hiddenSet(context.Background(), &sessionB)
		resultReady <- result{items: items, err: err}
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("session B hidden-channel read did not start")
	}

	server.hiddenMu.Lock()
	server.hiddenEpoch[sessionAID]++
	delete(server.hiddenCache, sessionAID)
	server.hiddenMu.Unlock()
	close(release)

	select {
	case result := <-resultReady:
		if result.err != nil || !result.items["live-for-b"] {
			t.Fatalf("session B projection = %#v, err=%v", result.items, result.err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("session B hidden-channel read did not finish")
	}
	if requests.Load() != 1 {
		t.Fatalf("unrelated mutation amplified session B reads to %d", requests.Load())
	}
}
