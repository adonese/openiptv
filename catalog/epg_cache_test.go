package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type epgTestProgram struct {
	title      string
	start, end time.Time
}

type epgTestUpstream struct {
	server   *httptest.Server
	calls    atomic.Int64
	started  chan struct{}
	mu       sync.Mutex
	status   int
	programs []epgTestProgram
	hold     chan struct{}
}

func newEPGTestUpstream(t *testing.T, programs ...epgTestProgram) *epgTestUpstream {
	t.Helper()
	upstream := &epgTestUpstream{status: http.StatusOK, programs: programs, started: make(chan struct{}, 16)}
	upstream.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstream.calls.Add(1)
		upstream.started <- struct{}{}
		upstream.mu.Lock()
		hold, status, current := upstream.hold, upstream.status, upstream.programs
		upstream.mu.Unlock()
		if hold != nil {
			select {
			case <-hold:
			case <-r.Context().Done():
				return
			}
		}
		if status != http.StatusOK {
			http.Error(w, "provider unavailable", status)
			return
		}
		listings := make([]map[string]any, 0, len(current))
		for index, program := range current {
			listings = append(listings, map[string]any{
				"id": "program-" + strconv.Itoa(index), "title": program.title,
				"start_timestamp": strconv.FormatInt(program.start.Unix(), 10),
				"stop_timestamp":  strconv.FormatInt(program.end.Unix(), 10),
			})
		}
		writeJSON(w, http.StatusOK, map[string]any{"epg_listings": listings})
	}))
	t.Cleanup(upstream.server.Close)
	return upstream
}

func (u *epgTestUpstream) set(status int, hold chan struct{}, programs ...epgTestProgram) {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.status, u.hold, u.programs = status, hold, programs
}

func newEPGTestService(t *testing.T, upstreamURL string) (*Service, Media) {
	t.Helper()
	store, err := openSQLiteTestStore(t.TempDir()+"/catalog.db", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	cfg := Config{
		ProviderName: "epg-test", UpstreamBaseURL: upstreamURL, ReadToken: "read-token",
		UpstreamUsername: "provider-user", UpstreamPassword: "provider-secret",
	}
	provider, err := store.EnsureProvider(t.Context(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	generation, err := store.NextGeneration(t.Context(), provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	channel := Media{
		ID: stableMediaID(provider.ID, ContentLive, "100"), ProviderID: provider.ID, RemoteID: "100",
		Type: ContentLive, Name: "News", StreamURL: "http://media.invalid/live/100.ts", EPGChannelID: "news",
	}
	if _, err := store.ReplaceCatalog(t.Context(), provider, generation, nil, func(writer *CatalogTx) error {
		return writer.UpsertMedia(t.Context(), channel)
	}); err != nil {
		t.Fatal(err)
	}
	loaded, err := store.MediaByID(t.Context(), channel.ID)
	if err != nil || loaded == nil {
		t.Fatalf("load channel = %#v, %v", loaded, err)
	}
	service := NewService(cfg, store)
	t.Cleanup(service.Close)
	return service, *loaded
}

func readEPGPrograms(t *testing.T, service *Service, mediaID, query string) (*httptest.ResponseRecorder, []Program) {
	t.Helper()
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+mediaID+"/programs"+query, ""))
	var payload ListResponse[Program]
	if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &payload) != nil {
		t.Fatalf("programs response=%d %s", recorder.Code, recorder.Body.String())
	}
	return recorder, payload.Items
}

func epgTitles(programs []Program) []string {
	titles := make([]string, 0, len(programs))
	for _, program := range programs {
		titles = append(titles, program.Title)
	}
	return titles
}

// expireEPGEntry makes a cached response stale as if its TTL had passed.
func expireEPGEntry(t *testing.T, service *Service, key epgCacheKey) {
	t.Helper()
	service.epgPrograms.mu.Lock()
	defer service.epgPrograms.mu.Unlock()
	element := service.epgPrograms.entries[key]
	if element == nil {
		t.Fatalf("no cached EPG entry for %#v", key)
	}
	element.Value.(*epgCacheEntry).freshUntil = time.Now().Add(-time.Second)
}

func simpleEPGKey(media Media) epgCacheKey {
	return epgCacheKey{MediaID: media.ID, SourceHash: media.SourceHash, Source: "simple", Limit: 500}
}

func TestEPGProgramsServeFreshCacheAndKeySeparately(t *testing.T) {
	now := time.Now()
	upstream := newEPGTestUpstream(t,
		epgTestProgram{"Morning News", now.Add(-10 * time.Minute), now.Add(50 * time.Minute)},
		epgTestProgram{"Weather", now.Add(50 * time.Minute), now.Add(time.Hour)},
	)
	service, channel := newEPGTestService(t, upstream.server.URL)

	first, programs := readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
	if first.Header().Get(epgCacheHeader) != "miss" || len(programs) != 2 || !programs[0].NowPlaying || upstream.calls.Load() != 1 {
		t.Fatalf("miss headers=%v programs=%#v calls=%d", first.Header(), programs, upstream.calls.Load())
	}
	second, cached := readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
	if second.Header().Get(epgCacheHeader) != "hit" || second.Header().Get("Warning") != "" ||
		upstream.calls.Load() != 1 || second.Body.String() != first.Body.String() || len(cached) != 2 {
		t.Fatalf("hit headers=%v calls=%d body=%s want=%s", second.Header(), upstream.calls.Load(), second.Body.String(), first.Body.String())
	}
	for _, test := range []struct{ path, want string }{
		{"/programs?limit=50&source=simple", "miss"},
		{"/programs?limit=500", "miss"},
		{"/epg?limit=500&source=simple", "hit"},
	} {
		response := httptest.NewRecorder()
		service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+channel.ID+test.path, ""))
		if response.Code != http.StatusOK || response.Header().Get(epgCacheHeader) != test.want {
			t.Fatalf("%s = %d cache=%q, want %q", test.path, response.Code, response.Header().Get(epgCacheHeader), test.want)
		}
	}
	if upstream.calls.Load() != 3 {
		t.Fatalf("limit and source must key the cache separately: calls=%d", upstream.calls.Load())
	}
}

func TestEPGProgramsServeStaleEntryAndRevalidateInBackground(t *testing.T) {
	now := time.Now()
	upstream := newEPGTestUpstream(t, epgTestProgram{"Old schedule", now.Add(-10 * time.Minute), now.Add(time.Hour)})
	service, channel := newEPGTestService(t, upstream.server.URL)
	readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
	<-upstream.started
	expireEPGEntry(t, service, simpleEPGKey(channel))

	release := make(chan struct{})
	upstream.set(http.StatusOK, release, epgTestProgram{"New schedule", now.Add(-10 * time.Minute), now.Add(time.Hour)})
	for index := range 3 {
		requestStarted := time.Now()
		response, programs := readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
		if elapsed := time.Since(requestStarted); elapsed > time.Second {
			t.Fatalf("stale read %d waited %s on a hanging provider", index, elapsed)
		}
		if response.Header().Get(epgCacheHeader) != "stale" || response.Header().Get("Warning") != revalidatingEPGWarning ||
			len(programs) != 1 || programs[0].Title != "Old schedule" {
			t.Fatalf("stale read %d headers=%v programs=%v", index, response.Header(), epgTitles(programs))
		}
		if index == 0 {
			select {
			case <-upstream.started:
			case <-time.After(5 * time.Second):
				t.Fatal("background EPG refresh did not start")
			}
		}
	}
	if upstream.calls.Load() != 2 {
		t.Fatalf("stale reads made %d provider calls, want one background refresh", upstream.calls.Load()-1)
	}
	close(release)
	waitForProviderRefreshes(t, &service.epgRefreshes)
	response, programs := readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
	if response.Header().Get(epgCacheHeader) != "hit" || len(programs) != 1 || programs[0].Title != "New schedule" {
		t.Fatalf("revalidated headers=%v programs=%v", response.Header(), epgTitles(programs))
	}
}

func TestEPGProgramsFallBackToStaleEntryWhenProviderFails(t *testing.T) {
	t.Run("background failure cools down", func(t *testing.T) {
		now := time.Now()
		upstream := newEPGTestUpstream(t, epgTestProgram{"Cached show", now.Add(-10 * time.Minute), now.Add(time.Hour)})
		service, channel := newEPGTestService(t, upstream.server.URL)
		readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
		expireEPGEntry(t, service, simpleEPGKey(channel))
		upstream.set(http.StatusBadGateway, nil)
		for range 3 {
			response, programs := readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
			if response.Header().Get(epgCacheHeader) != "stale" || len(programs) != 1 || programs[0].Title != "Cached show" {
				t.Fatalf("stale headers=%v programs=%v", response.Header(), epgTitles(programs))
			}
			waitForProviderRefreshes(t, &service.epgRefreshes)
		}
		if upstream.calls.Load() != 2 {
			t.Fatalf("failing provider was retried by every read: calls=%d", upstream.calls.Load())
		}
	})
	t.Run("blocking fetch after every program ended", func(t *testing.T) {
		upstream := newEPGTestUpstream(t)
		upstream.set(http.StatusBadGateway, nil)
		service, channel := newEPGTestService(t, upstream.server.URL)
		fetchedAt := time.Now().Add(-2 * time.Hour)
		service.epgPrograms.put(simpleEPGKey(channel), []Program{{
			ID: "ended", Title: "Ended", StartAt: timePtr(fetchedAt.Add(-time.Minute)), EndAt: timePtr(fetchedAt.Add(time.Hour)),
		}}, fetchedAt)
		response, programs := readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
		if response.Header().Get(epgCacheHeader) != "stale" || response.Header().Get("Warning") != staleEPGWarning ||
			len(programs) != 1 || programs[0].ID != "ended" || programs[0].NowPlaying || upstream.calls.Load() != 1 {
			t.Fatalf("failed refresh of an ended schedule headers=%v programs=%v calls=%d",
				response.Header(), epgTitles(programs), upstream.calls.Load())
		}
	})
	t.Run("miss without cache still reports provider failure", func(t *testing.T) {
		upstream := newEPGTestUpstream(t)
		upstream.set(http.StatusBadGateway, nil)
		service, channel := newEPGTestService(t, upstream.server.URL)
		recorder := httptest.NewRecorder()
		service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+channel.ID+"/programs", ""))
		if recorder.Code != http.StatusBadGateway {
			t.Fatalf("uncached failure = %d %s", recorder.Code, recorder.Body.String())
		}
	})
}

// The TV guide renders a lookback window, so ended programs stay in every
// response; only now_playing is recomputed at serve time.
func TestEPGProgramsKeepEndedProgramsAndRecomputeNowPlaying(t *testing.T) {
	upstream := newEPGTestUpstream(t)
	service, channel := newEPGTestService(t, upstream.server.URL)
	now := time.Now().UTC()
	// Fetched 30 s ago while "Ending" was on air; it ended 10 s ago, which
	// clamps the TTL to one minute, so the entry is still fresh.
	fetchedAt := now.Add(-30 * time.Second)
	service.epgPrograms.put(simpleEPGKey(channel), []Program{
		{ID: "past", Title: "Already over", StartAt: timePtr(now.Add(-2 * time.Hour)), EndAt: timePtr(now.Add(-time.Hour))},
		{ID: "ending", Title: "Ending", StartAt: timePtr(now.Add(-time.Hour)), EndAt: timePtr(now.Add(-10 * time.Second)), NowPlaying: true},
		{ID: "current", Title: "Current", StartAt: timePtr(now.Add(-10 * time.Second)), EndAt: timePtr(now.Add(time.Hour))},
		{ID: "untimed", Title: "Untimed"},
	}, fetchedAt)
	response, programs := readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
	if response.Header().Get(epgCacheHeader) != "hit" || upstream.calls.Load() != 0 {
		t.Fatalf("headers=%v calls=%d", response.Header(), upstream.calls.Load())
	}
	if len(programs) != 4 || programs[0].ID != "past" || programs[0].NowPlaying ||
		programs[1].ID != "ending" || programs[1].NowPlaying ||
		programs[2].ID != "current" || !programs[2].NowPlaying || programs[3].ID != "untimed" {
		t.Fatalf("serve-time programs=%#v", programs)
	}
	// Serving never mutates the cached entry.
	cached := service.epgPrograms.get(simpleEPGKey(channel), now)
	if cached == nil || len(cached.programs) != 4 || !cached.programs[1].NowPlaying || cached.programs[2].NowPlaying {
		t.Fatalf("serving mutated or lost the cached entry: %#v", cached)
	}
}

func TestEPGFreshUntilFollowsEarliestProgramEnd(t *testing.T) {
	fetchedAt := time.Date(2026, 11, 3, 12, 0, 0, 0, time.UTC)
	program := func(ends time.Duration) Program { return Program{EndAt: timePtr(fetchedAt.Add(ends))} }
	for _, test := range []struct {
		name     string
		programs []Program
		want     time.Duration
	}{
		{"earliest end", []Program{program(2 * time.Hour), program(7 * time.Minute)}, 7 * time.Minute},
		{"minimum", []Program{program(10 * time.Second)}, epgCacheMinimumTTL},
		{"maximum", []Program{program(3 * time.Hour)}, epgCacheMaximumTTL},
		{"ended programs ignored", []Program{program(-time.Minute), program(9 * time.Minute)}, 9 * time.Minute},
		{"no programs", nil, epgCacheMaximumTTL},
		{"untimed", []Program{{Title: "No times"}}, epgCacheMaximumTTL},
	} {
		if got := epgFreshUntil(test.programs, fetchedAt).Sub(fetchedAt); got != test.want {
			t.Errorf("%s: ttl=%s want %s", test.name, got, test.want)
		}
	}
	var cache epgProgramCache
	key := epgCacheKey{MediaID: "1:live:1", SourceHash: "hash", Source: "short", Limit: 50}
	cache.put(key, []Program{program(7 * time.Minute)}, fetchedAt)
	entry := cache.get(key, fetchedAt.Add(6*time.Minute))
	if entry == nil || !fetchedAt.Add(6*time.Minute).Before(entry.freshUntil) || fetchedAt.Add(8*time.Minute).Before(entry.freshUntil) {
		t.Fatalf("entry=%#v", entry)
	}
	if cache.get(key, fetchedAt.Add(epgCacheMaximumAge+time.Second)) != nil || len(cache.entries) != 0 {
		t.Fatal("an entry older than the maximum stale age was served")
	}
	cache.put(key, []Program{program(time.Hour)}, fetchedAt)
	cache.put(key, []Program{program(time.Hour), program(2 * time.Hour)}, fetchedAt.Add(-time.Minute))
	if entry := cache.get(key, fetchedAt); entry == nil || len(entry.programs) != 1 {
		t.Fatalf("an older response replaced a newer one: %#v", entry)
	}
}

func TestEPGProgramCacheIsBounded(t *testing.T) {
	var cache epgProgramCache
	now := time.Now().UTC()
	program := Program{EndAt: timePtr(now.Add(time.Hour))}
	key := func(index int) epgCacheKey {
		return epgCacheKey{MediaID: fmt.Sprintf("1:live:%d", index), SourceHash: "hash", Source: "short", Limit: 50}
	}
	for index := range maximumEPGCacheEntries {
		cache.put(key(index), []Program{program}, now)
	}
	cache.get(key(0), now) // most recently used survives the next insert
	cache.put(key(maximumEPGCacheEntries), []Program{program}, now)
	if len(cache.entries) != maximumEPGCacheEntries || cache.order.Len() != maximumEPGCacheEntries {
		t.Fatalf("entries=%d order=%d", len(cache.entries), cache.order.Len())
	}
	if cache.get(key(0), now) == nil || cache.get(key(1), now) != nil {
		t.Fatal("eviction is not least-recently-used")
	}

	var budget epgProgramCache
	large := make([]Program, 500)
	for index := range large {
		large[index] = program
	}
	for index := range maximumEPGCachePrograms/len(large) + 20 {
		budget.put(key(index), large, now)
	}
	if budget.programs > maximumEPGCachePrograms || budget.programs != len(budget.entries)*len(large) ||
		budget.get(key(0), now) != nil {
		t.Fatalf("cached programs=%d entries=%d bound=%d", budget.programs, len(budget.entries), maximumEPGCachePrograms)
	}

	cache.close()
	cache.put(key(1), []Program{program}, now)
	if cache.get(key(1), now) != nil || cache.programs != 0 {
		t.Fatal("closed cache accepted an entry")
	}
}

func TestEPGRevalidationIsCancelledOnClose(t *testing.T) {
	now := time.Now()
	upstream := newEPGTestUpstream(t, epgTestProgram{"Cached show", now.Add(-10 * time.Minute), now.Add(time.Hour)})
	service, channel := newEPGTestService(t, upstream.server.URL)
	readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
	<-upstream.started
	expireEPGEntry(t, service, simpleEPGKey(channel))
	upstream.set(http.StatusOK, make(chan struct{})) // never released
	readEPGPrograms(t, service, channel.ID, "?limit=500&source=simple")
	<-upstream.started

	closed := make(chan struct{})
	go func() {
		service.Close()
		close(closed)
	}()
	select {
	case <-closed:
	case <-time.After(5 * time.Second):
		t.Fatal("Close did not cancel the background EPG refresh")
	}
	if service.revalidateEPGPrograms(t.Context(), simpleEPGKey(channel), channel) ||
		service.epgPrograms.get(simpleEPGKey(channel), time.Now()) != nil {
		t.Fatal("closed service kept its EPG cache or admitted work")
	}
}

func timePtr(value time.Time) *time.Time { return &value }
