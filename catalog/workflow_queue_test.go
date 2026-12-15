package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestWorkflowEnqueueIsIdempotentAndInputChangesCreateDistinctWork(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	now := workflowTestTime()
	request := EnqueueWorkflowJob{
		JobType: "normalize_work", Source: "local", DedupKey: "work:42",
		Input:            map[string]any{"work_id": "42", "generation": 7},
		AlgorithmVersion: "normalize-v1", RunAfter: now, MaxAttempts: 4,
	}
	first, inserted, err := store.EnqueueWorkflowJob(t.Context(), request)
	if err != nil || !inserted {
		t.Fatalf("first enqueue = %#v inserted=%t err=%v", first, inserted, err)
	}
	if first.State != WorkflowJobPending || first.Source != "local" || first.InputHash == "" || first.MaxAttempts != 4 {
		t.Fatalf("first job = %#v", first)
	}
	retry, inserted, err := store.EnqueueWorkflowJob(t.Context(), request)
	if err != nil || inserted || retry.ID != first.ID || retry.InputHash != first.InputHash {
		t.Fatalf("idempotent enqueue = %#v inserted=%t err=%v", retry, inserted, err)
	}

	changed := request
	changed.Input = map[string]any{"work_id": "42", "generation": 8}
	changedInput, inserted, err := store.EnqueueWorkflowJob(t.Context(), changed)
	if err != nil || !inserted || changedInput.ID == first.ID || changedInput.InputHash == first.InputHash {
		t.Fatalf("changed input = %#v inserted=%t err=%v", changedInput, inserted, err)
	}
	changed.AlgorithmVersion = "normalize-v2"
	secondVersion, inserted, err := store.EnqueueWorkflowJob(t.Context(), changed)
	if err != nil || !inserted || secondVersion.ID == first.ID || secondVersion.InputHash == first.InputHash {
		t.Fatalf("new algorithm enqueue = %#v inserted=%t err=%v", secondVersion, inserted, err)
	}
	counts, err := store.WorkflowCounts(t.Context())
	if err != nil || counts[string(WorkflowJobPending)] != 3 {
		t.Fatalf("counts = %#v err=%v", counts, err)
	}
}

func TestWorkflowConcurrentClaimsAreAtomic(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	now := workflowTestTime()
	const jobCount = 48
	for index := 0; index < jobCount; index++ {
		enqueueWorkflowTestJob(t, store, now, fmt.Sprintf("job-%02d", index), "local", 3)
	}

	start := make(chan struct{})
	claimed := make(chan *WorkflowJob, jobCount)
	errorsFound := make(chan error, jobCount)
	var wait sync.WaitGroup
	for index := 0; index < jobCount; index++ {
		index := index
		wait.Add(1)
		go func() {
			defer wait.Done()
			<-start
			job, err := store.ClaimWorkflowJob(context.Background(), fmt.Sprintf("worker-%02d", index), nil, time.Minute, now)
			if err != nil {
				errorsFound <- err
				return
			}
			claimed <- job
		}()
	}
	close(start)
	wait.Wait()
	close(claimed)
	close(errorsFound)
	for err := range errorsFound {
		t.Errorf("claim: %v", err)
	}
	seen := make(map[int64]struct{}, jobCount)
	for job := range claimed {
		if job == nil {
			t.Error("concurrent claim returned nil")
			continue
		}
		if _, duplicate := seen[job.ID]; duplicate {
			t.Errorf("job %d was claimed more than once", job.ID)
		}
		seen[job.ID] = struct{}{}
		if job.State != WorkflowJobLeased || job.AttemptCount != 1 || job.LeaseGeneration != 1 || len(job.LeaseToken) != 32 {
			t.Errorf("claimed job = %#v", job)
		}
	}
	if len(seen) != jobCount {
		t.Fatalf("claimed %d jobs, want %d", len(seen), jobCount)
	}
	remaining, err := store.ClaimWorkflowJob(t.Context(), "extra-worker", nil, time.Minute, now)
	if err != nil || remaining != nil {
		t.Fatalf("remaining claim = %#v err=%v", remaining, err)
	}
}

func TestWorkflowLeaseTokenAndExpiryProtectNewLease(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	now := workflowTestTime()
	enqueueWorkflowTestJob(t, store, now, "leased", "local", 3)
	first := claimWorkflowTestJob(t, store, "same-owner", nil, time.Minute, now)
	if err := store.RenewWorkflowLease(t.Context(), first.ID, first.LeaseOwner, "wrong-token", time.Minute, now.Add(10*time.Second)); !errors.Is(err, ErrWorkflowLeaseLost) {
		t.Fatalf("wrong-token renew error = %v", err)
	}
	if err := store.CompleteWorkflowJob(t.Context(), first.ID, first.LeaseOwner, first.LeaseToken, now.Add(time.Minute)); !errors.Is(err, ErrWorkflowLeaseLost) {
		t.Fatalf("expired completion error = %v", err)
	}
	recovered, err := store.RecoverExpiredWorkflowLeases(t.Context(), now.Add(time.Minute))
	if err != nil || recovered != 1 {
		t.Fatalf("recover = %d err=%v", recovered, err)
	}
	second := claimWorkflowTestJob(t, store, "same-owner", nil, time.Minute, now.Add(time.Minute))
	if second.LeaseToken == first.LeaseToken || second.LeaseGeneration != 2 || second.AttemptCount != 2 {
		t.Fatalf("second lease = %#v first=%#v", second, first)
	}
	if err := store.CompleteWorkflowJob(t.Context(), first.ID, first.LeaseOwner, first.LeaseToken, now.Add(time.Minute+time.Second)); !errors.Is(err, ErrWorkflowLeaseLost) {
		t.Fatalf("stale completion error = %v", err)
	}
	if _, err := store.FailWorkflowJob(t.Context(), first.ID, first.LeaseOwner, first.LeaseToken,
		WorkflowFailure{Category: "STALE", Message: "stale worker"}, now.Add(time.Minute+time.Second)); !errors.Is(err, ErrWorkflowLeaseLost) {
		t.Fatalf("stale failure error = %v", err)
	}
	if err := store.CompleteWorkflowJob(t.Context(), second.ID, second.LeaseOwner, second.LeaseToken, now.Add(time.Minute+time.Second)); err != nil {
		t.Fatal(err)
	}
	stored := workflowTestJobByID(t, store, first.ID)
	if stored.State != WorkflowJobSucceeded || stored.LeaseToken != "" || stored.CompletedAt == nil {
		t.Fatalf("completed job = %#v", stored)
	}
}

func TestWorkflowExpiredLeasesRecoverOnRestartAndJobsRemainDurable(t *testing.T) {
	path := filepath.Join(t.TempDir(), "catalog.db")
	store, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	oldNow := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	retryJob := enqueueWorkflowTestJob(t, store, oldNow, "retry-on-restart", "retry-source", 3)
	deadJob := enqueueWorkflowTestJob(t, store, oldNow, "dead-on-restart", "dead-source", 1)
	pendingJob := enqueueWorkflowTestJob(t, store, oldNow.Add(24*time.Hour), "pending", "pending-source", 3)
	claimWorkflowTestJob(t, store, "worker", []string{"retry-source"}, time.Second, oldNow)
	claimWorkflowTestJob(t, store, "worker", []string{"dead-source"}, time.Second, oldNow)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	retryState := workflowTestJobByID(t, reopened, retryJob.ID)
	deadState := workflowTestJobByID(t, reopened, deadJob.ID)
	pendingState := workflowTestJobByID(t, reopened, pendingJob.ID)
	if retryState.State != WorkflowJobRetryWait || retryState.LastErrorCategory != "LEASE_EXPIRED" ||
		retryState.LeaseToken != "" || retryState.AttemptCount != 1 {
		t.Fatalf("recovered retry job = %#v", retryState)
	}
	if deadState.State != WorkflowJobDead || deadState.CompletedAt == nil || deadState.LastErrorCategory != "LEASE_EXPIRED" {
		t.Fatalf("recovered dead job = %#v", deadState)
	}
	if pendingState.State != WorkflowJobPending || pendingState.AttemptCount != 0 {
		t.Fatalf("durable pending job = %#v", pendingState)
	}
	if err := reopened.Close(); err != nil {
		t.Fatal(err)
	}

	reopenedAgain, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	defer reopenedAgain.Close()
	counts, err := reopenedAgain.WorkflowCounts(t.Context())
	if err != nil || counts[string(WorkflowJobRetryWait)] != 1 || counts[string(WorkflowJobDead)] != 1 || counts[string(WorkflowJobPending)] != 1 {
		t.Fatalf("restart counts = %#v err=%v", counts, err)
	}
}

func TestWorkflowRetryBackoffRetryAfterDeadAndRequeue(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	now := workflowTestTime()
	queued := enqueueWorkflowTestJob(t, store, now, "retry", "local", 3)
	first := claimWorkflowTestJob(t, store, "worker", nil, time.Minute, now)
	if first.ID != queued.ID {
		t.Fatalf("claimed id = %d want %d", first.ID, queued.ID)
	}
	firstFailure, err := store.failWorkflowJob(t.Context(), first.ID, first.LeaseOwner, first.LeaseToken, WorkflowFailure{
		Category: "HTTP_500",
		Message:  "request to https://user:password@example.test failed",
	}, now.Add(time.Second), func(maximum time.Duration) time.Duration {
		if maximum != 1250*time.Millisecond {
			t.Fatalf("jitter maximum = %s", maximum)
		}
		return 250 * time.Millisecond
	})
	if err != nil {
		t.Fatal(err)
	}
	wantFirstRun := now.Add(time.Second + 5250*time.Millisecond)
	if firstFailure.State != WorkflowJobRetryWait || !firstFailure.RunAfter.Equal(wantFirstRun) ||
		strings.Contains(firstFailure.LastError, "user:password") || firstFailure.LastErrorCategory != "HTTP_500" {
		t.Fatalf("first failure = %#v", firstFailure)
	}
	if early, err := store.ClaimWorkflowJob(t.Context(), "worker", nil, time.Minute, wantFirstRun.Add(-time.Millisecond)); err != nil || early != nil {
		t.Fatalf("early retry claim = %#v err=%v", early, err)
	}

	second := claimWorkflowTestJob(t, store, "worker", nil, time.Minute, wantFirstRun)
	secondFailure, err := store.failWorkflowJob(t.Context(), second.ID, second.LeaseOwner, second.LeaseToken, WorkflowFailure{
		Category: "RATE_LIMITED", Message: "retry later", RetryAfter: 42 * time.Second,
	}, wantFirstRun.Add(time.Second), func(time.Duration) time.Duration {
		t.Fatal("jitter called for Retry-After failure")
		return 0
	})
	if err != nil {
		t.Fatal(err)
	}
	wantSecondRun := wantFirstRun.Add(43 * time.Second)
	if secondFailure.State != WorkflowJobRetryWait || !secondFailure.RunAfter.Equal(wantSecondRun) {
		t.Fatalf("Retry-After failure = %#v want run_after=%s", secondFailure, wantSecondRun)
	}

	third := claimWorkflowTestJob(t, store, "worker", nil, time.Minute, wantSecondRun)
	dead, err := store.failWorkflowJob(t.Context(), third.ID, third.LeaseOwner, third.LeaseToken,
		WorkflowFailure{Category: "MALFORMED", Message: "permanent failure"}, wantSecondRun.Add(time.Second),
		func(time.Duration) time.Duration { return 0 })
	if err != nil {
		t.Fatal(err)
	}
	if dead.State != WorkflowJobDead || dead.CompletedAt == nil || dead.AttemptCount != 3 {
		t.Fatalf("dead job = %#v", dead)
	}

	requeueAt := wantSecondRun.Add(2 * time.Second)
	if err := store.RequeueDeadWorkflowJob(t.Context(), dead.ID, requeueAt); err != nil {
		t.Fatal(err)
	}
	requeued := workflowTestJobByID(t, store, dead.ID)
	if requeued.State != WorkflowJobPending || requeued.AttemptCount != 0 || requeued.CompletedAt != nil || !requeued.RunAfter.Equal(requeueAt) {
		t.Fatalf("requeued job = %#v", requeued)
	}
	fourth := claimWorkflowTestJob(t, store, "worker", nil, time.Minute, requeueAt)
	if fourth.AttemptCount != 1 || fourth.LeaseGeneration != 4 {
		t.Fatalf("post-requeue lease = %#v", fourth)
	}
	if err := store.CompleteWorkflowJob(t.Context(), fourth.ID, fourth.LeaseOwner, fourth.LeaseToken, requeueAt.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
}

func TestWorkflowClaimRespectsSourceAndRunAfter(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	now := workflowTestTime()
	tmdb := enqueueWorkflowTestJob(t, store, now, "tmdb", "tmdb", 3)
	wikidata := enqueueWorkflowTestJob(t, store, now, "wikidata", "wikidata", 3)
	tvmaze := enqueueWorkflowTestJob(t, store, now.Add(time.Hour), "tvmaze", "tvmaze", 3)

	selected := claimWorkflowTestJob(t, store, "worker", []string{" wikidata "}, time.Minute, now)
	if selected.ID != wikidata.ID {
		t.Fatalf("wikidata claim = %#v", selected)
	}
	if missing, err := store.ClaimWorkflowJob(t.Context(), "worker", []string{"missing"}, time.Minute, now); err != nil || missing != nil {
		t.Fatalf("missing source claim = %#v err=%v", missing, err)
	}
	selected = claimWorkflowTestJob(t, store, "worker", []string{"tmdb"}, time.Minute, now)
	if selected.ID != tmdb.ID {
		t.Fatalf("tmdb claim = %#v", selected)
	}
	if early, err := store.ClaimWorkflowJob(t.Context(), "worker", []string{"tvmaze"}, time.Minute, now); err != nil || early != nil {
		t.Fatalf("early tvmaze claim = %#v err=%v", early, err)
	}
	selected = claimWorkflowTestJob(t, store, "worker", []string{"tvmaze"}, time.Minute, now.Add(time.Hour))
	if selected.ID != tvmaze.ID {
		t.Fatalf("tvmaze claim = %#v", selected)
	}
}

func TestWorkflowInputRejectsSecretsAndOversizePayloads(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	now := workflowTestTime()
	invalid := []any{
		map[string]any{"password": "do-not-store"},
		map[string]any{"nested": map[string]any{"stream_url": "https://stream.invalid"}},
		map[string]any{"headers": map[string]any{"Authorization": "Basic do-not-store"}},
		map[string]any{"value": "Bearer do-not-store"},
		map[string]any{"endpoint": "https://user:password@example.test/path"},
	}
	for index, input := range invalid {
		_, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
			JobType: "secret_test", DedupKey: fmt.Sprintf("secret-%d", index), Input: input,
			AlgorithmVersion: "v1", RunAfter: now,
		})
		if err == nil {
			t.Errorf("secret input %d was accepted", index)
		}
	}
	if _, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "oversize", DedupKey: "oversize", Input: map[string]any{"value": strings.Repeat("x", 64<<10)},
		AlgorithmVersion: "v1", RunAfter: now,
	}); err == nil || !strings.Contains(err.Error(), "64 KiB") {
		t.Fatalf("oversize error = %v", err)
	}
	counts, err := store.WorkflowCounts(t.Context())
	if err != nil || counts[string(WorkflowJobPending)] != 0 {
		t.Fatalf("rejected input counts = %#v err=%v", counts, err)
	}
}

func TestWorkflowCountsInspectionAndClaimQueryPlans(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	now := workflowTestTime()
	enqueueWorkflowTestJob(t, store, now, "pending", "pending", 3)
	enqueueWorkflowTestJob(t, store, now, "leased", "leased", 3)
	enqueueWorkflowTestJob(t, store, now, "retry", "retry", 3)
	enqueueWorkflowTestJob(t, store, now, "succeeded", "succeeded", 3)
	enqueueWorkflowTestJob(t, store, now, "dead", "dead", 1)

	leased := claimWorkflowTestJob(t, store, "worker", []string{"leased"}, time.Minute, now)
	retry := claimWorkflowTestJob(t, store, "worker", []string{"retry"}, time.Minute, now)
	if _, err := store.failWorkflowJob(t.Context(), retry.ID, retry.LeaseOwner, retry.LeaseToken,
		WorkflowFailure{Category: "TEMPORARY", Message: "retry"}, now, func(time.Duration) time.Duration { return 0 }); err != nil {
		t.Fatal(err)
	}
	succeeded := claimWorkflowTestJob(t, store, "worker", []string{"succeeded"}, time.Minute, now)
	if err := store.CompleteWorkflowJob(t.Context(), succeeded.ID, succeeded.LeaseOwner, succeeded.LeaseToken, now); err != nil {
		t.Fatal(err)
	}
	dead := claimWorkflowTestJob(t, store, "worker", []string{"dead"}, time.Minute, now)
	if _, err := store.failWorkflowJob(t.Context(), dead.ID, dead.LeaseOwner, dead.LeaseToken,
		WorkflowFailure{Category: "PERMANENT", Message: "dead"}, now, func(time.Duration) time.Duration { return 0 }); err != nil {
		t.Fatal(err)
	}

	counts, err := store.WorkflowCounts(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	for _, state := range []WorkflowJobState{WorkflowJobPending, WorkflowJobLeased, WorkflowJobRetryWait, WorkflowJobSucceeded, WorkflowJobDead} {
		if counts[string(state)] != 1 {
			t.Errorf("%s count = %d, want 1; all=%#v", state, counts[string(state)], counts)
		}
	}
	leasedJobs, err := store.WorkflowJobs(t.Context(), WorkflowJobLeased, 10)
	if err != nil || len(leasedJobs) != 1 || leasedJobs[0].ID != leased.ID {
		t.Fatalf("leased inspection = %#v err=%v", leasedJobs, err)
	}
	encoded, err := json.Marshal(leasedJobs[0])
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(encoded), leased.LeaseToken) || strings.Contains(string(encoded), "work_id") {
		t.Fatalf("inspection JSON exposed private queue data: %s", encoded)
	}
	if _, err := store.WorkflowJobs(t.Context(), WorkflowJobState("INVALID"), 10); err == nil {
		t.Fatal("invalid workflow state was accepted")
	}

	unfilteredPlan := workflowQueryPlan(t, store, `
		SELECT id FROM workflow_jobs INDEXED BY workflow_jobs_claim_ready
		WHERE state IN ('PENDING', 'RETRY_WAIT') AND run_after<=?
		ORDER BY run_after, id LIMIT 1
	`, now.UnixMilli())
	if !strings.Contains(unfilteredPlan, "workflow_jobs_claim_ready") || strings.Contains(unfilteredPlan, "USE TEMP B-TREE") {
		t.Fatalf("unfiltered claim plan:\n%s", unfilteredPlan)
	}
	sourcePlan := workflowQueryPlan(t, store, `
		SELECT id FROM workflow_jobs INDEXED BY workflow_jobs_source_claim
		WHERE state IN ('PENDING', 'RETRY_WAIT') AND run_after<=? AND source=?
		ORDER BY run_after, id LIMIT 1
	`, now.UnixMilli(), "pending")
	if !strings.Contains(sourcePlan, "workflow_jobs_source_claim") || strings.Contains(sourcePlan, "USE TEMP B-TREE") {
		t.Fatalf("source claim plan:\n%s", sourcePlan)
	}
	countsPlan := workflowQueryPlan(t, store, `SELECT state, COUNT(*) FROM workflow_jobs GROUP BY state`)
	if !strings.Contains(countsPlan, "workflow_jobs_state_run_after") || strings.Contains(countsPlan, "USE TEMP B-TREE") {
		t.Fatalf("counts plan:\n%s", countsPlan)
	}
}

func newWorkflowQueueTestStore(t *testing.T) *Store {
	t.Helper()
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	return store
}

func workflowTestTime() time.Time {
	return time.Date(2026, 8, 13, 12, 0, 0, 123_000_000, time.UTC)
}

func enqueueWorkflowTestJob(t *testing.T, store *Store, runAfter time.Time, dedupKey, source string, maxAttempts int) WorkflowJob {
	t.Helper()
	job, inserted, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "test_job", Source: source, DedupKey: dedupKey,
		Input: map[string]any{"work_id": dedupKey}, AlgorithmVersion: "test-v1",
		RunAfter: runAfter, MaxAttempts: maxAttempts,
	})
	if err != nil || !inserted {
		t.Fatalf("enqueue %q = %#v inserted=%t err=%v", dedupKey, job, inserted, err)
	}
	return job
}

func claimWorkflowTestJob(t *testing.T, store *Store, owner string, sources []string, lease time.Duration, now time.Time) *WorkflowJob {
	t.Helper()
	job, err := store.ClaimWorkflowJob(t.Context(), owner, sources, lease, now)
	if err != nil || job == nil {
		t.Fatalf("claim owner=%q sources=%v = %#v err=%v", owner, sources, job, err)
	}
	return job
}

func workflowTestJobByID(t *testing.T, store *Store, id int64) WorkflowJob {
	t.Helper()
	job, err := workflowJobByID(t.Context(), store.db, id)
	if err != nil {
		t.Fatal(err)
	}
	return job
}

func workflowQueryPlan(t *testing.T, store *Store, query string, args ...any) string {
	t.Helper()
	rows, err := store.db.QueryContext(t.Context(), "EXPLAIN QUERY PLAN "+query, args...)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var plan strings.Builder
	for rows.Next() {
		var id, parent, unused int
		var detail string
		if err := rows.Scan(&id, &parent, &unused, &detail); err != nil {
			t.Fatal(err)
		}
		plan.WriteString(detail)
		plan.WriteByte('\n')
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return plan.String()
}

func TestWorkflowDeferredFailuresNeverExhaustAttempts(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	queued, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "deferred-test", Source: "deferred", DedupKey: "one", Input: map[string]int{"n": 1},
		AlgorithmVersion: "v1", MaxAttempts: 2,
	})
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	for attempt := range 5 {
		if _, err := store.db.Exec(`UPDATE workflow_jobs SET run_after=? WHERE id=?`, now.UnixMilli(), queued.ID); err != nil {
			t.Fatal(err)
		}
		job, err := store.ClaimWorkflowJob(t.Context(), "worker", []string{"deferred"}, time.Minute, now)
		if err != nil || job == nil {
			t.Fatalf("claim %d = %#v %v", attempt, job, err)
		}
		updated, err := store.FailWorkflowJob(t.Context(), job.ID, job.LeaseOwner, job.LeaseToken,
			WorkflowFailure{Category: "SOURCE_BUDGET", Deferred: true}, now)
		if err != nil || updated.State != WorkflowJobRetryWait || updated.AttemptCount != 0 ||
			updated.RunAfter.Before(now.Add(time.Second).Truncate(time.Millisecond)) {
			t.Fatalf("deferred attempt %d = %#v err=%v", attempt, updated, err)
		}
	}
}
