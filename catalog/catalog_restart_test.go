package main

import (
	"context"
	"fmt"
	"net/http"
	"testing"
	"time"
)

func TestCatalogRestartServesWhileMaintenanceWaits(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	s := NewService(Config{}, store)
	defer s.Close()
	setAccountVerifierForTest(t, s, catalogVerifierMap{"viewer": {Subject: "viewer"}})
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan struct{})
	go func() { defer close(done); runCatalogBackground(ctx, s, false, false) }()
	h := s.Routes()
	for _, path := range []string{"/v1/me/home", "/v1/football/fixtures", "/v1/media?type=MOVIE&sort=name_asc&limit=60"} {
		start := time.Now()
		w := performAccountRequest(h, http.MethodGet, path, "", "viewer")
		if w.Code != 200 {
			t.Fatalf("%s status=%d", path, w.Code)
		}
		t.Logf("%s %s", path, time.Since(start))
	}
	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("restart grace prevented shutdown")
	}
}

func TestCachedEpisodeSeriesPageAdvancesPastMissingSeries(t *testing.T) {
	store, _, series, _ := newFeedFixture(t)
	ctx := t.Context()
	// Fill the first page with stale episode rows. They must advance the cursor
	// even though none can enqueue work; the valid cached series is on page two.
	for i := 0; i < cachedEpisodeSeriesPageSize; i++ {
		id := fmt.Sprintf("!stale-%03d", i)
		if _, err := store.db.ExecContext(ctx, `INSERT INTO episodes(id,provider_id,series_id,series_remote_id,
		season_number,episode_number,name,stream_url,fetched_at) VALUES(?,1,?,'old',1,1,'old','',0)`, id, id); err != nil {
			t.Fatal(err)
		}
	}
	ids, next, err := store.cachedEpisodeSeriesPage(ctx, "")
	if err != nil || len(ids) != 0 || next == "" {
		t.Fatalf("first page = %v %q %v", ids, next, err)
	}
	ids, next, err = store.cachedEpisodeSeriesPage(ctx, next)
	if err != nil || len(ids) != 1 || ids[0] != series.ID || next != "" {
		t.Fatalf("last page = %v %q %v", ids, next, err)
	}
}
