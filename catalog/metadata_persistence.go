package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	MetadataEnrichmentWorkflowJobType = "metadata_enrichment"
	maximumMetadataFactsPerWrite      = 1000
	maximumMetadataFactJSONBytes      = 64 << 10
	maximumMetadataWriteJSONBytes     = 2 << 20
	defaultMetadataEnrichmentBatch    = 25
	maximumMetadataEnrichmentBatch    = 100
	maximumMetadataExternalIDs        = 16
	maximumMetadataFieldsPerRequest   = 32
	maximumMetadataFutureSkew         = 5 * time.Minute
	maximumMetadataSourceConcurrency  = 32
	maximumMetadataRetryAfter         = 7 * 24 * time.Hour
)

var (
	ErrInvalidMetadataPersistence = errors.New("invalid persisted metadata")
	ErrMalformedMetadataResponse  = errors.New("metadata source returned a malformed response")
	errInvalidEnrichmentRequest   = errors.New("invalid enrichment request")
	errMetadataMinuteBudget       = errors.New("metadata source minute budget exhausted")
	errMetadataDailyBudget        = errors.New("metadata source daily budget exhausted")
	metadataOpaqueIdentifier      = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:~-]*$`)
)

type storedMetadataFact struct {
	MetadataFact
	valueHash string
}

type storedMetadataOverride struct {
	MetadataOverride
	valueHash string
}

type MetadataSourceStatus struct {
	Source                string     `json:"source"`
	RequestsReserved      int64      `json:"requests_reserved"`
	RequestsSucceeded     int64      `json:"requests_succeeded"`
	RequestsFailed        int64      `json:"requests_failed"`
	BudgetDenials         int64      `json:"budget_denials"`
	UpstreamRateLimits    int64      `json:"upstream_rate_limits"`
	CurrentMinuteRequests int64      `json:"current_minute_requests"`
	CurrentDayRequests    int64      `json:"current_day_requests"`
	LastRequestAt         *time.Time `json:"last_request_at,omitempty"`
	LastSuccessAt         *time.Time `json:"last_success_at,omitempty"`
	LastFailureAt         *time.Time `json:"last_failure_at,omitempty"`
	LastFailureCategory   string     `json:"last_failure_category,omitempty"`
}

func (s *Store) UpsertMetadataFacts(ctx context.Context, facts []MetadataFact) (int64, error) {
	if len(facts) == 0 {
		return 0, nil
	}
	if len(facts) > maximumMetadataFactsPerWrite {
		return 0, invalidMetadataPersistencef(
			"metadata fact batch cannot exceed %d entries", maximumMetadataFactsPerWrite,
		)
	}
	receivedAt := time.Now().UTC().Truncate(time.Millisecond)
	prepared := make(map[string]storedMetadataFact, len(facts))
	totalJSONBytes := 0
	for index, fact := range facts {
		normalized, err := normalizeMetadataFactForStorage(fact, receivedAt)
		if err != nil {
			return 0, fmt.Errorf("metadata facts[%d]: %w", index, err)
		}
		totalJSONBytes += len(normalized.ValueJSON)
		if totalJSONBytes > maximumMetadataWriteJSONBytes {
			return 0, invalidMetadataPersistencef(
				"metadata fact batch JSON cannot exceed %d bytes", maximumMetadataWriteJSONBytes,
			)
		}
		key := metadataFactIdentity(normalized.MetadataFact)
		if current, found := prepared[key]; !found || storedMetadataFactWins(normalized, current) {
			prepared[key] = normalized
		}
	}
	ordered := make([]storedMetadataFact, 0, len(prepared))
	for _, fact := range prepared {
		ordered = append(ordered, fact)
	}
	sort.Slice(ordered, func(i, j int) bool {
		return metadataFactIdentity(ordered[i].MetadataFact) < metadataFactIdentity(ordered[j].MetadataFact)
	})

	var changed int64
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		for _, fact := range ordered {
			var expiresAt any
			if fact.ExpiresAt != nil {
				expiresAt = fact.ExpiresAt.UnixMilli()
			}
			result, err := tx.ExecContext(ctx, `
				INSERT INTO metadata_facts(
					work_id, field, value_json, value_hash, source, source_record_id,
					source_version, confidence, observed_at, expires_at, attribution, received_at
				) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT(work_id, field, source, source_record_id) DO UPDATE SET
					value_json=excluded.value_json,
					value_hash=excluded.value_hash,
					source_version=excluded.source_version,
					confidence=excluded.confidence,
					observed_at=excluded.observed_at,
					expires_at=excluded.expires_at,
					attribution=excluded.attribution,
					received_at=excluded.received_at
				WHERE excluded.observed_at > metadata_facts.observed_at
					OR (excluded.observed_at = metadata_facts.observed_at AND (
						excluded.source_version > metadata_facts.source_version
						OR (excluded.source_version = metadata_facts.source_version
							AND excluded.value_hash > metadata_facts.value_hash)
					))
			`, fact.WorkID, fact.Field, string(fact.ValueJSON), fact.valueHash, fact.Source,
				fact.SourceRecordID, fact.SourceVersion, fact.Confidence, fact.ObservedAt.UnixMilli(),
				expiresAt, fact.Attribution, receivedAt.UnixMilli())
			if err != nil {
				return err
			}
			rows, err := result.RowsAffected()
			if err != nil {
				return err
			}
			changed += rows
		}
		// Facts arrive in bulk from enrichment, thousands an hour while a
		// catalog is first enriched. They reach recommendations at the next
		// daily build (each build reads works changed since the catalog index),
		// rather than rebuilding every profile every half hour meanwhile. An
		// operator's override still refreshes profiles promptly.
		if changed > 0 {
			if err := promoteMetadataCanonicalFactsTx(ctx, tx, ordered, receivedAt); err != nil {
				return err
			}
		}
		return nil
	})
	if err == nil && changed > 0 {
		workIDs := make([]string, 0, len(facts))
		for _, fact := range facts {
			workIDs = append(workIDs, strings.TrimSpace(fact.WorkID))
		}
		s.noteRecommendationCatalogChange(workIDs, nil)
		s.noteMetadataGenreFacts(facts)
	}
	return changed, err
}

// TMDB facts with conservative match confidence can strengthen the canonical
// identity used by later catalog offers. Provider-owned media remains
// untouched, and populated canonical fields are never overwritten.
func promoteMetadataCanonicalFactsTx(
	ctx context.Context,
	tx *sql.Tx,
	facts []storedMetadataFact,
	now time.Time,
) error {
	for _, stored := range facts {
		fact := stored.MetadataFact
		if fact.Source != tmdbMetadataSourceName || fact.Confidence < 0.90 ||
			!validTMDBID.MatchString(fact.SourceRecordID) {
			continue
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO content_work_external_identities(work_id, source, external_id)
			SELECT ?, 'tmdb', ?
			WHERE NOT EXISTS (
				SELECT 1 FROM content_work_external_identities
				WHERE source='tmdb' AND external_id=? AND work_id<>?
			)
			ON CONFLICT(work_id, source, external_id) DO NOTHING
		`, fact.WorkID, fact.SourceRecordID, fact.SourceRecordID, fact.WorkID); err != nil {
			return err
		}
		switch fact.Field {
		case MetadataAliases:
			aliases, err := decodeRecommendationMetadataStrings(fact.ValueJSON)
			if err != nil {
				return err
			}
			for _, alias := range boundedStrings(aliases, maximumCanonicalAliases) {
				alias = strings.TrimSpace(alias)
				normalized := normalizeCanonicalTitle(alias)
				if normalized == "" || len(alias) > 512 || len(normalized) > 512 {
					continue
				}
				if _, err := tx.ExecContext(ctx, `
					INSERT INTO content_work_aliases(work_id, alias, normalized_alias)
					VALUES(?, ?, ?)
					ON CONFLICT(work_id, normalized_alias) DO NOTHING
				`, fact.WorkID, alias, normalized); err != nil {
					return err
				}
			}
		case MetadataYear:
			var year int
			if err := json.Unmarshal(fact.ValueJSON, &year); err != nil {
				return err
			}
			if _, err := tx.ExecContext(ctx, `
				UPDATE content_works SET identity_year=?, match_algorithm_version=?, updated_at=?
				WHERE work_id=? AND identity_year=0
			`, year, canonicalMatchAlgorithmVersion, now.UnixMilli(), fact.WorkID); err != nil {
				return err
			}
		case MetadataRuntimeMS:
			var runtimeMS int64
			if err := json.Unmarshal(fact.ValueJSON, &runtimeMS); err != nil {
				return err
			}
			if _, err := tx.ExecContext(ctx, `
				UPDATE content_works SET runtime_ms=?, match_algorithm_version=?, updated_at=?
				WHERE work_id=? AND runtime_ms=0
			`, runtimeMS, canonicalMatchAlgorithmVersion, now.UnixMilli(), fact.WorkID); err != nil {
				return err
			}
		case MetadataLanguage:
			var language string
			if err := json.Unmarshal(fact.ValueJSON, &language); err != nil {
				return err
			}
			language = normalizeCanonicalLanguage(language)
			if language != "" {
				if _, err := tx.ExecContext(ctx, `
					UPDATE content_works SET language=?, match_algorithm_version=?, updated_at=?
					WHERE work_id=? AND language=''
				`, language, canonicalMatchAlgorithmVersion, now.UnixMilli(), fact.WorkID); err != nil {
					return err
				}
			}
		}
	}
	return nil
}

func markAllRecommendationProfilesDirtyTx(ctx context.Context, tx *sql.Tx, changedAt time.Time) error {
	changedAt = changedAt.UTC().Truncate(time.Millisecond)
	if changedAt.IsZero() {
		changedAt = time.Now().UTC().Truncate(time.Millisecond)
	}
	_, err := tx.ExecContext(ctx, `
		UPDATE recommendation_profile_pipeline_state
		SET dirty_revision=dirty_revision+1,
			dirty_at=CASE WHEN dirty_at>? THEN dirty_at ELSE ? END,
			updated_at=CASE WHEN updated_at>? THEN updated_at ELSE ? END
		WHERE profile_id IN (SELECT id FROM profiles)
	`, changedAt.UnixMilli(), changedAt.UnixMilli(), changedAt.UnixMilli(), changedAt.UnixMilli())
	return err
}

func (s *Store) MetadataFactsForWork(
	ctx context.Context,
	workID string,
	includeExpired bool,
	now time.Time,
) ([]MetadataFact, error) {
	workID = strings.TrimSpace(workID)
	if err := validateMetadataOpaqueID("work_id", workID, 128, true); err != nil {
		return nil, err
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	query := `
		SELECT work_id, field, value_json, source, source_record_id, source_version,
			confidence, observed_at, expires_at, attribution
		FROM metadata_facts
		WHERE work_id=?`
	args := []any{workID}
	if !includeExpired {
		query += ` AND (expires_at IS NULL OR expires_at>?)`
		args = append(args, now.UTC().Truncate(time.Millisecond).UnixMilli())
	}
	query += ` ORDER BY field, source, source_record_id`
	rows, err := s.db.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make([]MetadataFact, 0)
	for rows.Next() {
		var fact MetadataFact
		var valueJSON string
		var observedAt int64
		var expiresAt sql.NullInt64
		if err := rows.Scan(
			&fact.WorkID, &fact.Field, &valueJSON, &fact.Source, &fact.SourceRecordID,
			&fact.SourceVersion, &fact.Confidence, &observedAt, &expiresAt, &fact.Attribution,
		); err != nil {
			return nil, err
		}
		fact.ValueJSON = json.RawMessage(valueJSON)
		fact.ObservedAt = time.UnixMilli(observedAt).UTC()
		if expiresAt.Valid {
			value := time.UnixMilli(expiresAt.Int64).UTC()
			fact.ExpiresAt = &value
		}
		result = append(result, fact)
	}
	return result, rows.Err()
}

func (s *Store) PutMetadataOverride(ctx context.Context, override MetadataOverride) (bool, error) {
	now := time.Now().UTC().Truncate(time.Millisecond)
	prepared, err := normalizeMetadataOverrideForStorage(override, now)
	if err != nil {
		return false, err
	}
	changed := false
	err = withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		result, err := tx.ExecContext(ctx, `
			INSERT INTO metadata_overrides(
				work_id, field, value_json, value_hash, updated_at, updated_by, revision
			) VALUES(?, ?, ?, ?, ?, ?, 1)
			ON CONFLICT(work_id, field) DO UPDATE SET
				value_json=excluded.value_json,
				value_hash=excluded.value_hash,
				updated_at=excluded.updated_at,
				updated_by=excluded.updated_by,
				revision=metadata_overrides.revision+1
			WHERE excluded.updated_at > metadata_overrides.updated_at
				OR (excluded.updated_at = metadata_overrides.updated_at AND (
					excluded.updated_by > metadata_overrides.updated_by
					OR (excluded.updated_by = metadata_overrides.updated_by
						AND excluded.value_hash > metadata_overrides.value_hash)
				))
		`, prepared.WorkID, prepared.Field, string(prepared.ValueJSON), prepared.valueHash,
			prepared.UpdatedAt.UnixMilli(), prepared.UpdatedBy)
		if err != nil {
			return err
		}
		rows, err := result.RowsAffected()
		if err != nil {
			return err
		}
		changed = rows > 0
		if changed {
			err = markAllRecommendationProfilesDirtyTx(ctx, tx, prepared.UpdatedAt)
		}
		return err
	})
	if err == nil && changed {
		s.noteRecommendationCatalogChange([]string{prepared.WorkID}, nil)
	}
	return changed, err
}

func (s *Store) DeleteMetadataOverride(ctx context.Context, workID string, field MetadataField) (bool, error) {
	workID = strings.TrimSpace(workID)
	field = MetadataField(strings.ToLower(strings.TrimSpace(string(field))))
	if err := validateMetadataOpaqueID("work_id", workID, 128, true); err != nil {
		return false, err
	}
	if !validMetadataField(field) {
		return false, invalidMetadataPersistencef("invalid metadata field")
	}
	changed := false
	now := time.Now().UTC().Truncate(time.Millisecond)
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		result, err := tx.ExecContext(ctx, `DELETE FROM metadata_overrides WHERE work_id=? AND field=?`, workID, field)
		if err != nil {
			return err
		}
		rows, err := result.RowsAffected()
		if err != nil {
			return err
		}
		changed = rows > 0
		if changed {
			err = markAllRecommendationProfilesDirtyTx(ctx, tx, now)
		}
		return err
	})
	if err == nil && changed {
		s.noteRecommendationCatalogChange([]string{workID}, nil)
	}
	return changed, err
}

func (s *Store) MetadataOverridesForWork(ctx context.Context, workID string) ([]MetadataOverride, error) {
	workID = strings.TrimSpace(workID)
	if err := validateMetadataOpaqueID("work_id", workID, 128, true); err != nil {
		return nil, err
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT work_id, field, value_json, updated_at, updated_by
		FROM metadata_overrides
		WHERE work_id=?
		ORDER BY field
	`, workID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make([]MetadataOverride, 0)
	for rows.Next() {
		var override MetadataOverride
		var valueJSON string
		var updatedAt int64
		if err := rows.Scan(
			&override.WorkID, &override.Field, &valueJSON, &updatedAt, &override.UpdatedBy,
		); err != nil {
			return nil, err
		}
		override.ValueJSON = json.RawMessage(valueJSON)
		override.UpdatedAt = time.UnixMilli(updatedAt).UTC()
		result = append(result, override)
	}
	return result, rows.Err()
}

func (s *Store) ResolveStoredMetadata(
	ctx context.Context,
	workID string,
	now time.Time,
	policy MetadataResolutionPolicy,
) (map[MetadataField]ResolvedMetadataValue, error) {
	if now.IsZero() {
		now = time.Now().UTC()
	}
	facts, err := s.MetadataFactsForWork(ctx, workID, false, now)
	if err != nil {
		return nil, err
	}
	overrides, err := s.MetadataOverridesForWork(ctx, workID)
	if err != nil {
		return nil, err
	}
	return ResolveMetadataFacts(strings.TrimSpace(workID), facts, overrides, now, policy)
}

func (s *Store) MetadataPersistenceCounts(ctx context.Context, now time.Time) (map[string]int64, error) {
	if now.IsZero() {
		now = time.Now().UTC()
	}
	now = now.UTC().Truncate(time.Millisecond)
	minuteStart := now.Truncate(time.Minute)
	dayStart := utcDayStart(now)
	counts := map[string]int64{
		"facts":                   0,
		"active_facts":            0,
		"expired_facts":           0,
		"fact_works":              0,
		"overrides":               0,
		"sources":                 0,
		"requests_current_minute": 0,
		"requests_current_day":    0,
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT 'facts', COUNT(*) FROM metadata_facts
		UNION ALL SELECT 'active_facts', COUNT(*) FROM metadata_facts
			WHERE expires_at IS NULL OR expires_at>?
		UNION ALL SELECT 'expired_facts', COUNT(*) FROM metadata_facts
			WHERE expires_at IS NOT NULL AND expires_at<=?
		UNION ALL SELECT 'fact_works', COUNT(DISTINCT work_id) FROM metadata_facts
		UNION ALL SELECT 'overrides', COUNT(*) FROM metadata_overrides
		UNION ALL SELECT 'sources', COUNT(*) FROM metadata_source_stats
		UNION ALL SELECT 'requests_current_minute', COALESCE(SUM(request_count), 0)
			FROM metadata_source_request_windows WHERE window_kind='MINUTE' AND window_start=?
		UNION ALL SELECT 'requests_current_day', COALESCE(SUM(request_count), 0)
			FROM metadata_source_request_windows WHERE window_kind='DAY' AND window_start=?
	`, now.UnixMilli(), now.UnixMilli(), minuteStart.UnixMilli(), dayStart.UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var name string
		var count int64
		if err := rows.Scan(&name, &count); err != nil {
			return nil, err
		}
		counts[name] = count
	}
	return counts, rows.Err()
}

func (s *Store) MetadataSourceStatuses(ctx context.Context, now time.Time) ([]MetadataSourceStatus, error) {
	if now.IsZero() {
		now = time.Now().UTC()
	}
	now = now.UTC().Truncate(time.Millisecond)
	rows, err := s.db.QueryContext(ctx, `
		SELECT stats.source, stats.requests_reserved, stats.requests_succeeded,
			stats.requests_failed, stats.budget_denials, stats.upstream_rate_limits,
			COALESCE(minute.request_count, 0), COALESCE(day.request_count, 0),
			stats.last_request_at, stats.last_success_at, stats.last_failure_at,
			stats.last_failure_category
		FROM metadata_source_stats stats
		LEFT JOIN metadata_source_request_windows minute
			ON minute.source=stats.source AND minute.window_kind='MINUTE' AND minute.window_start=?
		LEFT JOIN metadata_source_request_windows day
			ON day.source=stats.source AND day.window_kind='DAY' AND day.window_start=?
		ORDER BY stats.source
	`, now.Truncate(time.Minute).UnixMilli(), utcDayStart(now).UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make([]MetadataSourceStatus, 0)
	for rows.Next() {
		var status MetadataSourceStatus
		var lastRequest, lastSuccess, lastFailure sql.NullInt64
		if err := rows.Scan(
			&status.Source, &status.RequestsReserved, &status.RequestsSucceeded,
			&status.RequestsFailed, &status.BudgetDenials, &status.UpstreamRateLimits,
			&status.CurrentMinuteRequests, &status.CurrentDayRequests,
			&lastRequest, &lastSuccess, &lastFailure, &status.LastFailureCategory,
		); err != nil {
			return nil, err
		}
		status.LastRequestAt = nullableMetadataTime(lastRequest)
		status.LastSuccessAt = nullableMetadataTime(lastSuccess)
		status.LastFailureAt = nullableMetadataTime(lastFailure)
		result = append(result, status)
	}
	return result, rows.Err()
}

type MetadataSourceHTTPError struct {
	StatusCode int
	RetryAfter time.Duration
	Cause      error
}

func (e *MetadataSourceHTTPError) Error() string {
	if e == nil {
		return "metadata source HTTP error"
	}
	return fmt.Sprintf("metadata source returned HTTP %d", e.StatusCode)
}

func (e *MetadataSourceHTTPError) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Cause
}

func ParseMetadataRetryAfter(value string, now time.Time) time.Duration {
	value = strings.TrimSpace(value)
	if value == "" {
		return 0
	}
	if seconds, err := strconv.ParseInt(value, 10, 64); err == nil {
		if seconds <= 0 {
			return 0
		}
		if seconds > int64(maximumMetadataRetryAfter/time.Second) {
			return maximumMetadataRetryAfter
		}
		return min(time.Duration(seconds)*time.Second, maximumMetadataRetryAfter)
	}
	when, err := http.ParseTime(value)
	if err != nil {
		return 0
	}
	delay := when.Sub(now)
	if delay <= 0 {
		return 0
	}
	return min(delay, maximumMetadataRetryAfter)
}

type MetadataEnrichmentWorkflowConfig struct {
	MaximumBatchSize int
	Now              func() time.Time
}

type MetadataEnrichmentWorkflowHandler struct {
	store        *Store
	registry     *MetadataAdapterRegistry
	maximumBatch int
	now          func() time.Time
	semaphores   map[string]chan struct{}
}

func NewMetadataEnrichmentWorkflowHandler(
	store *Store,
	registry *MetadataAdapterRegistry,
	config MetadataEnrichmentWorkflowConfig,
) (*MetadataEnrichmentWorkflowHandler, error) {
	if store == nil {
		return nil, errors.New("metadata enrichment store is required")
	}
	if registry == nil {
		return nil, errors.New("metadata adapter registry is required")
	}
	maximumBatch := config.MaximumBatchSize
	if maximumBatch <= 0 {
		maximumBatch = defaultMetadataEnrichmentBatch
	}
	if maximumBatch > maximumMetadataEnrichmentBatch {
		return nil, fmt.Errorf("metadata enrichment batch cannot exceed %d", maximumMetadataEnrichmentBatch)
	}
	now := config.Now
	if now == nil {
		now = time.Now
	}
	semaphores := make(map[string]chan struct{})
	for _, descriptor := range registry.Sources() {
		source := strings.ToLower(strings.TrimSpace(descriptor.Name))
		if err := validateMetadataOpaqueID("source", source, 64, true); err != nil {
			return nil, err
		}
		if descriptor.MaximumConcurrency > maximumMetadataSourceConcurrency {
			return nil, fmt.Errorf(
				"metadata source %q concurrency cannot exceed %d", source, maximumMetadataSourceConcurrency,
			)
		}
		if descriptor.FactTTL < 0 {
			return nil, fmt.Errorf("metadata source %q fact TTL cannot be negative", source)
		}
		if err := validateMetadataText("attribution", strings.TrimSpace(descriptor.Attribution), 512, false); err != nil {
			return nil, fmt.Errorf("metadata source %q: %w", source, err)
		}
		semaphores[source] = make(chan struct{}, descriptor.MaximumConcurrency)
	}
	return &MetadataEnrichmentWorkflowHandler{
		store: store, registry: registry, maximumBatch: maximumBatch, now: now,
		semaphores: semaphores,
	}, nil
}

func (h *MetadataEnrichmentWorkflowHandler) JobType() string {
	return MetadataEnrichmentWorkflowJobType
}

func (h *MetadataEnrichmentWorkflowHandler) Enqueue(
	ctx context.Context,
	source string,
	requests []EnrichmentRequest,
	runAfter time.Time,
) (WorkflowJob, bool, error) {
	return h.enqueueWithExecutor(ctx, h.store.db, source, requests, runAfter)
}

func (h *MetadataEnrichmentWorkflowHandler) enqueueWithExecutor(
	ctx context.Context,
	executor workflowJobExecutor,
	source string,
	requests []EnrichmentRequest,
	runAfter time.Time,
) (WorkflowJob, bool, error) {
	_, descriptor, source, err := h.sourceAdapter(source)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	input, normalizedRequests, err := normalizeMetadataEnrichmentRequests(requests, h.maximumBatch)
	if err != nil {
		return WorkflowJob{}, false, fmt.Errorf("%w: %w", errInvalidEnrichmentRequest, err)
	}
	now := h.now().UTC()
	refreshInterval := descriptor.FactTTL
	if refreshInterval <= 0 {
		refreshInterval = 24 * time.Hour
	}
	input.RefreshEpochMS = now.Truncate(refreshInterval).UnixMilli()
	payload, err := json.Marshal(input)
	if err != nil {
		return WorkflowJob{}, false, err
	}
	workIDs := make([]string, 0, len(normalizedRequests))
	for _, request := range normalizedRequests {
		workIDs = append(workIDs, request.WorkID)
	}
	return enqueueWorkflowJob(ctx, executor, EnqueueWorkflowJob{
		JobType:          MetadataEnrichmentWorkflowJobType,
		Source:           source,
		DedupKey:         metadataEnrichmentDedupKey(source, workIDs),
		Input:            json.RawMessage(payload),
		AlgorithmVersion: strings.TrimSpace(descriptor.AlgorithmVersion),
		RunAfter:         runAfter,
		MaxAttempts:      8,
	}, now)
}

// metadataEnrichmentDedupKey names the enrichment of a batch of works by one
// source; the genre model looks TMDB's up to know TMDB had its chance.
func metadataEnrichmentDedupKey(source string, workIDs []string) string {
	identityHash := sha256.Sum256([]byte(strings.Join(workIDs, "\x00")))
	return source + ":" + hex.EncodeToString(identityHash[:16])
}

func (h *MetadataEnrichmentWorkflowHandler) HandleWorkflowJob(
	ctx context.Context,
	job WorkflowJob,
) *WorkflowFailure {
	if job.JobType != MetadataEnrichmentWorkflowJobType {
		return metadataWorkflowFailure("INVALID_JOB_TYPE", "metadata handler received an invalid job type", 0)
	}
	adapter, descriptor, source, err := h.sourceAdapter(job.Source)
	if err != nil {
		return metadataWorkflowFailure("UNREGISTERED_SOURCE", "metadata source is not registered", 0)
	}
	if strings.TrimSpace(job.AlgorithmVersion) != strings.TrimSpace(descriptor.AlgorithmVersion) {
		return metadataWorkflowFailure("ALGORITHM_MISMATCH", "metadata source algorithm version changed", 0)
	}
	input, err := decodeMetadataEnrichmentJobInput(job.InputJSON)
	if err != nil {
		return metadataWorkflowFailure("MALFORMED_JOB_INPUT", "metadata enrichment job input is invalid", 0)
	}
	_, requests, err := normalizeMetadataEnrichmentRequests(input.enrichmentRequests(), h.maximumBatch)
	if err != nil {
		return metadataWorkflowFailure("MALFORMED_JOB_INPUT", "metadata enrichment job input is invalid", 0)
	}

	semaphore := h.semaphores[source]
	select {
	case semaphore <- struct{}{}:
		defer func() { <-semaphore }()
	case <-ctx.Done():
		return metadataWorkflowFailure(
			"SOURCE_CONCURRENCY_TIMEOUT", "metadata request timed out waiting for a source slot", 0,
		)
	}
	now := h.now().UTC().Truncate(time.Millisecond)
	retryAfter, err := h.store.reserveMetadataSourceRequest(ctx, descriptor, now)
	if err != nil {
		return metadataWorkflowFailure("PERSISTENCE_ERROR", "metadata source budget could not be reserved", 0)
	}
	if retryAfter > 0 {
		return metadataWorkflowFailure("SOURCE_BUDGET", "metadata source request budget is exhausted", retryAfter)
	}

	facts, enrichErr := adapter.Enrich(ctx, requests)
	if enrichErr != nil {
		failure := classifyMetadataSourceFailure(enrichErr)
		if err := h.recordSourceOutcome(ctx, source, false, failure.Category, h.now().UTC()); err != nil {
			return metadataWorkflowFailure("PERSISTENCE_ERROR", "metadata source outcome could not be persisted", 0)
		}
		return failure
	}
	prepared, err := prepareAdapterMetadataFacts(facts, requests, descriptor, now)
	if err != nil {
		if outcomeErr := h.recordSourceOutcome(ctx, source, false, "MALFORMED_RESPONSE", h.now().UTC()); outcomeErr != nil {
			return metadataWorkflowFailure("PERSISTENCE_ERROR", "metadata source outcome could not be persisted", 0)
		}
		return metadataWorkflowFailure("MALFORMED_RESPONSE", "metadata source response is invalid", 0)
	}
	if _, err := h.store.UpsertMetadataFacts(ctx, prepared); err != nil {
		_ = h.recordSourceOutcome(ctx, source, false, "PERSISTENCE_ERROR", h.now().UTC())
		return metadataWorkflowFailure("PERSISTENCE_ERROR", "metadata facts could not be persisted", 0)
	}
	if err := h.recordSourceOutcome(ctx, source, true, "", h.now().UTC()); err != nil {
		return metadataWorkflowFailure("PERSISTENCE_ERROR", "metadata source outcome could not be persisted", 0)
	}
	return nil
}

func (h *MetadataEnrichmentWorkflowHandler) sourceAdapter(
	source string,
) (MetadataSourceAdapter, MetadataSourceDescriptor, string, error) {
	source = strings.ToLower(strings.TrimSpace(source))
	if err := validateMetadataOpaqueID("source", source, 64, true); err != nil {
		return nil, MetadataSourceDescriptor{}, "", err
	}
	adapter, found := h.registry.Adapter(source)
	if !found {
		return nil, MetadataSourceDescriptor{}, "", fmt.Errorf("metadata source %q is not registered", source)
	}
	descriptor := adapter.Descriptor()
	return adapter, descriptor, source, nil
}

func (h *MetadataEnrichmentWorkflowHandler) recordSourceOutcome(
	ctx context.Context,
	source string,
	succeeded bool,
	category string,
	now time.Time,
) error {
	persistenceCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
	defer cancel()
	return h.store.recordMetadataSourceOutcome(persistenceCtx, source, succeeded, category, now)
}

type metadataEnrichmentJobInput struct {
	Requests       []metadataEnrichmentWorkInput `json:"requests"`
	RefreshEpochMS int64                         `json:"refresh_epoch_ms,omitempty"`
}

type metadataEnrichmentWorkInput struct {
	WorkID      string                          `json:"work_id"`
	MediaType   string                          `json:"media_type"`
	Title       string                          `json:"title"`
	Year        int                             `json:"year,omitempty"`
	ExternalIDs []metadataExternalIdentityInput `json:"external_ids,omitempty"`
	Fields      []MetadataField                 `json:"fields,omitempty"`
}

type metadataExternalIdentityInput struct {
	Source string `json:"source"`
	ID     string `json:"id"`
}

func (input metadataEnrichmentJobInput) enrichmentRequests() []EnrichmentRequest {
	requests := make([]EnrichmentRequest, len(input.Requests))
	for index, request := range input.Requests {
		externalIDs := make([]ExternalIdentity, len(request.ExternalIDs))
		for identityIndex, identity := range request.ExternalIDs {
			externalIDs[identityIndex] = ExternalIdentity{Source: identity.Source, ID: identity.ID}
		}
		requests[index] = EnrichmentRequest{
			WorkID: request.WorkID, MediaType: request.MediaType, Title: request.Title,
			Year: request.Year, ExternalIDs: externalIDs, Fields: request.Fields,
		}
	}
	return requests
}

func normalizeMetadataEnrichmentRequests(
	requests []EnrichmentRequest,
	maximum int,
) (metadataEnrichmentJobInput, []EnrichmentRequest, error) {
	if len(requests) == 0 || len(requests) > maximum {
		return metadataEnrichmentJobInput{}, nil, fmt.Errorf(
			"metadata enrichment requests must contain between 1 and %d items", maximum,
		)
	}
	normalized := make([]EnrichmentRequest, len(requests))
	seenWorks := make(map[string]struct{}, len(requests))
	for index, request := range requests {
		request.WorkID = strings.TrimSpace(request.WorkID)
		request.MediaType = strings.ToUpper(strings.TrimSpace(request.MediaType))
		request.Title = strings.TrimSpace(request.Title)
		if err := validateMetadataOpaqueID("work_id", request.WorkID, 128, true); err != nil {
			return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: %w", index, err)
		}
		if _, duplicate := seenWorks[request.WorkID]; duplicate {
			return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: work_id is duplicated", index)
		}
		seenWorks[request.WorkID] = struct{}{}
		if request.MediaType != ContentMovie && request.MediaType != ContentSeries {
			return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: media_type must be MOVIE or SERIES", index)
		}
		if err := validateMetadataText("title", request.Title, 512, true); err != nil {
			return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: %w", index, err)
		}
		if request.Year < 0 || request.Year > 2200 {
			return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: year must be between 0 and 2200", index)
		}
		if len(request.ExternalIDs) > maximumMetadataExternalIDs {
			return metadataEnrichmentJobInput{}, nil, fmt.Errorf(
				"requests[%d]: external_ids cannot exceed %d", index, maximumMetadataExternalIDs,
			)
		}
		externalIDs := make([]ExternalIdentity, 0, len(request.ExternalIDs))
		seenExternalIDs := make(map[string]struct{}, len(request.ExternalIDs))
		for _, identity := range request.ExternalIDs {
			identity.Source = strings.ToLower(strings.TrimSpace(identity.Source))
			identity.ID = strings.TrimSpace(identity.ID)
			if err := validateMetadataOpaqueID("external identity source", identity.Source, 64, true); err != nil {
				return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: %w", index, err)
			}
			if err := validateMetadataOpaqueID("external identity id", identity.ID, 256, true); err != nil {
				return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: %w", index, err)
			}
			key := identity.Source + "\x00" + identity.ID
			if _, duplicate := seenExternalIDs[key]; duplicate {
				continue
			}
			seenExternalIDs[key] = struct{}{}
			externalIDs = append(externalIDs, identity)
		}
		sort.Slice(externalIDs, func(i, j int) bool {
			if externalIDs[i].Source != externalIDs[j].Source {
				return externalIDs[i].Source < externalIDs[j].Source
			}
			return externalIDs[i].ID < externalIDs[j].ID
		})
		request.ExternalIDs = externalIDs
		if len(request.Fields) > maximumMetadataFieldsPerRequest {
			return metadataEnrichmentJobInput{}, nil, fmt.Errorf(
				"requests[%d]: fields cannot exceed %d", index, maximumMetadataFieldsPerRequest,
			)
		}
		fields := make([]MetadataField, 0, len(request.Fields))
		seenFields := make(map[MetadataField]struct{}, len(request.Fields))
		for _, field := range request.Fields {
			field = MetadataField(strings.ToLower(strings.TrimSpace(string(field))))
			if !validMetadataField(field) {
				return metadataEnrichmentJobInput{}, nil, fmt.Errorf("requests[%d]: invalid metadata field", index)
			}
			if _, duplicate := seenFields[field]; duplicate {
				continue
			}
			seenFields[field] = struct{}{}
			fields = append(fields, field)
		}
		sort.Slice(fields, func(i, j int) bool { return fields[i] < fields[j] })
		request.Fields = fields
		normalized[index] = request
	}
	sort.Slice(normalized, func(i, j int) bool { return normalized[i].WorkID < normalized[j].WorkID })
	input := metadataEnrichmentJobInput{Requests: make([]metadataEnrichmentWorkInput, len(normalized))}
	for index, request := range normalized {
		externalIDs := make([]metadataExternalIdentityInput, len(request.ExternalIDs))
		for identityIndex, identity := range request.ExternalIDs {
			externalIDs[identityIndex] = metadataExternalIdentityInput{Source: identity.Source, ID: identity.ID}
		}
		input.Requests[index] = metadataEnrichmentWorkInput{
			WorkID: request.WorkID, MediaType: request.MediaType, Title: request.Title,
			Year: request.Year, ExternalIDs: externalIDs, Fields: request.Fields,
		}
	}
	return input, normalized, nil
}

func decodeMetadataEnrichmentJobInput(payload []byte) (metadataEnrichmentJobInput, error) {
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	var input metadataEnrichmentJobInput
	if err := decoder.Decode(&input); err != nil {
		return metadataEnrichmentJobInput{}, err
	}
	var trailing any
	if err := decoder.Decode(&trailing); err == nil {
		return metadataEnrichmentJobInput{}, errors.New("multiple JSON values")
	} else if !errors.Is(err, io.EOF) {
		return metadataEnrichmentJobInput{}, err
	}
	return input, nil
}

func prepareAdapterMetadataFacts(
	facts []MetadataFact,
	requests []EnrichmentRequest,
	descriptor MetadataSourceDescriptor,
	now time.Time,
) ([]MetadataFact, error) {
	if len(facts) > maximumMetadataFactsPerWrite {
		return nil, ErrMalformedMetadataResponse
	}
	source := strings.ToLower(strings.TrimSpace(descriptor.Name))
	requested := make(map[string]map[MetadataField]struct{}, len(requests))
	for _, request := range requests {
		fields := make(map[MetadataField]struct{}, len(request.Fields))
		for _, field := range request.Fields {
			fields[field] = struct{}{}
		}
		requested[request.WorkID] = fields
	}
	prepared := make([]MetadataFact, len(facts))
	for index, fact := range facts {
		fact.WorkID = strings.TrimSpace(fact.WorkID)
		allowedFields, found := requested[fact.WorkID]
		if !found {
			return nil, fmt.Errorf("%w: fact refers to an unrequested work", ErrMalformedMetadataResponse)
		}
		fact.Field = MetadataField(strings.ToLower(strings.TrimSpace(string(fact.Field))))
		if len(allowedFields) > 0 {
			if _, allowed := allowedFields[fact.Field]; !allowed {
				return nil, fmt.Errorf("%w: fact contains an unrequested field", ErrMalformedMetadataResponse)
			}
		}
		fact.Source = strings.ToLower(strings.TrimSpace(fact.Source))
		if fact.Source == "" {
			fact.Source = source
		}
		if fact.Source != source {
			return nil, fmt.Errorf("%w: fact source does not match its adapter", ErrMalformedMetadataResponse)
		}
		fact.SourceRecordID = strings.TrimSpace(fact.SourceRecordID)
		if fact.SourceRecordID == "" {
			fact.SourceRecordID = fact.WorkID
		}
		fact.SourceVersion = strings.TrimSpace(fact.SourceVersion)
		if fact.SourceVersion == "" {
			fact.SourceVersion = strings.TrimSpace(descriptor.AlgorithmVersion)
		}
		fact.Attribution = strings.TrimSpace(fact.Attribution)
		if fact.Attribution == "" {
			fact.Attribution = strings.TrimSpace(descriptor.Attribution)
		}
		if fact.ObservedAt.After(now.Add(maximumMetadataFutureSkew)) {
			fact.ObservedAt = now
		}
		if fact.ExpiresAt == nil && descriptor.FactTTL > 0 && !fact.ObservedAt.IsZero() {
			expiresAt := fact.ObservedAt.Add(descriptor.FactTTL).UTC().Truncate(time.Millisecond)
			fact.ExpiresAt = &expiresAt
		}
		if _, err := normalizeMetadataFactForStorage(fact, now); err != nil {
			return nil, fmt.Errorf("%w: fact %d is invalid", ErrMalformedMetadataResponse, index)
		}
		prepared[index] = fact
	}
	return prepared, nil
}

func (s *Store) reserveMetadataSourceRequest(
	ctx context.Context,
	descriptor MetadataSourceDescriptor,
	now time.Time,
) (time.Duration, error) {
	source := strings.ToLower(strings.TrimSpace(descriptor.Name))
	if err := validateMetadataOpaqueID("source", source, 64, true); err != nil {
		return 0, err
	}
	if descriptor.RequestsPerMinute < 1 || descriptor.DailyRequestBudget < 1 {
		return 0, errors.New("metadata source budgets must be positive")
	}
	requestCost := descriptor.RequestCost
	if requestCost <= 0 {
		requestCost = 1
	}
	now = now.UTC().Truncate(time.Millisecond)
	minuteStart := now.Truncate(time.Minute)
	dayStart := utcDayStart(now)
	var retryAfter time.Duration
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		// The conditional UPSERT atomically serializes workers on each budget
		// window, avoiding a read-then-write race that could over-reserve quota.
		for _, window := range []struct {
			kind    string
			start   time.Time
			maximum int
			exhaust error
		}{
			{"DAY", dayStart, descriptor.DailyRequestBudget, errMetadataDailyBudget},
			{"MINUTE", minuteStart, descriptor.RequestsPerMinute, errMetadataMinuteBudget},
		} {
			result, err := tx.ExecContext(ctx, `
				INSERT INTO metadata_source_request_windows(
					source, window_kind, window_start, request_count, updated_at
				) VALUES(?, ?, ?, ?, ?)
				ON CONFLICT(source, window_kind, window_start) DO UPDATE SET
					request_count=metadata_source_request_windows.request_count+excluded.request_count,
					updated_at=excluded.updated_at
				WHERE metadata_source_request_windows.request_count+excluded.request_count<=?
			`, source, window.kind, window.start.UnixMilli(), requestCost, now.UnixMilli(), window.maximum)
			if err != nil {
				return err
			}
			changed, err := result.RowsAffected()
			if err != nil {
				return err
			}
			if changed != 1 {
				return window.exhaust
			}
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO metadata_source_stats(source, requests_reserved, last_request_at, updated_at)
			VALUES(?, ?, ?, ?)
			ON CONFLICT(source) DO UPDATE SET
				requests_reserved=metadata_source_stats.requests_reserved+excluded.requests_reserved,
				last_request_at=excluded.last_request_at,
				updated_at=excluded.updated_at
		`, source, requestCost, now.UnixMilli(), now.UnixMilli()); err != nil {
			return err
		}
		_, cleanupErr := tx.ExecContext(ctx, `
			DELETE FROM metadata_source_request_windows
			WHERE (window_kind='MINUTE' AND window_start<?)
				OR (window_kind='DAY' AND window_start<?)
		`, minuteStart.Add(-2*time.Minute).UnixMilli(), dayStart.Add(-48*time.Hour).UnixMilli())
		return cleanupErr
	})
	switch {
	case errors.Is(err, errMetadataDailyBudget):
		retryAfter = dayStart.Add(24 * time.Hour).Sub(now)
	case errors.Is(err, errMetadataMinuteBudget):
		retryAfter = minuteStart.Add(time.Minute).Sub(now)
	}
	if retryAfter > 0 {
		if recordErr := s.recordMetadataBudgetDenial(ctx, source, now); recordErr != nil {
			return 0, recordErr
		}
		err = nil
	}
	if retryAfter > 0 && retryAfter < time.Millisecond {
		retryAfter = time.Millisecond
	}
	return retryAfter, err
}

func (s *Store) recordMetadataBudgetDenial(ctx context.Context, source string, now time.Time) error {
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO metadata_source_stats(
			source, budget_denials, last_failure_at, last_failure_category, updated_at
		) VALUES(?, 1, ?, 'SOURCE_BUDGET', ?)
		ON CONFLICT(source) DO UPDATE SET
			budget_denials=metadata_source_stats.budget_denials+1,
			last_failure_at=excluded.last_failure_at,
			last_failure_category=excluded.last_failure_category,
			updated_at=excluded.updated_at
	`, source, now.UnixMilli(), now.UnixMilli())
	return err
}

func (s *Store) recordMetadataSourceOutcome(
	ctx context.Context,
	source string,
	succeeded bool,
	category string,
	now time.Time,
) error {
	source = strings.ToLower(strings.TrimSpace(source))
	category = strings.ToUpper(strings.TrimSpace(category))
	if len(category) > 64 {
		category = category[:64]
	}
	now = now.UTC().Truncate(time.Millisecond)
	if succeeded {
		_, err := s.db.ExecContext(ctx, `
			INSERT INTO metadata_source_stats(
				source, requests_succeeded, last_success_at, updated_at
			) VALUES(?, 1, ?, ?)
			ON CONFLICT(source) DO UPDATE SET
				requests_succeeded=metadata_source_stats.requests_succeeded+1,
				last_success_at=excluded.last_success_at,
				updated_at=excluded.updated_at
		`, source, now.UnixMilli(), now.UnixMilli())
		return err
	}
	rateLimited := 0
	if category == "SOURCE_RATE_LIMITED" {
		rateLimited = 1
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO metadata_source_stats(
			source, requests_failed, upstream_rate_limits, last_failure_at,
			last_failure_category, updated_at
		) VALUES(?, 1, ?, ?, ?, ?)
		ON CONFLICT(source) DO UPDATE SET
			requests_failed=metadata_source_stats.requests_failed+1,
			upstream_rate_limits=metadata_source_stats.upstream_rate_limits+excluded.upstream_rate_limits,
			last_failure_at=excluded.last_failure_at,
			last_failure_category=excluded.last_failure_category,
			updated_at=excluded.updated_at
	`, source, rateLimited, now.UnixMilli(), category, now.UnixMilli())
	return err
}

func classifyMetadataSourceFailure(err error) *WorkflowFailure {
	var httpError *MetadataSourceHTTPError
	switch {
	case errors.As(err, &httpError) && httpError.StatusCode == http.StatusTooManyRequests:
		return metadataWorkflowFailure(
			"SOURCE_RATE_LIMITED", "metadata source rate limited the request", httpError.RetryAfter,
		)
	case errors.As(err, &httpError) && httpError.StatusCode >= 500 && httpError.StatusCode <= 599:
		return metadataWorkflowFailure(
			"SOURCE_UNAVAILABLE", "metadata source is temporarily unavailable", httpError.RetryAfter,
		)
	case errors.As(err, &httpError) && httpError.StatusCode >= 400 && httpError.StatusCode <= 499:
		return metadataWorkflowFailure(
			"SOURCE_REJECTED", "metadata source rejected the request", httpError.RetryAfter,
		)
	case errors.Is(err, ErrMalformedMetadataResponse):
		return metadataWorkflowFailure("MALFORMED_RESPONSE", "metadata source response is invalid", 0)
	case errors.Is(err, context.DeadlineExceeded):
		return metadataWorkflowFailure("SOURCE_TIMEOUT", "metadata source request timed out", 0)
	case errors.Is(err, context.Canceled):
		return metadataWorkflowFailure("SOURCE_CANCELED", "metadata source request was canceled", 0)
	}
	var networkError net.Error
	if errors.As(err, &networkError) && networkError.Timeout() {
		return metadataWorkflowFailure("SOURCE_TIMEOUT", "metadata source request timed out", 0)
	}
	return metadataWorkflowFailure("SOURCE_ERROR", "metadata source request failed", 0)
}

func metadataWorkflowFailure(category, message string, retryAfter time.Duration) *WorkflowFailure {
	return &WorkflowFailure{Category: category, Message: message, RetryAfter: retryAfter}
}

func normalizeMetadataFactForStorage(fact MetadataFact, now time.Time) (storedMetadataFact, error) {
	fact.WorkID = strings.TrimSpace(fact.WorkID)
	fact.Field = MetadataField(strings.ToLower(strings.TrimSpace(string(fact.Field))))
	fact.Source = strings.ToLower(strings.TrimSpace(fact.Source))
	fact.SourceRecordID = strings.TrimSpace(fact.SourceRecordID)
	if fact.SourceRecordID == "" {
		fact.SourceRecordID = fact.WorkID
	}
	fact.SourceVersion = strings.TrimSpace(fact.SourceVersion)
	fact.Attribution = strings.TrimSpace(fact.Attribution)
	if err := validateMetadataOpaqueID("work_id", fact.WorkID, 128, true); err != nil {
		return storedMetadataFact{}, err
	}
	if !validMetadataField(fact.Field) {
		return storedMetadataFact{}, invalidMetadataPersistencef("invalid metadata field")
	}
	if err := validateMetadataOpaqueID("source", fact.Source, 64, true); err != nil {
		return storedMetadataFact{}, err
	}
	if err := validateMetadataOpaqueID("source_record_id", fact.SourceRecordID, 256, true); err != nil {
		return storedMetadataFact{}, err
	}
	if err := validateMetadataOpaqueID("source_version", fact.SourceVersion, 128, false); err != nil {
		return storedMetadataFact{}, err
	}
	if err := validateMetadataText("attribution", fact.Attribution, 512, false); err != nil {
		return storedMetadataFact{}, err
	}
	if math.IsNaN(fact.Confidence) || math.IsInf(fact.Confidence, 0) || fact.Confidence < 0 || fact.Confidence > 1 {
		return storedMetadataFact{}, invalidMetadataPersistencef("confidence must be between 0 and 1")
	}
	if fact.ObservedAt.IsZero() {
		return storedMetadataFact{}, invalidMetadataPersistencef("observed_at is required")
	}
	fact.ObservedAt = fact.ObservedAt.UTC().Truncate(time.Millisecond)
	if fact.ObservedAt.After(now.Add(maximumMetadataFutureSkew)) {
		fact.ObservedAt = now.UTC().Truncate(time.Millisecond)
	}
	if fact.ExpiresAt != nil {
		if fact.ExpiresAt.IsZero() {
			return storedMetadataFact{}, invalidMetadataPersistencef("expires_at cannot be zero")
		}
		expiresAt := fact.ExpiresAt.UTC().Truncate(time.Millisecond)
		if !expiresAt.After(fact.ObservedAt) {
			return storedMetadataFact{}, invalidMetadataPersistencef("expires_at must be after observed_at")
		}
		fact.ExpiresAt = &expiresAt
	}
	canonicalJSON, err := canonicalMetadataJSON(fact.ValueJSON)
	if err != nil {
		return storedMetadataFact{}, err
	}
	if len(canonicalJSON) > maximumMetadataFactJSONBytes {
		return storedMetadataFact{}, invalidMetadataPersistencef(
			"metadata fact JSON cannot exceed %d bytes", maximumMetadataFactJSONBytes,
		)
	}
	if err := validateMetadataFieldValue(fact.Field, canonicalJSON); err != nil {
		return storedMetadataFact{}, err
	}
	fact.ValueJSON = canonicalJSON
	hash := sha256.Sum256(canonicalJSON)
	return storedMetadataFact{MetadataFact: fact, valueHash: hex.EncodeToString(hash[:])}, nil
}

func normalizeMetadataOverrideForStorage(
	override MetadataOverride,
	now time.Time,
) (storedMetadataOverride, error) {
	override.WorkID = strings.TrimSpace(override.WorkID)
	override.Field = MetadataField(strings.ToLower(strings.TrimSpace(string(override.Field))))
	override.UpdatedBy = strings.TrimSpace(override.UpdatedBy)
	if err := validateMetadataOpaqueID("work_id", override.WorkID, 128, true); err != nil {
		return storedMetadataOverride{}, err
	}
	if !validMetadataField(override.Field) {
		return storedMetadataOverride{}, invalidMetadataPersistencef("invalid metadata field")
	}
	if err := validateMetadataOpaqueID("updated_by", override.UpdatedBy, 128, true); err != nil {
		return storedMetadataOverride{}, err
	}
	if override.UpdatedAt.IsZero() {
		return storedMetadataOverride{}, invalidMetadataPersistencef("updated_at is required")
	}
	override.UpdatedAt = override.UpdatedAt.UTC().Truncate(time.Millisecond)
	if override.UpdatedAt.After(now.Add(maximumMetadataFutureSkew)) {
		override.UpdatedAt = now
	}
	canonicalJSON, err := canonicalMetadataJSON(override.ValueJSON)
	if err != nil {
		return storedMetadataOverride{}, err
	}
	if len(canonicalJSON) > maximumMetadataFactJSONBytes {
		return storedMetadataOverride{}, invalidMetadataPersistencef(
			"metadata override JSON cannot exceed %d bytes", maximumMetadataFactJSONBytes,
		)
	}
	if err := validateMetadataFieldValue(override.Field, canonicalJSON); err != nil {
		return storedMetadataOverride{}, err
	}
	override.ValueJSON = canonicalJSON
	hash := sha256.Sum256(canonicalJSON)
	return storedMetadataOverride{
		MetadataOverride: override,
		valueHash:        hex.EncodeToString(hash[:]),
	}, nil
}

func canonicalMetadataJSON(value json.RawMessage) (json.RawMessage, error) {
	if len(value) == 0 || len(value) > maximumMetadataFactJSONBytes+1 {
		return nil, invalidMetadataPersistencef("metadata value must contain bounded JSON")
	}
	decoder := json.NewDecoder(bytes.NewReader(value))
	decoder.UseNumber()
	var decoded any
	if err := decoder.Decode(&decoded); err != nil {
		return nil, invalidMetadataPersistencef("metadata value contains invalid JSON")
	}
	var trailing any
	if err := decoder.Decode(&trailing); err == nil {
		return nil, invalidMetadataPersistencef("metadata value contains multiple JSON values")
	} else if !errors.Is(err, io.EOF) {
		return nil, invalidMetadataPersistencef("metadata value contains invalid trailing data")
	}
	canonical, err := json.Marshal(decoded)
	if err != nil {
		return nil, invalidMetadataPersistencef("metadata value cannot be normalized")
	}
	return json.RawMessage(canonical), nil
}

func validateMetadataFieldValue(field MetadataField, value json.RawMessage) error {
	decoder := json.NewDecoder(bytes.NewReader(value))
	decoder.UseNumber()
	var decoded any
	if err := decoder.Decode(&decoded); err != nil {
		return invalidMetadataPersistencef("metadata value has an invalid shape")
	}
	switch field {
	case MetadataTitle, MetadataPlot, MetadataLanguage, MetadataCountry,
		MetadataFranchise, MetadataCollection:
		text, ok := decoded.(string)
		if !ok {
			return invalidMetadataPersistencef("%s must be a JSON string", field)
		}
		maximum := maximumMetadataFactJSONBytes
		switch field {
		case MetadataTitle:
			maximum = 512
		case MetadataLanguage:
			maximum = 64
		case MetadataCountry:
			maximum = 128
		case MetadataFranchise, MetadataCollection:
			maximum = 256
		}
		return validateMetadataText(string(field), strings.TrimSpace(text), maximum, field == MetadataTitle)
	case MetadataAliases, MetadataGenres, MetadataTags, MetadataCast, MetadataDirector, MetadataCreator:
		return validateMetadataStringCollection(field, decoded)
	case MetadataYear:
		return validateMetadataInteger(field, decoded, 0, 2200)
	case MetadataRuntimeMS:
		return validateMetadataInteger(field, decoded, 0, int64((7*24*time.Hour)/time.Millisecond))
	case MetadataRating:
		number, ok := decoded.(json.Number)
		if !ok {
			return invalidMetadataPersistencef("rating must be a JSON number")
		}
		rating, err := number.Float64()
		if err != nil || math.IsNaN(rating) || math.IsInf(rating, 0) || rating < 0 || rating > 10 {
			return invalidMetadataPersistencef("rating must be between 0 and 10")
		}
		return nil
	case MetadataPopularity:
		number, ok := decoded.(json.Number)
		if !ok {
			return invalidMetadataPersistencef("popularity must be a JSON number")
		}
		popularity, err := number.Float64()
		if err != nil || math.IsNaN(popularity) || math.IsInf(popularity, 0) || popularity < 0 || popularity > 1 {
			return invalidMetadataPersistencef("popularity must be between 0 and 1")
		}
		return nil
	case MetadataBackdropURL:
		rawURL, ok := decoded.(string)
		if !ok {
			return invalidMetadataPersistencef("backdrop_url must be a JSON string")
		}
		rawURL = strings.TrimSpace(rawURL)
		if rawURL == "" {
			return nil
		}
		if err := validateMetadataText(string(field), rawURL, 4096, false); err != nil {
			return err
		}
		parsed, err := url.Parse(rawURL)
		if err != nil || (parsed.Scheme != "https" && parsed.Scheme != "http") ||
			parsed.Host == "" || parsed.User != nil || redactURL(rawURL) != rawURL {
			return invalidMetadataPersistencef("backdrop_url must be an HTTP URL without credentials")
		}
		return nil
	default:
		return invalidMetadataPersistencef("invalid metadata field")
	}
}

func validateMetadataStringCollection(field MetadataField, decoded any) error {
	values := make([]string, 0, 1)
	switch typed := decoded.(type) {
	case string:
		values = append(values, typed)
	case []any:
		if len(typed) > 256 {
			return invalidMetadataPersistencef("%s cannot exceed 256 entries", field)
		}
		for _, item := range typed {
			text, ok := item.(string)
			if !ok {
				return invalidMetadataPersistencef("%s must contain only JSON strings", field)
			}
			values = append(values, text)
		}
	default:
		return invalidMetadataPersistencef("%s must be a JSON string or string array", field)
	}
	for _, value := range values {
		if err := validateMetadataText(string(field), strings.TrimSpace(value), 512, false); err != nil {
			return err
		}
	}
	return nil
}

func validateMetadataInteger(field MetadataField, decoded any, minimum, maximum int64) error {
	number, ok := decoded.(json.Number)
	if !ok {
		return invalidMetadataPersistencef("%s must be a JSON integer", field)
	}
	value, err := number.Int64()
	if err != nil || value < minimum || value > maximum {
		return invalidMetadataPersistencef("%s must be between %d and %d", field, minimum, maximum)
	}
	return nil
}

func validMetadataField(field MetadataField) bool {
	switch field {
	case MetadataTitle, MetadataAliases, MetadataGenres, MetadataTags, MetadataPlot,
		MetadataCast, MetadataDirector, MetadataCreator, MetadataYear, MetadataRuntimeMS,
		MetadataLanguage, MetadataCountry, MetadataFranchise, MetadataCollection,
		MetadataRating, MetadataPopularity, MetadataBackdropURL:
		return true
	default:
		return false
	}
}

func validateMetadataOpaqueID(name, value string, maximum int, required bool) error {
	if value == "" {
		if required {
			return invalidMetadataPersistencef("%s is required", name)
		}
		return nil
	}
	if len(value) > maximum || !utf8.ValidString(value) || !metadataOpaqueIdentifier.MatchString(value) {
		return invalidMetadataPersistencef("%s contains invalid characters or exceeds %d bytes", name, maximum)
	}
	if strings.Contains(value, "://") || redactURL(value) != value {
		return invalidMetadataPersistencef("%s contains sensitive data", name)
	}
	return nil
}

func validateMetadataText(name, value string, maximum int, required bool) error {
	if value == "" {
		if required {
			return invalidMetadataPersistencef("%s is required", name)
		}
		return nil
	}
	if len(value) > maximum || !utf8.ValidString(value) {
		return invalidMetadataPersistencef("%s exceeds %d bytes or is invalid UTF-8", name, maximum)
	}
	for _, character := range value {
		if unicode.IsControl(character) && character != '\n' && character != '\t' {
			return invalidMetadataPersistencef("%s contains control characters", name)
		}
	}
	lower := strings.ToLower(strings.TrimSpace(value))
	if strings.HasPrefix(lower, "bearer ") || redactURL(value) != value {
		return invalidMetadataPersistencef("%s contains sensitive data", name)
	}
	return nil
}

func metadataFactIdentity(fact MetadataFact) string {
	return fact.WorkID + "\x00" + string(fact.Field) + "\x00" + fact.Source + "\x00" + fact.SourceRecordID
}

func storedMetadataFactWins(candidate, current storedMetadataFact) bool {
	if !candidate.ObservedAt.Equal(current.ObservedAt) {
		return candidate.ObservedAt.After(current.ObservedAt)
	}
	if candidate.SourceVersion != current.SourceVersion {
		return candidate.SourceVersion > current.SourceVersion
	}
	return candidate.valueHash > current.valueHash
}

func invalidMetadataPersistencef(format string, args ...any) error {
	return fmt.Errorf("%w: %s", ErrInvalidMetadataPersistence, fmt.Sprintf(format, args...))
}

func utcDayStart(value time.Time) time.Time {
	value = value.UTC()
	return time.Date(value.Year(), value.Month(), value.Day(), 0, 0, 0, 0, time.UTC)
}

func nullableMetadataTime(value sql.NullInt64) *time.Time {
	if !value.Valid {
		return nil
	}
	result := time.UnixMilli(value.Int64).UTC()
	return &result
}

var _ WorkflowHandler = (*MetadataEnrichmentWorkflowHandler)(nil)
