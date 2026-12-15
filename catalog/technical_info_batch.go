package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

const (
	maximumTechnicalInfoBatchSize = 24
	// technicalInfoBatchInterval is how often an idle background lane looks
	// for due work, and how long it rests after a batch that made no progress.
	technicalInfoBatchInterval = 5 * time.Minute
	// technicalInfoBatchSpacing is the least time between the starts of two
	// background provider calls. While work is due the lane runs batch after
	// batch at this pace: at most 3,600 metadata calls an hour (the provider
	// served about that many series-info calls an hour through October 2026),
	// and a 250k-offer catalog is traversed in three to four days, pausing
	// during syncs. Caught up, it refreshes about 8k offers a day. Metadata
	// calls do not use the account's single stream connection.
	technicalInfoBatchSpacing = time.Second
	// This many consecutive calls the provider did not answer end a batch
	// early: it is then most likely unreachable, and the rest stay due.
	technicalInfoBatchFailureStreak = 3
	technicalInfoSeriesBatchTimeout = 10 * time.Second
	technicalInfoMovieBatchTimeout  = 15 * time.Second
	technicalInfoRetryBase          = 30 * time.Minute
	technicalInfoRetryMaximum       = 24 * time.Hour
)

var errTechnicalInfoBatchRunning = errors.New("technical info batch already running")

type technicalInfoBatchResult struct {
	Due       int // candidates the batch read
	Refreshed int
	Failed    int
	Busy      bool // a sync or another batch holds the lane
	// ProviderUnavailable means the batch stopped after consecutive calls
	// the provider did not answer.
	ProviderUnavailable bool
}

// providerUnavailable reports whether err means the provider did not answer
// usefully at all. An answer without usable data, such as an empty
// get_vod_info for a dead listing, is a failure of that item only.
func providerUnavailable(err error) bool {
	var upstream *UpstreamError
	if !errors.As(err, &upstream) {
		return false
	}
	switch upstream.Kind {
	case upstreamFailureInvalidResponse, upstreamFailureRequest:
		return false
	case upstreamFailureHTTPStatus:
		return upstream.StatusCode >= http.StatusInternalServerError ||
			upstream.StatusCode == http.StatusTooManyRequests
	}
	return true
}

type technicalInfoCandidate struct {
	Media        Media
	AttemptCount int
}

// DueTechnicalInfoCandidates is backed by the refresh queue's (due_at,
// media_id) index. The queue is maintained during catalog publication, so a
// batch never has to scan the catalog to discover uncached offers.
func (s *Store) DueTechnicalInfoCandidates(
	ctx context.Context,
	limit int,
	now time.Time,
) ([]technicalInfoCandidate, error) {
	return s.dueTechnicalInfoCandidates(ctx, limit, now, "")
}

func (s *Store) dueTechnicalInfoCandidates(ctx context.Context, limit int, now time.Time, contentType string) ([]technicalInfoCandidate, error) {
	if limit <= 0 || limit > maximumTechnicalInfoBatchSize {
		return nil, fmt.Errorf("technical info batch limit must be between 1 and %d", maximumTechnicalInfoBatchSize)
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	filter := ""
	args := []any{now.UTC().Truncate(time.Millisecond).UnixMilli()}
	if contentType != "" {
		if contentType != ContentMovie && contentType != ContentSeries {
			return nil, errors.New("unsupported technical info content type")
		}
		filter = " AND m.type=?"
		args = append(args, contentType)
	}
	args = append(args, limit)
	rows, err := s.db.QueryContext(ctx, `
		SELECT m.id, m.provider_id, m.remote_id, m.type, m.source_hash, q.attempt_count,
			m.name, m.logo_url, m.backdrop_url, m.genre, m.category_remote_id, m.locked
		FROM technical_info_refresh_queue q
		JOIN media m ON m.id=q.media_id
			AND m.provider_id=q.provider_id AND m.source_hash=q.source_hash
		JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
		WHERE q.due_at<=? AND m.type IN ('MOVIE', 'SERIES')`+filter+`
		ORDER BY q.priority DESC, q.due_at,
			CASE WHEN m.type='SERIES' THEN 0 ELSE 1 END,
			q.media_id
		LIMIT ?
	`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	candidates := make([]technicalInfoCandidate, 0, limit)
	for rows.Next() {
		var candidate technicalInfoCandidate
		var locked int
		if err := rows.Scan(
			&candidate.Media.ID, &candidate.Media.ProviderID, &candidate.Media.RemoteID,
			&candidate.Media.Type, &candidate.Media.SourceHash, &candidate.AttemptCount,
			&candidate.Media.Name, &candidate.Media.LogoURL, &candidate.Media.BackdropURL,
			&candidate.Media.Genre, &candidate.Media.CategoryRemoteID, &locked,
		); err != nil {
			return nil, err
		}
		// CacheEpisodes also persists the parent presentation and visibility
		// snapshot used by episode details and continuation cards.
		candidate.Media.Locked = intBool(locked)
		candidates = append(candidates, candidate)
	}
	return candidates, rows.Err()
}

// The overnight Temporal worker advances one durable queue entry at a time.
// Both provider I/O and the cache write are bounded by the server's own window.
func (s *Service) warmNextSeries(ctx context.Context, now time.Time) (probecontract.WarmResponse, error) {
	ctx, cancel, open := s.cfg.StreamProbes.Window.Context(ctx, now)
	defer cancel()
	if !open {
		return probecontract.WarmResponse{}, nil
	}
	return s.warmNextMetadata(ctx, now, ContentSeries)
}

func (s *Service) warmNextMovie(ctx context.Context, now time.Time, request probecontract.MovieWarmRequest) (probecontract.WarmResponse, error) {
	ctx, cancel, open, err := request.Context(ctx, s.cfg.StreamProbes.Window, now)
	defer cancel()
	if err != nil || !open {
		return probecontract.WarmResponse{}, err
	}
	return s.warmNextMetadata(ctx, now, ContentMovie)
}

func (s *Service) warmNextMetadata(ctx context.Context, now time.Time, contentType string) (probecontract.WarmResponse, error) {
	result := probecontract.WarmResponse{WindowOpen: true}
	if s.syncRunning.Load() {
		result.Busy = true
		return result, nil
	}
	if !s.vodDetailBatchRunning.CompareAndSwap(false, true) {
		result.Busy = true
		return result, nil
	}
	defer s.vodDetailBatchRunning.Store(false)
	candidates, err := s.store.dueTechnicalInfoCandidates(ctx, 1, now, contentType)
	if err != nil || len(candidates) == 0 {
		return result, err
	}
	candidate := candidates[0]
	if contentType == ContentSeries {
		// Register probing before CacheEpisodes advances the refresh due date.
		if _, err := s.store.RequestSeriesStreamProbes(ctx, []Media{candidate.Media}, 0, now); err != nil {
			return result, err
		}
	}
	result.Attempted = 1
	operation := "overnight_episode_warm"
	if contentType == ContentMovie {
		operation = "overnight_movie_warm"
		_, err = s.fetchAndCacheVODDetails(ctx, candidate.Media, s.vodDetailBatchSlots, technicalInfoMovieBatchTimeout)
	} else {
		err = s.refreshSeriesTechnicalInfo(ctx, candidate.Media)
	}
	if err != nil {
		if ctx.Err() != nil {
			return result, ctx.Err()
		}
		s.reportUpstreamFailure(operation, candidate.Media.ID, err)
		result.Failed = 1
		return result, s.store.DeferTechnicalInfoCandidate(ctx, candidate, time.Now())
	}
	result.Refreshed = 1
	return result, nil
}

func (s *Store) DeferTechnicalInfoCandidate(
	ctx context.Context,
	candidate technicalInfoCandidate,
	attemptedAt time.Time,
) error {
	if strings.TrimSpace(candidate.Media.ID) == "" || strings.TrimSpace(candidate.Media.SourceHash) == "" {
		return ErrVODDetailTargetNotFound
	}
	if attemptedAt.IsZero() {
		attemptedAt = time.Now().UTC()
	}
	backoff := technicalInfoRetryBase
	for attempt := 0; attempt < candidate.AttemptCount && backoff < technicalInfoRetryMaximum; attempt++ {
		backoff *= 2
		if backoff > technicalInfoRetryMaximum {
			backoff = technicalInfoRetryMaximum
		}
	}
	result, err := s.db.ExecContext(ctx, `
		UPDATE technical_info_refresh_queue
		SET due_at=?, attempt_count=attempt_count+1, last_attempt_at=?
		WHERE media_id=? AND provider_id=? AND source_hash=?
	`, attemptedAt.Add(backoff).UTC().Truncate(time.Millisecond).UnixMilli(),
		attemptedAt.UTC().Truncate(time.Millisecond).UnixMilli(), candidate.Media.ID,
		candidate.Media.ProviderID, candidate.Media.SourceHash)
	if err != nil {
		return err
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if changed == 0 {
		return ErrVODDetailTargetNotFound
	}
	return nil
}

// RequestTechnicalInfoRefresh makes an offer's durable refresh entry due no
// later than now after a viewer-triggered revalidation failed. Its attempt
// count is left to the batch, which applies backoff on its own failures. It
// reports false when the offer no longer has an entry for this catalog source.
func (s *Store) RequestTechnicalInfoRefresh(
	ctx context.Context,
	media Media,
	priority int,
	now time.Time,
) (bool, error) {
	if strings.TrimSpace(media.ID) == "" || strings.TrimSpace(media.SourceHash) == "" {
		return false, ErrVODDetailTargetNotFound
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	nowMS := now.UTC().Truncate(time.Millisecond).UnixMilli()
	result, err := s.db.ExecContext(ctx, `
		UPDATE technical_info_refresh_queue
		SET due_at=CASE WHEN due_at>? THEN ? ELSE due_at END,
			priority=CASE WHEN priority<? THEN ? ELSE priority END,
			last_attempt_at=?
		WHERE media_id=? AND provider_id=? AND source_hash=?
	`, nowMS, nowMS, priority, priority, nowMS, media.ID, media.ProviderID, media.SourceHash)
	if err != nil {
		return false, err
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return false, err
	}
	return changed > 0, nil
}

func (s *Store) TechnicalInfoCandidateDue(
	ctx context.Context,
	candidate technicalInfoCandidate,
	now time.Time,
) (bool, error) {
	if now.IsZero() {
		now = time.Now().UTC()
	}
	var due bool
	err := s.db.QueryRowContext(ctx, `
		SELECT EXISTS(
			SELECT 1 FROM technical_info_refresh_queue
			WHERE media_id=? AND provider_id=? AND source_hash=? AND due_at<=?
		)
	`, candidate.Media.ID, candidate.Media.ProviderID, candidate.Media.SourceHash,
		now.UTC().Truncate(time.Millisecond).UnixMilli()).Scan(&due)
	return due, err
}

// RunVODDetailBatch warms movie VOD details and series episode technical
// information outside request paths. Work is deliberately sequential, paced
// by technicalInfoBatchSpacing, and uses a dedicated one-slot background lane,
// leaving both established foreground movie-detail slots untouched.
func (s *Service) RunVODDetailBatch(ctx context.Context) (int, error) {
	result, err := s.runVODDetailBatch(ctx)
	return result.Refreshed, err
}

func (s *Service) runVODDetailBatch(ctx context.Context) (technicalInfoBatchResult, error) {
	var result technicalInfoBatchResult
	if s == nil || s.store == nil || s.upstream == nil {
		return result, errors.New("technical info batch is unavailable")
	}
	if s.syncRunning.Load() {
		result.Busy = true
		return result, nil
	}
	if !s.vodDetailBatchRunning.CompareAndSwap(false, true) {
		result.Busy = true
		return result, errTechnicalInfoBatchRunning
	}
	defer s.vodDetailBatchRunning.Store(false)

	candidates, err := s.store.DueTechnicalInfoCandidates(
		ctx, maximumTechnicalInfoBatchSize, time.Now().UTC(),
	)
	if err != nil {
		return result, err
	}
	result.Due = len(candidates)
	var batchErrors []error
	var lastCall time.Time
	failureStreak := 0
	for _, candidate := range candidates {
		if err := ctx.Err(); err != nil {
			return result, errors.Join(append(batchErrors, err)...)
		}
		due, dueErr := s.store.TechnicalInfoCandidateDue(ctx, candidate, time.Now().UTC())
		if dueErr != nil {
			batchErrors = append(batchErrors, dueErr)
			continue
		}
		if !due {
			continue
		}
		if err := s.waitForTechnicalInfoSpacing(ctx, lastCall); err != nil {
			return result, errors.Join(append(batchErrors, err)...)
		}
		lastCall = time.Now()
		var refreshErr error
		switch candidate.Media.Type {
		case ContentMovie:
			_, refreshErr = s.refreshVODDetailsInBatch(ctx, candidate.Media)
		case ContentSeries:
			refreshErr = s.refreshSeriesTechnicalInfo(ctx, candidate.Media)
		default:
			refreshErr = errors.New("unsupported technical info candidate type")
		}
		if refreshErr == nil {
			result.Refreshed++
			failureStreak = 0
			continue
		}
		result.Failed++
		s.reportUpstreamFailure("technical_info_batch", candidate.Media.ID, refreshErr)
		deferErr := s.store.DeferTechnicalInfoCandidate(
			ctx, candidate, time.Now().UTC(),
		)
		if deferErr != nil && !errors.Is(deferErr, ErrVODDetailTargetNotFound) {
			batchErrors = append(batchErrors, fmt.Errorf("defer technical info candidate: %w", deferErr))
		}
		batchErrors = append(batchErrors, refreshErr)
		if !providerUnavailable(refreshErr) {
			failureStreak = 0
			continue
		}
		if failureStreak++; failureStreak >= technicalInfoBatchFailureStreak {
			result.ProviderUnavailable = true
			batchErrors = append(batchErrors, fmt.Errorf("batch stopped after %d consecutive provider failures", failureStreak))
			break
		}
	}
	return result, errors.Join(batchErrors...)
}

// waitForTechnicalInfoSpacing delays the next background provider call until
// technicalInfoSpacing has passed since the previous one started.
func (s *Service) waitForTechnicalInfoSpacing(ctx context.Context, previous time.Time) error {
	if previous.IsZero() || s.technicalInfoSpacing <= 0 {
		return nil
	}
	wait := time.Until(previous.Add(s.technicalInfoSpacing))
	if wait <= 0 {
		return nil
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

func (s *Service) refreshSeriesTechnicalInfo(ctx context.Context, series Media) error {
	timeout := s.episodeFetchTimeout
	if timeout <= 0 || timeout > technicalInfoSeriesBatchTimeout {
		timeout = technicalInfoSeriesBatchTimeout
	}
	detailsCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	select {
	case s.vodDetailBatchSlots <- struct{}{}:
		defer func() { <-s.vodDetailBatchSlots }()
	case <-detailsCtx.Done():
		return wrapUpstreamTransportError("get_series_info", detailsCtx.Err())
	}
	episodes, err := s.upstream.SeriesEpisodes(detailsCtx, series.RemoteID)
	if err != nil {
		return err
	}
	if err := s.store.CacheEpisodes(detailsCtx, series, episodes); err != nil {
		return err
	}
	// Not enqueueSeriesEnrichment: its details-priority probe request
	// promotes this same series' refresh again, so every background refresh
	// re-queued itself ahead of all movies and the lane never left a few
	// hundred series. Probing is requested by searches, detail views and the
	// overnight warmer, and CacheEpisodes re-queues probes a series already has.
	s.enqueueSeriesCollectionWork(detailsCtx, series, episodes)
	return nil
}

// runTechnicalInfoBackfill is the background lane's scheduler. It runs a
// batch when woken (startup, a search or details request that promoted
// refreshes) or when its timer fires. A full batch that worked through its
// rows means more is due, so the next one follows after the call spacing;
// otherwise, or when the provider stopped answering, the lane rests for the
// batch interval. Only this loop starts scheduled batches, so they never
// overlap one another.
func (s *Service) runTechnicalInfoBackfill(ctx context.Context) {
	timer := time.NewTimer(technicalInfoBatchInterval)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		case <-s.technicalInfoWake:
		}
		timer.Reset(s.runTechnicalInfoBackfillBatch(ctx))
	}
}

// runTechnicalInfoBackfillBatch runs one batch and returns the delay before
// the next one.
func (s *Service) runTechnicalInfoBackfillBatch(ctx context.Context) time.Duration {
	started := time.Now()
	result, err := s.runVODDetailBatch(ctx)
	switch {
	case result.Busy || errors.Is(err, context.Canceled):
	case err != nil:
		log.Printf("technical info batch failed: refreshed=%d failed=%d: %v",
			result.Refreshed, result.Failed, redactError(err))
	case result.Refreshed > 0:
		log.Printf("technical info batch completed: refreshed=%d duration=%s",
			result.Refreshed, time.Since(started).Round(time.Millisecond))
	}
	return s.technicalInfoBackfillDelay(result)
}

func (s *Service) technicalInfoBackfillDelay(result technicalInfoBatchResult) time.Duration {
	// Failed rows were deferred, so the next batch reads new ones.
	attempted := result.Refreshed + result.Failed
	if !result.Busy && !result.ProviderUnavailable && result.Due == maximumTechnicalInfoBatchSize && attempted > 0 {
		return max(s.technicalInfoSpacing, 0)
	}
	return technicalInfoBatchInterval
}

// wakeTechnicalInfoBackfill asks the background lane to look for due work
// now. It never blocks; a wake already pending covers this one.
func (s *Service) wakeTechnicalInfoBackfill() {
	select {
	case s.technicalInfoWake <- struct{}{}:
	default:
	}
}
