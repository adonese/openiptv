package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestMetadataPersistenceFactsOverridesAndRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "catalog.db")
	store := openMetadataPersistenceTestStore(t, path)
	base := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	expiredAt := base.Add(10 * time.Minute)
	facts := []MetadataFact{
		{
			WorkID: "work-1", Field: MetadataTitle, ValueJSON: json.RawMessage(`"Source title"`),
			Source: "fixture", SourceRecordID: "record-1", SourceVersion: "v1",
			Confidence: 0.8, ObservedAt: base, Attribution: "Fixture data",
		},
		{
			WorkID: "work-1", Field: MetadataGenres, ValueJSON: json.RawMessage(`["drama", "mystery"]`),
			Source: "fixture", SourceRecordID: "record-1", SourceVersion: "v1",
			Confidence: 0.9, ObservedAt: base, ExpiresAt: &expiredAt, Attribution: "Fixture data",
		},
	}
	changed, err := store.UpsertMetadataFacts(t.Context(), facts)
	if err != nil || changed != 2 {
		t.Fatalf("initial fact upsert changed=%d err=%v", changed, err)
	}
	changed, err = store.UpsertMetadataFacts(t.Context(), facts)
	if err != nil || changed != 0 {
		t.Fatalf("idempotent fact upsert changed=%d err=%v", changed, err)
	}

	older := facts[0]
	older.ValueJSON = json.RawMessage(`"Stale title"`)
	older.ObservedAt = base.Add(-time.Minute)
	changed, err = store.UpsertMetadataFacts(t.Context(), []MetadataFact{older})
	if err != nil || changed != 0 {
		t.Fatalf("stale fact upsert changed=%d err=%v", changed, err)
	}
	newer := facts[0]
	newer.ValueJSON = json.RawMessage("  \"Fresh title\" \n")
	newer.SourceVersion = "v2"
	newer.ObservedAt = base.Add(time.Minute)
	changed, err = store.UpsertMetadataFacts(t.Context(), []MetadataFact{newer})
	if err != nil || changed != 1 {
		t.Fatalf("new fact upsert changed=%d err=%v", changed, err)
	}

	active, err := store.MetadataFactsForWork(t.Context(), "work-1", false, time.Now().UTC())
	if err != nil || len(active) != 1 || string(active[0].ValueJSON) != `"Fresh title"` {
		t.Fatalf("active facts = %#v err=%v", active, err)
	}
	all, err := store.MetadataFactsForWork(t.Context(), "work-1", true, time.Now().UTC())
	if err != nil || len(all) != 2 {
		t.Fatalf("all facts = %#v err=%v", all, err)
	}

	override := MetadataOverride{
		WorkID: "work-1", Field: MetadataTitle, ValueJSON: json.RawMessage(`"Editorial title"`),
		UpdatedAt: base.Add(2 * time.Minute), UpdatedBy: "admin-1",
	}
	applied, err := store.PutMetadataOverride(t.Context(), override)
	if err != nil || !applied {
		t.Fatalf("put override applied=%t err=%v", applied, err)
	}
	applied, err = store.PutMetadataOverride(t.Context(), override)
	if err != nil || applied {
		t.Fatalf("idempotent override applied=%t err=%v", applied, err)
	}
	staleOverride := override
	staleOverride.ValueJSON = json.RawMessage(`"Stale editorial title"`)
	staleOverride.UpdatedAt = base
	applied, err = store.PutMetadataOverride(t.Context(), staleOverride)
	if err != nil || applied {
		t.Fatalf("stale override applied=%t err=%v", applied, err)
	}
	resolved, err := store.ResolveStoredMetadata(t.Context(), "work-1", time.Time{}, MetadataResolutionPolicy{})
	if err != nil || !resolved[MetadataTitle].Override ||
		string(resolved[MetadataTitle].ValueJSON) != `"Editorial title"` {
		t.Fatalf("resolved title = %#v err=%v", resolved[MetadataTitle], err)
	}

	counts, err := store.MetadataPersistenceCounts(t.Context(), time.Now().UTC())
	if err != nil || counts["facts"] != 2 || counts["active_facts"] != 1 ||
		counts["expired_facts"] != 1 || counts["overrides"] != 1 || counts["fact_works"] != 1 {
		t.Fatalf("metadata counts = %#v err=%v", counts, err)
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened := openMetadataPersistenceTestStore(t, path)
	all, err = reopened.MetadataFactsForWork(t.Context(), "work-1", true, time.Now().UTC())
	if err != nil || len(all) != 2 {
		t.Fatalf("reopened facts = %#v err=%v", all, err)
	}
	overrides, err := reopened.MetadataOverridesForWork(t.Context(), "work-1")
	if err != nil || len(overrides) != 1 || string(overrides[0].ValueJSON) != `"Editorial title"` {
		t.Fatalf("reopened overrides = %#v err=%v", overrides, err)
	}
	deleted, err := reopened.DeleteMetadataOverride(t.Context(), "work-1", MetadataTitle)
	if err != nil || !deleted {
		t.Fatalf("delete override deleted=%t err=%v", deleted, err)
	}
	deleted, err = reopened.DeleteMetadataOverride(t.Context(), "work-1", MetadataTitle)
	if err != nil || deleted {
		t.Fatalf("idempotent delete override deleted=%t err=%v", deleted, err)
	}
	revision, err := loadRecommendationProfileRevision(t.Context(), reopened.db, defaultProfileID)
	// Enrichment facts reach profiles at their next daily build; only the
	// operator's two changed override writes refresh them at once.
	if err != nil || revision.DirtyRevision != 2 {
		t.Fatalf("metadata dirty revision = %d err=%v, want the 2 changed override writes only", revision.DirtyRevision, err)
	}
}

func TestMetadataPersistenceRejectsMalformedBatchAtomically(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	now := time.Now().UTC().Add(-time.Minute)
	valid := MetadataFact{
		WorkID: "work-valid", Field: MetadataTitle, ValueJSON: json.RawMessage(`"Valid"`),
		Source: "fixture", SourceRecordID: "valid", SourceVersion: "v1",
		Confidence: 1, ObservedAt: now,
	}
	invalid := valid
	invalid.WorkID = "work-invalid"
	invalid.ValueJSON = json.RawMessage(`{"unexpected":"object"}`)
	if _, err := store.UpsertMetadataFacts(t.Context(), []MetadataFact{valid, invalid}); !errors.Is(err, ErrInvalidMetadataPersistence) {
		t.Fatalf("malformed batch error = %v", err)
	}
	var count int
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM metadata_facts`).Scan(&count); err != nil {
		t.Fatal(err)
	}
	if count != 0 {
		t.Fatalf("malformed batch persisted %d facts", count)
	}

	badValues := []MetadataFact{
		withMetadataTestValue(valid, MetadataYear, `2024.5`),
		withMetadataTestValue(valid, MetadataRuntimeMS, `999999999999`),
		withMetadataTestValue(valid, MetadataRating, `10.1`),
		withMetadataTestValue(valid, MetadataGenres, `["ok", 7]`),
		withMetadataTestValue(valid, MetadataBackdropURL, `"http://user:password@example.test/image.jpg"`),
		withMetadataTestValue(valid, MetadataPlot, `"Bearer hidden-token"`),
	}
	orphan := valid
	orphan.WorkID = "work-orphan"
	if _, err := store.UpsertMetadataFacts(t.Context(), []MetadataFact{orphan}); err == nil || !strings.Contains(err.Error(), "FOREIGN KEY") {
		t.Fatalf("orphan fact error = %v", err)
	}
	for _, fact := range badValues {
		if _, err := store.UpsertMetadataFacts(t.Context(), []MetadataFact{fact}); !errors.Is(err, ErrInvalidMetadataPersistence) {
			t.Errorf("field %s malformed value error = %v", fact.Field, err)
		}
	}
}

func TestMetadataPersistenceSchemaIsAdditiveReversibleAndIndexed(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	if _, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "sentinel", Source: "local", DedupKey: "sentinel", Input: map[string]string{"id": "sentinel"},
		AlgorithmVersion: "v1",
	}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Add(-time.Minute)
	if _, err := store.UpsertMetadataFacts(t.Context(), []MetadataFact{{
		WorkID: "work-plan", Field: MetadataTitle, ValueJSON: json.RawMessage(`"Plan"`),
		Source: "fixture", SourceRecordID: "record", SourceVersion: "v1", Confidence: 1, ObservedAt: now,
	}}); err != nil {
		t.Fatal(err)
	}
	plans := []struct {
		query string
		args  []any
		index string
	}{
		{`SELECT field, source, source_record_id FROM metadata_facts WHERE work_id=? ORDER BY field, source, source_record_id`, []any{"work-plan"}, "sqlite_autoindex_metadata_facts_1"},
		{`SELECT work_id FROM metadata_facts WHERE source=? AND expires_at>?`, []any{"fixture", now.UnixMilli()}, "metadata_facts_source_expiry"},
		{`SELECT value_json FROM metadata_overrides WHERE work_id=? AND field=?`, []any{"work-plan", MetadataTitle}, "sqlite_autoindex_metadata_overrides_1"},
		{`SELECT request_count FROM metadata_source_request_windows WHERE source=? AND window_kind=? AND window_start=?`, []any{"fixture", "MINUTE", now.UnixMilli()}, "sqlite_autoindex_metadata_source_request_windows_1"},
	}
	for _, test := range plans {
		plan := workflowQueryPlan(t, store, test.query, test.args...)
		if !strings.Contains(plan, test.index) || strings.Contains(plan, "USE TEMP B-TREE") {
			t.Errorf("query plan missing %q:\n%s", test.index, plan)
		}
	}

	if err := withSQLTransaction(t.Context(), store.db, func(tx *sql.Tx) error {
		_, err := tx.ExecContext(t.Context(), metadataPersistenceDownSQL)
		return err
	}); err != nil {
		t.Fatal(err)
	}
	var sentinelCount int
	if err := store.db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM workflow_jobs WHERE job_type='sentinel'`).Scan(&sentinelCount); err != nil {
		t.Fatal(err)
	}
	if sentinelCount != 1 {
		t.Fatalf("rollback changed existing workflow rows: %d", sentinelCount)
	}
	if _, err := store.db.ExecContext(t.Context(), `SELECT 1 FROM metadata_facts`); err == nil {
		t.Fatal("metadata_facts still exists after rollback")
	}
}

func TestMetadataEnrichmentEnqueueAndSuccessfulPersistence(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	adapter := &metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("fixture", 2, 100, 1000),
		enrich: func(_ context.Context, requests []EnrichmentRequest) ([]MetadataFact, error) {
			facts := make([]MetadataFact, 0, len(requests))
			for _, request := range requests {
				facts = append(facts, MetadataFact{
					WorkID: request.WorkID, Field: MetadataTitle,
					ValueJSON:  json.RawMessage(fmt.Sprintf("%q", "Enriched "+request.Title)),
					Confidence: 0.95, ObservedAt: now,
				})
			}
			return facts, nil
		},
	}
	handler := newMetadataPersistenceTestHandler(t, store, func() time.Time { return now }, adapter)
	requests := []EnrichmentRequest{
		{WorkID: "work-b", MediaType: ContentSeries, Title: "Second", Fields: []MetadataField{MetadataYear, MetadataTitle}},
		{WorkID: "work-a", MediaType: ContentMovie, Title: "First", ExternalIDs: []ExternalIdentity{{Source: "imdb", ID: "tt0001"}}, Fields: []MetadataField{MetadataTitle}},
	}
	job, inserted, err := handler.Enqueue(t.Context(), " FIXTURE ", requests, now)
	if err != nil || !inserted {
		t.Fatalf("enqueue = %#v inserted=%t err=%v", job, inserted, err)
	}
	reordered := []EnrichmentRequest{requests[1], requests[0]}
	reordered[1].Fields = []MetadataField{MetadataTitle, MetadataYear}
	retry, inserted, err := handler.Enqueue(t.Context(), "fixture", reordered, now.Add(time.Hour))
	if err != nil || inserted || retry.ID != job.ID || retry.InputHash != job.InputHash {
		t.Fatalf("canonical retry = %#v inserted=%t err=%v", retry, inserted, err)
	}
	changedRequest := append([]EnrichmentRequest(nil), reordered...)
	changedRequest[0].Title = "First changed"
	changed, inserted, err := handler.Enqueue(t.Context(), "fixture", changedRequest, now)
	if err != nil || !inserted || changed.ID == job.ID || changed.InputHash == job.InputHash {
		t.Fatalf("changed input = %#v inserted=%t err=%v", changed, inserted, err)
	}

	if failure := handler.HandleWorkflowJob(t.Context(), job); failure != nil {
		t.Fatalf("handle success failure = %#v", failure)
	}
	for _, workID := range []string{"work-a", "work-b"} {
		facts, err := store.MetadataFactsForWork(t.Context(), workID, false, now)
		if err != nil || len(facts) != 1 || facts[0].Source != "fixture" ||
			facts[0].SourceVersion != "fixture-v1" || facts[0].Attribution != "Fixture metadata" ||
			facts[0].ExpiresAt == nil || !facts[0].ExpiresAt.Equal(now.Add(24*time.Hour)) {
			t.Errorf("facts for %s = %#v err=%v", workID, facts, err)
		}
	}
	statuses, err := store.MetadataSourceStatuses(t.Context(), now)
	if err != nil || len(statuses) != 1 || statuses[0].RequestsReserved != 1 ||
		statuses[0].RequestsSucceeded != 1 || statuses[0].RequestsFailed != 0 ||
		statuses[0].CurrentMinuteRequests != 1 || statuses[0].CurrentDayRequests != 1 {
		t.Fatalf("source statuses = %#v err=%v", statuses, err)
	}
}

func TestMetadataEnrichmentBoundsPerSourceConcurrency(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	var active atomic.Int32
	var maximum atomic.Int32
	adapter := &metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("bounded", 2, 1000, 1000),
		enrich: func(ctx context.Context, requests []EnrichmentRequest) ([]MetadataFact, error) {
			current := active.Add(1)
			defer active.Add(-1)
			for {
				prior := maximum.Load()
				if current <= prior || maximum.CompareAndSwap(prior, current) {
					break
				}
			}
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(20 * time.Millisecond):
			}
			return []MetadataFact{{
				WorkID: requests[0].WorkID, Field: MetadataTitle,
				ValueJSON: json.RawMessage(`"Bounded"`), Confidence: 1, ObservedAt: now,
			}}, nil
		},
	}
	handler := newMetadataPersistenceTestHandler(t, store, func() time.Time { return now }, adapter)
	const jobsCount = 10
	jobs := make([]WorkflowJob, jobsCount)
	for index := range jobs {
		job, inserted, err := handler.Enqueue(t.Context(), "bounded", []EnrichmentRequest{{
			WorkID: fmt.Sprintf("work-%02d", index), MediaType: ContentMovie, Title: "Bounded",
		}}, now)
		if err != nil || !inserted {
			t.Fatalf("enqueue %d inserted=%t err=%v", index, inserted, err)
		}
		jobs[index] = job
	}
	start := make(chan struct{})
	failures := make(chan *WorkflowFailure, jobsCount)
	var wait sync.WaitGroup
	for _, job := range jobs {
		job := job
		wait.Add(1)
		go func() {
			defer wait.Done()
			<-start
			failures <- handler.HandleWorkflowJob(context.Background(), job)
		}()
	}
	close(start)
	wait.Wait()
	close(failures)
	for failure := range failures {
		if failure != nil {
			t.Errorf("concurrent handle failure = %#v", failure)
		}
	}
	if maximum.Load() != 2 {
		t.Fatalf("maximum source concurrency = %d, want 2", maximum.Load())
	}
	counts, err := store.MetadataPersistenceCounts(t.Context(), now)
	if err != nil || counts["facts"] != jobsCount || counts["requests_current_minute"] != jobsCount {
		t.Fatalf("concurrent counts = %#v err=%v", counts, err)
	}
}

func TestMetadataEnrichmentDurableMinuteAndDailyBudgets(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	current := time.Date(2026, 8, 13, 12, 0, 0, 250_000_000, time.UTC)
	adapter := &metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("budgeted", 1, 1, 2),
		enrich: func(_ context.Context, requests []EnrichmentRequest) ([]MetadataFact, error) {
			return []MetadataFact{{
				WorkID: requests[0].WorkID, Field: MetadataTitle,
				ValueJSON: json.RawMessage(`"Budgeted"`), Confidence: 1, ObservedAt: current,
			}}, nil
		},
	}
	handler := newMetadataPersistenceTestHandler(t, store, func() time.Time { return current }, adapter)
	job, inserted, err := handler.Enqueue(t.Context(), "budgeted", []EnrichmentRequest{{
		WorkID: "work-budget", MediaType: ContentMovie, Title: "Budgeted",
	}}, current)
	if err != nil || !inserted {
		t.Fatalf("enqueue inserted=%t err=%v", inserted, err)
	}
	if failure := handler.HandleWorkflowJob(t.Context(), job); failure != nil {
		t.Fatalf("first request failure = %#v", failure)
	}
	failure := handler.HandleWorkflowJob(t.Context(), job)
	if failure == nil || failure.Category != "SOURCE_BUDGET" ||
		failure.RetryAfter != 59*time.Second+750*time.Millisecond {
		t.Fatalf("minute budget failure = %#v", failure)
	}
	current = current.Truncate(time.Minute).Add(time.Minute)
	if failure := handler.HandleWorkflowJob(t.Context(), job); failure != nil {
		t.Fatalf("second reserved request failure = %#v", failure)
	}
	failure = handler.HandleWorkflowJob(t.Context(), job)
	wantDailyWait := utcDayStart(current).Add(24 * time.Hour).Sub(current)
	if failure == nil || failure.Category != "SOURCE_BUDGET" || failure.RetryAfter != wantDailyWait {
		t.Fatalf("daily budget failure = %#v want=%s", failure, wantDailyWait)
	}
	statuses, err := store.MetadataSourceStatuses(t.Context(), current)
	if err != nil || len(statuses) != 1 || statuses[0].RequestsReserved != 2 ||
		statuses[0].RequestsSucceeded != 2 || statuses[0].BudgetDenials != 2 ||
		statuses[0].CurrentMinuteRequests != 1 || statuses[0].CurrentDayRequests != 2 {
		t.Fatalf("budget status = %#v err=%v", statuses, err)
	}
}

func TestMetadataEnrichmentClassifiesMalformedHTTPAndTimeoutFailures(t *testing.T) {
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	tests := []struct {
		name          string
		enrich        func(context.Context, []EnrichmentRequest) ([]MetadataFact, error)
		context       func() (context.Context, context.CancelFunc)
		category      string
		retryAfter    time.Duration
		rateLimitHits int64
	}{
		{
			name: "malformed response",
			enrich: func(_ context.Context, requests []EnrichmentRequest) ([]MetadataFact, error) {
				return []MetadataFact{{
					WorkID: requests[0].WorkID, Field: MetadataTitle,
					ValueJSON: json.RawMessage(`{"not":"a title"}`), Confidence: 1, ObservedAt: now,
				}}, nil
			},
			category: "MALFORMED_RESPONSE",
		},
		{
			name: "server error",
			enrich: func(context.Context, []EnrichmentRequest) ([]MetadataFact, error) {
				return nil, &MetadataSourceHTTPError{
					StatusCode: 503, Cause: errors.New("http://host/live/user/password/stream"),
				}
			},
			category: "SOURCE_UNAVAILABLE",
		},
		{
			name: "rate limited",
			enrich: func(context.Context, []EnrichmentRequest) ([]MetadataFact, error) {
				return nil, &MetadataSourceHTTPError{
					StatusCode: 429, RetryAfter: 37 * time.Second, Cause: errors.New("api_key=hidden"),
				}
			},
			category: "SOURCE_RATE_LIMITED", retryAfter: 37 * time.Second, rateLimitHits: 1,
		},
		{
			name: "timeout",
			enrich: func(ctx context.Context, _ []EnrichmentRequest) ([]MetadataFact, error) {
				<-ctx.Done()
				return nil, ctx.Err()
			},
			context: func() (context.Context, context.CancelFunc) {
				return context.WithTimeout(context.Background(), 5*time.Millisecond)
			},
			category: "SOURCE_TIMEOUT",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			store := newMetadataPersistenceTestStore(t)
			adapter := &metadataPersistenceTestAdapter{
				descriptor: metadataTestSourceDescriptor("failure", 1, 100, 100),
				enrich:     test.enrich,
			}
			handler := newMetadataPersistenceTestHandler(t, store, func() time.Time { return now }, adapter)
			job, inserted, err := handler.Enqueue(t.Context(), "failure", []EnrichmentRequest{{
				WorkID: "work-failure", MediaType: ContentMovie, Title: "Failure",
			}}, now)
			if err != nil || !inserted {
				t.Fatalf("enqueue inserted=%t err=%v", inserted, err)
			}
			ctx := context.Background()
			cancel := func() {}
			if test.context != nil {
				ctx, cancel = test.context()
			}
			defer cancel()
			failure := handler.HandleWorkflowJob(ctx, job)
			if failure == nil || failure.Category != test.category || failure.RetryAfter != test.retryAfter {
				t.Fatalf("failure = %#v", failure)
			}
			for _, secret := range []string{"user", "password", "hidden", "api_key"} {
				if strings.Contains(strings.ToLower(failure.Message), secret) {
					t.Errorf("failure leaked %q: %#v", secret, failure)
				}
			}
			counts, err := store.MetadataPersistenceCounts(t.Context(), now)
			if err != nil || counts["facts"] != 0 {
				t.Fatalf("failure counts = %#v err=%v", counts, err)
			}
			statuses, err := store.MetadataSourceStatuses(t.Context(), now)
			if err != nil || len(statuses) != 1 || statuses[0].RequestsReserved != 1 ||
				statuses[0].RequestsFailed != 1 || statuses[0].LastFailureCategory != test.category ||
				statuses[0].UpstreamRateLimits != test.rateLimitHits {
				t.Fatalf("failure status = %#v err=%v", statuses, err)
			}
		})
	}
}

func TestMetadataEnrichmentDoesNotHideOutcomePersistenceFailure(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	adapter := &metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("outcome", 1, 100, 100),
		enrich: func(context.Context, []EnrichmentRequest) ([]MetadataFact, error) {
			return nil, &MetadataSourceHTTPError{StatusCode: http.StatusServiceUnavailable}
		},
	}
	handler := newMetadataPersistenceTestHandler(t, store, func() time.Time { return now }, adapter)
	job, inserted, err := handler.Enqueue(t.Context(), "outcome", []EnrichmentRequest{{
		WorkID: "work", MediaType: ContentMovie, Title: "Outcome",
	}}, now)
	if err != nil || !inserted {
		t.Fatalf("enqueue inserted=%t err=%v", inserted, err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		CREATE TRIGGER reject_failed_metadata_outcome
		BEFORE UPDATE OF requests_failed ON metadata_source_stats
		WHEN NEW.requests_failed > OLD.requests_failed
		BEGIN
			SELECT RAISE(ABORT, 'injected outcome failure');
		END;
	`); err != nil {
		t.Fatal(err)
	}
	failure := handler.HandleWorkflowJob(t.Context(), job)
	if failure == nil || failure.Category != "PERSISTENCE_ERROR" {
		t.Fatalf("outcome persistence failure = %#v", failure)
	}
}

func TestMetadataEnrichmentRunnerHonorsRetryAfterThenSucceeds(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	var attempts atomic.Int32
	adapter := &metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("retry", 1, 100, 100),
		enrich: func(_ context.Context, requests []EnrichmentRequest) ([]MetadataFact, error) {
			if attempts.Add(1) == 1 {
				return nil, &MetadataSourceHTTPError{StatusCode: 429, RetryAfter: 5 * time.Millisecond}
			}
			return []MetadataFact{{
				WorkID: requests[0].WorkID, Field: MetadataTitle,
				ValueJSON: json.RawMessage(`"Retried"`), Confidence: 1, ObservedAt: now,
			}}, nil
		},
	}
	handler := newMetadataPersistenceTestHandler(t, store, time.Now, adapter)
	job, inserted, err := handler.Enqueue(t.Context(), "retry", []EnrichmentRequest{{
		WorkID: "work-retry", MediaType: ContentMovie, Title: "Retry",
	}}, time.Now().UTC())
	if err != nil || !inserted {
		t.Fatalf("enqueue inserted=%t err=%v", inserted, err)
	}
	runner, err := NewWorkflowRunner(store, WorkflowRunnerConfig{
		Owner: "metadata-retry", Sources: []string{"retry"}, Concurrency: 1,
		LeaseDuration: time.Second, RenewInterval: 100 * time.Millisecond,
		PollInterval: time.Millisecond, AttemptTimeout: time.Second,
	}, handler)
	if err != nil {
		t.Fatal(err)
	}
	runWorkflowRunnerUntil(t, runner, func() bool {
		return workflowTestJobByID(t, store, job.ID).State == WorkflowJobSucceeded
	})
	stored := workflowTestJobByID(t, store, job.ID)
	if stored.AttemptCount != 2 || attempts.Load() != 2 {
		t.Fatalf("retried job=%#v adapter attempts=%d", stored, attempts.Load())
	}
	statuses, err := store.MetadataSourceStatuses(t.Context(), time.Now().UTC())
	if err != nil || len(statuses) != 1 || statuses[0].UpstreamRateLimits != 1 ||
		statuses[0].RequestsSucceeded != 1 || statuses[0].RequestsFailed != 1 {
		t.Fatalf("retry status = %#v err=%v", statuses, err)
	}
}

func TestMetadataEnrichmentRejectsMalformedJobsAndBounds(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	adapter := &metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("fixture", 1, 10, 10),
		enrich: func(context.Context, []EnrichmentRequest) ([]MetadataFact, error) {
			t.Fatal("adapter called for malformed input")
			return nil, nil
		},
	}
	handler := newMetadataPersistenceTestHandler(t, store, time.Now, adapter)
	badRequests := [][]EnrichmentRequest{
		nil,
		{{WorkID: "http://host/live/user/password/id", MediaType: ContentMovie, Title: "Secret"}},
		{{WorkID: "work", MediaType: "LIVE", Title: "Wrong type"}},
		{{WorkID: "work", MediaType: ContentMovie, Title: "Bearer token"}},
		{{WorkID: "work", MediaType: ContentMovie, Title: "Duplicate"}, {WorkID: "work", MediaType: ContentMovie, Title: "Duplicate"}},
	}
	for index, requests := range badRequests {
		if _, _, err := handler.Enqueue(t.Context(), "fixture", requests, time.Time{}); err == nil {
			t.Errorf("bad request %d was accepted", index)
		}
	}
	failure := handler.HandleWorkflowJob(t.Context(), WorkflowJob{
		JobType: MetadataEnrichmentWorkflowJobType, Source: "fixture", AlgorithmVersion: "fixture-v1",
		InputJSON: json.RawMessage(`{"requests":[],"unknown":true}`),
	})
	if failure == nil || failure.Category != "MALFORMED_JOB_INPUT" {
		t.Fatalf("malformed job failure = %#v", failure)
	}
	statuses, err := store.MetadataSourceStatuses(t.Context(), time.Now().UTC())
	if err != nil || len(statuses) != 0 {
		t.Fatalf("malformed job consumed a source budget: %#v err=%v", statuses, err)
	}

	oversizedRegistry, err := NewMetadataAdapterRegistry(&metadataPersistenceTestAdapter{
		descriptor: metadataTestSourceDescriptor("oversized", maximumMetadataSourceConcurrency+1, 10, 10),
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := NewMetadataEnrichmentWorkflowHandler(store, oversizedRegistry, MetadataEnrichmentWorkflowConfig{}); err == nil {
		t.Fatal("oversized source concurrency was accepted")
	}
}

func TestParseMetadataRetryAfter(t *testing.T) {
	now := time.Date(2026, 8, 13, 12, 0, 0, 0, time.UTC)
	if got := ParseMetadataRetryAfter("37", now); got != 37*time.Second {
		t.Fatalf("delta retry after = %s", got)
	}
	if got := ParseMetadataRetryAfter(now.Add(90*time.Second).Format(http.TimeFormat), now); got != 90*time.Second {
		t.Fatalf("date retry after = %s", got)
	}
	if got := ParseMetadataRetryAfter("999999999999999999", now); got != maximumMetadataRetryAfter {
		t.Fatalf("bounded retry after = %s", got)
	}
	for _, value := range []string{"", "0", "-1", "not-a-date"} {
		if got := ParseMetadataRetryAfter(value, now); got != 0 {
			t.Errorf("ParseMetadataRetryAfter(%q) = %s", value, got)
		}
	}
}

type metadataPersistenceTestAdapter struct {
	descriptor MetadataSourceDescriptor
	enrich     func(context.Context, []EnrichmentRequest) ([]MetadataFact, error)
}

func (a *metadataPersistenceTestAdapter) Descriptor() MetadataSourceDescriptor {
	return a.descriptor
}

func (a *metadataPersistenceTestAdapter) Enrich(
	ctx context.Context,
	requests []EnrichmentRequest,
) ([]MetadataFact, error) {
	if a.enrich == nil {
		return nil, nil
	}
	return a.enrich(ctx, requests)
}

func metadataTestSourceDescriptor(source string, concurrency, perMinute, perDay int) MetadataSourceDescriptor {
	return MetadataSourceDescriptor{
		Name: source, Attribution: "Fixture metadata", AlgorithmVersion: source + "-v1",
		MaximumConcurrency: concurrency, RequestsPerMinute: perMinute,
		DailyRequestBudget: perDay, FactTTL: 24 * time.Hour,
	}
}

func newMetadataPersistenceTestHandler(
	t *testing.T,
	store *Store,
	now func() time.Time,
	adapters ...MetadataSourceAdapter,
) *MetadataEnrichmentWorkflowHandler {
	t.Helper()
	registry, err := NewMetadataAdapterRegistry(adapters...)
	if err != nil {
		t.Fatal(err)
	}
	handler, err := NewMetadataEnrichmentWorkflowHandler(store, registry, MetadataEnrichmentWorkflowConfig{Now: now})
	if err != nil {
		t.Fatal(err)
	}
	return handler
}

func newMetadataPersistenceTestStore(t *testing.T) *Store {
	t.Helper()
	return openMetadataPersistenceTestStore(t, filepath.Join(t.TempDir(), "catalog.db"))
}

func openMetadataPersistenceTestStore(t *testing.T, path string) *Store {
	t.Helper()
	store, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), metadataPersistenceSchemaSQL); err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	for _, workID := range []string{
		"work", "work-1", "work-a", "work-b", "work-budget", "work-failure",
		"work-plan", "work-retry", "work-valid",
	} {
		insertMetadataPersistenceTestWork(t, store, workID)
	}
	for index := 0; index < 10; index++ {
		insertMetadataPersistenceTestWork(t, store, fmt.Sprintf("work-%02d", index))
	}
	t.Cleanup(func() { _ = store.Close() })
	return store
}

func insertMetadataPersistenceTestWork(t *testing.T, store *Store, workID string) {
	t.Helper()
	now := time.Now().UTC().UnixMilli()
	_, err := store.db.ExecContext(t.Context(), `
		INSERT OR IGNORE INTO content_works(
			work_id, media_type, display_title, normalized_title, match_algorithm_version,
			created_at, updated_at
		) VALUES(?, 'MOVIE', ?, ?, 'test-v1', ?, ?)
	`, workID, workID, workID, now, now)
	if err != nil {
		t.Fatal(err)
	}
}

func withMetadataTestValue(fact MetadataFact, field MetadataField, value string) MetadataFact {
	fact.Field = field
	fact.ValueJSON = json.RawMessage(value)
	return fact
}
