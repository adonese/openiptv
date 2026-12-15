package main

import (
	"context"
	"encoding/json"
	"log"
	"strings"
	"time"
)

const (
	retentionInterval   = time.Hour
	retentionBatchSize  = 500
	retentionMaxBatches = 20
	workflowRetention   = 30 * 24 * time.Hour
	ledgerRetention     = 120 * 24 * time.Hour
	// Ranking reads the previous seven UTC days, beyond the 48-hour cursor TTL.
	snapshotRetention = 8 * 24 * time.Hour
)

// Reuse Schedule's maintenance tick. Each statement commits a small batch;
// bounded runs and a timeout keep backlog cleanup from monopolizing the store.
func (s *Store) runRetention(ctx context.Context, now time.Time) {
	if !s.retentionMu.TryLock() {
		return
	}
	defer s.retentionMu.Unlock()
	if !s.lastRetentionRun.IsZero() && now.Sub(s.lastRetentionRun) < retentionInterval {
		return
	}
	s.lastRetentionRun = now
	ctx, cancel := context.WithTimeout(ctx, 2*time.Minute)
	defer cancel()
	updated, err := s.redactLegacyStreamObservations(ctx)
	if err != nil {
		log.Printf("event=stream_observation_redact updated=%d error=%q", updated, redactError(err))
	} else if updated > 0 {
		log.Printf("event=stream_observation_redact updated=%d", updated)
	}
	pruners := []struct {
		table string
		prune func(context.Context, time.Time) (int64, error)
	}{
		{"viewing_context_events", s.pruneViewingContext},
		{"tv_commands", s.pruneTVCommands},
		{"tv_devices", s.pruneTVDevices},
		{"tv_command_limits", s.pruneTVLimits},
		{"workflow_jobs", s.pruneWorkflowJobs},
		{"stream_observations", s.pruneStreamObservations},
		{"recommendation_snapshots", s.pruneRecommendationSnapshots},
		{"recommendation_exposures", s.pruneRecommendationExposures},
		{"recommendation_profile_dirty_events", s.pruneRecommendationDirtyEvents},
		{"account_hidden_channel_events", s.pruneHiddenChannelEvents},
	}
	for _, pruner := range pruners {
		deleted, err := pruner.prune(ctx, now)
		if err != nil {
			log.Printf("event=retention_prune table=%s deleted=%d error=%q", pruner.table, deleted, redactError(err))
		} else {
			log.Printf("event=retention_prune table=%s deleted=%d", pruner.table, deleted)
		}
	}
}

func (s *Store) pruneRetentionBatches(ctx context.Context, query string, batchSize int, args ...any) (int64, error) {
	var total int64
	for range retentionMaxBatches {
		result, err := s.db.ExecContext(ctx, query, args...)
		if err != nil {
			return total, err
		}
		deleted, err := result.RowsAffected()
		total += deleted
		if err != nil || deleted < int64(batchSize) {
			return total, err
		}
	}
	return total, nil
}

// Enqueue audit:
//   - Index pages are generation-bound. Keep the current generation; an old
//     generation cannot reindex today's catalog. FK-referenced checkpoints stay.
//   - Snapshot builds and episode metadata use daily / seven-day input buckets.
//     Thirty days exceeds both, including their possible retry lifetime.
//   - Segment resolve/analyze have NO refresh bucket: keep the newest terminal
//     row per type, dedup key, algorithm and state indefinitely. The same rule
//     covers metadata enrichment, whose configurable TTL can be 180 days.
//   - Interaction ingestion deduplicates in interaction_events, and its repair
//     sweep only enqueues missing interaction_effects. Both ledgers are retained.
//   - Unknown types are retained until their enqueue contract has been audited.
func workflowRetentionEligible(job WorkflowJob, newerTerminal bool, generations map[int64]int64, now time.Time) bool {
	if (job.State != WorkflowJobSucceeded && job.State != WorkflowJobDead) ||
		!job.UpdatedAt.Before(now.Add(-workflowRetention)) {
		return false
	}
	switch job.JobType {
	case RecommendationIndexWorkflowJobType:
		var input recommendationIndexJobInput
		return json.Unmarshal(job.InputJSON, &input) == nil && input.ExpectedGeneration > 0 &&
			input.ExpectedGeneration < generations[input.ProviderID]
	case RecommendationBuildWorkflowJobType, EpisodeMetadataWorkflowJobType:
		var input struct {
			RefreshEpochMS int64 `json:"refresh_epoch_ms"`
		}
		return json.Unmarshal(job.InputJSON, &input) == nil && input.RefreshEpochMS > 0 &&
			input.RefreshEpochMS < now.Add(-workflowRetention).UnixMilli()
	case MediaSegmentResolveWorkflowJobType:
		if _, err := decodeMediaSegmentSeasonInput(job.InputJSON); err != nil {
			// A job carrying an identity its decoder rejects (the provider's TMDB
			// "0") could never run; enqueues now drop such identities.
			return true
		}
		return newerTerminal
	case MediaSegmentAnalyzeWorkflowJobType, MetadataEnrichmentWorkflowJobType:
		return newerTerminal
	case InteractionEffectWorkflowJobType:
		return true
	default:
		return false
	}
}

func (s *Store) pruneWorkflowJobs(ctx context.Context, now time.Time) (int64, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id, generation FROM providers`)
	if err != nil {
		return 0, err
	}
	generations := make(map[int64]int64)
	for rows.Next() {
		var id, generation int64
		if err := rows.Scan(&id, &generation); err != nil {
			rows.Close()
			return 0, err
		}
		generations[id] = generation
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return 0, err
	}
	var total int64
	cutoff := now.Add(-workflowRetention).UnixMilli()
	for range retentionMaxBatches {
		// Keyset scan is capped even when most old rows are dedup checkpoints.
		// The in-process cursor resumes next hour and wraps at the end.
		rows, err := s.db.QueryContext(ctx, `
			SELECT j.id, j.job_type, j.state, j.input_json, j.updated_at,
				EXISTS(SELECT 1 FROM workflow_jobs newer
					WHERE newer.job_type=j.job_type AND newer.dedup_key=j.dedup_key
					AND newer.algorithm_version=j.algorithm_version AND newer.state=j.state AND newer.id>j.id)
			FROM workflow_jobs j WHERE j.id>? AND j.state IN ('SUCCEEDED','DEAD') AND j.updated_at<?
			ORDER BY j.id LIMIT ?`, s.retentionWorkflowAfterID, cutoff, retentionBatchSize)
		if err != nil {
			return total, err
		}
		ids := make([]any, 0, retentionBatchSize)
		var lastID int64
		var scanned int
		for rows.Next() {
			var job WorkflowJob
			var input string
			var updated int64
			var newer bool
			if err := rows.Scan(&job.ID, &job.JobType, &job.State, &input, &updated, &newer); err != nil {
				rows.Close()
				return total, err
			}
			job.UpdatedAt = time.UnixMilli(updated)
			job.InputJSON = json.RawMessage(input)
			lastID = job.ID
			scanned++
			if workflowRetentionEligible(job, newer, generations, now) {
				ids = append(ids, job.ID)
			}
		}
		err = rows.Err()
		rows.Close()
		if err != nil {
			return total, err
		}
		if len(ids) > 0 {
			// Recheck terminal state after selection (an admin may requeue), and
			// retain references instead of relying on ON DELETE SET NULL.
			query := `DELETE FROM workflow_jobs WHERE id IN (` + strings.TrimSuffix(strings.Repeat("?,", len(ids)), ",") + `)
				AND state IN ('SUCCEEDED','DEAD') AND updated_at<?
				AND NOT EXISTS(SELECT 1 FROM recommendation_pipeline_generations g
					WHERE g.current_job_id=workflow_jobs.id OR g.completion_job_id=workflow_jobs.id)
				AND NOT EXISTS(SELECT 1 FROM recommendation_profile_pipeline_state p
					WHERE p.current_build_job_id=workflow_jobs.id)`
			result, err := s.db.ExecContext(ctx, query, append(ids, cutoff)...)
			if err != nil {
				return total, err
			}
			n, err := result.RowsAffected()
			total += n
			if err != nil {
				return total, err
			}
		}
		s.retentionWorkflowAfterID = lastID
		if scanned < retentionBatchSize {
			s.retentionWorkflowAfterID = 0
			break
		}
	}
	return total, nil
}

// Observations are kept as long as the API accepts and serves them. A shorter
// window would delete an accepted observation and store its re-send as new.
func (s *Store) pruneStreamObservations(ctx context.Context, now time.Time) (int64, error) {
	return s.pruneRetentionBatches(ctx, `DELETE FROM stream_observations WHERE (subject_id,profile_id,event_id) IN (
		SELECT subject_id,profile_id,event_id FROM stream_observations WHERE observed_at<?
		ORDER BY observed_at,subject_id,profile_id,event_id LIMIT ?
	)`, retentionBatchSize, now.Add(-streamObservationMaxAge).UnixMilli(), retentionBatchSize)
}

func (s *Store) pruneRecommendationSnapshots(ctx context.Context, now time.Time) (int64, error) {
	// One parent per statement cascades at most 8 rows and 500 items. Keep the
	// highest revision (even FAILED) because publication allocates MAX+1, and
	// keep all live cursors, ranking history, active/published and event references.
	return s.pruneRetentionBatches(ctx, `DELETE FROM recommendation_snapshots WHERE snapshot_id IN (
		SELECT s.snapshot_id FROM recommendation_snapshots s
		WHERE s.status IN ('COMPLETE','FAILED') AND s.expires_at<? AND s.generated_at<?
			AND EXISTS(SELECT 1 FROM recommendation_snapshots newer WHERE newer.profile_id=s.profile_id AND newer.revision>s.revision)
			AND NOT EXISTS(SELECT 1 FROM recommendation_active_snapshots a WHERE a.snapshot_id=s.snapshot_id)
			AND NOT EXISTS(SELECT 1 FROM recommendation_profile_pipeline_state p WHERE p.published_snapshot_id=s.snapshot_id)
			AND NOT EXISTS(SELECT 1 FROM interaction_events e WHERE e.snapshot_id=s.snapshot_id)
		ORDER BY s.generated_at,s.snapshot_id LIMIT 1
	)`, 1, now.UnixMilli(), now.Add(-snapshotRetention).UnixMilli())
}

func (s *Store) pruneRecommendationExposures(ctx context.Context, now time.Time) (int64, error) {
	// This is an exposure dedup/count projection, not taste input. The original
	// interaction event remains, so an identical event-id retry stays a no-op.
	return s.pruneRetentionBatches(ctx, `DELETE FROM recommendation_exposures WHERE (profile_id,event_id) IN (
		SELECT profile_id,event_id FROM recommendation_exposures WHERE exposed_at<?
		ORDER BY exposed_at,profile_id,event_id LIMIT ?
	)`, retentionBatchSize, now.Add(-ledgerRetention).UnixMilli(), retentionBatchSize)
}

func (s *Store) pruneRecommendationDirtyEvents(ctx context.Context, now time.Time) (int64, error) {
	// Only the interaction consumer writes these keys. A durable applied effect
	// prevents replay from incrementing the revision again; retain unknown keys.
	return s.pruneRetentionBatches(ctx, `DELETE FROM recommendation_profile_dirty_events WHERE (profile_id,idempotency_key) IN (
		SELECT d.profile_id,d.idempotency_key FROM recommendation_profile_dirty_events d
		WHERE d.changed_at<? AND EXISTS(SELECT 1 FROM interaction_effects e
			WHERE e.profile_id=d.profile_id AND d.idempotency_key='interaction:'||e.profile_id||':'||e.event_id
			AND e.dirty_applied_at<?)
		ORDER BY d.changed_at,d.profile_id,d.idempotency_key LIMIT ?
	)`, retentionBatchSize, now.Add(-ledgerRetention).UnixMilli(), now.Add(-ledgerRetention).UnixMilli(), retentionBatchSize)
}

func (s *Store) pruneHiddenChannelEvents(ctx context.Context, now time.Time) (int64, error) {
	// Like subtitle preferences: keep canonical hides/unhide tombstones and all
	// clock-clamped events. Pull cursors read states, not this retry ledger.
	return s.pruneRetentionBatches(ctx, `DELETE FROM account_hidden_channel_events WHERE (subject_id,profile_id,event_id) IN (
		SELECT e.subject_id,e.profile_id,e.event_id FROM account_hidden_channel_events e
		WHERE e.received_at<? AND e.changed_at=e.client_changed_at
			AND NOT EXISTS(SELECT 1 FROM account_hidden_channels h WHERE h.subject_id=e.subject_id
				AND h.profile_id=e.profile_id AND h.event_id=e.event_id)
		ORDER BY e.received_at,e.subject_id,e.profile_id,e.event_id LIMIT ?
	)`, retentionBatchSize, now.Add(-ledgerRetention).UnixMilli(), retentionBatchSize)
}

// interaction_events is intentionally retained: completion suppressions,
// long-term taste, undo/ratings and ordered health folds still read its history.
// account_sync_events is the permanent cross-kind retry/conflict ledger; it has
// no original timestamp/payload with which to prove a pruned replay harmless.

func (s *Store) pruneTVCommands(ctx context.Context, now time.Time) (int64, error) {
	return s.pruneRetentionBatches(ctx, `DELETE FROM tv_commands WHERE id IN (
		SELECT id FROM tv_commands WHERE expires_at<=? ORDER BY expires_at LIMIT ?)`,
		retentionBatchSize, now.Add(-10*time.Minute).UnixMilli(), retentionBatchSize)
}

func (s *Store) pruneTVDevices(ctx context.Context, now time.Time) (int64, error) {
	return s.pruneRetentionBatches(ctx, `DELETE FROM tv_devices WHERE last_seen_at<=? AND (subject_id,tenant_id,profile_id,installation_id) IN (
		SELECT subject_id,tenant_id,profile_id,installation_id FROM tv_devices WHERE last_seen_at<=? ORDER BY last_seen_at LIMIT ?)`,
		retentionBatchSize, now.Add(-24*time.Hour).UnixMilli(), now.Add(-24*time.Hour).UnixMilli(), retentionBatchSize)
}

func (s *Store) pruneTVLimits(ctx context.Context, now time.Time) (int64, error) {
	return s.pruneRetentionBatches(ctx, `DELETE FROM tv_command_limits WHERE window_start<? AND subject_id IN (
		SELECT subject_id FROM tv_command_limits WHERE window_start<? ORDER BY window_start LIMIT ?)`,
		retentionBatchSize, now.Add(-time.Minute).UnixMilli(), now.Add(-time.Minute).UnixMilli(), retentionBatchSize)
}

func (s *Store) pruneViewingContext(ctx context.Context, now time.Time) (int64, error) {
	return s.pruneRetentionBatches(ctx, `DELETE FROM viewing_context_events WHERE (profile_id,event_id) IN (
 SELECT profile_id,event_id FROM viewing_context_events WHERE expires_at<=? ORDER BY expires_at LIMIT ?)`, retentionBatchSize, now.UnixMilli(), retentionBatchSize)
}
