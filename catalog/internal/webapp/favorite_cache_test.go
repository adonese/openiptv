package webapp

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestFavoriteSetFollowsOnlyConfirmedCopiesInOneRead(t *testing.T) {
	var reads atomic.Int32
	m := Media{ID: "movie:a", Name: "A", Type: ContentMovie, RemoteID: "a", ProviderID: 1, Generation: 8}
	m.ExactWork = &ExactWork{RootIDs: []string{m.ID, "movie:b"}}
	root := &m.ExactWork.Root
	root.ID, root.MediaType, root.RemoteID, root.ProviderID, root.Name, root.CurrentGeneration = m.ID, m.Type, m.RemoteID, 1, m.Name, 8
	changed := m
	changed.ID, changed.Generation = "movie:c", 9
	changed.ExactWork = &ExactWork{Root: *root, RootIDs: []string{changed.ID, "movie:d"}}
	changed.ExactWork.Root.ID = changed.ID
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reads.Add(1)
		if r.URL.Path != "/v1/me/favorites" {
			t.Errorf("unexpected extra lookup %s", r.URL.Path)
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(FavoritePage{Items: []Favorite{{MediaID: m.ID, Media: &m}, {MediaID: changed.ID, Media: &changed}}})
	}))
	defer upstream.Close()
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	for range 2 {
		set, err := server.favoriteSet(t.Context(), &session)
		if err != nil || !set[m.ID] || !set["movie:b"] || !set[changed.ID] || set["movie:d"] {
			t.Fatalf("unexpected copies %v %v", set, err)
		}
		delete(set, "movie:b")
	}
	if reads.Load() != 1 {
		t.Fatalf("loaded the favorites list %d times", reads.Load())
	}
}

func TestFavoriteMutationDoesNotExportAuthenticationSessionBearer(t *testing.T) {
	var downstreamSessionID string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/v1/media/opaque:movie:favorite":
			_ = json.NewEncoder(w).Encode(Media{
				ID: "opaque:movie:favorite", Type: ContentMovie, Name: "Favorite", Active: true,
			})
		case r.Method == http.MethodPut && r.URL.Path == "/v1/me/favorites/opaque:movie:favorite":
			var body struct {
				SessionID string `json:"session_id"`
			}
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
				t.Errorf("decode favorite mutation: %v", err)
			}
			downstreamSessionID = body.SessionID
			w.WriteHeader(http.StatusNoContent)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	form := url.Values{"csrf": {session.CSRF}, "action": {"add"}, "return_to": {"/favorites"}}
	request := httptest.NewRequest(
		http.MethodPost, "http://web.test/actions/favorite/opaque:movie:favorite", strings.NewReader(form.Encode()),
	)
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	addAuthenticatedCookie(request, server, session.ID)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusSeeOther {
		t.Fatalf("favorite mutation status = %d, body=%s", response.Code, response.Body.String())
	}
	want := server.interactionSessionID(session.ID)
	if downstreamSessionID == "" || downstreamSessionID != want || downstreamSessionID == session.ID {
		t.Fatalf("downstream session_id=%q, auth bearer=%q, derived=%q", downstreamSessionID, session.ID, want)
	}
}

func TestBoostedFavoriteFailureUsesSafeGlobalErrorSurface(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/v1/media/opaque:movie:failure":
			_ = json.NewEncoder(w).Encode(Media{
				ID: "opaque:movie:failure", Type: ContentMovie, Name: "Failure", Active: true,
			})
		case r.Method == http.MethodPut && r.URL.Path == "/v1/me/favorites/opaque:movie:failure":
			http.Error(w, "private-upstream-error-marker", http.StatusServiceUnavailable)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	form := url.Values{"csrf": {session.CSRF}, "action": {"add"}, "return_to": {"/favorites"}}
	request := httptest.NewRequest(
		http.MethodPost, "http://web.test/actions/favorite/opaque:movie:failure", strings.NewReader(form.Encode()),
	)
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("HX-Request", "true")
	addAuthenticatedCookie(request, server, session.ID)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusBadGateway || response.Header().Get("HX-Retarget") != "#flash" ||
		response.Header().Get("HX-Reswap") != "innerHTML" ||
		response.Header().Get("HX-Reselect") != ".notice" ||
		!strings.HasPrefix(response.Header().Get("Content-Type"), "text/html") ||
		!strings.Contains(response.Body.String(), "Favorite could not be saved") {
		t.Fatalf("favorite failure = %d, target=%q, swap=%q, type=%q, body=%s", response.Code,
			response.Header().Get("HX-Retarget"), response.Header().Get("HX-Reswap"),
			response.Header().Get("Content-Type"), response.Body.String())
	}
	if strings.Contains(response.Body.String(), "private-upstream-error-marker") {
		t.Fatal("boosted error reflected a private upstream response")
	}
}

func TestMissingSessionCannotRepopulateInflightAccountProjectionCaches(t *testing.T) {
	tests := []struct {
		name       string
		path       string
		writeBody  func(http.ResponseWriter)
		load       func(*Server, *Session) error
		cacheAlive func(*Server, string) bool
	}{
		{
			name: "favorites", path: "/v1/me/favorites",
			writeBody: func(w http.ResponseWriter) {
				_ = json.NewEncoder(w).Encode(FavoritePage{Items: []Favorite{{MediaID: "late-favorite"}}})
			},
			load: func(server *Server, session *Session) error {
				_, err := server.favoriteSet(context.Background(), session)
				return err
			},
			cacheAlive: func(server *Server, id string) bool { _, ok := server.favoriteCache[id]; return ok },
		},
		{
			name: "hidden channels", path: "/v1/me/hidden-channels",
			writeBody: func(w http.ResponseWriter) {
				_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: []HiddenChannel{{MediaID: "late-hidden", Hidden: true}}})
			},
			load: func(server *Server, session *Session) error {
				_, err := server.hiddenSet(context.Background(), session)
				return err
			},
			cacheAlive: func(server *Server, id string) bool { _, ok := server.hiddenCache[id]; return ok },
		},
		{
			name: "progress", path: "/v1/me/progress",
			writeBody: func(w http.ResponseWriter) {
				_ = json.NewEncoder(w).Encode(ProgressPage{Items: []PlaybackState{{MediaID: "late-progress"}}})
			},
			load: func(server *Server, session *Session) error {
				_, err := server.progressSet(context.Background(), session)
				return err
			},
			cacheAlive: func(server *Server, id string) bool { _, ok := server.progressCache[id]; return ok },
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			started := make(chan struct{})
			release := make(chan struct{})
			var once sync.Once
			var requests atomic.Int32
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != test.path {
					http.NotFound(w, r)
					return
				}
				requests.Add(1)
				once.Do(func() { close(started) })
				<-release
				w.Header().Set("Content-Type", "application/json")
				test.writeBody(w)
			}))
			t.Cleanup(upstream.Close)
			server, session := newHiddenAccountTestServer(t, upstream.URL)
			result := make(chan error, 1)
			go func() { result <- test.load(server, &session) }()
			select {
			case <-started:
			case <-time.After(time.Second):
				t.Fatal("account projection read did not start")
			}
			// This is the path taken when the durable session lookup reports that
			// a request's cookie has expired or was deleted. The load has not yet
			// populated any cache or epoch entry, so active-load tracking is the
			// only authenticated evidence that makes cleanup retire the ID.
			server.clearMissingSessionCaches(session.ID)
			close(release)
			select {
			case err := <-result:
				if !errors.Is(err, errAccountSessionRetired) {
					t.Fatalf("projection error = %v, want errAccountSessionRetired", err)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("retired projection read did not finish")
			}
			server.hiddenMu.Lock()
			alive := test.cacheAlive(server, session.ID)
			server.hiddenMu.Unlock()
			if alive {
				t.Fatal("retired session repopulated an account projection cache")
			}
			if requests.Load() != 1 {
				t.Fatalf("retired projection made %d requests, want no retry", requests.Load())
			}
		})
	}
}

func TestProgressMutationInvalidatesInflightCollectionLoad(t *testing.T) {
	var collectionRequests atomic.Int32
	started := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/v1/me/progress":
			if collectionRequests.Add(1) == 1 {
				once.Do(func() { close(started) })
				<-release
				_ = json.NewEncoder(w).Encode(ProgressPage{})
				return
			}
			_ = json.NewEncoder(w).Encode(ProgressPage{Items: []PlaybackState{{MediaID: "movie", PositionMS: 900, DurationMS: 1_000}}})
		case r.Method == http.MethodPut && r.URL.Path == "/v1/me/progress/movie":
			w.WriteHeader(http.StatusNoContent)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	type loadResult struct {
		items map[string]PlaybackState
		err   error
	}
	resultReady := make(chan loadResult, 1)
	go func() {
		items, err := server.progressSet(context.Background(), &session)
		resultReady <- loadResult{items: items, err: err}
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("initial progress collection read did not start")
	}

	request := httptest.NewRequest(http.MethodPost, "http://web.test/actions/progress/movie", bytes.NewBufferString(`{"position_ms":900,"duration_ms":1000,"completed":false}`))
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("X-CSRF-Token", session.CSRF)
	addAuthenticatedCookie(request, server, session.ID)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusNoContent {
		t.Fatalf("progress mutation status = %d, body=%s", response.Code, response.Body.String())
	}
	close(release)

	select {
	case result := <-resultReady:
		if result.err != nil {
			t.Fatalf("progressSet() error = %v", result.err)
		}
		if got := result.items["movie"].PositionMS; got != 900 {
			t.Fatalf("progressSet() returned stale position %d", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("progressSet() did not retry after the mutation")
	}
	if collectionRequests.Load() != 2 {
		t.Fatalf("progress collection requests = %d, want one stale read and one retry", collectionRequests.Load())
	}
}

func TestFavoriteProjectionRetriesWhenMutationInvalidatesInflightLoad(t *testing.T) {
	var requests atomic.Int32
	started := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/me/favorites" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		if requests.Add(1) == 1 {
			once.Do(func() { close(started) })
			<-release
			_ = json.NewEncoder(w).Encode(FavoritePage{})
			return
		}
		_ = json.NewEncoder(w).Encode(FavoritePage{Items: []Favorite{{MediaID: "opaque:movie:new-favorite"}}})
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	type result struct {
		items map[string]bool
		err   error
	}
	resultReady := make(chan result, 1)
	go func() {
		items, err := server.favoriteSet(context.Background(), &session)
		resultReady <- result{items: items, err: err}
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("initial favorite read did not start")
	}

	server.hiddenMu.Lock()
	server.favoriteEpoch[session.ID]++
	delete(server.favoriteCache, session.ID)
	server.hiddenMu.Unlock()
	close(release)

	select {
	case result := <-resultReady:
		if result.err != nil {
			t.Fatalf("favoriteSet() error = %v", result.err)
		}
		if !result.items["opaque:movie:new-favorite"] {
			t.Fatalf("favoriteSet() returned stale projection: %#v", result.items)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("favoriteSet() did not retry after the mutation")
	}
	if requests.Load() != 2 {
		t.Fatalf("favorite projection requests = %d, want one stale read and one retry", requests.Load())
	}
	if cached, ok := server.cachedBoolSet(server.favoriteCache, session.ID); !ok || !cached["opaque:movie:new-favorite"] {
		t.Fatalf("cache contains stale projection: %#v, ok=%v", cached, ok)
	}
}

func TestFavoriteMutationDoesNotInvalidateAnotherSessionsInflightLoad(t *testing.T) {
	var requests atomic.Int32
	var once sync.Once
	started := make(chan struct{})
	release := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/me/favorites" {
			http.NotFound(w, r)
			return
		}
		requests.Add(1)
		once.Do(func() { close(started) })
		<-release
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(FavoritePage{Items: []Favorite{{MediaID: "movie-for-b"}}})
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
		items, err := server.favoriteSet(context.Background(), &sessionB)
		resultReady <- result{items: items, err: err}
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("session B favorite read did not start")
	}

	server.hiddenMu.Lock()
	server.favoriteEpoch[sessionAID]++
	delete(server.favoriteCache, sessionAID)
	server.hiddenMu.Unlock()
	close(release)

	select {
	case result := <-resultReady:
		if result.err != nil || !result.items["movie-for-b"] {
			t.Fatalf("session B projection = %#v, err=%v", result.items, result.err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("session B favorite read did not finish")
	}
	if requests.Load() != 1 {
		t.Fatalf("unrelated mutation amplified session B reads to %d", requests.Load())
	}
}
