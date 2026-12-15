package main

import (
	"context"
	cryptorand "crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"math/rand/v2"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

type WorkflowJobState string

const (
	WorkflowJobPending   WorkflowJobState = "PENDING"
	WorkflowJobLeased    WorkflowJobState = "LEASED"
	WorkflowJobRetryWait WorkflowJobState = "RETRY_WAIT"
	WorkflowJobSucceeded WorkflowJobState = "SUCCEEDED"
	WorkflowJobDead      WorkflowJobState = "DEAD"
)

var (
	ErrWorkflowLeaseLost = errors.New("workflow job lease is no longer owned by this worker")
	workflowSecretKey    = regexp.MustCompile(`(?i)(authorization|bearer|credential|password|passwd|secret|stream[_-]?url|access[_-]?token|api[_-]?key)`)
)

type WorkflowJob struct {
	ID                int64            `json:"id"`
	JobType           string           `json:"job_type"`
	Source            string           `json:"source"`
	DedupKey          string           `json:"dedup_key"`
	InputJSON         json.RawMessage  `json:"-"`
	InputHash         string           `json:"input_hash"`
	AlgorithmVersion  string           `json:"algorithm_version"`
	State             WorkflowJobState `json:"state"`
	LeaseOwner        string           `json:"lease_owner,omitempty"`
	LeaseToken        string           `json:"-"`
	LeaseGeneration   int64            `json:"lease_generation"`
	LeaseExpiresAt    *time.Time       `json:"lease_expires_at,omitempty"`
	RunAfter          time.Time        `json:"run_after"`
	AttemptCount      int              `json:"attempt_count"`
	MaxAttempts       int              `json:"max_attempts"`
	LastErrorCategory string           `json:"last_error_category,omitempty"`
	LastError         string           `json:"last_error,omitempty"`
	CreatedAt         time.Time        `json:"created_at"`
	UpdatedAt         time.Time        `json:"updated_at"`
	CompletedAt       *time.Time       `json:"completed_at,omitempty"`
}

type EnqueueWorkflowJob struct {
	JobType          string
	Source           string
	DedupKey         string
	Input            any
	AlgorithmVersion string
	RunAfter         time.Time
	MaxAttempts      int
}

type WorkflowFailure struct {
	Category   string
	Message    string
	RetryAfter time.Duration
	// Permanent skips the remaining retry budget. Handlers should set it only
	// when the durable input can never become valid (for example, a malformed
	// immutable reference), not for dependency or persistence failures.
	Permanent bool
	// Deferred means the attempt did no upstream work because a local budget
	// or pause was in effect. The job waits RetryAfter (at least one second)
	// and the attempt is not counted against MaxAttempts.
	Deferred bool
}

type workflowJitter func(max time.Duration) time.Duration

func (s *Store) EnqueueWorkflowJob(ctx context.Context, request EnqueueWorkflowJob) (WorkflowJob, bool, error) {
	return enqueueWorkflowJob(ctx, s.db, request, time.Now().UTC())
}

type workflowJobExecutor interface {
	ExecContext(context.Context, string, ...any) (sql.Result, error)
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

// enqueueWorkflowJob accepts either the database or an existing SQL
// transaction. The latter lets domain writes and their durable work item cross
// one commit boundary instead of relying on a best-effort post-commit enqueue.
func enqueueWorkflowJob(
	ctx context.Context,
	executor workflowJobExecutor,
	request EnqueueWorkflowJob,
	now time.Time,
) (WorkflowJob, bool, error) {
	jobType := strings.TrimSpace(request.JobType)
	dedupKey := strings.TrimSpace(request.DedupKey)
	algorithmVersion := strings.TrimSpace(request.AlgorithmVersion)
	if jobType == "" || dedupKey == "" || algorithmVersion == "" {
		return WorkflowJob{}, false, errors.New("job_type, dedup_key, and algorithm_version are required")
	}
	if len([]byte(jobType)) > 64 {
		return WorkflowJob{}, false, errors.New("job_type cannot exceed 64 characters")
	}
	if len([]byte(dedupKey)) > 256 {
		return WorkflowJob{}, false, errors.New("dedup_key cannot exceed 256 characters")
	}
	if len([]byte(algorithmVersion)) > 128 {
		return WorkflowJob{}, false, errors.New("algorithm_version cannot exceed 128 characters")
	}
	source := strings.TrimSpace(request.Source)
	if source == "" {
		source = "local"
	}
	if len([]byte(source)) > 64 {
		return WorkflowJob{}, false, errors.New("source cannot exceed 64 characters")
	}
	input, err := json.Marshal(request.Input)
	if err != nil {
		return WorkflowJob{}, false, fmt.Errorf("marshal workflow input: %w", err)
	}
	if len(input) > 64<<10 {
		return WorkflowJob{}, false, errors.New("workflow input exceeds 64 KiB")
	}
	if err := validateWorkflowInput(input); err != nil {
		return WorkflowJob{}, false, err
	}
	hash := sha256.Sum256(input)
	inputHash := hex.EncodeToString(hash[:])
	now = now.UTC().Truncate(time.Millisecond)
	if now.IsZero() {
		now = time.Now().UTC().Truncate(time.Millisecond)
	}
	runAfter := request.RunAfter.UTC().Truncate(time.Millisecond)
	if request.RunAfter.IsZero() {
		runAfter = now
	}
	maxAttempts := request.MaxAttempts
	if maxAttempts <= 0 {
		maxAttempts = 8
	}
	if maxAttempts > 100 {
		return WorkflowJob{}, false, errors.New("max_attempts cannot exceed 100")
	}

	result, err := executor.ExecContext(ctx, `
		INSERT INTO workflow_jobs(
			job_type, source, dedup_key, input_json, input_hash, algorithm_version,
			state, run_after, max_attempts, created_at, updated_at
		) VALUES(?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?)
		ON CONFLICT(job_type, dedup_key, input_hash, algorithm_version) DO NOTHING
	`, jobType, source, dedupKey, string(input), inputHash, algorithmVersion,
		runAfter.UnixMilli(), maxAttempts, now.UnixMilli(), now.UnixMilli())
	if err != nil {
		return WorkflowJob{}, false, err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return WorkflowJob{}, false, err
	}
	job, err := workflowJobByIdentity(ctx, executor, jobType, dedupKey, inputHash, algorithmVersion)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	return job, inserted == 1, nil
}

func (s *Store) ClaimWorkflowJob(
	ctx context.Context,
	owner string,
	sources []string,
	leaseDuration time.Duration,
	now time.Time,
) (*WorkflowJob, error) {
	if s.claimWorkflowJobForTest != nil {
		return s.claimWorkflowJobForTest(ctx, owner, sources, leaseDuration, now)
	}
	owner = strings.TrimSpace(owner)
	if owner == "" {
		return nil, errors.New("lease owner is required")
	}
	if leaseDuration <= 0 {
		return nil, errors.New("lease duration must be positive")
	}
	now = now.UTC().Truncate(time.Millisecond)
	leaseExpires := now.Add(leaseDuration).UTC().Truncate(time.Millisecond)
	leaseToken, err := newWorkflowLeaseToken()
	if err != nil {
		return nil, fmt.Errorf("create workflow lease token: %w", err)
	}
	cleanSources := make([]string, 0, len(sources))
	for _, source := range sources {
		if source = strings.TrimSpace(source); source != "" {
			cleanSources = append(cleanSources, source)
		}
	}
	query := `
		WITH candidate AS (
			SELECT id FROM workflow_jobs
			WHERE state IN ('PENDING', 'RETRY_WAIT') AND run_after<=?`
	args := []any{now.UnixMilli()}
	if len(cleanSources) > 0 {
		query += ` AND source IN (` + strings.TrimSuffix(strings.Repeat("?,", len(cleanSources)), ",") + `)`
		for _, source := range cleanSources {
			args = append(args, source)
		}
	}
	query += ` ORDER BY run_after, id
			FOR UPDATE SKIP LOCKED
			LIMIT 1
		)
		UPDATE workflow_jobs AS jobs
		SET state='LEASED', lease_owner=?, lease_token=?, lease_generation=jobs.lease_generation+1,
			lease_expires_at=?, attempt_count=jobs.attempt_count+1, updated_at=?
		FROM candidate
		WHERE jobs.id=candidate.id
		RETURNING ` + qualifiedWorkflowJobColumns("jobs")
	args = append(args, owner, leaseToken, leaseExpires.UnixMilli(), now.UnixMilli())
	job, err := scanWorkflowJob(s.db.QueryRowContext(ctx, query, args...))
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &job, nil
}

func qualifiedWorkflowJobColumns(alias string) string {
	columns := strings.Split(workflowJobColumns, ",")
	for index := range columns {
		columns[index] = alias + "." + strings.TrimSpace(columns[index])
	}
	return strings.Join(columns, ", ")
}

func (s *Store) RenewWorkflowLease(
	ctx context.Context,
	jobID int64,
	owner string,
	leaseToken string,
	leaseDuration time.Duration,
	now time.Time,
) error {
	owner = strings.TrimSpace(owner)
	leaseToken = strings.TrimSpace(leaseToken)
	if owner == "" || leaseToken == "" {
		return errors.New("lease owner and token are required")
	}
	if leaseDuration <= 0 {
		return errors.New("lease duration must be positive")
	}
	now = now.UTC().Truncate(time.Millisecond)
	result, err := s.db.ExecContext(ctx, `
		UPDATE workflow_jobs
		SET lease_expires_at=?, updated_at=?
		WHERE id=? AND state='LEASED' AND lease_owner=? AND lease_token=? AND lease_expires_at>?
	`, now.Add(leaseDuration).UnixMilli(), now.UnixMilli(), jobID, owner, leaseToken, now.UnixMilli())
	if err != nil {
		return err
	}
	return requireSingleWorkflowChange(result)
}

func (s *Store) CompleteWorkflowJob(ctx context.Context, jobID int64, owner, leaseToken string, now time.Time) error {
	owner = strings.TrimSpace(owner)
	leaseToken = strings.TrimSpace(leaseToken)
	if owner == "" || leaseToken == "" {
		return errors.New("lease owner and token are required")
	}
	now = now.UTC().Truncate(time.Millisecond)
	result, err := s.db.ExecContext(ctx, `
		UPDATE workflow_jobs
		SET state='SUCCEEDED', lease_owner='', lease_token='', lease_expires_at=NULL,
			completed_at=?, updated_at=?, last_error_category='', last_error=''
		WHERE id=? AND state='LEASED' AND lease_owner=? AND lease_token=? AND lease_expires_at>?
	`, now.UnixMilli(), now.UnixMilli(), jobID, owner, leaseToken, now.UnixMilli())
	if err != nil {
		return err
	}
	return requireSingleWorkflowChange(result)
}

func (s *Store) FailWorkflowJob(
	ctx context.Context,
	jobID int64,
	owner, leaseToken string,
	failure WorkflowFailure,
	now time.Time,
) (WorkflowJob, error) {
	return s.failWorkflowJob(ctx, jobID, owner, leaseToken, failure, now, randomWorkflowJitter)
}

func (s *Store) failWorkflowJob(
	ctx context.Context,
	jobID int64,
	owner, leaseToken string,
	failure WorkflowFailure,
	now time.Time,
	jitter workflowJitter,
) (WorkflowJob, error) {
	owner = strings.TrimSpace(owner)
	leaseToken = strings.TrimSpace(leaseToken)
	if owner == "" || leaseToken == "" {
		return WorkflowJob{}, errors.New("lease owner and token are required")
	}
	now = now.UTC().Truncate(time.Millisecond)
	category := cleanWorkflowError(failure.Category, 64)
	if category == "" {
		category = "UNKNOWN"
	}
	message := cleanWorkflowError(failure.Message, 500)
	var updated WorkflowJob
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		current, err := workflowJobByID(ctx, tx, jobID)
		if err != nil {
			return err
		}
		if current.State != WorkflowJobLeased || current.LeaseOwner != owner || current.LeaseToken != leaseToken ||
			current.LeaseExpiresAt == nil || !current.LeaseExpiresAt.After(now) {
			return ErrWorkflowLeaseLost
		}
		state := WorkflowJobRetryWait
		var completedAt any
		runAfter := now
		refundedAttempts := 0
		switch {
		case failure.Deferred && !failure.Permanent:
			delay := max(failure.RetryAfter, time.Second)
			runAfter = now.Add(delay).UTC().Truncate(time.Millisecond)
			if current.AttemptCount > 0 {
				refundedAttempts = 1
			}
		case failure.Permanent || current.AttemptCount >= current.MaxAttempts:
			state = WorkflowJobDead
			completedAt = now.UnixMilli()
		default:
			delay := failure.RetryAfter
			if delay <= 0 {
				delay = workflowBackoff(current.AttemptCount, jitter)
			}
			runAfter = now.Add(delay).UTC().Truncate(time.Millisecond)
		}
		result, err := tx.ExecContext(ctx, `
			UPDATE workflow_jobs
			SET state=?, lease_owner='', lease_token='', lease_expires_at=NULL, run_after=?,
				attempt_count=attempt_count-?,
				last_error_category=?, last_error=?, updated_at=?, completed_at=?
			WHERE id=? AND state='LEASED' AND lease_owner=? AND lease_token=? AND lease_expires_at>?
		`, state, runAfter.UnixMilli(), refundedAttempts, category, message, now.UnixMilli(), completedAt,
			jobID, owner, leaseToken, now.UnixMilli())
		if err != nil {
			return err
		}
		if err := requireSingleWorkflowChange(result); err != nil {
			return err
		}
		updated, err = workflowJobByID(ctx, tx, jobID)
		return err
	})
	return updated, err
}

func (s *Store) RecoverExpiredWorkflowLeases(ctx context.Context, now time.Time) (int64, error) {
	now = now.UTC().Truncate(time.Millisecond)
	result, err := s.db.ExecContext(ctx, `
		UPDATE workflow_jobs
		SET state=CASE WHEN attempt_count>=max_attempts THEN 'DEAD' ELSE 'RETRY_WAIT' END,
			lease_owner='', lease_token='', lease_expires_at=NULL, run_after=?, updated_at=?,
			last_error_category='LEASE_EXPIRED',
			last_error='worker lease expired before completion',
				completed_at=CASE WHEN attempt_count>=max_attempts THEN CAST(? AS BIGINT) ELSE NULL END
		WHERE state='LEASED' AND lease_expires_at<=?
	`, now.UnixMilli(), now.UnixMilli(), now.UnixMilli(), now.UnixMilli())
	if err != nil {
		return 0, err
	}
	return result.RowsAffected()
}

func (s *Store) RequeueDeadWorkflowJob(ctx context.Context, jobID int64, now time.Time) error {
	now = now.UTC().Truncate(time.Millisecond)
	result, err := s.db.ExecContext(ctx, `
		UPDATE workflow_jobs
		SET state='PENDING', lease_owner='', lease_token='', lease_expires_at=NULL,
			run_after=?, attempt_count=0, last_error_category='', last_error='',
			updated_at=?, completed_at=NULL
		WHERE id=? AND state='DEAD'
	`, now.UnixMilli(), now.UnixMilli(), jobID)
	if err != nil {
		return err
	}
	return requireSingleWorkflowChange(result)
}

func (s *Store) WorkflowJobs(ctx context.Context, state WorkflowJobState, limit int) ([]WorkflowJobSummary, error) {
	limit = max(1, min(limit, 200))
	query := `SELECT ` + workflowJobSummaryColumns + ` FROM workflow_jobs`
	args := make([]any, 0, 2)
	if state != "" {
		if !validWorkflowState(state) {
			return nil, fmt.Errorf("invalid workflow state %q", state)
		}
		query += ` WHERE state=?`
		args = append(args, state)
	}
	query += ` ORDER BY updated_at DESC, id DESC LIMIT ?`
	args = append(args, limit)
	rows, err := s.db.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	jobs := make([]WorkflowJobSummary, 0, limit)
	for rows.Next() {
		job, err := scanWorkflowJobSummary(rows)
		if err != nil {
			return nil, err
		}
		jobs = append(jobs, job)
	}
	return jobs, rows.Err()
}

type WorkflowJobSummary struct {
	ID                int64            `json:"id"`
	JobType           string           `json:"job_type"`
	Source            string           `json:"source"`
	DedupKey          string           `json:"dedup_key"`
	InputHash         string           `json:"input_hash"`
	AlgorithmVersion  string           `json:"algorithm_version"`
	State             WorkflowJobState `json:"state"`
	LeaseOwner        string           `json:"lease_owner,omitempty"`
	LeaseGeneration   int64            `json:"lease_generation"`
	LeaseExpiresAt    *time.Time       `json:"lease_expires_at,omitempty"`
	RunAfter          time.Time        `json:"run_after"`
	AttemptCount      int              `json:"attempt_count"`
	MaxAttempts       int              `json:"max_attempts"`
	LastErrorCategory string           `json:"last_error_category,omitempty"`
	LastError         string           `json:"last_error,omitempty"`
	CreatedAt         time.Time        `json:"created_at"`
	UpdatedAt         time.Time        `json:"updated_at"`
	CompletedAt       *time.Time       `json:"completed_at,omitempty"`
}

func (s *Store) WorkflowCounts(ctx context.Context) (map[string]int64, error) {
	counts := map[string]int64{
		string(WorkflowJobPending):   0,
		string(WorkflowJobLeased):    0,
		string(WorkflowJobRetryWait): 0,
		string(WorkflowJobSucceeded): 0,
		string(WorkflowJobDead):      0,
	}
	rows, err := s.db.QueryContext(ctx, `SELECT state, COUNT(*) FROM workflow_jobs GROUP BY state`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var state string
		var count int64
		if err := rows.Scan(&state, &count); err != nil {
			return nil, err
		}
		counts[state] = count
	}
	return counts, rows.Err()
}

const workflowJobColumns = `
	id, job_type, source, dedup_key, input_json, input_hash, algorithm_version,
	state, lease_owner, lease_token, lease_generation, lease_expires_at, run_after, attempt_count, max_attempts,
	last_error_category, last_error, created_at, updated_at, completed_at
`

const workflowJobSummaryColumns = `
	id, job_type, source, dedup_key, input_hash, algorithm_version,
	state, lease_owner, lease_generation, lease_expires_at, run_after, attempt_count, max_attempts,
	last_error_category, last_error, created_at, updated_at, completed_at
`

type workflowScanner interface {
	Scan(...any) error
}

func scanWorkflowJob(scanner workflowScanner) (WorkflowJob, error) {
	var job WorkflowJob
	var input string
	var leaseExpiresAt, completedAt sql.NullInt64
	var runAfter, createdAt, updatedAt int64
	err := scanner.Scan(
		&job.ID, &job.JobType, &job.Source, &job.DedupKey, &input, &job.InputHash,
		&job.AlgorithmVersion, &job.State, &job.LeaseOwner, &job.LeaseToken, &job.LeaseGeneration, &leaseExpiresAt,
		&runAfter, &job.AttemptCount, &job.MaxAttempts, &job.LastErrorCategory,
		&job.LastError, &createdAt, &updatedAt, &completedAt,
	)
	if err != nil {
		return WorkflowJob{}, err
	}
	job.InputJSON = json.RawMessage(input)
	job.RunAfter = time.UnixMilli(runAfter).UTC()
	job.CreatedAt = time.UnixMilli(createdAt).UTC()
	job.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	if leaseExpiresAt.Valid {
		value := time.UnixMilli(leaseExpiresAt.Int64).UTC()
		job.LeaseExpiresAt = &value
	}
	if completedAt.Valid {
		value := time.UnixMilli(completedAt.Int64).UTC()
		job.CompletedAt = &value
	}
	return job, nil
}

func scanWorkflowJobSummary(scanner workflowScanner) (WorkflowJobSummary, error) {
	var job WorkflowJobSummary
	var leaseExpiresAt, completedAt sql.NullInt64
	var runAfter, createdAt, updatedAt int64
	err := scanner.Scan(
		&job.ID, &job.JobType, &job.Source, &job.DedupKey, &job.InputHash,
		&job.AlgorithmVersion, &job.State, &job.LeaseOwner, &job.LeaseGeneration, &leaseExpiresAt,
		&runAfter, &job.AttemptCount, &job.MaxAttempts, &job.LastErrorCategory,
		&job.LastError, &createdAt, &updatedAt, &completedAt,
	)
	if err != nil {
		return WorkflowJobSummary{}, err
	}
	job.RunAfter = time.UnixMilli(runAfter).UTC()
	job.CreatedAt = time.UnixMilli(createdAt).UTC()
	job.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	if leaseExpiresAt.Valid {
		value := time.UnixMilli(leaseExpiresAt.Int64).UTC()
		job.LeaseExpiresAt = &value
	}
	if completedAt.Valid {
		value := time.UnixMilli(completedAt.Int64).UTC()
		job.CompletedAt = &value
	}
	return job, nil
}

func (s *Store) workflowJobByIdentity(ctx context.Context, jobType, dedupKey, inputHash, algorithmVersion string) (WorkflowJob, error) {
	return workflowJobByIdentity(ctx, s.db, jobType, dedupKey, inputHash, algorithmVersion)
}

func workflowJobByIdentity(
	ctx context.Context,
	queryer interface {
		QueryRowContext(context.Context, string, ...any) *sql.Row
	},
	jobType, dedupKey, inputHash, algorithmVersion string,
) (WorkflowJob, error) {
	return scanWorkflowJob(queryer.QueryRowContext(ctx, `
		SELECT `+workflowJobColumns+`
		FROM workflow_jobs
		WHERE job_type=? AND dedup_key=? AND input_hash=? AND algorithm_version=?
	`, jobType, dedupKey, inputHash, algorithmVersion))
}

func workflowJobByID(ctx context.Context, queryer interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, jobID int64) (WorkflowJob, error) {
	return scanWorkflowJob(queryer.QueryRowContext(ctx, `
		SELECT `+workflowJobColumns+` FROM workflow_jobs WHERE id=?
	`, jobID))
}

func requireSingleWorkflowChange(result sql.Result) error {
	changed, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if changed != 1 {
		return ErrWorkflowLeaseLost
	}
	return nil
}

func workflowBackoff(attempt int, jitter workflowJitter) time.Duration {
	base := 5 * time.Second
	exponent := min(max(attempt-1, 0), 10)
	delay := time.Duration(float64(base) * math.Pow(2, float64(exponent)))
	if delay > time.Hour {
		delay = time.Hour
	}
	return delay + jitter(delay/4)
}

func randomWorkflowJitter(maximum time.Duration) time.Duration {
	if maximum <= 0 {
		return 0
	}
	return time.Duration(rand.Int64N(int64(maximum) + 1))
}

func newWorkflowLeaseToken() (string, error) {
	var raw [16]byte
	if _, err := cryptorand.Read(raw[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(raw[:]), nil
}

func cleanWorkflowError(value string, limit int) string {
	value = strings.TrimSpace(redactURL(value))
	if len([]byte(value)) > limit {
		value = string([]byte(value)[:limit])
		for !utf8.ValidString(value) {
			value = value[:len(value)-1]
		}
	}
	return value
}

func validateWorkflowInput(input []byte) error {
	var value any
	if err := json.Unmarshal(input, &value); err != nil {
		return fmt.Errorf("workflow input must be valid JSON: %w", err)
	}
	return inspectWorkflowInput(value)
}

func inspectWorkflowInput(value any) error {
	switch typed := value.(type) {
	case map[string]any:
		for key, child := range typed {
			if workflowSecretKey.MatchString(key) {
				return fmt.Errorf("workflow input field %q is not allowed", key)
			}
			if err := inspectWorkflowInput(child); err != nil {
				return err
			}
		}
	case []any:
		for _, child := range typed {
			if err := inspectWorkflowInput(child); err != nil {
				return err
			}
		}
	case string:
		trimmed := strings.TrimSpace(typed)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "bearer ") {
			return errors.New("workflow input contains a bearer credential")
		}
		if redactURL(trimmed) != trimmed {
			return errors.New("workflow input contains a credential-bearing URL")
		}
	}
	return nil
}

func validWorkflowState(state WorkflowJobState) bool {
	switch state {
	case WorkflowJobPending, WorkflowJobLeased, WorkflowJobRetryWait, WorkflowJobSucceeded, WorkflowJobDead:
		return true
	default:
		return false
	}
}
