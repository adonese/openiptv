package main

import (
	"errors"
	"fmt"
	"testing"
	"time"
)

func versionMovie(remote, title string, year int, ids map[string]string) Media {
	media := versionMedia(remote, title, year, ids)
	media.Type, media.CategoryRemoteID = ContentMovie, "movies"
	media.ID = stableMediaID(media.ProviderID, media.Type, remote)
	return media
}

func TestSharedProgressUpgradeCapturesIdentityBeforeFirstCatalogWrite(t *testing.T) {
	exerciseUpgradeProgressIdentities(t, newVersionFixture(t, nil))
}

func exerciseUpgradeProgressIdentities(t *testing.T, store *Store) {
	t.Helper()
	for _, reuse := range []bool{false, true} {
		t.Run(fmt.Sprintf("reuse=%t", reuse), func(t *testing.T) {
			old := versionMovie("upgrade-source", "Lost", 2004, map[string]string{"tmdb": "4607"})
			publishVersionFixture(t, store, 1, []Media{old})
			scope := versionScope(t, store, fmt.Sprintf("upgrade-%t", reuse))
			at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
			if _, _, err := store.AccountPutProgress(t.Context(), scope, old.ID, ProgressMutationRequest{
				PositionMS: 123000, DurationMS: 600000, PlayedAt: at, EventID: "old-work-watch",
			}); err != nil {
				t.Fatal(err)
			}
			if _, _, err := store.AccountRemoveProgress(t.Context(), scope, old.ID, RemoveProgressRequest{PlayedAt: at.Add(time.Minute), EventID: "old-work-remove"}); err != nil {
				t.Fatal(err)
			}
			// Model schema21 progress with newly migrated, empty identity tables.
			// The first operation after migration is publication, never a read.
			for _, table := range []string{"content_progress_work_states", "content_progress_origins", "content_identity_snapshots"} {
				if _, err := store.db.Exec(`DELETE FROM ` + table); err != nil {
					t.Fatal(err)
				}
			}
			if _, err := store.db.Exec(`UPDATE content_identity_epoch SET initialized=0`); err != nil {
				t.Fatal(err)
			}
			store.contentIdentityMu.Lock()
			store.contentIdentitiesReady = false
			store.progressReconciled = nil
			store.contentIdentityMu.Unlock()
			replacement := versionMovie("upgrade-replacement", "مفقود", 2004, map[string]string{"tmdb": "4607"})
			items := []Media{replacement}
			repurposed := old
			repurposed.Name, repurposed.Metadata = "Fringe", map[string]string{"tmdb": "1705"}
			if reuse {
				items = append(items, repurposed)
			}
			publishVersionFixture(t, store, 1, items)
			state, err := store.AccountPlaybackState(t.Context(), scope, replacement.ID)
			if err != nil || !state.Removed || state.PositionMS != 123000 || state.EventID != "old-work-remove" {
				t.Fatalf("replacement lost migrated work=%+v err=%v", state, err)
			}
			if reuse {
				if state, err := store.AccountPlaybackState(t.Context(), scope, repurposed.ID); !errors.Is(err, ErrProgressStateNotFound) {
					t.Fatalf("repurposed media inherited old work=%+v err=%v", state, err)
				}
				// New work's clock can be older than the old work's checkpoint.
				state, applied, err := store.AccountPutProgress(t.Context(), scope, repurposed.ID, ProgressMutationRequest{
					PositionMS: 55000, DurationMS: 600000, PlayedAt: at.Add(-time.Minute), EventID: "new-work-watch",
				})
				if err != nil || !applied || state.EventID != "new-work-watch" || state.Removed {
					t.Fatalf("new work blocked by old LWW=%+v applied=%t err=%v", state, applied, err)
				}
			}
			states, err := store.AccountPlaybackStates(t.Context(), scope, 100)
			if err != nil {
				t.Fatal(err)
			}
			found := false
			for _, state := range states {
				if state.MediaID == replacement.ID {
					found = state.Removed && state.EventID == "old-work-remove"
				}
			}
			if !found {
				t.Fatalf("migrated replacement omitted from sync=%+v", states)
			}
			if state, err := store.AccountPlaybackState(t.Context(), scope, replacement.ID); err != nil || state.EventID != "old-work-remove" || !state.Removed {
				t.Fatalf("repurpose erased old durable work=%+v err=%v", state, err)
			}
		})
	}
}

func TestPartialExternalIDCannotBridgeSharedEpisodeProgress(t *testing.T) {
	exercisePartialExternalIDProgress(t, newVersionFixture(t, nil))
}

func TestReusedEpisodeCoordinatesRetainPrunableWorkTombstones(t *testing.T) {
	exerciseReusedEpisodeCoordinates(t, newVersionFixture(t, nil))
}

func exerciseReusedEpisodeCoordinates(t *testing.T, store *Store) {
	t.Helper()
	a, b := versionMedia("coordinate-a", "Coordinate Fixture", 2015, nil), versionMedia("coordinate-b", "Coordinate Fixture [4K]", 2015, nil)
	publishVersionFixture(t, store, 1, []Media{a, b})
	ea := cacheVersionEpisodes(t, store, a)
	scope := versionScope(t, store, "coordinate-review")
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, ProgressMutationRequest{PositionMS: 123000, DurationMS: 600000, PlayedAt: at, EventID: "coordinate-watch"}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountRemoveProgress(t.Context(), scope, ea[0].ID, RemoveProgressRequest{PlayedAt: at.Add(time.Minute), EventID: "coordinate-remove"}); err != nil {
		t.Fatal(err)
	}
	stored, err := store.MediaByID(t.Context(), a.ID)
	if err != nil {
		t.Fatal(err)
	}
	ea[0].SeasonNumber = 2 // Provider reused this episode ID for S2E1.
	if err := store.CacheEpisodes(t.Context(), *stored, ea); err != nil {
		t.Fatal(err)
	}
	if state, err := store.AccountPlaybackState(t.Context(), scope, ea[0].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("reused coordinate inherited S1E1=%+v err=%v", state, err)
	}
	if state, applied, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, ProgressMutationRequest{PositionMS: 44000, DurationMS: 600000, PlayedAt: at.Add(-time.Minute), EventID: "coordinate-new-watch"}); err != nil || !applied || state.Removed || state.EventID != "coordinate-new-watch" {
		t.Fatalf("new coordinate blocked by old tuple=%+v applied=%t err=%v", state, applied, err)
	}
	if _, err := store.PruneAccountPlaybackEvents(t.Context(), time.Now().UTC().Add(2*playbackEventRetention)); err != nil {
		t.Fatal(err)
	}
	// The retired coordinate has no canonical per-media row left. Its work
	// checkpoint must retain its event/origin through ordinary ledger pruning.
	var retained int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE subject_id=? AND profile_id=? AND event_id='coordinate-remove'`, scope.Subject, scope.ProfileID).Scan(&retained); err != nil || retained != 1 {
		t.Fatalf("work checkpoint event pruned count=%d err=%v", retained, err)
	}
	eb := cacheVersionEpisodes(t, store, b)
	if state, err := store.AccountPlaybackState(t.Context(), scope, eb[0].ID); err != nil || !state.Removed || state.PositionMS != 123000 || state.EventID != "coordinate-remove" {
		t.Fatalf("late version lost retired-coordinate tombstone=%+v err=%v", state, err)
	}
	if state, err := store.AccountPlaybackState(t.Context(), scope, ea[0].ID); err != nil || state.EventID != "coordinate-new-watch" || state.Removed {
		t.Fatalf("late S1E1 hydration changed S2E1=%+v err=%v", state, err)
	}
	// A delayed upstream response belongs to the source fingerprint fetched,
	// never to a different show which has since reused its parent series ID.
	a.Name = "Repurposed Coordinate Fixture"
	publishVersionFixture(t, store, 1, []Media{a, b})
	if err := store.CacheEpisodes(t.Context(), *stored, ea); !errors.Is(err, ErrProgressTargetNotFound) {
		t.Fatalf("stale series hydration accepted after source change=%v", err)
	}
}

func exercisePartialExternalIDProgress(t *testing.T, store *Store) {
	t.Helper()
	a := versionMedia("partial-a", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt0411008"})
	b := versionMedia("partial-b", "مفقود", 2004, map[string]string{"tmdb": "4607"})
	c := versionMedia("partial-c", "Perdus", 2004, map[string]string{"tmdb": "4607", "imdb": "tt1234567"})
	publishVersionFixture(t, store, 1, []Media{a, b, c})
	ea, eb, ec := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b), cacheVersionEpisodes(t, store, c)
	scope := versionScope(t, store, "partial-id-review")
	if versions, err := store.SeriesVersions(t.Context(), b.ID, true); err != nil || len(versions) != 0 {
		t.Fatalf("partial ID discovery bridged identities=%+v err=%v", versions, err)
	}
	request := ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Hour), EventID: "partial-source-watch"}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, eb[0].ID, request); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{ea[0].ID, ec[0].ID} {
		if state, err := store.AccountPlaybackState(t.Context(), scope, id); !errors.Is(err, ErrProgressStateNotFound) {
			t.Fatalf("partial ID watch bridged identities=%+v err=%v", state, err)
		}
	}
	states, err := store.AccountPlaybackStates(t.Context(), scope, 100)
	if err != nil || len(states) != 1 || states[0].MediaID != eb[0].ID {
		t.Fatalf("partial ID sync projections=%+v err=%v", states, err)
	}
}

func TestVODDetailIdentitiesInvalidateAmbiguousRemakeProgress(t *testing.T) {
	exerciseVODIdentityProgress(t, newVersionFixture(t, nil))
}

func exerciseVODIdentityProgress(t *testing.T, store *Store) {
	t.Helper()
	a, b := versionMovie("vod-a", "The Thing", 0, nil), versionMovie("vod-b", "The Thing", 0, nil)
	publishVersionFixture(t, store, 1, []Media{a, b})
	scope := versionScope(t, store, "vod-identity-review")
	at := time.Now().UTC().Add(-time.Hour)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, a.ID, ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: at, EventID: "weak-listing-watch"}); err != nil {
		t.Fatal(err)
	}
	for index, item := range []Media{a, b} {
		media, err := store.MediaByID(t.Context(), item.ID)
		if err != nil || media == nil {
			t.Fatalf("detail target=%+v err=%v", media, err)
		}
		year, id := 1982, "1091"
		if index == 1 {
			year, id = 2011, "60935"
		}
		if _, err := store.PutVODDetails(t.Context(), *media, VODDetails{Year: &year, ExternalIDs: map[string]string{"tmdb": id}}, time.Now().UTC(), time.Hour, 2*time.Hour); err != nil {
			t.Fatal(err)
		}
	}
	for _, id := range []string{a.ID, b.ID} {
		if state, err := store.AccountPlaybackState(t.Context(), scope, id); !errors.Is(err, ErrProgressStateNotFound) {
			t.Fatalf("weak origin crossed enriched remakes=%+v err=%v", state, err)
		}
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, a.ID, ProgressMutationRequest{PositionMS: 50000, DurationMS: 600000, PlayedAt: at.Add(-time.Minute), EventID: "identified-1982-watch"}); err != nil {
		t.Fatal(err)
	}
	if state, err := store.AccountPlaybackState(t.Context(), scope, b.ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("identified detail crossed remake=%+v err=%v", state, err)
	}
	// An unchanged listing must retain effective detail identity across sync.
	publishVersionFixture(t, store, 1, []Media{a, b})
	if state, err := store.AccountPlaybackState(t.Context(), scope, a.ID); err != nil || state.EventID != "identified-1982-watch" {
		t.Fatalf("unchanged sync lost detail identity=%+v err=%v", state, err)
	}
	if state, err := store.AccountPlaybackState(t.Context(), scope, b.ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("unchanged sync restored remake bridge=%+v err=%v", state, err)
	}
	// Stale hydration cannot overwrite a new provider fingerprint.
	stale, err := store.MediaByID(t.Context(), b.ID)
	if err != nil {
		t.Fatal(err)
	}
	b.Name = "A Different Movie"
	publishVersionFixture(t, store, 1, []Media{a, b})
	year := 1982
	if _, err := store.PutVODDetails(t.Context(), *stale, VODDetails{Year: &year, ExternalIDs: map[string]string{"tmdb": "1091"}}, time.Now().UTC().Add(time.Minute), time.Hour, 2*time.Hour); !errors.Is(err, ErrVODDetailTargetNotFound) {
		t.Fatalf("stale details accepted after fingerprint change=%v", err)
	}
	identity, err := contentIdentityByID(t.Context(), store.db, b.ID)
	if err != nil || identity.TitleKey != "a different movie" || identity.Year != 0 || identity.TMDBID != "" {
		t.Fatalf("new fingerprint retained old detail identity=%+v err=%v", identity, err)
	}
}

func TestIdentityEpochReconcilesChangesFromAnotherStore(t *testing.T) {
	exerciseIdentityEpochProgress(t, newVersionFixture(t, nil))
}

func TestAccountWorkHistoryDeletionCascadesAndLegacyRemains(t *testing.T) {
	exerciseWorkHistoryCascade(t, newVersionFixture(t, nil))
}

func exerciseWorkHistoryCascade(t *testing.T, store *Store) {
	t.Helper()
	a, b := versionMovie("cascade-a", "Cascade Fixture", 2001, nil), versionMovie("cascade-b", "Cascade Fixture [4K]", 2001, nil)
	publishVersionFixture(t, store, 1, []Media{a, b})
	at := time.Now().UTC().Add(-time.Hour)
	if _, _, err := store.PutProgress(t.Context(), a.ID, ProgressMutationRequest{PositionMS: 66000, DurationMS: 600000, PlayedAt: at, EventID: "cascade-legacy-watch"}); err != nil {
		t.Fatal(err)
	}
	scope := versionScope(t, store, "cascade-review")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, a.ID, ProgressMutationRequest{PositionMS: 99000, DurationMS: 600000, PlayedAt: at, EventID: "cascade-account-watch"}); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`DELETE FROM account_profiles WHERE subject_id=? AND profile_id=?`, scope.Subject, scope.ProfileID); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"content_progress_origins", "content_progress_work_states"} {
		var count int
		if err := store.db.QueryRow(`SELECT COUNT(*) FROM `+table+` WHERE subject_id=? AND profile_id=?`, scope.Subject, scope.ProfileID).Scan(&count); err != nil || count != 0 {
			t.Fatalf("account deletion retained %s rows=%d err=%v", table, count, err)
		}
	}
	scope = versionScope(t, store, scope.Subject)
	if state, err := store.AccountPlaybackState(t.Context(), scope, b.ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("new profile resurrected deleted account history=%+v err=%v", state, err)
	}
	if state, err := store.PlaybackState(t.Context(), b.ID); err != nil || state.PositionMS != 66000 || state.EventID != "cascade-legacy-watch" {
		t.Fatalf("account deletion changed legacy history=%+v err=%v", state, err)
	}
}

func TestDefaultOwnerAdoptionRetainsImmutableWorkHistory(t *testing.T) {
	exerciseDefaultOwnerWorkHistory(t, newVersionFixture(t, nil))
}

func exerciseDefaultOwnerWorkHistory(t *testing.T, store *Store) {
	t.Helper()
	a, b := versionMovie("adoption-a", "Adoption Fixture", 2007, map[string]string{"tmdb": "4607"}), versionMovie("adoption-b", "Adoption Fixture [4K]", 2007, map[string]string{"tmdb": "4607"})
	publishVersionFixture(t, store, 1, []Media{a})
	at := time.Now().UTC().Add(-time.Hour)
	if _, _, err := store.PutProgress(t.Context(), a.ID, ProgressMutationRequest{PositionMS: 121000, DurationMS: 600000, PlayedAt: at, EventID: "adoption-legacy-watch"}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.RemoveProgress(t.Context(), a.ID, RemoveProgressRequest{PlayedAt: at.Add(time.Minute), EventID: "adoption-legacy-remove"}); err != nil {
		t.Fatal(err)
	}
	a.Name, a.Metadata = "Other Adopted Fixture", map[string]string{"tmdb": "99999"}
	publishVersionFixture(t, store, 1, []Media{a, b})
	options := DefaultOwnerMigrationOptions{Action: defaultOwnerActionApply, MigrationID: "work-history-adoption", OwnerSubject: "work-history-owner", ServiceStoppedConfirmed: true}
	if _, err := store.RunDefaultOwnerMigration(t.Context(), options); err != nil {
		t.Fatal(err)
	}
	scope := versionScope(t, store, options.OwnerSubject)
	if state, err := store.AccountPlaybackState(t.Context(), scope, b.ID); err != nil || !state.Removed || state.EventID != "adoption-legacy-remove" || state.PositionMS != 121000 {
		t.Fatalf("adoption lost immutable old work=%+v err=%v", state, err)
	}
	if state, err := store.AccountPlaybackState(t.Context(), scope, a.ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("adoption relabeled reused media=%+v err=%v", state, err)
	}
	options.Action = defaultOwnerActionRollback
	if _, err := store.RunDefaultOwnerMigration(t.Context(), options); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"content_progress_origins", "content_progress_work_states"} {
		var count int
		if err := store.db.QueryRow(`SELECT COUNT(*) FROM `+table+` WHERE subject_id=?`, scope.Subject).Scan(&count); err != nil || count != 0 {
			t.Fatalf("adoption rollback retained %s rows=%d err=%v", table, count, err)
		}
	}
	if state, err := store.PlaybackState(t.Context(), b.ID); err != nil || !state.Removed || state.EventID != "adoption-legacy-remove" {
		t.Fatalf("adoption rollback changed legacy checkpoint=%+v err=%v", state, err)
	}
}

func exerciseIdentityEpochProgress(t *testing.T, writer *Store) {
	t.Helper()
	// Independent serving/worker Store instances share the database, not their
	// in-memory reconciliation maps. Multiple pool connections exercise SQL.
	reader := &Store{db: writer.db, archive: writer.archive}
	a, b := versionMedia("epoch-a", "Epoch Fixture", 1997, nil), versionMedia("epoch-b", "Epoch Fixture [4K]", 1997, nil)
	publishVersionFixture(t, writer, 1, []Media{a})
	ea := cacheVersionEpisodes(t, writer, a)
	scope := versionScope(t, writer, "epoch-review")
	if _, _, err := writer.AccountPutProgress(t.Context(), scope, ea[0].ID, ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Hour), EventID: "epoch-watch"}); err != nil {
		t.Fatal(err)
	}
	if states, err := reader.AccountPlaybackStates(t.Context(), scope, 100); err != nil || len(states) != 1 {
		t.Fatalf("initial reader reconcile=%+v err=%v", states, err)
	}
	publishVersionFixture(t, writer, 1, []Media{b})
	eb := cacheVersionEpisodes(t, writer, b)
	states, err := reader.AccountPlaybackStates(t.Context(), scope, 100)
	if err != nil {
		t.Fatal(err)
	}
	found := false
	for _, state := range states {
		found = found || state.MediaID == eb[0].ID && state.EventID == "epoch-watch"
	}
	if !found {
		t.Fatalf("independent Store missed hydrated version=%+v", states)
	}
	feed, err := reader.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentSeries, IncludeLocked: true, Limit: 2})
	if err != nil || len(feed.Sections[0].Items) != 1 || feed.Sections[0].Items[0].MediaID != eb[0].ID {
		t.Fatalf("independent Store feed missed replacement=%+v err=%v", feed, err)
	}
}

func TestContinueWatchingVersionsCannotCrowdOutDistinctWorks(t *testing.T) {
	for _, kind := range []string{ContentMovie, ContentSeries} {
		t.Run(kind, func(t *testing.T) {
			exerciseCrowdedVersionFeed(t, newVersionFixture(t, nil), kind)
		})
	}
}

func TestContentIdentityRollbackRefusesDurableHistoryLoss(t *testing.T) {
	media := versionMovie("rollback", "Rollback Fixture", 2001, nil)
	store := newVersionFixture(t, []Media{media})
	if _, _, err := store.PutProgress(t.Context(), media.ID, ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Hour), EventID: "rollback-watch"}); err != nil {
		t.Fatal(err)
	}
	exerciseWorkHistoryRollbackGuard(t, store)
}

func exerciseWorkHistoryRollbackGuard(t *testing.T, store *Store) {
	t.Helper()
	tx, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tx.ExecContext(t.Context(), contentIdentityDownSQL); err == nil {
		_ = tx.Rollback()
		t.Fatal("rollback allowed dropping durable work history")
	}
	if err := tx.Rollback(); err != nil {
		t.Fatal(err)
	}
	var count int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM content_progress_work_states`).Scan(&count); err != nil || count == 0 {
		t.Fatalf("rejected rollback discarded checkpoints count=%d err=%v", count, err)
	}
	if _, err := contentIdentityEpoch(t.Context(), store.db); err != nil {
		t.Fatalf("rejected rollback discarded identity epoch=%v", err)
	}
}

func exerciseCrowdedVersionFeed(t *testing.T, store *Store, kind string) {
	t.Helper()
	const versions = 11 // exceeds the former 4*limit=8 raw-row window
	media := make([]Media, 0, versions+1)
	for index := range versions {
		item := versionMedia(fmt.Sprintf("crowded-%02d", index), "Lost", 2004, nil)
		if kind == ContentMovie {
			item = versionMovie(item.RemoteID, "Lost", 2004, nil)
		}
		media = append(media, item)
	}
	other := versionMedia("crowded-other", "Fringe", 2008, nil)
	if kind == ContentMovie {
		other = versionMovie(other.RemoteID, "Fringe", 2008, nil)
	}
	media = append(media, other)
	publishVersionFixture(t, store, 1, media)
	ids := make([]string, len(media))
	for index, item := range media {
		ids[index] = item.ID
		if kind == ContentSeries {
			ids[index] = cacheVersionEpisodes(t, store, item)[0].ID
		}
	}
	scope := versionScope(t, store, "crowded-review-"+kind)
	at := time.Now().UTC().Add(-time.Hour)
	for index, id := range []string{ids[len(ids)-1], ids[versions-1]} {
		if _, _, err := store.AccountPutProgress(t.Context(), scope, id, ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: at.Add(time.Duration(index) * time.Minute), EventID: fmt.Sprintf("crowded-watch-%d", index)}); err != nil {
			t.Fatal(err)
		}
	}
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: kind, IncludeLocked: true, Limit: 2})
	if err != nil || len(feed.Sections[0].Items) != 2 {
		t.Fatalf("aliases crowded out distinct work=%+v err=%v", feed, err)
	}
	if feed.Sections[0].Items[0].MediaID != ids[versions-1] || feed.Sections[0].Items[1].MediaID != ids[len(ids)-1] {
		t.Fatalf("feed lost source or older distinct work=%+v", feed.Sections[0].Items)
	}
}
