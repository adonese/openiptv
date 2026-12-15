package main

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	defaultWorkflowStorageAttempts  = 6
	defaultWorkflowStorageDelay     = 20 * time.Millisecond
	defaultWorkflowStorageMaxDelay  = 500 * time.Millisecond
	maximumWorkflowRecoveryInterval = 30 * time.Second
)

// WorkflowHandler performs one idempotent attempt. Returning nil marks the
// job successful; a failure is persisted with the queue's retry/backoff rules.
type WorkflowHandler interface {
	JobType() string
	HandleWorkflowJob(context.Context, WorkflowJob) *WorkflowFailure
}

type WorkflowHandlerFunc struct {
	Type   string
	Handle func(context.Context, WorkflowJob) *WorkflowFailure
}

func (h WorkflowHandlerFunc) JobType() string { return h.Type }

func (h WorkflowHandlerFunc) HandleWorkflowJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	return h.Handle(ctx, job)
}

type WorkflowRunnerConfig struct {
	Owner            string
	Sources          []string
	Concurrency      int
	LeaseDuration    time.Duration
	RenewInterval    time.Duration
	RecoveryInterval time.Duration
	PollInterval     time.Duration
	AttemptTimeout   time.Duration
}

type WorkflowRunner struct {
	store        *Store
	config       WorkflowRunnerConfig
	handlers     map[string]WorkflowHandler
	storageRetry workflowStorageRetryPolicy
}

type workflowStorageRetryPolicy struct {
	maxAttempts  int
	initialDelay time.Duration
	maximumDelay time.Duration
}

func NewWorkflowRunner(store *Store, config WorkflowRunnerConfig, handlers ...WorkflowHandler) (*WorkflowRunner, error) {
	if store == nil {
		return nil, errors.New("workflow runner store is required")
	}
	config.Owner = strings.TrimSpace(config.Owner)
	if config.Owner == "" {
		return nil, errors.New("workflow runner owner is required")
	}
	if config.Concurrency <= 0 {
		config.Concurrency = 1
	}
	if config.Concurrency > 32 {
		return nil, errors.New("workflow runner concurrency cannot exceed 32")
	}
	if config.LeaseDuration <= 0 {
		config.LeaseDuration = 2 * time.Minute
	}
	if config.RenewInterval <= 0 {
		config.RenewInterval = config.LeaseDuration / 3
	}
	if config.RenewInterval <= 0 || config.RenewInterval >= config.LeaseDuration {
		return nil, errors.New("workflow renew interval must be positive and shorter than the lease")
	}
	if config.RecoveryInterval <= 0 {
		config.RecoveryInterval = min(config.LeaseDuration/2, maximumWorkflowRecoveryInterval)
	}
	if config.RecoveryInterval <= 0 || config.RecoveryInterval > config.LeaseDuration {
		return nil, errors.New("workflow recovery interval must be positive and no longer than the lease")
	}
	if config.PollInterval <= 0 {
		config.PollInterval = time.Second
	}
	if config.AttemptTimeout <= 0 {
		config.AttemptTimeout = 10 * time.Minute
	}

	registry := make(map[string]WorkflowHandler, len(handlers))
	for _, handler := range handlers {
		if handler == nil {
			return nil, errors.New("workflow handler cannot be nil")
		}
		jobType := strings.TrimSpace(handler.JobType())
		if jobType == "" {
			return nil, errors.New("workflow handler job type is required")
		}
		if _, duplicate := registry[jobType]; duplicate {
			return nil, fmt.Errorf("workflow handler %q is registered more than once", jobType)
		}
		registry[jobType] = handler
	}
	return &WorkflowRunner{
		store: store, config: config, handlers: registry,
		storageRetry: workflowStorageRetryPolicy{
			maxAttempts: defaultWorkflowStorageAttempts, initialDelay: defaultWorkflowStorageDelay,
			maximumDelay: defaultWorkflowStorageMaxDelay,
		},
	}, nil
}

// Run blocks until ctx is canceled or a queue-level error occurs. Handler
// failures belong to individual jobs and never stop unrelated workers.
func (r *WorkflowRunner) Run(ctx context.Context) error {
	if err := r.recoverExpiredLeases(ctx); err != nil {
		return fmt.Errorf("recover workflow leases: %w", err)
	}
	workerCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	errorsFound := make(chan error, r.config.Concurrency+1)
	var workers sync.WaitGroup
	// Lease recovery has one coordinator per runner, independent of worker
	// concurrency. Keeping it out of runWorker avoids both a recovery stampede
	// and recovery starvation while every worker is handling a long-running job.
	workers.Add(1)
	go func() {
		defer workers.Done()
		if err := r.runLeaseRecovery(workerCtx); err != nil && !errors.Is(err, context.Canceled) {
			select {
			case errorsFound <- err:
			default:
			}
			cancel()
		}
	}()
	for index := 0; index < r.config.Concurrency; index++ {
		workers.Add(1)
		go func(index int) {
			defer workers.Done()
			owner := fmt.Sprintf("%s-%d", r.config.Owner, index+1)
			if err := r.runWorker(workerCtx, owner); err != nil && !errors.Is(err, context.Canceled) {
				select {
				case errorsFound <- err:
				default:
				}
				cancel()
			}
		}(index)
	}

	workers.Wait()
	select {
	case err := <-errorsFound:
		return err
	default:
		return nil
	}
}

func (r *WorkflowRunner) runLeaseRecovery(ctx context.Context) error {
	timer := time.NewTimer(r.config.RecoveryInterval)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-timer.C:
			if err := r.recoverExpiredLeases(ctx); err != nil {
				return fmt.Errorf("recover workflow leases: %w", err)
			}
			timer.Reset(r.config.RecoveryInterval)
		}
	}
}

func (r *WorkflowRunner) recoverExpiredLeases(ctx context.Context) error {
	return r.retryTransientStorage(ctx, func() error {
		_, err := r.store.RecoverExpiredWorkflowLeases(ctx, time.Now().UTC())
		return err
	})
}

func (r *WorkflowRunner) runWorker(ctx context.Context, owner string) error {
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		var job *WorkflowJob
		err := r.retryTransientStorage(ctx, func() error {
			var err error
			job, err = r.store.ClaimWorkflowJob(
				ctx, owner, r.config.Sources, r.config.LeaseDuration, time.Now().UTC(),
			)
			return err
		})
		if err != nil {
			return fmt.Errorf("claim workflow job: %w", err)
		}
		if job == nil {
			if err := waitWorkflowPoll(ctx, r.config.PollInterval); err != nil {
				return err
			}
			continue
		}
		if err := r.processClaim(ctx, owner, *job); err != nil {
			return fmt.Errorf("process workflow job %d: %w", job.ID, err)
		}
	}
}

func (r *WorkflowRunner) processClaim(runnerCtx context.Context, owner string, job WorkflowJob) error {
	handler := r.handlers[job.JobType]
	if handler == nil {
		finalizeCtx, cancelFinalize, err := workflowLeaseContext(runnerCtx, job.LeaseExpiresAt)
		if err != nil {
			return err
		}
		defer cancelFinalize()
		_, err = r.failClaim(finalizeCtx, job, owner, WorkflowFailure{
			Category: "UNSUPPORTED_JOB_TYPE",
			Message:  "no handler is registered for this workflow job type",
		})
		return err
	}

	attemptCtx, cancelAttempt := context.WithTimeout(runnerCtx, r.config.AttemptTimeout)
	defer cancelAttempt()
	var leaseExpiresAt atomic.Int64
	if job.LeaseExpiresAt == nil {
		return ErrWorkflowLeaseLost
	}
	leaseExpiresAt.Store(job.LeaseExpiresAt.UTC().Truncate(time.Millisecond).UnixMilli())
	renewCtx, stopRenewal := context.WithCancel(runnerCtx)
	renewalStopped := make(chan struct{})
	renewalError := make(chan error, 1)
	go r.renewClaim(renewCtx, cancelAttempt, owner, job, &leaseExpiresAt, renewalStopped, renewalError)
	failure := safelyHandleWorkflowJob(handler, attemptCtx, job)
	stopRenewal()
	<-renewalStopped
	select {
	case err := <-renewalError:
		if err != nil {
			return fmt.Errorf("renew lease: %w", err)
		}
	default:
	}
	if runnerCtx.Err() != nil {
		// Let the lease expire so another process can safely recover it. Completing
		// against a canceled process context could lose an unfinished effect.
		return runnerCtx.Err()
	}
	if failure == nil && errors.Is(attemptCtx.Err(), context.DeadlineExceeded) {
		failure = &WorkflowFailure{
			Category: "ATTEMPT_TIMEOUT",
			Message:  "workflow handler exceeded its attempt timeout",
		}
	}
	finalizeDeadline := time.UnixMilli(leaseExpiresAt.Load()).UTC()
	if !time.Now().UTC().Before(finalizeDeadline) {
		return ErrWorkflowLeaseLost
	}
	finalizeCtx, cancelFinalize := context.WithDeadline(runnerCtx, finalizeDeadline)
	defer cancelFinalize()
	if failure == nil {
		return r.retryTransientStorage(finalizeCtx, func() error {
			return r.store.CompleteWorkflowJob(
				finalizeCtx, job.ID, owner, job.LeaseToken, time.Now().UTC(),
			)
		})
	}
	_, err := r.failClaim(finalizeCtx, job, owner, *failure)
	return err
}

func workflowLeaseContext(parent context.Context, expiresAt *time.Time) (context.Context, context.CancelFunc, error) {
	if expiresAt == nil || !time.Now().UTC().Before(*expiresAt) {
		return nil, nil, ErrWorkflowLeaseLost
	}
	ctx, cancel := context.WithDeadline(parent, expiresAt.UTC())
	return ctx, cancel, nil
}

func (r *WorkflowRunner) renewClaim(
	ctx context.Context,
	cancelAttempt context.CancelFunc,
	owner string,
	job WorkflowJob,
	leaseExpiresAt *atomic.Int64,
	stopped chan<- struct{},
	renewalError chan<- error,
) {
	defer close(stopped)
	ticker := time.NewTicker(r.config.RenewInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			currentDeadline := time.UnixMilli(leaseExpiresAt.Load()).UTC()
			renewCtx, cancelRenew := context.WithDeadline(ctx, currentDeadline)
			var renewedAt time.Time
			err := r.retryTransientStorage(renewCtx, func() error {
				renewedAt = time.Now().UTC().Truncate(time.Millisecond)
				return r.store.RenewWorkflowLease(
					renewCtx, job.ID, owner, job.LeaseToken, r.config.LeaseDuration, renewedAt,
				)
			})
			cancelRenew()
			if err != nil {
				if ctx.Err() != nil {
					return
				}
				cancelAttempt()
				select {
				case renewalError <- err:
				default:
				}
				return
			}
			leaseExpiresAt.Store(
				renewedAt.Add(r.config.LeaseDuration).UTC().Truncate(time.Millisecond).UnixMilli(),
			)
		}
	}
}

func (r *WorkflowRunner) failClaim(
	ctx context.Context,
	job WorkflowJob,
	owner string,
	failure WorkflowFailure,
) (WorkflowJob, error) {
	var updated WorkflowJob
	err := r.retryTransientStorage(ctx, func() error {
		var err error
		updated, err = r.store.FailWorkflowJob(
			ctx, job.ID, owner, job.LeaseToken, failure, time.Now().UTC(),
		)
		return err
	})
	return updated, err
}

// retryTransientStorage repeats the complete lease-fenced store operation for
// PostgreSQL serialization, deadlock, lock-timeout, and connection failures.
// Callers finalizing or renewing a lease bound retries by lease expiration.
func (r *WorkflowRunner) retryTransientStorage(ctx context.Context, operation func() error) error {
	policy := r.storageRetry
	if policy.maxAttempts <= 0 {
		policy.maxAttempts = defaultWorkflowStorageAttempts
	}
	if policy.initialDelay <= 0 {
		policy.initialDelay = defaultWorkflowStorageDelay
	}
	if policy.maximumDelay < policy.initialDelay {
		policy.maximumDelay = max(defaultWorkflowStorageMaxDelay, policy.initialDelay)
	}
	for attempt := 1; attempt <= policy.maxAttempts; attempt++ {
		if err := ctx.Err(); err != nil {
			return err
		}
		err := operation()
		if err == nil || !isTransientStorageError(err) {
			return err
		}
		if attempt == policy.maxAttempts {
			return fmt.Errorf("transient storage retry exhausted after %d attempts: %w", attempt, err)
		}
		if err := waitWorkflowPoll(ctx, workflowStorageRetryDelay(policy, attempt)); err != nil {
			return err
		}
	}
	return nil
}

func workflowStorageRetryDelay(policy workflowStorageRetryPolicy, failedAttempt int) time.Duration {
	delay := policy.initialDelay
	for index := 1; index < failedAttempt && delay < policy.maximumDelay; index++ {
		if delay > policy.maximumDelay/2 {
			return policy.maximumDelay
		}
		delay *= 2
	}
	return min(delay, policy.maximumDelay)
}

func safelyHandleWorkflowJob(handler WorkflowHandler, ctx context.Context, job WorkflowJob) (failure *WorkflowFailure) {
	defer func() {
		if recover() != nil {
			// Stack traces can contain handler-local data. Keep them out of the
			// durable error ledger and expose only a bounded category/message.
			failure = &WorkflowFailure{Category: "HANDLER_PANIC", Message: "workflow handler panicked"}
		}
	}()
	return handler.HandleWorkflowJob(ctx, job)
}

func waitWorkflowPoll(ctx context.Context, delay time.Duration) error {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}
