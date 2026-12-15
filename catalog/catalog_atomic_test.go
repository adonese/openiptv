package main

import (
	"bytes"
	"context"
	"database/sql"
	"errors"
	"fmt"
	"log"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func TestCatalogPublishLogsLockWindow(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)

	previousWriter := log.Writer()
	previousFlags := log.Flags()
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})

	_, err := store.ReplaceCatalog(
		context.Background(), provider, 1,
		[]Category{{RemoteID: "news", Name: "News", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(context.Background(), liveMedia("one", "One", "news"))
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	for _, fragment := range []string{
		"catalog publish started provider_id=1 generation=1 staged_live=1 staged_movie=0 staged_series=0",
		"catalog publish completed provider_id=1 generation=1 live=1 movie=0 series=0 categories=1 duration=",
	} {
		if !strings.Contains(output.String(), fragment) {
			t.Fatalf("catalog publish log does not contain %q:\n%s", fragment, output.String())
		}
	}

	output.Reset()
	fault := errors.New("injected publish fault")
	store.beforeCatalogPublishCommit = func(*sql.Tx) error { return fault }
	defer func() { store.beforeCatalogPublishCommit = nil }()
	_, err = store.ReplaceCatalog(
		context.Background(), provider, 2,
		[]Category{{RemoteID: "news", Name: "News", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(context.Background(), liveMedia("one", "One", "news"))
		},
	)
	if !errors.Is(err, fault) {
		t.Fatalf("ReplaceCatalog error = %v, want injected publish fault", err)
	}
	if fragment := "catalog publish failed provider_id=1 generation=2 duration="; !strings.Contains(output.String(), fragment) {
		t.Fatalf("catalog publish failure log does not contain %q:\n%s", fragment, output.String())
	}
}

func TestCatalogRefreshKeepsActiveCatalogVisibleBetweenCommittedBatches(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)

	ctx := context.Background()
	observedPublish := false
	batchCommitted := make(chan struct{})
	continueRefresh := make(chan struct{})
	var releaseOnce sync.Once
	releaseRefresh := func() { releaseOnce.Do(func() { close(continueRefresh) }) }
	defer releaseRefresh()
	observeOldCatalog := func() error {
		return checkActiveCatalog(ctx, store, 1, map[string]string{"keep": "Old Name", "remove": "Removed Name"}, []string{"news"})
	}
	store.beforeCatalogPublishCommit = func(*sql.Tx) error {
		observedPublish = true
		return observeOldCatalog()
	}
	type refreshResult struct {
		counts CountSet
		err    error
	}
	result := make(chan refreshResult, 1)
	go func() {
		counts, err := store.ReplaceCatalog(ctx, provider, 2,
			[]Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}},
			func(writer *CatalogTx) error {
				writer.afterBatchCommit = func(batch int) error {
					if batch == 1 {
						close(batchCommitted)
						<-continueRefresh
					}
					return nil
				}
				for index := 0; index < catalogBatchSize+1; index++ {
					item := liveMedia(fmt.Sprintf("new-%04d", index), fmt.Sprintf("New %04d", index), "sports")
					if index == 0 {
						item = liveMedia("keep", "Published Name", "sports")
					}
					if err := writer.UpsertMedia(ctx, item); err != nil {
						return err
					}
				}
				return nil
			},
		)
		result <- refreshResult{counts: counts, err: err}
	}()
	<-batchCommitted
	var staged int
	if err := store.db.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM staged_media WHERE provider_id=? AND generation=?
	`, provider.ID, 2).Scan(&staged); err != nil {
		t.Fatal(err)
	}
	if staged != catalogBatchSize {
		t.Fatalf("committed staged rows = %d, want %d", staged, catalogBatchSize)
	}
	if err := observeOldCatalog(); err != nil {
		t.Fatal(err)
	}
	releaseRefresh()
	refresh := <-result
	store.beforeCatalogPublishCommit = nil
	if refresh.err != nil {
		t.Fatal(refresh.err)
	}
	if !observedPublish {
		t.Fatal("active catalog was not observed immediately before publish commit")
	}
	if refresh.counts.Live != int64(catalogBatchSize+1) {
		t.Fatalf("live count = %d, want %d", refresh.counts.Live, catalogBatchSize+1)
	}
	if err := checkActiveCatalog(ctx, store, 2, nil, []string{"sports"}); err != nil {
		t.Fatal(err)
	}
	items, _, _, err := store.ListMedia(ctx, ListMediaOptions{Type: ContentLive, Limit: 500, IncludeLocked: true})
	if err != nil {
		t.Fatal(err)
	}
	if len(items) != 500 {
		t.Fatalf("published first page rows = %d, want 500", len(items))
	}
	media, err := store.MediaByID(ctx, stableMediaID(provider.ID, ContentLive, "keep"))
	if err != nil {
		t.Fatal(err)
	}
	if media == nil || media.Name != "Published Name" || media.CategoryRemoteID != "sports" {
		t.Fatalf("published kept media = %#v", media)
	}
	assertNoCatalogStaging(t, store)
}

func TestCatalogRefreshFailureAfterCommittedBatchLeavesOldCatalogIntact(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)

	fault := errors.New("injected staging fault")
	ctx := context.Background()
	_, err := store.ReplaceCatalog(ctx, provider, 2,
		[]Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}},
		func(writer *CatalogTx) error {
			writer.afterBatchCommit = func(int) error { return fault }
			for index := 0; index < catalogBatchSize; index++ {
				if err := writer.UpsertMedia(ctx, liveMedia(fmt.Sprintf("new-%04d", index), "New", "sports")); err != nil {
					return err
				}
			}
			return nil
		},
	)
	if !errors.Is(err, fault) {
		t.Fatalf("ReplaceCatalog error = %v, want injected fault", err)
	}
	if err := checkActiveCatalog(ctx, store, 1, map[string]string{"keep": "Old Name", "remove": "Removed Name"}, []string{"news"}); err != nil {
		t.Fatal(err)
	}
	assertNoCatalogStaging(t, store)
	assertArchiveState(t, store, 0, 0, 0, 0)
}

func TestCatalogWriterDoesNotHoldEmptyTransactionBetweenBatches(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	ctx := context.Background()
	if err := store.prepareCatalogStage(ctx, provider.ID, 1, nil); err != nil {
		t.Fatal(err)
	}
	writer, err := newCatalogTx(ctx, store.db, provider.ID, 1)
	if err != nil {
		t.Fatal(err)
	}
	defer writer.Rollback()
	for index := 0; index < catalogBatchSize; index++ {
		if err := writer.UpsertMedia(ctx, liveMedia(fmt.Sprintf("batch-%04d", index), "Batch", "")); err != nil {
			t.Fatal(err)
		}
	}
	if writer.tx != nil || writer.media != nil || writer.pending != 0 {
		t.Fatalf("writer retained an empty transaction after a committed batch: tx=%v statement=%v pending=%d", writer.tx, writer.media, writer.pending)
	}
}

func TestCatalogRefreshCancellationAfterCommittedBatchLeavesOldCatalogIntact(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	_, err := store.ReplaceCatalog(ctx, provider, 2,
		[]Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}},
		func(writer *CatalogTx) error {
			writer.afterBatchCommit = func(int) error {
				cancel()
				return nil
			}
			for index := 0; index < catalogBatchSize+1; index++ {
				if err := writer.UpsertMedia(ctx, liveMedia(fmt.Sprintf("new-%04d", index), "New", "sports")); err != nil {
					return err
				}
			}
			return nil
		},
	)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("ReplaceCatalog error = %v, want context cancellation", err)
	}
	if err := checkActiveCatalog(context.Background(), store, 1, map[string]string{"keep": "Old Name", "remove": "Removed Name"}, []string{"news"}); err != nil {
		t.Fatal(err)
	}
	assertNoCatalogStaging(t, store)
}

func TestCatalogPublishFailureRollsBackPruneArchiveAndGeneration(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)

	fault := errors.New("injected publish fault")
	observedOld := false
	store.beforeCatalogPublishCommit = func(*sql.Tx) error {
		observedOld = true
		if err := checkActiveCatalog(context.Background(), store, 1, map[string]string{"keep": "Old Name", "remove": "Removed Name"}, []string{"news"}); err != nil {
			return err
		}
		return fault
	}
	_, err := store.ReplaceCatalog(context.Background(), provider, 2,
		[]Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(context.Background(), liveMedia("new", "New", "sports"))
		},
	)
	store.beforeCatalogPublishCommit = nil
	if !observedOld || !errors.Is(err, fault) {
		t.Fatalf("publish observation/error = %t/%v, want true/injected fault", observedOld, err)
	}
	if err := checkActiveCatalog(context.Background(), store, 1, map[string]string{"keep": "Old Name", "remove": "Removed Name"}, []string{"news"}); err != nil {
		t.Fatal(err)
	}
	assertNoCatalogStaging(t, store)
	assertArchiveState(t, store, 0, 0, 0, 0)
}

func TestCatalogPublishAtomicallyUpdatesPrunesAndArchives(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)

	ctx := context.Background()
	counts, err := store.ReplaceCatalog(ctx, provider, 2,
		[]Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}},
		func(writer *CatalogTx) error {
			for _, item := range []Media{
				liveMedia("keep", "Updated Name", "sports"),
				liveMedia("new", "New Name", "sports"),
			} {
				if err := writer.UpsertMedia(ctx, item); err != nil {
					return err
				}
			}
			return nil
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	if counts.ArchivedMedia != 1 || counts.ArchivedCategories != 1 {
		t.Fatalf("archived media/categories = %d/%d, want 1/1", counts.ArchivedMedia, counts.ArchivedCategories)
	}
	if err := checkActiveCatalog(ctx, store, 2, map[string]string{"keep": "Updated Name", "new": "New Name"}, []string{"sports"}); err != nil {
		t.Fatal(err)
	}
	assertNoCatalogStaging(t, store)
	assertArchiveState(t, store, 1, 1, 0, 0)
	var archivedMedia string
	if err := store.archive.QueryRowContext(ctx, `SELECT name FROM archived_media WHERE remote_id='remove'`).Scan(&archivedMedia); err != nil {
		t.Fatal(err)
	}
	if archivedMedia != "Removed Name" {
		t.Fatalf("archived removed media name = %q", archivedMedia)
	}
}

func TestArchiveOutboxRecoversAfterPublishDeliveryFailure(t *testing.T) {
	dir := t.TempDir()
	mainPath := filepath.Join(dir, "catalog.db")
	archivePath := filepath.Join(dir, "catalog.archive.db")
	store, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	provider := ensureAtomicProvider(t, store)
	seedAtomicCatalog(t, store, provider)
	if err := store.archive.Close(); err != nil {
		t.Fatal(err)
	}

	ctx := context.Background()
	counts, err := store.ReplaceCatalog(ctx, provider, 2,
		[]Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(ctx, liveMedia("keep", "Updated Name", "sports"))
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	if counts.ArchivedMedia != 1 || counts.ArchivedCategories != 1 {
		t.Fatalf("queued archive counts = %d/%d, want 1/1", counts.ArchivedMedia, counts.ArchivedCategories)
	}
	assertArchiveState(t, store, -1, -1, 1, 1)
	if err := store.db.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	assertArchiveState(t, reopened, 1, 1, 0, 0)
	var deliveries int
	if err := reopened.archive.QueryRow(`SELECT COUNT(*) FROM archive_deliveries`).Scan(&deliveries); err != nil {
		t.Fatal(err)
	}
	if deliveries != 2 {
		t.Fatalf("archive deliveries = %d, want 2", deliveries)
	}
}

func TestOpenStoreMigratesLegacySchemaWithoutChangingActiveCatalog(t *testing.T) {
	dir := t.TempDir()
	mainPath := filepath.Join(dir, "catalog.db")
	archivePath := filepath.Join(dir, "catalog.archive.db")
	store, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	provider := ensureAtomicProvider(t, store)
	seedAtomicCatalog(t, store, provider)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	legacyMain, err := sql.Open("sqlite", sqliteDSN(mainPath))
	if err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"staged_media", "staged_categories", "catalog_staging_runs", "archive_media_outbox", "archive_category_outbox"} {
		if _, err := legacyMain.Exec(`DROP TABLE ` + table); err != nil {
			t.Fatal(err)
		}
	}
	if err := legacyMain.Close(); err != nil {
		t.Fatal(err)
	}
	legacyArchive, err := sql.Open("sqlite", sqliteDSN(archivePath))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := legacyArchive.Exec(`DROP TABLE archive_deliveries`); err != nil {
		t.Fatal(err)
	}
	if err := legacyArchive.Close(); err != nil {
		t.Fatal(err)
	}

	migrated, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	defer migrated.Close()
	if err := checkActiveCatalog(context.Background(), migrated, 1, map[string]string{"keep": "Old Name", "remove": "Removed Name"}, []string{"news"}); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"staged_media", "staged_categories", "catalog_staging_runs", "archive_media_outbox", "archive_category_outbox"} {
		var found int
		if err := migrated.db.QueryRow(`SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?`, table).Scan(&found); err != nil {
			t.Fatal(err)
		}
		if found != 1 {
			t.Errorf("migrated table %q count = %d, want 1", table, found)
		}
	}
}

func TestOpenStoreRepairsInterruptedRunsAndDefersLegacyCacheOrphans(t *testing.T) {
	dir := t.TempDir()
	mainPath := filepath.Join(dir, "catalog.db")
	archivePath := filepath.Join(dir, "catalog.archive.db")
	store, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	provider := ensureAtomicProvider(t, store)
	seedAtomicCatalog(t, store, provider)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	legacy, err := sql.Open("sqlite", mainPath)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := legacy.Exec(`PRAGMA foreign_keys=OFF`); err != nil {
		t.Fatal(err)
	}
	if _, err := legacy.Exec(`INSERT INTO stream_checks(media_id, status) VALUES('missing', 'failed')`); err != nil {
		t.Fatal(err)
	}
	if _, err := legacy.Exec(`INSERT INTO sync_runs(started_at, status, message) VALUES(1, 'running', 'startup')`); err != nil {
		t.Fatal(err)
	}
	if err := legacy.Close(); err != nil {
		t.Fatal(err)
	}

	repaired, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	defer repaired.Close()

	var before int
	if err := repaired.db.QueryRow(`SELECT COUNT(*) FROM stream_checks WHERE media_id='missing'`).Scan(&before); err != nil || before != 1 {
		t.Fatalf("orphan repair ran before maintenance: count=%d err=%v", before, err)
	}
	if err := repaired.repairOrphanStreamChecks(t.Context()); err != nil {
		t.Fatal(err)
	}
	var orphanCount int
	if err := repaired.db.QueryRow(`SELECT COUNT(*) FROM stream_checks WHERE media_id='missing'`).Scan(&orphanCount); err != nil {
		t.Fatal(err)
	}
	if orphanCount != 0 {
		t.Fatalf("orphan stream checks = %d, want 0", orphanCount)
	}
	var status, message string
	var finishedAt sql.NullInt64
	if err := repaired.db.QueryRow(`SELECT status, message, finished_at FROM sync_runs WHERE started_at=1`).Scan(&status, &message, &finishedAt); err != nil {
		t.Fatal(err)
	}
	if status != "failed" || message != "interrupted before completion" || !finishedAt.Valid {
		t.Fatalf("repaired sync run = status %q message %q finished %v", status, message, finishedAt.Valid)
	}
}

func TestOpenStoreCleansCrashStagingWithoutChangingActiveCatalog(t *testing.T) {
	dir := t.TempDir()
	mainPath := filepath.Join(dir, "catalog.db")
	archivePath := filepath.Join(dir, "catalog.archive.db")
	store, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	provider := ensureAtomicProvider(t, store)
	seedAtomicCatalog(t, store, provider)
	ctx := context.Background()
	if err := store.prepareCatalogStage(ctx, provider.ID, 2, []Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}}); err != nil {
		t.Fatal(err)
	}
	writer, err := newCatalogTx(ctx, store.db, provider.ID, 2)
	if err != nil {
		t.Fatal(err)
	}
	if err := writer.UpsertMedia(ctx, liveMedia("new", "New", "sports")); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(ctx); err != nil {
		t.Fatal(err)
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if err := checkActiveCatalog(ctx, reopened, 1, map[string]string{"keep": "Old Name", "remove": "Removed Name"}, []string{"news"}); err != nil {
		t.Fatal(err)
	}
	assertNoCatalogStaging(t, reopened)
}

func newAtomicCatalogFixture(t *testing.T) (*Store, Provider) {
	t.Helper()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := store.Close(); err != nil {
			t.Errorf("close store: %v", err)
		}
	})
	return store, ensureAtomicProvider(t, store)
}

func ensureAtomicProvider(t *testing.T, store *Store) Provider {
	t.Helper()
	provider, err := store.EnsureProvider(context.Background(), Config{
		ProviderName:     "atomic-test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
		UserAgent:        "test-agent",
	})
	if err != nil {
		t.Fatal(err)
	}
	return provider
}

func seedAtomicCatalog(t *testing.T, store *Store, provider Provider) {
	t.Helper()
	ctx := context.Background()
	_, err := store.ReplaceCatalog(ctx, provider, 1,
		[]Category{{RemoteID: "news", Name: "News", Type: ContentLive}},
		func(writer *CatalogTx) error {
			for _, item := range []Media{
				liveMedia("keep", "Old Name", "news"),
				liveMedia("remove", "Removed Name", "news"),
			} {
				if err := writer.UpsertMedia(ctx, item); err != nil {
					return err
				}
			}
			return nil
		},
	)
	if err != nil {
		t.Fatal(err)
	}
}

func checkActiveCatalog(ctx context.Context, store *Store, generation int64, wantMedia map[string]string, wantCategories []string) error {
	provider, err := store.Provider(ctx)
	if err != nil {
		return err
	}
	if provider == nil || provider.Generation != generation {
		return fmt.Errorf("provider generation = %#v, want %d", provider, generation)
	}
	items, _, _, err := store.ListMedia(ctx, ListMediaOptions{Type: ContentLive, Limit: 500, IncludeLocked: true})
	if err != nil {
		return err
	}
	if wantMedia != nil {
		if len(items) != len(wantMedia) {
			return fmt.Errorf("active media count = %d, want %d", len(items), len(wantMedia))
		}
		for _, item := range items {
			wantName, ok := wantMedia[item.RemoteID]
			if !ok || item.Name != wantName {
				return fmt.Errorf("unexpected active media remote/name = %q/%q", item.RemoteID, item.Name)
			}
		}
	}
	categories, _, err := store.ListCategories(ctx, ContentLive, true, false)
	if err != nil {
		return err
	}
	if len(categories) != len(wantCategories) {
		return fmt.Errorf("active category count = %d, want %d", len(categories), len(wantCategories))
	}
	for index := range categories {
		if categories[index].RemoteID != wantCategories[index] {
			return fmt.Errorf("active category %d = %q, want %q", index, categories[index].RemoteID, wantCategories[index])
		}
	}
	return nil
}

func assertNoCatalogStaging(t *testing.T, store *Store) {
	t.Helper()
	for _, table := range []string{"staged_media", "staged_categories", "catalog_staging_runs"} {
		var count int
		if err := store.db.QueryRow(`SELECT COUNT(*) FROM ` + table).Scan(&count); err != nil {
			t.Fatal(err)
		}
		if count != 0 {
			t.Errorf("staging table %s rows = %d, want 0", table, count)
		}
	}
}

func assertArchiveState(t *testing.T, store *Store, media int, categories int, mediaOutbox int, categoryOutbox int) {
	t.Helper()
	checks := []struct {
		db    *sql.DB
		query string
		want  int
	}{
		{store.archive, `SELECT COUNT(*) FROM archived_media`, media},
		{store.archive, `SELECT COUNT(*) FROM archived_categories`, categories},
		{store.db, `SELECT COUNT(*) FROM archive_media_outbox`, mediaOutbox},
		{store.db, `SELECT COUNT(*) FROM archive_category_outbox`, categoryOutbox},
	}
	for _, check := range checks {
		if check.want < 0 {
			continue
		}
		var got int
		if err := check.db.QueryRow(check.query).Scan(&got); err != nil {
			t.Fatal(err)
		}
		if got != check.want {
			t.Errorf("%s count = %d, want %d", check.query, got, check.want)
		}
	}
}
