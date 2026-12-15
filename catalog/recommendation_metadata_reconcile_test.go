package main

import (
	"bytes"
	"errors"
	"log"
	"strings"
	"testing"
	"time"
)

func enableTestMetadataRefresh(t *testing.T, f recommendationPipelineFixture) {
	t.Helper()
	const source = "pipeline-metadata"
	adapter := &metadataPersistenceTestAdapter{descriptor: metadataTestSourceDescriptor(source, 2, 100, 1000)}
	f.pipeline.metadataSource = source
	f.pipeline.metadataEnrichment = newMetadataPersistenceTestHandler(t, f.store, f.pipeline.now, adapter)
}

func TestMetadataRefreshSkipsInvalidWorksAndAdvancesOnlyOnCommit(t *testing.T) {
	const page = recommendationMetadataRefreshPage
	f := newRecommendationPipelineFixture(t, "refresh.db", page, page+2)
	ctx := t.Context()
	if _, _, err := f.pipeline.EnqueueCurrentCatalog(ctx); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, f.store, f.pipeline)
	enableTestMetadataRefresh(t, f)
	rows, err := f.store.db.QueryContext(ctx, `SELECT work_id FROM content_works ORDER BY work_id`)
	if err != nil {
		t.Fatal(err)
	}
	var works []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			t.Fatal(err)
		}
		works = append(works, id)
	}
	rows.Close()
	if err := rows.Err(); err != nil || len(works) != page+2 {
		t.Fatalf("fixture works=%d err=%v", len(works), err)
	}
	if _, err := f.store.db.ExecContext(ctx, `INSERT INTO content_work_external_identities VALUES (?, 'tmdb', '/123456')`, works[1]); err != nil {
		t.Fatal(err)
	}
	if _, err := f.store.db.ExecContext(ctx, `UPDATE content_works SET display_title='Bearer test-sentinel' WHERE work_id=?`, works[page-1]); err != nil {
		t.Fatal(err)
	}
	// Fail the third work after the valid first item and invalid second item.
	if _, err := f.store.db.ExecContext(ctx, `CREATE TRIGGER fail_enqueue BEFORE INSERT ON workflow_jobs
		WHEN NEW.job_type='metadata_enrichment' AND json_extract(NEW.input_json, '$.requests[0].work_id')=
			(SELECT work_id FROM content_works ORDER BY work_id LIMIT 1 OFFSET 2)
		BEGIN SELECT RAISE(ABORT, 'fixture queue unavailable'); END`); err != nil {
		t.Fatal(err)
	}
	if _, enqueued, err := f.pipeline.EnqueueMetadataRefreshPage(ctx); err == nil || enqueued != 0 || f.pipeline.metadataRefreshAfterWorkID != "" {
		t.Fatalf("queue failure: enqueued=%d cursor=%q err=%v", enqueued, f.pipeline.metadataRefreshAfterWorkID, err)
	}
	if _, err := f.store.db.ExecContext(ctx, `DROP TRIGGER fail_enqueue`); err != nil {
		t.Fatal(err)
	}
	var messages bytes.Buffer
	previous := log.Writer()
	log.SetOutput(&messages)
	defer log.SetOutput(previous)
	checkPage := func(scanned, queued int, last string) {
		t.Helper()
		n, q, err := f.pipeline.EnqueueMetadataRefreshPage(ctx)
		if err != nil || n != scanned || q != queued || f.pipeline.metadataRefreshAfterWorkID != last {
			t.Fatalf("refresh: scanned=%d queued=%d cursor=%q err=%v", n, q, f.pipeline.metadataRefreshAfterWorkID, err)
		}
	}
	checkPage(page, page-2, works[page-1])
	checkPage(2, 2, works[page+1])
	*f.now = f.now.Add(30 * time.Second)
	checkPage(page, 0, works[page-1]) // Revisit and deduplicate the good jobs.
	if s := messages.String(); strings.Count(s, "event=recommendation_metadata_skipped") != 1 ||
		!strings.Contains(s, "count=2") || strings.Contains(s, "test-sentinel") || strings.Contains(s, "/123456") {
		t.Fatal("expected one count-only skip report across repeated pages")
	}
	*f.now = f.now.Add(time.Hour)
	checkPage(2, 0, works[page+1])
	if strings.Count(messages.String(), "event=recommendation_metadata_skipped count=2") != 2 {
		t.Fatal("suppressed skips were not reported at the next interval")
	}
}

func TestCatalogIndexIgnoresMalformedProviderIdentity(t *testing.T) {
	f := newRecommendationPipelineFixture(t, "provider-ids.db", 3, 3)
	ctx := t.Context()
	enableTestMetadataRefresh(t, f)
	if _, err := f.store.db.ExecContext(ctx, `UPDATE media SET metadata_json=? WHERE id=?`,
		`{"tmdb_id":"/123456","imdb_id":"tt1234567"}`, f.media[0].ID); err != nil {
		t.Fatal(err)
	}
	if _, err := f.store.db.ExecContext(ctx, `UPDATE media SET name='Bearer test-sentinel' WHERE id=?`, f.media[1].ID); err != nil {
		t.Fatal(err)
	}
	if _, _, err := f.pipeline.EnqueueCurrentCatalog(ctx); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, f.store, f.pipeline)
	var invalid, retained, jobs int
	if err := f.store.db.QueryRowContext(ctx, `SELECT
		(SELECT count(*) FROM content_work_external_identities WHERE external_id='/123456'),
		(SELECT count(*) FROM content_work_external_identities WHERE source='imdb' AND external_id='tt1234567'),
		(SELECT count(*) FROM workflow_jobs WHERE job_type='metadata_enrichment')`).Scan(&invalid, &retained, &jobs); err != nil {
		t.Fatal(err)
	}
	if invalid != 0 || retained != 1 || jobs != 2 {
		t.Fatalf("invalid hints=%d valid hints=%d enrichment jobs=%d", invalid, retained, jobs)
	}
	for _, id := range []ExternalIdentity{{Source: "tmdb", ID: "/123456"}, {Source: "tmdb", ID: "123ر4567"}, {Source: "bad/source", ID: "12"}} {
		_, err := f.store.IndexCatalogOffering(ctx, CatalogOfferingIndexInput{
			ProviderID: f.provider.ID, MediaID: f.media[0].ID, ExternalIDs: []ExternalIdentity{id},
		})
		if !errors.Is(err, ErrInvalidRecommendationSnapshot) {
			t.Fatalf("direct canonical write with malformed identity: %v", err)
		}
	}
}

func assertPostgresTMDBIdentityRepair(t *testing.T, store *Store) {
	t.Helper()
	ctx := t.Context()
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	// Shadow the real table for this transaction and exercise the shipped SQL.
	if _, err := tx.ExecContext(ctx, `CREATE TEMP TABLE content_work_external_identities
		(LIKE public.content_work_external_identities INCLUDING CONSTRAINTS) ON COMMIT DROP`); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO content_work_external_identities (work_id, source, external_id)
		VALUES ('w','tmdb','/123456'), ('w','tmdb','123ر4567'), ('w','tmdb','https://images.invalid/art.jpg'),
		       ('w','tmdb','123456'), ('w','imdb','tt1234567'), ('w','tmdb',repeat('a',256))`); err != nil {
		t.Fatal(err)
	}
	for _, want := range []int64{3, 0} {
		result, err := tx.ExecContext(ctx, sharedPostgresTestMigration("000049_invalid_tmdb_identities", "up"))
		if err != nil {
			t.Fatal(err)
		}
		if n, err := result.RowsAffected(); err != nil || n != want {
			t.Fatalf("repair removed %d rows, want %d: %v", n, want, err)
		}
	}
	var kept int
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM content_work_external_identities
		WHERE (source='tmdb' AND external_id IN ('123456',repeat('a',256))) OR (source='imdb' AND external_id='tt1234567')`).Scan(&kept); err != nil || kept != 3 {
		t.Fatalf("surviving valid identifiers=%d, err=%v", kept, err)
	}
}
