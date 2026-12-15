package main

import (
	"context"
	"net/http"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type providerCacheHarness struct {
	manager *ManagedCatalogs
	now     time.Time
	mu      sync.Mutex
	calls   map[string]int
	result  func(token string) ([]ManagedCatalogProvider, error)
	gate    func(token string)
}

func newProviderCacheHarness(t *testing.T, ttl time.Duration) *providerCacheHarness {
	t.Helper()
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	h := &providerCacheHarness{now: time.Date(2026, 11, 9, 12, 0, 0, 0, time.UTC), calls: map[string]int{}}
	h.manager = &ManagedCatalogs{root: &Service{cfg: Config{ManagedAccountURL: "https://account.example"}}, ctx: ctx,
		providerCache: newManagedProviderCache(ttl)}
	h.manager.providerCache.now = func() time.Time {
		h.mu.Lock()
		defer h.mu.Unlock()
		return h.now
	}
	h.result = func(string) ([]ManagedCatalogProvider, error) { return testCacheProviders(1), nil }
	h.manager.fetch = func(_ context.Context, _, token, _ string) ([]ManagedCatalogProvider, error) {
		h.mu.Lock()
		h.calls[token]++
		gate, result := h.gate, h.result
		h.mu.Unlock()
		if gate != nil {
			gate(token)
		}
		return result(token)
	}
	return h
}

func (h *providerCacheHarness) advance(d time.Duration) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.now = h.now.Add(d)
}

func (h *providerCacheHarness) fetches(token string) int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.calls[token]
}

// waitIdle waits until no fetch is running, so background refreshes are done.
func (h *providerCacheHarness) waitIdle(t *testing.T) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		c := &h.manager.providerCache
		c.mu.Lock()
		running := len(c.flights)
		c.mu.Unlock()
		if running == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatal("provider fetch did not finish")
		}
		time.Sleep(time.Millisecond)
	}
}

func testCacheProviders(revision int64, ids ...string) []ManagedCatalogProvider {
	if len(ids) == 0 {
		ids = []string{testManagedRouterProviderID}
	}
	out := make([]ManagedCatalogProvider, 0, len(ids))
	for _, id := range ids {
		out = append(out, ManagedCatalogProvider{ID: id, Kind: "xtream", Revision: revision})
	}
	return out
}

func mustProviders(t *testing.T, h *providerCacheHarness, token, subject string) []ManagedCatalogProvider {
	t.Helper()
	providers, err := h.manager.managedProviders(t.Context(), token, subject)
	if err != nil {
		t.Fatalf("managedProviders(%s): %v", token, err)
	}
	return providers
}

func TestManagedProviderCacheReusesASubjectsListForARotatedToken(t *testing.T) {
	h := newProviderCacheHarness(t, defaultManagedProviderCacheTTL)
	mustProviders(t, h, "tv", "alice")
	h.advance(10 * time.Second)
	mustProviders(t, h, "tv", "alice")
	if got := h.fetches("tv"); got != 1 {
		t.Fatalf("fetches inside the refresh age = %d, want 1", got)
	}
	// A rotated token the account service has not seen yet is answered from
	// the subject's list at once and checked behind the request.
	release := make(chan struct{})
	h.gate = func(token string) {
		if token == "tv-rotated" {
			<-release
		}
	}
	answered := make(chan error, 1)
	go func() {
		_, err := h.manager.managedProviders(context.Background(), "tv-rotated", "alice")
		answered <- err
	}()
	select {
	case err := <-answered:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("a rotated token waited on the account service")
	}
	close(release)
	h.waitIdle(t)
	if got := h.fetches("tv-rotated"); got != 1 {
		t.Fatalf("the rotated token must be checked once in the background, fetches = %d", got)
	}
	mustProviders(t, h, "tv-rotated", "alice")
	if got := h.fetches("tv-rotated"); got != 1 {
		t.Fatalf("an accepted rotated token refetched inside the refresh age, fetches = %d", got)
	}
	// Another subject has no list to ride and waits for its own.
	mustProviders(t, h, "tv", "bob")
	if got := h.fetches("tv"); got != 2 {
		t.Fatalf("another subject must fetch, fetches = %d", got)
	}
}

// A token the account service rejects behind a cached answer is never answered
// from the cache again, even after a good token warms the subject's list.
func TestManagedProviderCacheNeverServesARejectedTokenAgain(t *testing.T) {
	h := newProviderCacheHarness(t, defaultManagedProviderCacheTTL)
	h.result = func(token string) ([]ManagedCatalogProvider, error) {
		if token == "odd" {
			return nil, ErrManagedCatalogSourceUnauthorized
		}
		return testCacheProviders(1), nil
	}
	mustProviders(t, h, "tv", "alice")
	mustProviders(t, h, "odd", "alice") // answered from the list, rejected behind it
	h.waitIdle(t)
	// The rejection dropped the subject's list: the good token waits once.
	mustProviders(t, h, "tv", "alice")
	if got := h.fetches("tv"); got != 2 {
		t.Fatalf("the list was not dropped after a rejection, fetches = %d", got)
	}
	if _, err := h.manager.managedProviders(t.Context(), "odd", "alice"); err != ErrManagedCatalogSourceUnauthorized {
		t.Fatalf("a rejected token was answered from the cache: err=%v", err)
	}
	if got := h.fetches("odd"); got != 2 {
		t.Fatalf("a rejected token must be checked by the account service, fetches = %d", got)
	}
	// Remembered rejections expire with the token memory.
	h.advance(managedProviderTokenMemory)
	h.manager.pruneProviderCache()
	h.manager.providerCache.mu.Lock()
	remembered := len(h.manager.providerCache.rejected)
	h.manager.providerCache.mu.Unlock()
	if remembered != 0 {
		t.Fatalf("rejected tokens kept past the token memory: %d", remembered)
	}
}

// A TV asks every 20–60 s. With the production TTL those requests are answered
// from the cache without waiting, and refreshed behind them after 30 s.
func TestManagedProviderCacheAnswersASparseCallerWithoutWaiting(t *testing.T) {
	h := newProviderCacheHarness(t, defaultManagedProviderCacheTTL)
	mustProviders(t, h, "tv", "alice")
	h.advance(25 * time.Second)
	mustProviders(t, h, "tv", "alice")
	h.waitIdle(t)
	if got := h.fetches("tv"); got != 1 {
		t.Fatalf("a request younger than the refresh age refreshed: fetches = %d", got)
	}

	// 50 s later: answered at once while the refresh is still held upstream.
	h.advance(50 * time.Second)
	release := make(chan struct{})
	h.gate = func(string) { <-release }
	h.result = func(string) ([]ManagedCatalogProvider, error) { return testCacheProviders(2), nil }
	answered := make(chan []ManagedCatalogProvider, 1)
	go func() {
		providers, _ := h.manager.managedProviders(context.Background(), "tv", "alice")
		answered <- providers
	}()
	select {
	case got := <-answered:
		if got[0].Revision != 1 {
			t.Fatalf("stale-while-refresh answer revision = %d, want 1", got[0].Revision)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("a cached request waited on the account service")
	}
	close(release)
	h.waitIdle(t)
	h.gate = nil
	if got := mustProviders(t, h, "tv", "alice"); got[0].Revision != 2 || h.fetches("tv") != 2 {
		t.Fatalf("after the background refresh: revision=%d fetches=%d", got[0].Revision, h.fetches("tv"))
	}

	// Past the TTL nothing is served: the request waits for a fresh list and
	// gets the account service's error when it fails.
	h.result = func(string) ([]ManagedCatalogProvider, error) { return nil, ErrManagedCatalogSourceUnavailable }
	h.advance(defaultManagedProviderCacheTTL)
	if _, err := h.manager.managedProviders(t.Context(), "tv", "alice"); err != ErrManagedCatalogSourceUnavailable {
		t.Fatalf("an entry past the TTL was served: err=%v", err)
	}
}

func TestManagedProviderCacheKeepsOnlyTheNewestList(t *testing.T) {
	h := newProviderCacheHarness(t, 30*time.Second)
	const removed = "00000000-0000-4000-8000-000000000002"
	oldStarted, releaseOld := make(chan struct{}), make(chan struct{})
	h.result = func(token string) ([]ManagedCatalogProvider, error) {
		if token == "old" {
			return testCacheProviders(1, testManagedRouterProviderID, removed), nil
		}
		return testCacheProviders(1), nil
	}
	h.gate = func(token string) {
		if token == "old" {
			close(oldStarted)
			<-releaseOld
		}
	}
	oldDone := make(chan []ManagedCatalogProvider, 1)
	go func() {
		providers, _ := h.manager.managedProviders(context.Background(), "old", "alice")
		oldDone <- providers
	}()
	<-oldStarted
	// The newer fetch starts after the old one and finishes first.
	if got := mustProviders(t, h, "new", "alice"); len(got) != 1 {
		t.Fatalf("newer list = %d providers", len(got))
	}
	close(releaseOld)
	if got := <-oldDone; len(got) != 2 {
		t.Fatalf("the delayed request still answers with its own response, got %d providers", len(got))
	}
	// The delayed, older list must not replace the newer one: the removed
	// provider never comes back from the cache, for either token.
	for _, token := range []string{"new", "old"} {
		if got := mustProviders(t, h, token, "alice"); len(got) != 1 || got[0].ID != testManagedRouterProviderID {
			t.Fatalf("token %s served a stale list: %+v", token, got)
		}
	}
	if h.fetches("new") != 1 || h.fetches("old") != 1 {
		t.Fatalf("both tokens were accepted and must be cached, fetches new=%d old=%d", h.fetches("new"), h.fetches("old"))
	}
}

func TestManagedProviderCacheSharesOneFetchBetweenConcurrentMisses(t *testing.T) {
	h := newProviderCacheHarness(t, 30*time.Second)
	release := make(chan struct{})
	var started atomic.Int32
	h.gate = func(string) {
		started.Add(1)
		<-release
	}
	var wg sync.WaitGroup
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if _, err := h.manager.managedProviders(context.Background(), "tv", "alice"); err != nil {
				t.Error(err)
			}
		}()
	}
	for started.Load() == 0 {
		time.Sleep(time.Millisecond)
	}
	time.Sleep(20 * time.Millisecond)
	close(release)
	wg.Wait()
	if got := h.fetches("tv"); got != 1 {
		t.Fatalf("concurrent misses made %d fetches, want 1", got)
	}
}

func TestManagedProviderCacheForgetsATokenTheAccountServiceRejects(t *testing.T) {
	h := newProviderCacheHarness(t, 30*time.Second)
	mustProviders(t, h, "tv", "alice")
	h.advance(20 * time.Second)
	h.result = func(string) ([]ManagedCatalogProvider, error) { return nil, ErrManagedCatalogSourceUnauthorized }
	mustProviders(t, h, "tv", "alice") // served, refresh is rejected in the background
	h.waitIdle(t)
	if _, err := h.manager.managedProviders(t.Context(), "tv", "alice"); err != ErrManagedCatalogSourceUnauthorized {
		t.Fatalf("a rejected token must not be served from the cache: err=%v", err)
	}
}

func TestManagedProviderCacheWaiterGivingUpDoesNotFailOthers(t *testing.T) {
	h := newProviderCacheHarness(t, 30*time.Second)
	release := make(chan struct{})
	h.gate = func(string) { <-release }
	ctx, cancel := context.WithCancel(t.Context())
	first := make(chan error, 1)
	go func() {
		_, err := h.manager.managedProviders(ctx, "tv", "alice")
		first <- err
	}()
	second := make(chan error, 1)
	go func() {
		_, err := h.manager.managedProviders(context.Background(), "tv", "alice")
		second <- err
	}()
	for h.fetches("tv") == 0 {
		time.Sleep(time.Millisecond)
	}
	cancel()
	if err := <-first; err != ErrManagedCatalogSourceUnavailable {
		t.Fatalf("cancelled waiter err=%v", err)
	}
	close(release)
	if err := <-second; err != nil {
		t.Fatalf("the remaining waiter failed: %v", err)
	}
}

func TestManagedRouterAsksTheAccountServiceOnceAndChecksRotatedTokensBehind(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example",
		ManagedProviderCacheTTL: time.Hour}, store)
	root.accountVerifier = catalogVerifierMap{"alice": {Subject: "alice"}, "alice-rotated": {Subject: "alice"}}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	var fetches atomic.Int32
	manager.fetch = func(context.Context, string, string, string) ([]ManagedCatalogProvider, error) {
		fetches.Add(1)
		return nil, nil
	}
	handler := manager.Handler()
	for range 3 {
		if response := performAccountRequest(handler, http.MethodGet, "/v1/media", "", "alice"); response.Code != http.StatusNotFound {
			t.Fatalf("response=%d %s", response.Code, response.Body.String())
		}
	}
	if got := fetches.Load(); got != 1 {
		t.Fatalf("account service fetches = %d, want 1", got)
	}
	// A rotated token for the same verified subject rides the list and is
	// checked once behind the request.
	if response := performAccountRequest(handler, http.MethodGet, "/v1/media", "", "alice-rotated"); response.Code != http.StatusNotFound {
		t.Fatalf("rotated token response=%d %s", response.Code, response.Body.String())
	}
	deadline := time.Now().Add(3 * time.Second)
	for fetches.Load() < 2 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if got := fetches.Load(); got != 2 {
		t.Fatalf("the rotated token was not checked behind the request, fetches = %d", got)
	}
	// JWT verification still runs on every request: an unknown token is
	// rejected before any cached list is consulted.
	if response := performAccountRequest(handler, http.MethodGet, "/v1/media", "", "mallory"); response.Code != http.StatusUnauthorized {
		t.Fatalf("unverified token response=%d", response.Code)
	}
}
