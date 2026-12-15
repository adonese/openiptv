package main

import (
	"fmt"
	"sync"
	"testing"
	"time"
)

func TestPostgresExactVersionsAndSharedProgress(t *testing.T) {
	if *postgresIntegrationMainURL == "" {
		t.Skip("PostgreSQL rehearsal URL was not supplied")
	}
	resetPostgresRehearsal(t, *postgresIntegrationMainURL)
	store, err := OpenStore(*postgresIntegrationMainURL, "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	if _, err := store.EnsureProvider(t.Context(), Config{ProviderName: "Versions rehearsal", UpstreamBaseURL: "https://fixture.invalid"}); err != nil {
		t.Fatal(err)
	}
	a, b, c := versionMedia("a", "Lost [720p]", 2004, nil), versionMedia("b", "Lost [4K]", 2004, nil), versionMedia("c", "Lost [1080p]", 2004, nil)
	publishVersionFixture(t, store, 1, []Media{a, b, c, versionMedia("remake", "Lost", 2018, nil)})
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	scope := versionScope(t, store, "versions-postgres-owner")
	versions, err := store.SeriesVersions(t.Context(), a.ID, false)
	if err != nil || len(versions) != 2 {
		t.Fatalf("PostgreSQL versions=%+v err=%v", versions, err)
	}

	base := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	const workers = 40
	start := make(chan struct{})
	failures := make(chan error, workers)
	var group sync.WaitGroup
	for index := range workers {
		group.Add(1)
		go func() {
			defer group.Done()
			<-start
			id := ea[0].ID
			if index%2 == 1 {
				id = eb[0].ID
			}
			_, _, err := store.AccountPutProgress(t.Context(), scope, id, ProgressMutationRequest{
				PositionMS: int64(index + 1), DurationMS: 600000,
				PlayedAt: base.Add(time.Duration(index) * time.Millisecond), EventID: fmt.Sprintf("version-concurrent-%02d", index),
			})
			if err != nil {
				failures <- err
			}
		}()
	}
	close(start)
	group.Wait()
	close(failures)
	for err := range failures {
		t.Errorf("PostgreSQL concurrent alias save: %v", err)
	}
	for _, id := range []string{ea[0].ID, eb[0].ID} {
		state, err := store.AccountPlaybackState(t.Context(), scope, id)
		if err != nil || state.EventID != "version-concurrent-39" || state.PositionMS != workers {
			t.Fatalf("PostgreSQL converged alias=%+v err=%v", state, err)
		}
	}
	var eventCount int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE subject_id=?`, scope.Subject).Scan(&eventCount); err != nil || eventCount != workers {
		t.Fatalf("PostgreSQL source ledger=%d err=%v", eventCount, err)
	}
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentSeries, IncludeLocked: true, Limit: 30})
	if err != nil || len(feed.Sections[0].Items) != 1 || feed.Sections[0].Items[0].MediaID != eb[0].ID {
		t.Fatalf("PostgreSQL deduplicated feed=%+v err=%v", feed, err)
	}
	if _, applied, err := store.AccountRemoveProgress(t.Context(), scope, ea[0].ID, RemoveProgressRequest{PlayedAt: base.Add(time.Minute), EventID: "version-remove"}); err != nil || !applied {
		t.Fatalf("PostgreSQL remove applied=%t err=%v", applied, err)
	}
	ec := cacheVersionEpisodes(t, store, c)
	state, err := store.AccountPlaybackState(t.Context(), scope, ec[0].ID)
	if err != nil || !state.Removed || state.EventID != "version-remove" {
		t.Fatalf("PostgreSQL hydrated tombstone=%+v err=%v", state, err)
	}
	seen := make(map[string]bool)
	cursor := accountProgressCursor{}
	for {
		states, next, err := store.AccountPlaybackStatesPage(t.Context(), scope, 1, cursor)
		if err != nil {
			t.Fatal(err)
		}
		for _, state := range states {
			if seen[state.MediaID] || !state.Removed {
				t.Fatalf("PostgreSQL progress page=%+v", state)
			}
			seen[state.MediaID] = true
		}
		if next == "" {
			break
		}
		cursor, err = parseAccountProgressCursor(next, scope)
		if err != nil {
			t.Fatal(err)
		}
	}
	if len(seen) != 3 {
		t.Fatalf("PostgreSQL walked versions=%v", seen)
	}
	assertPostgresMigrationVersion(t, store.db, 22)
	t.Run("upgrade before first read", func(t *testing.T) { exerciseUpgradeProgressIdentities(t, store) })
	t.Run("partial ID ambiguity", func(t *testing.T) { exercisePartialExternalIDProgress(t, store) })
	t.Run("reused episode coordinates", func(t *testing.T) { exerciseReusedEpisodeCoordinates(t, store) })
	t.Run("effective VOD identity", func(t *testing.T) { exerciseVODIdentityProgress(t, store) })
	t.Run("independent serving Store", func(t *testing.T) { exerciseIdentityEpochProgress(t, store) })
	for _, kind := range []string{ContentMovie, ContentSeries} {
		t.Run("crowded continuation "+kind, func(t *testing.T) { exerciseCrowdedVersionFeed(t, store, kind) })
	}
	t.Run("profile deletion cascade", func(t *testing.T) { exerciseWorkHistoryCascade(t, store) })
	t.Run("default owner work adoption", func(t *testing.T) { exerciseDefaultOwnerWorkHistory(t, store) })
	t.Run("rollback retains work history", func(t *testing.T) { exerciseWorkHistoryRollbackGuard(t, store) })
}
