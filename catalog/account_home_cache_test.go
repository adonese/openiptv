package main

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestHomeCacheVersionsKeysAndExpiry(t *testing.T) {
	var cache accountHomeCache
	now := time.Now()
	key := accountHomeRequestKey{Subject: "alice", ProfileID: "default", StorageProfileID: "storage", Limit: 30, IncludeLocked: true}
	version := accountHomeVersion{Providers: "1:3;", IdentityEpoch: 4, SnapshotID: "snapshot", SnapshotRevision: 5}
	body := accountHomeRepresentation{Payload: []byte("home\n"), ETag: `"home"`}
	cache.put(key, version, body, now)
	if got, hit := cache.get(key, version, now.Add(time.Minute)); !hit || got.ETag != body.ETag || string(got.Payload) != string(body.Payload) {
		t.Fatalf("cached response=%+v hit=%t", got, hit)
	}
	for _, change := range []func(*accountHomeVersion){
		func(v *accountHomeVersion) { v.Providers = "1:4;" },
		func(v *accountHomeVersion) { v.IdentityEpoch++ },
		func(v *accountHomeVersion) { v.SnapshotID = "new" },
		func(v *accountHomeVersion) { v.SnapshotRevision++ },
		func(v *accountHomeVersion) { v.SnapshotStale = true },
		func(v *accountHomeVersion) { v.Writes.counter++ },
		func(v *accountHomeVersion) { v.Writes.epoch++ },
	} {
		changed := version
		change(&changed)
		if _, hit := cache.get(key, changed, now); hit {
			t.Fatalf("served changed version: %+v", changed)
		}
	}
	for _, change := range []func(*accountHomeRequestKey){
		func(k *accountHomeRequestKey) { k.Subject = "bob" },
		func(k *accountHomeRequestKey) { k.ProfileID = "kids" },
		func(k *accountHomeRequestKey) { k.StorageProfileID = "other" },
		func(k *accountHomeRequestKey) { k.ContentType = ContentSeries },
		func(k *accountHomeRequestKey) { k.Layout = feedLayoutBrowse },
		func(k *accountHomeRequestKey) { k.Limit = 50 },
		func(k *accountHomeRequestKey) { k.IncludeLocked = false },
	} {
		changed := key
		change(&changed)
		if _, hit := cache.get(changed, version, now); hit {
			t.Fatalf("served another key: %+v", changed)
		}
	}
	if _, hit := cache.get(key, version, now.Add(homeFallbackCacheMaxAge)); !hit {
		t.Fatal("snapshot response expired with the fallback bound")
	}
	if _, hit := cache.get(key, version, now.Add(homeCacheMaxAge)); hit {
		t.Fatal("served expired response")
	}
	fallback := key
	fallback.Limit = 20
	cache.put(fallback, accountHomeVersion{Providers: "1:3;"}, body, now)
	if _, hit := cache.get(fallback, accountHomeVersion{Providers: "1:3;"}, now.Add(homeFallbackCacheMaxAge)); hit {
		t.Fatal("served a fallback response past its five-minute expiry bucket")
	}
	cache.put(key, version, accountHomeRepresentation{Payload: []byte("old")}, now.Add(-time.Second))
	if got, _ := cache.get(key, version, now); got.ETag != body.ETag {
		t.Fatal("late worker replaced newer response")
	}
}

func TestHomeCacheBoundsAndPrewarmKeys(t *testing.T) {
	var cache accountHomeCache
	now := time.Now()
	scope := AccountScope{Subject: "alice", ProfileID: "default", StorageProfileID: "storage"}
	personalized := cache.prewarmKeys(scope, now)[0]
	browse := personalized
	browse.Layout, browse.ContentType = feedLayoutBrowse, ContentSeries
	cache.remember(browse, now)
	stale := personalized
	stale.ContentType = ContentMovie
	cache.remember(stale, now.Add(-homePrewarmActiveWindow))
	other := browse
	other.Subject = "bob"
	cache.remember(other, now)
	keys := cache.prewarmKeys(scope, now)
	if len(keys) != 2 || keys[0] != personalized || keys[1] != browse || !keys[0].IncludeLocked {
		t.Fatalf("prewarm keys=%+v", keys)
	}
	for i := 0; i < maximumHomeEntries; i++ {
		key := personalized
		key.Subject = fmt.Sprint(i)
		cache.put(key, accountHomeVersion{}, accountHomeRepresentation{Payload: []byte("home")}, now)
	}
	if len(cache.entries) != maximumHomeEntries || cache.entries[browse] != nil {
		t.Fatal("entry bound did not evict the least recently used key")
	}
	kept := personalized
	kept.Subject = "0"
	cache.get(kept, accountHomeVersion{}, now)
	cache.put(personalized, accountHomeVersion{}, accountHomeRepresentation{Payload: []byte("home")}, now)
	if cache.entries[kept] == nil {
		t.Fatal("recently used entry was evicted")
	}
	cache.put(personalized, accountHomeVersion{}, accountHomeRepresentation{Payload: make([]byte, maximumHomeBytes+1)}, now)
	if cache.bytes > maximumHomeBytes || cache.entries[personalized] != nil {
		t.Fatal("payload byte bound was exceeded")
	}
}

func TestHomeRefreshWaitsForQuietWrites(t *testing.T) {
	var cache accountHomeCache
	key := homeWriteKey{"alice", "default"}
	now := time.Now()
	if !cache.deferRefresh(key, now.Add(homeRefreshQuiet)) {
		t.Fatal("first write did not schedule a refresh")
	}
	if cache.deferRefresh(key, now.Add(homeRefreshQuiet+30*time.Second)) {
		t.Fatal("a later write scheduled a second refresh")
	}
	if wait := cache.refreshWait(key, now.Add(homeRefreshQuiet)); wait != 30*time.Second {
		t.Fatalf("refresh ran %s before the viewer was quiet", wait)
	}
	if wait := cache.refreshWait(key, now.Add(2*homeRefreshQuiet)); wait != 0 {
		t.Fatalf("due refresh waited %s", wait)
	}
	if !cache.deferRefresh(key, now.Add(3*homeRefreshQuiet)) {
		t.Fatal("a write after the refresh did not schedule another")
	}
}

func TestHomeMutationInvalidatesBeforeResponseIncludingPartialFailures(t *testing.T) {
	service := &Service{viewerProfileStore: &Store{}}
	scope := AccountScope{Subject: "alice", ProfileID: "kids"}
	key := homeWriteKey{scope.Subject, scope.ProfileID}
	for _, method := range []string{http.MethodPut, http.MethodPost, http.MethodDelete, http.MethodPatch} {
		before := service.viewerProfileStore.homeWrites.current(key)
		writer := &homeInvalidationRecorder{ResponseRecorder: httptest.NewRecorder(), check: func() {
			if service.viewerProfileStore.homeWrites.current(key) == before {
				t.Fatal("write response escaped before invalidation")
			}
		}}
		service.serveAccountHomeMutation(writer, httptest.NewRequest(method, "/", nil), scope,
			func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusInternalServerError) })
		if service.viewerProfileStore.homeWrites.current(key).counter != before.counter+1 {
			t.Fatal("write was not counted exactly once")
		}
	}
	before := service.viewerProfileStore.homeWrites.current(key)
	service.serveAccountHomeMutation(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/", nil), scope,
		func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	if service.viewerProfileStore.homeWrites.current(key) != before || service.viewerProfileStore.homeWrites.current(homeWriteKey{"bob", "kids"}).counter != 0 {
		t.Fatal("read or unrelated account invalidated")
	}
	for i := 0; i < maximumHomeWriteKeys; i++ {
		service.viewerProfileStore.homeWrites.bump(homeWriteKey{fmt.Sprint(i), "default"})
	}
	if service.viewerProfileStore.homeWrites.current(key) == before || len(service.viewerProfileStore.homeWrites.writes) > maximumHomeWriteKeys {
		t.Fatal("bounded counter reset reused a prior version")
	}
}

type homeInvalidationRecorder struct {
	*httptest.ResponseRecorder
	check func()
}

func (w *homeInvalidationRecorder) WriteHeader(status int) {
	w.check()
	w.ResponseRecorder.WriteHeader(status)
}

func TestHomeDetachedBuildFillsCacheAfterClientLeaves(t *testing.T) {
	var group inflightGroup[string, int]
	var cache accountHomeCache
	key := accountHomeRequestKey{Subject: "alice"}
	ctx, cancel := context.WithCancel(t.Context())
	started, release, completed := make(chan struct{}), make(chan struct{}), make(chan struct{})
	result := make(chan error, 1)
	go func() {
		_, err := group.DoFinishing(ctx, "home", time.Second, func(worker context.Context) (int, error) {
			defer close(completed)
			close(started)
			select {
			case <-worker.Done():
				return 0, worker.Err()
			case <-release:
				cache.put(key, accountHomeVersion{}, accountHomeRepresentation{Payload: []byte("home")}, time.Now())
				return 1, nil
			}
		})
		result <- err
	}()
	<-started
	cancel()
	if err := <-result; !errors.Is(err, context.Canceled) {
		t.Fatalf("client err=%v", err)
	}
	close(release)
	<-completed
	if _, hit := cache.get(key, accountHomeVersion{}, time.Now()); !hit {
		t.Fatal("abandoned build did not finish into cache")
	}
	group.Close()
}
