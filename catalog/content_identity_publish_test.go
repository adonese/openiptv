package main

import (
	"context"
	"database/sql"
	"fmt"
	"reflect"
	"sort"
	"testing"
	"time"
)

// legacyPublishContentIdentities is identity publication as it was before it
// became change-only: write every staged listing identity, copy every staged
// series' identity onto its stored episodes, then restore every movie's
// detail identity. The change-only publish must store exactly what this did.
func legacyPublishContentIdentities(ctx context.Context, tx *sql.Tx, providerID, generation int64) error {
	if _, err := tx.ExecContext(ctx, `
		INSERT INTO content_identity_snapshots(media_id, provider_id, media_type, title_key, release_year, imdb_id, tmdb_id, tvdb_id)
		SELECT media_id, provider_id, media_type, title_key, release_year, imdb_id, tmdb_id, tvdb_id
		FROM staged_content_identities WHERE provider_id=? AND generation=?
		ON CONFLICT(media_id) DO UPDATE SET
			provider_id=excluded.provider_id, media_type=excluded.media_type,
			title_key=excluded.title_key, release_year=excluded.release_year,
			imdb_id=excluded.imdb_id, tmdb_id=excluded.tmdb_id, tvdb_id=excluded.tvdb_id
	`, providerID, generation); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `
		UPDATE content_identity_snapshots SET
			title_key=(SELECT s.title_key FROM staged_content_identities s WHERE s.media_id=parent_series_id AND s.provider_id=? AND s.generation=?),
			release_year=(SELECT s.release_year FROM staged_content_identities s WHERE s.media_id=parent_series_id AND s.provider_id=? AND s.generation=?),
			imdb_id=(SELECT s.imdb_id FROM staged_content_identities s WHERE s.media_id=parent_series_id AND s.provider_id=? AND s.generation=?),
			tmdb_id=(SELECT s.tmdb_id FROM staged_content_identities s WHERE s.media_id=parent_series_id AND s.provider_id=? AND s.generation=?),
			tvdb_id=(SELECT s.tvdb_id FROM staged_content_identities s WHERE s.media_id=parent_series_id AND s.provider_id=? AND s.generation=?)
		WHERE media_type='EPISODE' AND EXISTS(SELECT 1 FROM staged_content_identities s WHERE s.media_id=parent_series_id AND s.provider_id=? AND s.generation=?)
	`, providerID, generation, providerID, generation, providerID, generation, providerID, generation, providerID, generation, providerID, generation); err != nil {
		return err
	}
	_, err := refreshEffectiveVODIdentities(ctx, tx, providerID, "")
	return err
}

func identitySnapshotsForTest(ctx context.Context, queryer sqlQueryer) (map[string]contentIdentity, error) {
	rows, err := queryer.QueryContext(ctx, `SELECT `+contentIdentityColumns+` FROM content_identity_snapshots`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	identities := make(map[string]contentIdentity)
	for rows.Next() {
		identity, err := scanContentIdentity(rows)
		if err != nil {
			return nil, err
		}
		identities[identity.MediaID] = identity
	}
	return identities, rows.Err()
}

// workKeysForTest derives logged work keys the way bumpContentIdentityEpochFor does.
func workKeysForTest(identities ...contentIdentity) map[contentIdentity]bool {
	keys := make(map[contentIdentity]bool)
	for _, identity := range identities {
		work := identity.asWork()
		keys[contentIdentity{MediaType: work.MediaType, TitleKey: work.TitleKey,
			IMDbID: work.IMDbID, TMDBID: work.TMDBID, TVDBID: work.TVDBID}] = true
	}
	return keys
}

// sharingWorkKeysForTest adds to keys the work keys of the stored movies and
// series sharing an external ID with one of them.
func sharingWorkKeysForTest(keys map[contentIdentity]bool, stored map[string]contentIdentity) map[contentIdentity]bool {
	ids := make(map[contentIdentity]bool)
	for key := range keys {
		for _, id := range []contentIdentity{
			{MediaType: key.MediaType, IMDbID: key.IMDbID}, {MediaType: key.MediaType, TMDBID: key.TMDBID},
			{MediaType: key.MediaType, TVDBID: key.TVDBID},
		} {
			if id.IMDbID+id.TMDBID+id.TVDBID != "" {
				ids[id] = true
			}
		}
	}
	all := make(map[contentIdentity]bool, len(keys))
	for key := range keys {
		all[key] = true
	}
	for _, identity := range stored {
		if identity.MediaType != ContentMovie && identity.MediaType != ContentSeries {
			continue
		}
		if identity.IMDbID != "" && ids[contentIdentity{MediaType: identity.MediaType, IMDbID: identity.IMDbID}] ||
			identity.TMDBID != "" && ids[contentIdentity{MediaType: identity.MediaType, TMDBID: identity.TMDBID}] ||
			identity.TVDBID != "" && ids[contentIdentity{MediaType: identity.MediaType, TVDBID: identity.TVDBID}] {
			for key := range workKeysForTest(identity) {
				all[key] = true
			}
		}
	}
	return all
}

func loggedWorkKeysForTest(t *testing.T, store *Store, after uint64) map[contentIdentity]bool {
	t.Helper()
	rows, err := store.db.QueryContext(t.Context(), `SELECT media_type, title_key, imdb_id, tmdb_id, tvdb_id
		FROM content_identity_epoch_changes WHERE revision>?`, int64(after))
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	keys := make(map[contentIdentity]bool)
	for rows.Next() {
		var key contentIdentity
		if err := rows.Scan(&key.MediaType, &key.TitleKey, &key.IMDbID, &key.TMDBID, &key.TVDBID); err != nil {
			t.Fatal(err)
		}
		keys[key] = true
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return keys
}

func describeKeysForTest(keys map[contentIdentity]bool) []string {
	described := make([]string, 0, len(keys))
	for key := range keys {
		described = append(described, fmt.Sprintf("%s|%s|%s|%s|%s", key.MediaType, key.TitleKey, key.IMDbID, key.TMDBID, key.TVDBID))
	}
	sort.Strings(described)
	return described
}

type checkedIdentityPublish struct {
	changed  map[string]contentIdentity // stored identities the publish inserted or changed
	logged   map[contentIdentity]bool   // work keys logged by the publish's epoch advance
	advanced uint64                     // how far the publish advanced the epoch
}

// publishIdentitiesChecked publishes media as provider 1's next generation
// and checks, inside the publish transaction, that the legacy publication
// would store nothing different. It reports what changed and what was logged,
// and fails unless exactly the work keys of the changed rows, and of the works
// sharing their external IDs, were logged.
func publishIdentitiesChecked(t *testing.T, store *Store, media []Media) checkedIdentityPublish {
	t.Helper()
	ctx := t.Context()
	before, err := identitySnapshotsForTest(ctx, store.db)
	if err != nil {
		t.Fatal(err)
	}
	revision := identityEpochForTest(t, store)
	generation, err := store.NextGeneration(ctx, 1)
	if err != nil {
		t.Fatal(err)
	}
	checked := false
	var referenceErr error
	store.beforeCatalogPublishCommit = func(tx *sql.Tx) error {
		checked = true
		published, err := identitySnapshotsForTest(ctx, tx)
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `SAVEPOINT legacy_identity_publish`); err != nil {
			return err
		}
		if err := legacyPublishContentIdentities(ctx, tx, 1, generation); err != nil {
			return err
		}
		legacy, err := identitySnapshotsForTest(ctx, tx)
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `ROLLBACK TO SAVEPOINT legacy_identity_publish`); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `RELEASE SAVEPOINT legacy_identity_publish`); err != nil {
			return err
		}
		for id, want := range legacy {
			if got, found := published[id]; !found || got != want {
				referenceErr = fmt.Errorf("identity %s published as %+v (found=%t), legacy publication stores %+v", id, got, found, want)
				return nil
			}
		}
		if len(published) != len(legacy) {
			referenceErr = fmt.Errorf("published %d identities, legacy publication stores %d", len(published), len(legacy))
		}
		return nil
	}
	publishVersionFixture(t, store, 1, media)
	store.beforeCatalogPublishCommit = nil
	if !checked {
		t.Fatal("the publish did not reach its commit hook")
	}
	if referenceErr != nil {
		t.Fatal(referenceErr)
	}
	after, err := identitySnapshotsForTest(ctx, store.db)
	if err != nil {
		t.Fatal(err)
	}
	result := checkedIdentityPublish{changed: make(map[string]contentIdentity)}
	var sides []contentIdentity
	for id, identity := range after {
		previous, found := before[id]
		if found && previous == identity {
			continue
		}
		result.changed[id] = identity
		if found {
			sides = append(sides, previous)
		}
		sides = append(sides, identity)
	}
	for id := range before {
		if _, found := after[id]; !found {
			t.Fatalf("publish deleted the stored identity of %s", id)
		}
	}
	result.advanced = identityEpochForTest(t, store) - revision
	result.logged = loggedWorkKeysForTest(t, store, revision)
	if want := sharingWorkKeysForTest(workKeysForTest(sides...), after); !reflect.DeepEqual(result.logged, want) {
		t.Fatalf("logged work keys %v, want the keys of the changed identities and of the works sharing their IDs %v",
			describeKeysForTest(result.logged), describeKeysForTest(want))
	}
	if want := uint64(min(1, len(result.changed))); result.advanced != want {
		t.Fatalf("publish of %d changed identities advanced the epoch by %d, want %d", len(result.changed), result.advanced, want)
	}
	return result
}

func putMovieDetailsForTest(t *testing.T, store *Store, movie Media, details VODDetails) {
	t.Helper()
	stored, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || stored == nil {
		t.Fatalf("movie lookup: %v %v", stored, err)
	}
	if _, err := store.PutVODDetails(t.Context(), *stored, details, time.Now().UTC(), time.Hour, 24*time.Hour); err != nil {
		t.Fatal(err)
	}
}

// countIdentitySnapshotWritesForTest counts every inserted or updated
// identity row from now on.
func countIdentitySnapshotWritesForTest(t *testing.T, store *Store) func() int {
	t.Helper()
	for _, statement := range []string{
		`CREATE TABLE identity_snapshot_writes(media_id TEXT NOT NULL)`,
		`CREATE TRIGGER identity_snapshot_inserted AFTER INSERT ON content_identity_snapshots
			BEGIN INSERT INTO identity_snapshot_writes(media_id) VALUES(new.media_id); END`,
		`CREATE TRIGGER identity_snapshot_updated AFTER UPDATE ON content_identity_snapshots
			BEGIN INSERT INTO identity_snapshot_writes(media_id) VALUES(new.media_id); END`,
	} {
		if _, err := store.db.ExecContext(t.Context(), statement); err != nil {
			t.Fatal(err)
		}
	}
	writes := func() int {
		t.Helper()
		var writes int
		if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM identity_snapshot_writes`).Scan(&writes); err != nil {
			t.Fatal(err)
		}
		if _, err := store.db.ExecContext(t.Context(), `DELETE FROM identity_snapshot_writes`); err != nil {
			t.Fatal(err)
		}
		return writes
	}
	// An unchanged value rewritten is still a write.
	if _, err := store.db.ExecContext(t.Context(), `UPDATE content_identity_snapshots SET title_key=title_key
		WHERE media_id=(SELECT MIN(media_id) FROM content_identity_snapshots)`); err != nil {
		t.Fatal(err)
	}
	if counted := writes(); counted != 1 {
		t.Fatalf("fixture: a rewritten identity counted %d writes, want 1", counted)
	}
	return writes
}

// The hourly publish wrote every identity (about 1.26M rows) and advanced the
// epoch unlogged, so every account's next progress or Home read reconciled
// all of its playback rows (about a minute) after only ~10 real changes.
func TestCatalogPublishWritesAndLogsOnlyChangedIdentities(t *testing.T) {
	store := newVersionFixture(t, nil)
	lost := versionMedia("lost", "Lost (2004)", 0, map[string]string{"tmdb": "4607"})
	fringe := versionMedia("fringe", "Fringe", 2008, nil)
	thing := versionMovie("thing", "The Thing", 0, nil)
	heat := versionMovie("heat", "Heat (1995)", 0, nil)
	alien := versionMovie("alien", "Alien", 1979, nil)
	dune := versionMovie("dune", "Dune (2021)", 0, nil)
	catalog := []Media{lost, fringe, thing, heat, alien}

	first := publishIdentitiesChecked(t, store, catalog)
	if len(first.changed) != len(catalog) {
		t.Fatalf("first publish changed %d identities, want %d", len(first.changed), len(catalog))
	}
	cacheVersionEpisodes(t, store, lost)
	cacheVersionEpisodes(t, store, fringe)
	year := 1982
	putMovieDetailsForTest(t, store, thing, VODDetails{Year: &year, ExternalIDs: map[string]string{"tmdb": "1091"}})
	putMovieDetailsForTest(t, store, heat, VODDetails{ExternalIDs: map[string]string{"tmdb": "949"}})
	putMovieDetailsForTest(t, store, alien, VODDetails{ExternalIDs: map[string]string{"tmdb": "348"}})

	t.Run("unchanged republish writes and advances nothing", func(t *testing.T) {
		writes := countIdentitySnapshotWritesForTest(t, store)
		unchanged := publishIdentitiesChecked(t, store, catalog)
		if len(unchanged.changed) != 0 || unchanged.advanced != 0 || len(unchanged.logged) != 0 {
			t.Fatalf("unchanged republish changed=%v advanced=%d logged=%v", unchanged.changed, unchanged.advanced,
				describeKeysForTest(unchanged.logged))
		}
		if written := writes(); written != 0 {
			t.Fatalf("unchanged republish wrote %d identity rows", written)
		}
	})

	t.Run("changed, added and removed identities log exactly their keys", func(t *testing.T) {
		retitled := lost
		retitled.Name, retitled.Metadata = "Lost", map[string]string{"tmdb": "4608"}
		identified := thing // a listing field outside the fingerprint; details still apply
		identified.Metadata = map[string]string{"imdb": "tt0084787"}
		changed := publishIdentitiesChecked(t, store, []Media{retitled, fringe, identified, heat, dune}) // alien removed
		ids := make([]string, 0, len(changed.changed))
		for id := range changed.changed {
			ids = append(ids, id)
		}
		sort.Strings(ids)
		episodes := []string{
			stableMediaID(1, MediaTypeEpisode, "lost-1"), stableMediaID(1, MediaTypeEpisode, "lost-2"),
		}
		want := []string{lost.ID, thing.ID, dune.ID, episodes[0], episodes[1]}
		sort.Strings(want)
		if !reflect.DeepEqual(ids, want) {
			t.Fatalf("changed identities %v, want the series, its episodes, the movie and the new movie %v", ids, want)
		}
		wantKeys := map[contentIdentity]bool{
			{MediaType: ContentSeries, TitleKey: "lost", TMDBID: "4607"}:                          true,
			{MediaType: ContentSeries, TitleKey: "lost", TMDBID: "4608"}:                          true,
			{MediaType: ContentMovie, TitleKey: "the thing", TMDBID: "1091"}:                      true,
			{MediaType: ContentMovie, TitleKey: "the thing", IMDbID: "tt0084787", TMDBID: "1091"}: true,
			{MediaType: ContentMovie, TitleKey: "dune"}:                                           true,
		}
		if !reflect.DeepEqual(changed.logged, wantKeys) {
			t.Fatalf("logged keys %v, want %v", describeKeysForTest(changed.logged), describeKeysForTest(wantKeys))
		}
		for _, episode := range episodes {
			if identity := changed.changed[episode]; identity.TMDBID != "4608" || identity.Year != 0 || identity.Season != 1 {
				t.Fatalf("episode %s did not inherit its series' new identity: %+v", episode, identity)
			}
		}
		removed, err := contentIdentityByID(t.Context(), store.db, alien.ID)
		if err != nil || removed.TMDBID != "348" {
			t.Fatalf("a removed movie lost its last identity: %+v err=%v", removed, err)
		}
		catalog = []Media{retitled, fringe, identified, heat, dune}
	})

	t.Run("a new listing fingerprint drops detail identity", func(t *testing.T) {
		renamed := heat
		renamed.Name = "Heat [4K] (1995)"
		catalog[3] = renamed
		changed := publishIdentitiesChecked(t, store, catalog)
		if identity, found := changed.changed[heat.ID]; len(changed.changed) != 1 || !found || identity.TMDBID != "" {
			t.Fatalf("renamed movie changes=%v, want only its listing identity without the cached TMDB id", changed.changed)
		}
	})

	t.Run("unusable cached details fall back to the listing identity", func(t *testing.T) {
		if _, err := store.db.ExecContext(t.Context(), `UPDATE vod_detail_cache SET details_json=? WHERE media_id=?`,
			`{"year":"not a number"}`, thing.ID); err != nil {
			t.Fatal(err)
		}
		changed := publishIdentitiesChecked(t, store, catalog)
		if identity, found := changed.changed[thing.ID]; len(changed.changed) != 1 || !found || identity.TMDBID != "" || identity.IMDbID != "tt0084787" {
			t.Fatalf("unusable details changes=%v, want the movie's listing identity", changed.changed)
		}
	})
}

// A many-key change advances unlogged, so the next reconcile is a full one.
func TestEpochAdvanceWithTooManyKeysIsUnlogged(t *testing.T) {
	store := newVersionFixture(t, nil)
	changed := make([]contentIdentity, 0, maximumLoggedEpochKeys+1)
	for index := range maximumLoggedEpochKeys + 1 {
		changed = append(changed, contentIdentity{MediaType: ContentMovie, TitleKey: fmt.Sprintf("work %d", index)})
	}
	before := identityEpochForTest(t, store)
	for _, identities := range [][]contentIdentity{changed[:maximumLoggedEpochKeys], changed} {
		tx, err := store.db.BeginTx(t.Context(), nil)
		if err != nil {
			t.Fatal(err)
		}
		if err := bumpContentIdentityEpochFor(t.Context(), tx, identities); err != nil {
			t.Fatal(err)
		}
		if err := tx.Commit(); err != nil {
			t.Fatal(err)
		}
	}
	var logged, revisions int
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*), COUNT(DISTINCT revision)
		FROM content_identity_epoch_changes WHERE revision>?`, int64(before)).Scan(&logged, &revisions); err != nil {
		t.Fatal(err)
	}
	if after := identityEpochForTest(t, store); after != before+2 || logged != maximumLoggedEpochKeys || revisions != 1 {
		t.Fatalf("epoch %d -> %d with %d keys in %d revisions; want two advances, the first fully logged", before, after, logged, revisions)
	}
}

type reconcileConvergenceFixture struct {
	store *Store
	scope AccountScope
	plans func() []reconcilePlanForTest
}

// progressRow is the stored progress of one media ID as a list read returns
// it; a rewritten row would show a new revision.
type progressRow struct {
	MediaID, ParentSeriesID, EventID string
	PositionMS, Revision             int64
	PlayedAt                         int64
	Removed                          bool
}

// states waits for the scope's reconcile, then lists its progress.
func (fixture reconcileConvergenceFixture) states(t *testing.T) []progressRow {
	t.Helper()
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, fixture.scope)
	if err := fixture.store.reconcileSharedProgressWithin(ctx, &fixture.scope, 0); err != nil {
		t.Fatal(err)
	}
	states, _, err := fixture.store.AccountPlaybackStatesPage(t.Context(), fixture.scope, 100, accountProgressCursor{})
	if err != nil {
		t.Fatal(err)
	}
	rows := make([]progressRow, len(states))
	for index, state := range states {
		rows[index] = progressRow{MediaID: state.MediaID, ParentSeriesID: state.ParentSeriesID, EventID: state.EventID,
			PositionMS: state.PositionMS, Revision: state.Revision, PlayedAt: state.PlayedAt.UnixMilli(), Removed: state.Removed}
	}
	return rows
}

// assertConverged checks that a full reconcile finds nothing the incremental
// one after a publish missed.
func (fixture reconcileConvergenceFixture) assertConverged(t *testing.T, incremental []progressRow) {
	t.Helper()
	tx, err := fixture.store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := bumpContentIdentityEpoch(t.Context(), tx); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	fixture.store.markContentIdentityChange()
	full := fixture.states(t)
	if plans := fixture.plans(); len(plans) != 1 || plans[0].incremental {
		t.Fatalf("forced reconcile plans=%+v, want one full reconcile", plans)
	}
	if !reflect.DeepEqual(full, incremental) {
		t.Fatalf("a full reconcile changed progress the incremental one left:\nincremental=%+v\nfull=%+v", incremental, full)
	}
}

func newReconcileConvergenceFixture(t *testing.T, media []Media, watched string) reconcileConvergenceFixture {
	t.Helper()
	store := newVersionFixture(t, media)
	scope := versionScope(t, store, "owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, watched, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	fixture := reconcileConvergenceFixture{store: store, scope: scope}
	fixture.states(t) // the first reconcile has no mark and is full
	fixture.plans = recordReconcilePlans(store)
	return fixture
}

func playbackEventOn(states []progressRow, mediaID string) string {
	for _, state := range states {
		if state.MediaID == mediaID {
			return state.EventID
		}
	}
	return ""
}

// After a publish only the progress sharing a changed work key is re-checked,
// and that re-check finds everything a full reconcile would.
func TestCatalogPublishReconcilesIncrementallyAndConverges(t *testing.T) {
	t.Run("an unchanged republish leaves the reconcile done", func(t *testing.T) {
		watched := versionMovie("watched", "Heat (1995)", 0, nil)
		copied := versionMovie("copy", "Heat (1995) [4K]", 0, nil)
		fixture := newReconcileConvergenceFixture(t, []Media{watched, copied}, watched.ID)
		before := fixture.states(t)
		publishIdentitiesChecked(t, fixture.store, []Media{watched, copied})
		if after := fixture.states(t); !reflect.DeepEqual(after, before) {
			t.Fatalf("unchanged republish changed progress %+v -> %+v", before, after)
		}
		if plans := fixture.plans(); len(plans) != 0 {
			t.Fatalf("unchanged republish ran reconciles %+v", plans)
		}
	})

	t.Run("an added copy inherits progress", func(t *testing.T) {
		watched := versionMovie("watched", "Lost Film (2004)", 0, map[string]string{"tmdb": "777"})
		other := versionMovie("other", "Other Film (2001)", 0, nil)
		fixture := newReconcileConvergenceFixture(t, []Media{watched, other}, watched.ID)
		translated := versionMovie("translated", "فيلم ضائع (2004)", 0, map[string]string{"tmdb": "777"})
		publishIdentitiesChecked(t, fixture.store, []Media{watched, other, translated})
		states := fixture.states(t)
		if plans := fixture.plans(); len(plans) != 1 || !plans[0].incremental || plans[0].works+plans[0].states == 0 {
			t.Fatalf("plans=%+v, want one incremental reconcile re-checking the watched work", plans)
		}
		if playbackEventOn(states, translated.ID) != "watch" {
			t.Fatalf("the added copy did not inherit progress: %+v", states)
		}
		fixture.assertConverged(t, states)
	})

	t.Run("a retitled series' cached episodes inherit progress", func(t *testing.T) {
		watched := versionMedia("watched", "Show A (2010)", 0, map[string]string{"tmdb": "100"})
		other := versionMedia("other", "Show B", 0, nil)
		store := newVersionFixture(t, []Media{watched, other})
		watchedEpisodes := cacheVersionEpisodes(t, store, watched)
		otherEpisodes := cacheVersionEpisodes(t, store, other)
		scope := versionScope(t, store, "owner")
		if _, _, err := store.AccountPutProgress(t.Context(), scope, watchedEpisodes[0].ID, ProgressMutationRequest{
			PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
		}); err != nil {
			t.Fatal(err)
		}
		fixture := reconcileConvergenceFixture{store: store, scope: scope}
		fixture.states(t)
		fixture.plans = recordReconcilePlans(store)
		retitled := other
		retitled.Name, retitled.Metadata = "Show A (2010)", map[string]string{"tmdb": "100"}
		publishIdentitiesChecked(t, store, []Media{watched, retitled})
		states := fixture.states(t)
		if plans := fixture.plans(); len(plans) != 1 || !plans[0].incremental {
			t.Fatalf("plans=%+v, want one incremental reconcile", plans)
		}
		if playbackEventOn(states, otherEpisodes[0].ID) != "watch" {
			t.Fatalf("the retitled series' episode did not inherit progress: %+v", states)
		}
		fixture.assertConverged(t, states)
	})

	// The changed copy shares no key with the watched work. It is only a
	// witness the matcher reaches through the TVDB/TMDB ids of a copy that
	// does share the watched work's IMDb id, and its conflicting TVDB id kept
	// those two apart until the provider dropped it.
	t.Run("a witness reached through another copy's ids resolves an ambiguity", func(t *testing.T) {
		watched := versionMovie("watched", "Lost", 2004, map[string]string{"imdb": "tt0411008"})
		copied := versionMovie("copy", "Lost", 2004, map[string]string{"imdb": "tt0411008", "tmdb": "4607", "tvdb": "73739"})
		witness := versionMovie("witness", "Perdidos", 2004, map[string]string{"tmdb": "4607", "tvdb": "99999"})
		fixture := newReconcileConvergenceFixture(t, []Media{watched, copied, witness}, watched.ID)
		if event := playbackEventOn(fixture.states(t), copied.ID); event != "" {
			t.Fatalf("fixture: an ambiguous copy inherited progress (%s)", event)
		}
		fixture.plans()
		corrected := witness
		corrected.Metadata = map[string]string{"tmdb": "4607"}
		publishIdentitiesChecked(t, fixture.store, []Media{watched, copied, corrected})
		states := fixture.states(t)
		if plans := fixture.plans(); len(plans) != 1 || !plans[0].incremental {
			t.Fatalf("plans=%+v, want one incremental reconcile", plans)
		}
		if playbackEventOn(states, copied.ID) != "watch" {
			t.Fatalf("the no longer ambiguous copy did not inherit progress: %+v", states)
		}
		fixture.assertConverged(t, states)
	})

	// Only the moved identity's old key matches the watched work: a remake
	// leaving the title's cohort resolves the ambiguity that kept two copies
	// apart.
	t.Run("an identity moving away resolves an ambiguity through its old key", func(t *testing.T) {
		watched := versionMovie("watched", "Lost", 0, nil)
		dated := versionMovie("dated", "Lost (2004)", 0, nil)
		remake := versionMovie("remake", "Lost (2018)", 0, nil)
		fixture := newReconcileConvergenceFixture(t, []Media{watched, dated, remake}, watched.ID)
		if event := playbackEventOn(fixture.states(t), dated.ID); event != "" {
			t.Fatalf("fixture: an ambiguous copy inherited progress (%s)", event)
		}
		fixture.plans()
		moved := remake
		moved.Name = "Lost Highway (2018)"
		published := publishIdentitiesChecked(t, fixture.store, []Media{watched, dated, moved})
		if !published.logged[contentIdentity{MediaType: ContentMovie, TitleKey: "lost"}] {
			t.Fatalf("the moved identity's old key was not logged: %v", describeKeysForTest(published.logged))
		}
		states := fixture.states(t)
		if plans := fixture.plans(); len(plans) != 1 || !plans[0].incremental {
			t.Fatalf("plans=%+v, want one incremental reconcile", plans)
		}
		if playbackEventOn(states, dated.ID) != "watch" {
			t.Fatalf("the no longer ambiguous copy did not inherit progress: %+v", states)
		}
		fixture.assertConverged(t, states)
	})

	// A removed offer keeps its stored identity, so it changes no alias and
	// needs no reconcile: a full one finds nothing either. That holds for the
	// watched offer itself and for a remake whose identity keeps two copies
	// apart.
	for _, test := range []struct {
		name            string
		catalog, kept   []Media
		watched, copied Media
		inherits        bool
	}{
		{
			name:    "a removed watched offer changes nothing",
			catalog: []Media{versionMovie("watched", "Heat (1995)", 0, nil), versionMovie("copy", "Heat (1995) [4K]", 0, nil), versionMovie("other", "Alien (1979)", 0, nil)},
			kept:    []Media{versionMovie("copy", "Heat (1995) [4K]", 0, nil)},
			watched: versionMovie("watched", "Heat (1995)", 0, nil), copied: versionMovie("copy", "Heat (1995) [4K]", 0, nil),
			inherits: true,
		},
		{
			name:    "a removed remake changes nothing",
			catalog: []Media{versionMovie("watched", "Lost", 0, nil), versionMovie("dated", "Lost (2004)", 0, nil), versionMovie("remake", "Lost (2018)", 0, nil)},
			kept:    []Media{versionMovie("watched", "Lost", 0, nil), versionMovie("dated", "Lost (2004)", 0, nil)},
			watched: versionMovie("watched", "Lost", 0, nil), copied: versionMovie("dated", "Lost (2004)", 0, nil),
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			fixture := newReconcileConvergenceFixture(t, test.catalog, test.watched.ID)
			before := fixture.states(t)
			if inherited := playbackEventOn(before, test.copied.ID) == "watch"; inherited != test.inherits {
				t.Fatalf("fixture: copy inherited=%t, want %t: %+v", inherited, test.inherits, before)
			}
			removed := publishIdentitiesChecked(t, fixture.store, test.kept)
			if len(removed.changed) != 0 || removed.advanced != 0 {
				t.Fatalf("removing offers changed identities %v", removed.changed)
			}
			states := fixture.states(t)
			if plans := fixture.plans(); len(plans) != 0 {
				t.Fatalf("removing offers ran reconciles %+v", plans)
			}
			if !reflect.DeepEqual(states, before) {
				t.Fatalf("removing offers changed progress %+v -> %+v", before, states)
			}
			fixture.assertConverged(t, states)
		})
	}
}
