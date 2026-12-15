package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

const testManagedRouterProviderID = "00000000-0000-4000-8000-000000000001"

func TestManagedRouterSeparatesIdenticalMediaIDsByAccountAndProvider(t *testing.T) {
	rootStore, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example", ReadToken: "operator"}, rootStore)
	root.accountVerifier = catalogVerifierMap{"alice": {Subject: "alice"}, "bob": {Subject: "bob"}}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	revision := int64(1)
	removed := false
	manager.fetch = func(_ context.Context, _, _, subject string) ([]ManagedCatalogProvider, error) {
		if removed {
			return nil, nil
		}
		return []ManagedCatalogProvider{{ID: testManagedRouterProviderID, Kind: "xtream", Revision: revision, DisplayName: subject, Configuration: ManagedCatalogConfiguration{Endpoint: "https://provider.example", Username: subject, Password: "private"}}}, nil
	}
	var mu sync.Mutex
	built := make(map[string]int)
	genres := map[string]string{"alice": "drama", "bob": "comedy"}
	manager.newRuntime = func(_ context.Context, cfg Config, _ *Store, subject, id string) (*TenantRuntime, error) {
		if cfg.UpstreamUsername != subject || cfg.UpstreamPassword != "private" || cfg.TelegramAlerts.Enabled || cfg.MediaSegments.SkipDB.Enabled {
			t.Error("tenant source/config was not isolated")
		}
		store, movie, _, _ := newFeedFixture(t)
		if _, err := store.db.Exec(`UPDATE media SET name=?,stream_url=? WHERE id=?`, subject, "https://provider.example/"+subject+"/movie.mp4", movie.ID); err != nil {
			t.Fatal(err)
		}
		row := mediaGenreRow{MediaID: movie.ID, WorkKey: movie.ID, CopyRank: 1, Genres: genres[subject]}
		if err := store.writeMediaGenreRows(t.Context(), []mediaGenreRow{row}, map[string]bool{movie.ID: true}, time.Now()); err != nil {
			t.Fatal(err)
		}
		service := NewService(cfg, store)
		if err := store.SetAccountCatalogAccess(t.Context(), subject, true); err != nil {
			t.Fatal(err)
		}
		mu.Lock()
		built[subject]++
		mu.Unlock()
		return &TenantRuntime{Service: service, Handler: service.Routes(), cancel: func() {}}, nil
	}
	handler := manager.Handler()
	for _, viewer := range []string{"alice", "bob", "alice"} {
		response := performAccountRequest(handler, http.MethodGet, "/v1/media?type=MOVIE", "", viewer)
		if response.Code != http.StatusOK || !strings.Contains(response.Body.String(), "https://provider.example/"+viewer+"/movie.mp4") {
			t.Fatalf("%s response=%d %s", viewer, response.Code, response.Body.String())
		}
		other := "alice"
		if viewer == other {
			other = "bob"
		}
		if strings.Contains(response.Body.String(), "https://provider.example/"+other+"/") {
			t.Fatal("cross-account stream disclosure")
		}
		response = performAccountRequest(handler, http.MethodGet, "/v1/genres?type=MOVIE&include_locked=false", "", viewer)
		var page ListResponse[MediaGenreCount]
		if err := json.Unmarshal(response.Body.Bytes(), &page); err != nil || response.Code != 200 ||
			len(page.Items) != 1 || page.Items[0].ID != genres[viewer] || page.Items[0].Count != 1 {
			t.Fatalf("%s genre counts = %d %s", viewer, response.Code, response.Body.String())
		}
	}
	if built["alice"] != 1 || built["bob"] != 1 {
		t.Fatalf("runtime reuse=%v", built)
	}
	revision = 2
	response := performAccountRequest(handler, http.MethodGet, "/v1/media", "", "alice")
	if response.Code != http.StatusOK || built["alice"] != 2 {
		t.Fatalf("revision replacement=%d built=%v", response.Code, built)
	}
	removed = true
	response = performAccountRequest(handler, http.MethodGet, "/v1/media", "", "alice")
	if response.Code != http.StatusNotFound {
		t.Fatalf("deleted source response=%d %s", response.Code, response.Body.String())
	}
}

func TestManagedRouterNeverFallsBackToOperatorCatalog(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example"}, store)
	root.accountVerifier = catalogVerifierMap{"alice": {Subject: "alice"}}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	manager.newRuntime = func(context.Context, Config, *Store, string, string) (*TenantRuntime, error) {
		t.Fatal("unexpected tenant creation")
		return nil, nil
	}
	for _, test := range []struct {
		name      string
		providers []ManagedCatalogProvider
		err       error
		status    int
	}{
		{name: "no providers", status: 404},
		{name: "outage", err: ErrManagedCatalogSourceUnavailable, status: 503},
		{name: "identity mismatch", err: ErrManagedCatalogSourceIdentity, status: 403},
		{name: "forged catalog reference", providers: []ManagedCatalogProvider{{ID: testManagedRouterProviderID, Kind: "catalog_server", Revision: 1, Configuration: ManagedCatalogConfiguration{Endpoint: "https://catalog.example"}}}, status: 404},
	} {
		t.Run(test.name, func(t *testing.T) {
			manager.fetch = func(context.Context, string, string, string) ([]ManagedCatalogProvider, error) {
				return test.providers, test.err
			}
			response := performAccountRequest(manager.Handler(), http.MethodGet, "/v1/media", "", "alice")
			if response.Code != test.status {
				t.Fatalf("response=%d %s", response.Code, response.Body.String())
			}
			if strings.Contains(response.Body.String(), "stream_url") {
				t.Fatal("operator catalog leaked")
			}
		})
	}
}

func TestManagedFailedRevisionCannotReviveDelayedOldCredentials(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example"}, store)
	root.accountVerifier = catalogVerifierMap{
		"initial": {Subject: "revision-owner"},
		"delayed": {Subject: "revision-owner"},
		"updated": {Subject: "revision-owner"},
	}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	delayedFetched := make(chan struct{})
	releaseDelayed := make(chan struct{})
	var releaseOnce sync.Once
	release := func() { releaseOnce.Do(func() { close(releaseDelayed) }) }
	t.Cleanup(release)
	manager.fetch = func(ctx context.Context, _, token, _ string) ([]ManagedCatalogProvider, error) {
		revision := int64(1)
		if token == "updated" {
			revision = 2
		}
		if token == "delayed" {
			close(delayedFetched)
			select {
			case <-releaseDelayed:
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		return []ManagedCatalogProvider{{ID: testManagedRouterProviderID, Kind: "xtream", Revision: revision,
			Configuration: ManagedCatalogConfiguration{Endpoint: "https://provider.example", Username: "owner", Password: "private"}}}, nil
	}
	var mu sync.Mutex
	builds := map[int64]int{}
	manager.newRuntime = func(_ context.Context, cfg Config, _ *Store, subject, _ string) (*TenantRuntime, error) {
		mu.Lock()
		builds[cfg.ManagedSourceRevision]++
		mu.Unlock()
		if cfg.ManagedSourceRevision == 2 {
			return nil, errors.New("new source temporarily unavailable")
		}
		tenantStore, _, _, _ := newFeedFixture(t)
		service := NewService(cfg, tenantStore)
		if err := tenantStore.SetAccountCatalogAccess(t.Context(), subject, true); err != nil {
			t.Fatal(err)
		}
		return &TenantRuntime{Service: service, Handler: service.Routes(), cancel: func() {}}, nil
	}
	handler := manager.Handler()
	initial := performAccountRequest(handler, http.MethodGet, "/v1/media", "", "initial")
	if initial.Code != http.StatusOK {
		t.Fatalf("initial catalog=%d %s", initial.Code, initial.Body.String())
	}
	delayedResponse := make(chan *httptest.ResponseRecorder, 1)
	go func() { delayedResponse <- performAccountRequest(handler, http.MethodGet, "/v1/media", "", "delayed") }()
	select {
	case <-delayedFetched:
	case <-time.After(3 * time.Second):
		t.Fatal("old bootstrap did not start")
	}
	updated := performAccountRequest(handler, http.MethodGet, "/v1/media", "", "updated")
	if updated.Code != http.StatusServiceUnavailable {
		t.Fatalf("failed revision response=%d %s", updated.Code, updated.Body.String())
	}
	release()
	select {
	case response := <-delayedResponse:
		if response.Code != http.StatusConflict || !strings.Contains(response.Body.String(), "provider_changed") {
			t.Fatalf("delayed revision revived old source=%d %s", response.Code, response.Body.String())
		}
	case <-time.After(3 * time.Second):
		t.Fatal("delayed bootstrap did not finish")
	}
	mu.Lock()
	defer mu.Unlock()
	if builds[1] != 1 || builds[2] != 1 {
		t.Fatalf("source construction attempts=%v", builds)
	}
}

func TestManagedCatalogConfigRejectsUnsafeControlPlane(t *testing.T) {
	for _, account := range []string{"http://account.example", "https://user:secret@account.example", "https://account.example?token=secret", ""} {
		cfg := Config{AccountAuth: AccountAuthConfig{Enabled: true}, ManagedAccountURL: account, ManagedCatalogURL: "https://catalog.example"}
		if err := validateManagedCatalogConfig(cfg); err == nil {
			t.Errorf("accepted account URL %q", account)
		}
	}
	for _, account := range []string{"http://127.0.0.1:8090/account", "https://account.example/account"} {
		cfg := Config{AccountAuth: AccountAuthConfig{Enabled: true}, ManagedAccountURL: account, ManagedCatalogURL: "https://catalog.example"}
		if err := validateManagedCatalogConfig(cfg); err != nil {
			t.Error(fmt.Errorf("valid config rejected: %w", err))
		}
	}
}

func TestManagedRuntimeEvictionWaitsBeforeReopeningSameNamespace(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	manager := NewManagedCatalogs(t.Context(), NewService(Config{}, store))
	t.Cleanup(manager.Close)
	entry, release, err := manager.acquire(t.Context(), "eviction-viewer", testManagedRouterProviderID)
	if err != nil {
		t.Fatal(err)
	}
	closed := make(chan struct{})
	finishWorker := make(chan struct{})
	var finishOnce sync.Once
	finish := func() { finishOnce.Do(func() { close(finishWorker) }) }
	t.Cleanup(finish)
	runtime := &TenantRuntime{Service: NewService(Config{}, store), cancel: func() { close(closed) }}
	runtime.goRun(func() { <-finishWorker })
	entry.runtime = runtime
	release()
	manager.mu.Lock()
	entry.lastUsed = time.Now().Add(-managedRuntimeIdleTTL - time.Second)
	manager.mu.Unlock()
	evicted := make(chan struct{})
	go func() { manager.evictIdle(); close(evicted) }()
	select {
	case <-closed:
	case <-time.After(3 * time.Second):
		t.Fatal("eviction did not stop the old runtime")
	}
	type acquisition struct {
		entry   *managedRuntimeEntry
		release func()
		err     error
	}
	acquired := make(chan acquisition, 1)
	go func() {
		next, releaseNext, err := manager.acquire(t.Context(), "eviction-viewer", testManagedRouterProviderID)
		acquired <- acquisition{next, releaseNext, err}
	}()
	select {
	case next := <-acquired:
		if next.release != nil {
			next.release()
		}
		t.Fatal("replacement namespace opened while old background worker still ran")
	case <-time.After(50 * time.Millisecond):
	}
	finish()
	select {
	case <-evicted:
	case <-time.After(3 * time.Second):
		t.Fatal("eviction did not finish after worker stopped")
	}
	select {
	case next := <-acquired:
		if next.err != nil || next.entry == entry {
			t.Fatalf("replacement acquire err=%v", next.err)
		}
		next.release()
	case <-time.After(3 * time.Second):
		t.Fatal("replacement namespace did not open after old runtime closed")
	}
}

func TestManagedRemovedRuntimeDrainsActiveRequestsBeforeRetiring(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	manager := NewManagedCatalogs(t.Context(), NewService(Config{}, store))
	t.Cleanup(manager.Close)
	entry, releaseFirst, err := manager.acquire(t.Context(), "retired-viewer", testManagedRouterProviderID)
	if err != nil {
		t.Fatal(err)
	}
	_, releaseSecond, err := manager.acquire(t.Context(), "retired-viewer", testManagedRouterProviderID)
	if err != nil {
		t.Fatal(err)
	}
	closed := make(chan struct{})
	entry.runtime = &TenantRuntime{Service: NewService(Config{}, store), cancel: func() { close(closed) }}
	manager.retireRemovedProviders("retired-viewer", nil)
	select {
	case <-closed:
		t.Fatal("runtime closed during active requests")
	default:
	}
	if _, release, err := manager.acquire(t.Context(), "retired-viewer", testManagedRouterProviderID); !errors.Is(err, ErrManagedCatalogProviderNotFound) {
		if release != nil {
			release()
		}
		t.Fatalf("retired runtime accepted a new request: %v", err)
	}
	releaseFirst()
	select {
	case <-closed:
		t.Fatal("runtime closed before final active request completed")
	default:
	}
	releaseSecond()
	select {
	case <-closed:
	default:
		t.Fatal("removed runtime remained alive after final active request")
	}
	manager.mu.Lock()
	remaining := len(manager.entries)
	manager.mu.Unlock()
	if remaining != 0 {
		t.Fatalf("retired runtime retained %d entries", remaining)
	}
}
