package main

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type workflowRunnerPostgresTestError struct {
	state string
}

func (err workflowRunnerPostgresTestError) Error() string {
	return fmt.Sprintf("postgres test error (%s)", err.state)
}

func (err workflowRunnerPostgresTestError) SQLState() string { return err.state }

type workflowRunnerSQLiteTestError struct {
	code int
}

func (err workflowRunnerSQLiteTestError) Error() string {
	return fmt.Sprintf("sqlite test error (%d)", err.code)
}
func (err workflowRunnerSQLiteTestError) Code() int { return err.code }

func TestWorkflowRunnerRetriesThenCompletesWithoutStoppingOtherWork(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	first := enqueueWorkflowTestJob(t, store, time.Now().UTC(), "retry", "local", 3)
	second := enqueueWorkflowTestJob(t, store, time.Now().UTC(), "success", "local", 3)
	var attempts atomic.Int32
	runner := newWorkflowRunnerForTest(t, store, 2, WorkflowHandlerFunc{
		Type: "test_job",
		Handle: func(_ context.Context, job WorkflowJob) *WorkflowFailure {
			if job.ID == first.ID && attempts.Add(1) == 1 {
				return &WorkflowFailure{Category: "TEMPORARY", Message: "retry", RetryAfter: time.Millisecond}
			}
			return nil
		},
	})
	runWorkflowRunnerUntil(t, runner, func() bool {
		return workflowTestJobByID(t, store, first.ID).State == WorkflowJobSucceeded &&
			workflowTestJobByID(t, store, second.ID).State == WorkflowJobSucceeded
	})
	if attempts.Load() != 2 {
		t.Fatalf("retry attempts = %d, want 2", attempts.Load())
	}
	firstState := workflowTestJobByID(t, store, first.ID)
	secondState := workflowTestJobByID(t, store, second.ID)
	if firstState.AttemptCount != 2 || firstState.LeaseGeneration != 2 ||
		secondState.AttemptCount != 1 || secondState.LeaseGeneration != 1 {
		t.Fatalf("database retries changed logical attempts: first=%#v second=%#v", firstState, secondState)
	}
}

func TestWorkflowRunnerRenewsShortLeaseDuringSlowAttempt(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	queued := enqueueWorkflowTestJob(t, store, time.Now().UTC(), "slow", "local", 2)
	var initialLeaseExpiresAt atomic.Int64
	var renewalObserved atomic.Bool
	releaseHandler := make(chan struct{})
	runner, err := NewWorkflowRunner(store, WorkflowRunnerConfig{
		// Keep enough scheduling headroom for instrumented/race builds. The test
		// below synchronizes on the persisted renewal instead of assuming that a
		// goroutine must run within a few milliseconds of a wall-clock sleep.
		Owner: "slow-runner", Concurrency: 1, LeaseDuration: 5 * time.Second,
		RenewInterval: 100 * time.Millisecond, PollInterval: time.Millisecond,
		AttemptTimeout: 5 * time.Second,
	}, WorkflowHandlerFunc{
		Type: "test_job",
		Handle: func(ctx context.Context, job WorkflowJob) *WorkflowFailure {
			if job.LeaseExpiresAt == nil {
				return &WorkflowFailure{Category: "MISSING_LEASE", Message: "missing lease expiration"}
			}
			initialLeaseExpiresAt.Store(job.LeaseExpiresAt.UnixMilli())
			select {
			case <-ctx.Done():
				return &WorkflowFailure{Category: "CANCELED", Message: "canceled"}
			case <-releaseHandler:
				return nil
			}
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	runWorkflowRunnerUntil(t, runner, func() bool {
		stored := workflowTestJobByID(t, store, queued.ID)
		initial := initialLeaseExpiresAt.Load()
		if !renewalObserved.Load() && initial != 0 && stored.LeaseExpiresAt != nil &&
			stored.LeaseExpiresAt.UnixMilli() > initial {
			renewalObserved.Store(true)
			close(releaseHandler)
		}
		return stored.State == WorkflowJobSucceeded
	})
	stored := workflowTestJobByID(t, store, queued.ID)
	if !renewalObserved.Load() || stored.LeaseGeneration != 1 || stored.AttemptCount != 1 {
		t.Fatalf("renewed job = %#v", stored)
	}
}

func TestWorkflowRunnerRecoversLeaseExpiringAfterRestartWithoutAnotherRestart(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	abandoned := enqueueWorkflowTestJob(t, store, time.Now().UTC(), "abandoned", "local", 3)
	claimed, err := store.ClaimWorkflowJob(
		t.Context(), "departed-runner", nil, 10*time.Second, time.Now().UTC(),
	)
	if err != nil || claimed == nil || claimed.ID != abandoned.ID || claimed.LeaseExpiresAt == nil {
		t.Fatalf("departed claim = %#v err=%v", claimed, err)
	}
	barrier := enqueueWorkflowTestJob(t, store, time.Now().UTC(), "startup-barrier", "local", 3)

	barrierHandled := make(chan struct{}, 1)
	abandonedHandled := make(chan WorkflowJob, 1)
	var abandonedAttempts atomic.Int32
	runner, err := NewWorkflowRunner(store, WorkflowRunnerConfig{
		Owner: "replacement-runner", Concurrency: 8, LeaseDuration: 200 * time.Millisecond,
		RenewInterval: 50 * time.Millisecond, RecoveryInterval: 10 * time.Millisecond,
		PollInterval: time.Millisecond, AttemptTimeout: time.Second,
	}, WorkflowHandlerFunc{
		Type: "test_job",
		Handle: func(_ context.Context, job WorkflowJob) *WorkflowFailure {
			switch job.ID {
			case barrier.ID:
				barrierHandled <- struct{}{}
			case abandoned.ID:
				abandonedAttempts.Add(1)
				abandonedHandled <- job
			}
			return nil
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	finished := make(chan error, 1)
	go func() {
		finished <- runner.Run(ctx)
		close(finished)
	}()
	defer func() {
		cancel()
		if err, ok := <-finished; ok && err != nil {
			t.Fatalf("workflow runner shutdown: %v", err)
		}
	}()

	select {
	case <-barrierHandled:
	case err := <-finished:
		t.Fatalf("replacement runner stopped during startup: %v", err)
	case <-ctx.Done():
		t.Fatal("replacement runner did not process startup barrier")
	}
	if remaining := time.Until(*claimed.LeaseExpiresAt); remaining < 5*time.Second {
		t.Fatalf("replacement runner was not proven alive before lease expiry: %v remaining", remaining)
	}
	if stored := workflowTestJobByID(t, store, abandoned.ID); stored.State != WorkflowJobLeased {
		t.Fatalf("startup recovery changed unexpired lease: %#v", stored)
	}
	// The barrier proves Run has completed its one-time startup recovery. Move
	// only this abandoned lease's deadline closer so the periodic path can be
	// exercised quickly without relying on scheduler progress during startup.
	acceleratedExpiry := time.Now().UTC().Add(-time.Second).Truncate(time.Millisecond)
	result, err := store.db.ExecContext(t.Context(), `
		UPDATE workflow_jobs SET lease_expires_at=?
		WHERE id=? AND state='LEASED' AND lease_token=?
	`, acceleratedExpiry.UnixMilli(), abandoned.ID, claimed.LeaseToken)
	if err != nil {
		t.Fatal(err)
	}
	if changed, err := result.RowsAffected(); err != nil || changed != 1 {
		t.Fatalf("accelerate abandoned lease changed=%d err=%v", changed, err)
	}

	select {
	case reclaimed := <-abandonedHandled:
		if reclaimed.LeaseToken == claimed.LeaseToken || reclaimed.AttemptCount != 2 ||
			reclaimed.LeaseGeneration != 2 || reclaimed.LastErrorCategory != "LEASE_EXPIRED" {
			t.Fatalf("reclaimed delivery = %#v, first claim = %#v", reclaimed, claimed)
		}
	case err := <-finished:
		t.Fatalf("replacement runner stopped before reclaim: %v", err)
	case <-ctx.Done():
		t.Fatal("lease expiring after startup was not recovered and reclaimed")
	}
	for workflowTestJobByID(t, store, abandoned.ID).State != WorkflowJobSucceeded {
		select {
		case err := <-finished:
			t.Fatalf("replacement runner stopped before completion: %v", err)
		case <-ctx.Done():
			t.Fatal("reclaimed workflow job was not completed")
		case <-time.After(time.Millisecond):
		}
	}
	stored := workflowTestJobByID(t, store, abandoned.ID)
	if abandonedAttempts.Load() != 1 || stored.AttemptCount != 2 || stored.LeaseGeneration != 2 {
		t.Fatalf("reclaimed job attempts=%d state=%#v", abandonedAttempts.Load(), stored)
	}
}

func TestWorkflowRunnerBoundsConcurrencyAndContainsPanics(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	panicJob := enqueueWorkflowTestJob(t, store, time.Now().UTC(), "panic", "local", 1)
	for index := 0; index < 7; index++ {
		enqueueWorkflowTestJob(t, store, time.Now().UTC(), "bounded-"+string(rune('a'+index)), "local", 2)
	}
	// This fixture verifies handler concurrency, not SQLite writer concurrency.
	// Serialize the legacy test database connection so SQLITE_BUSY_SNAPSHOT
	// cannot make a PostgreSQL-only runner test nondeterministic while handlers
	// still execute concurrently below.
	store.db.SetMaxOpenConns(1)
	store.db.SetMaxIdleConns(1)
	var active atomic.Int32
	var maximum atomic.Int32
	runner := newWorkflowRunnerForTest(t, store, 3, WorkflowHandlerFunc{
		Type: "test_job",
		Handle: func(_ context.Context, job WorkflowJob) *WorkflowFailure {
			if job.ID == panicJob.ID {
				panic("do not persist this value")
			}
			current := active.Add(1)
			for {
				prior := maximum.Load()
				if current <= prior || maximum.CompareAndSwap(prior, current) {
					break
				}
			}
			time.Sleep(15 * time.Millisecond)
			active.Add(-1)
			return nil
		},
	})
	runWorkflowRunnerUntil(t, runner, func() bool {
		counts, err := store.WorkflowCounts(t.Context())
		return err == nil && counts[string(WorkflowJobPending)] == 0 &&
			counts[string(WorkflowJobLeased)] == 0 && counts[string(WorkflowJobRetryWait)] == 0
	})
	if maximum.Load() > 3 || maximum.Load() < 2 {
		t.Fatalf("maximum concurrency = %d", maximum.Load())
	}
	panicState := workflowTestJobByID(t, store, panicJob.ID)
	if panicState.State != WorkflowJobDead || panicState.LastErrorCategory != "HANDLER_PANIC" ||
		panicState.LastError != "workflow handler panicked" {
		t.Fatalf("panic job = %#v", panicState)
	}
}

func TestWorkflowRunnerRejectsUnsafeConfigurationAndDuplicateHandlers(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	handler := WorkflowHandlerFunc{Type: "same", Handle: func(context.Context, WorkflowJob) *WorkflowFailure { return nil }}
	invalid := []WorkflowRunnerConfig{
		{},
		{Owner: "worker", Concurrency: 33},
		{Owner: "worker", LeaseDuration: time.Second, RenewInterval: time.Second},
		{Owner: "worker", LeaseDuration: time.Second, RecoveryInterval: 2 * time.Second},
	}
	for _, config := range invalid {
		if _, err := NewWorkflowRunner(store, config, handler); err == nil {
			t.Fatalf("invalid config accepted: %#v", config)
		}
	}
	if _, err := NewWorkflowRunner(store, WorkflowRunnerConfig{Owner: "worker"}, handler, handler); err == nil {
		t.Fatal("duplicate handler registration succeeded")
	}
}

func TestWorkflowRunnerRetriesTransientPostgresFailures(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	runner := newWorkflowRunnerForTest(t, store, 1, WorkflowHandlerFunc{
		Type: "test_job", Handle: func(context.Context, WorkflowJob) *WorkflowFailure { return nil },
	})
	runner.storageRetry = workflowStorageRetryPolicy{
		maxAttempts: 4, initialDelay: time.Microsecond, maximumDelay: 4 * time.Microsecond,
	}
	for _, state := range []string{
		"40001",
		"40P01",
		"55P03",
		"08006",
	} {
		t.Run(state, func(t *testing.T) {
			attempts := 0
			err := runner.retryTransientStorage(t.Context(), func() error {
				attempts++
				if attempts < 3 {
					return fmt.Errorf("wrapped contention: %w", workflowRunnerPostgresTestError{state: state})
				}
				return nil
			})
			if err != nil || attempts != 3 {
				t.Fatalf("retry result attempts=%d err=%v", attempts, err)
			}
		})
	}
}

func TestWorkflowRunnerRetriesTransientSQLiteWriterContention(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	runner := newWorkflowRunnerForTest(t, store, 1, WorkflowHandlerFunc{
		Type: "test_job", Handle: func(context.Context, WorkflowJob) *WorkflowFailure { return nil },
	})
	runner.storageRetry = workflowStorageRetryPolicy{
		maxAttempts: 4, initialDelay: time.Microsecond, maximumDelay: 4 * time.Microsecond,
	}
	for _, code := range []int{5, 517, 6, 262} {
		t.Run(fmt.Sprint(code), func(t *testing.T) {
			attempts := 0
			err := runner.retryTransientStorage(t.Context(), func() error {
				attempts++
				if attempts < 3 {
					return fmt.Errorf("wrapped contention: %w", workflowRunnerSQLiteTestError{code: code})
				}
				return nil
			})
			if err != nil || attempts != 3 {
				t.Fatalf("retry result attempts=%d err=%v", attempts, err)
			}
		})
	}
}

func TestWorkflowRunnerPostgresRetryIsBounded(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	runner := newWorkflowRunnerForTest(t, store, 1, WorkflowHandlerFunc{
		Type: "test_job", Handle: func(context.Context, WorkflowJob) *WorkflowFailure { return nil },
	})
	runner.storageRetry = workflowStorageRetryPolicy{
		maxAttempts: 3, initialDelay: time.Microsecond, maximumDelay: 2 * time.Microsecond,
	}
	attempts := 0
	err := runner.retryTransientStorage(t.Context(), func() error {
		attempts++
		return workflowRunnerPostgresTestError{state: "40001"}
	})
	if attempts != 3 || err == nil || !strings.Contains(err.Error(), "retry exhausted after 3 attempts") {
		t.Fatalf("exhaustion attempts=%d err=%v", attempts, err)
	}
	var postgresErr workflowRunnerPostgresTestError
	if !errors.As(err, &postgresErr) || postgresErr.state != "40001" {
		t.Fatalf("exhaustion lost original PostgreSQL error: %v", err)
	}

	attempts = 0
	nonRetryable := errors.New("schema is malformed")
	err = runner.retryTransientStorage(t.Context(), func() error {
		attempts++
		return nonRetryable
	})
	if attempts != 1 || !errors.Is(err, nonRetryable) {
		t.Fatalf("non-retryable result attempts=%d err=%v", attempts, err)
	}
}

func TestWorkflowRunnerPostgresRetryStopsAtContextDeadline(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	runner := newWorkflowRunnerForTest(t, store, 1, WorkflowHandlerFunc{
		Type: "test_job", Handle: func(context.Context, WorkflowJob) *WorkflowFailure { return nil },
	})
	runner.storageRetry = workflowStorageRetryPolicy{
		maxAttempts: 10, initialDelay: time.Second, maximumDelay: time.Second,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Millisecond)
	defer cancel()
	attempts := 0
	err := runner.retryTransientStorage(ctx, func() error {
		attempts++
		return workflowRunnerPostgresTestError{state: "55P03"}
	})
	if attempts != 1 || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("deadline result attempts=%d err=%v", attempts, err)
	}
}

func TestWorkflowRunnerNeverFinalizesAfterLeaseExpiry(t *testing.T) {
	store := newWorkflowQueueTestStore(t)
	queued := enqueueWorkflowTestJob(t, store, time.Now().UTC(), "expired-finalize", "local", 3)
	claimed, err := store.ClaimWorkflowJob(
		t.Context(), "expiry-runner-1", nil, 30*time.Millisecond, time.Now().UTC(),
	)
	if err != nil || claimed == nil || claimed.ID != queued.ID {
		t.Fatalf("claim = %#v err=%v", claimed, err)
	}
	runner := newWorkflowRunnerForTest(t, store, 1, WorkflowHandlerFunc{
		Type: "test_job",
		Handle: func(context.Context, WorkflowJob) *WorkflowFailure {
			time.Sleep(70 * time.Millisecond)
			return nil
		},
	})
	// Keep this direct processClaim test from renewing so the original lease
	// deadline proves the finalization fence. Production configurations always
	// validate that renewal is earlier than expiration.
	runner.config.LeaseDuration = 30 * time.Millisecond
	runner.config.RenewInterval = 100 * time.Millisecond
	err = runner.processClaim(t.Context(), claimed.LeaseOwner, *claimed)
	if !errors.Is(err, ErrWorkflowLeaseLost) {
		t.Fatalf("expired finalization error = %v", err)
	}
	stored := workflowTestJobByID(t, store, queued.ID)
	if stored.State != WorkflowJobLeased || stored.LeaseToken != claimed.LeaseToken || stored.AttemptCount != 1 {
		t.Fatalf("expired worker mutated its fenced lease: %#v", stored)
	}
	now := time.Now().UTC()
	if recovered, err := store.RecoverExpiredWorkflowLeases(t.Context(), now); err != nil || recovered != 1 {
		t.Fatalf("recover expired lease = %d err=%v", recovered, err)
	}
	reclaimed, err := store.ClaimWorkflowJob(t.Context(), "expiry-runner-2", nil, time.Second, now)
	if err != nil || reclaimed == nil {
		t.Fatalf("reclaim = %#v err=%v", reclaimed, err)
	}
	if reclaimed.LeaseToken == claimed.LeaseToken || reclaimed.LeaseGeneration != 2 || reclaimed.AttemptCount != 2 {
		t.Fatalf("reclaimed lease = %#v first=%#v", reclaimed, claimed)
	}
}

func newWorkflowRunnerForTest(t *testing.T, store *Store, concurrency int, handler WorkflowHandler) *WorkflowRunner {
	t.Helper()
	runner, err := NewWorkflowRunner(store, WorkflowRunnerConfig{
		Owner: "test-runner", Concurrency: concurrency, LeaseDuration: time.Second,
		RenewInterval: 100 * time.Millisecond, PollInterval: time.Millisecond,
		AttemptTimeout: time.Second,
	}, handler)
	if err != nil {
		t.Fatal(err)
	}
	return runner
}

func runWorkflowRunnerUntil(t *testing.T, runner *WorkflowRunner, done func() bool) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	finished := make(chan error, 1)
	go func() { finished <- runner.Run(ctx) }()
	for !done() {
		select {
		case err := <-finished:
			cancel()
			t.Fatalf("workflow runner stopped early: %v", err)
		case <-ctx.Done():
			cancel()
			t.Fatal("workflow runner did not reach expected state")
		case <-time.After(5 * time.Millisecond):
		}
	}
	cancel()
	if err := <-finished; err != nil {
		t.Fatalf("workflow runner shutdown: %v", err)
	}
}
