package main

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// Genre classification asks a language model for the genres of movies and
// series that TMDB and the provider leave unknown, and of live channels no
// genre rule files. The catalog picks the titles and stores the answers; the
// recommendation worker holds the model credential and answers one batch per
// Temporal workflow (genre_classification_temporal.go). Answers for titles are
// metadata facts of source "ai", below TMDB's; answers for channels are kept
// by channel name in live_channel_genres. Account catalogs do not run it.

const (
	genreClassificationSource     = "ai"
	genreClassificationConfidence = 0.6 // TMDB's matches are 0.92 to 1.
	genreClassificationFactTTL    = 365 * 24 * time.Hour
	genreClassificationStartDelay = 5 * time.Minute
	genreClassificationSpacing    = 20 * time.Second
	genreClassificationRetryDelay = 5 * time.Minute
	genreClassificationIdleDelay  = time.Hour
	// Without TMDB discovery a work is asked about once it is this old.
	genreClassificationMinimumAge = 3 * 24 * time.Hour
	// Candidates are read this many batches at a time, up to this many
	// pages, so works TMDB has not tried yet do not starve the ones it has.
	genreClassificationCandidateBatches = 25
	genreClassificationCandidatePages   = 10
	// The live directory is rebuilt with new channel answers at most this
	// often while a backlog lasts, and when it ends.
	genreClassificationLiveRebuild = time.Hour
)

type genreClassifier struct {
	cfg     GenreClassificationConfig
	version string
	runner  genreClassificationRunner
	// With TMDB discovery on, a work is asked about only after TMDB's
	// enrichment of it finished.
	tmdbDiscovery bool
	preferLive    bool
	limitLogged   time.Time
	liveRebuiltAt time.Time
}

func newGenreClassifier(cfg Config, runner genreClassificationRunner) *genreClassifier {
	return &genreClassifier{
		cfg: cfg.GenreClassification, runner: runner,
		version:       genreClassifierVersion(cfg.GenreClassification.Model, cfg.GenreClassification.ReasoningEffort),
		tmdbDiscovery: cfg.MetadataEnrichment.TMDB.DiscoveryEnabled(),
	}
}

// budget persists the daily batch limit with the metadata source budgets, so
// a restart does not reset it; its counts show in /v1/status.
func (g *genreClassifier) budget() MetadataSourceDescriptor {
	return MetadataSourceDescriptor{
		Name: genreClassificationSource, RequestsPerMinute: 10,
		DailyRequestBudget: g.cfg.DailyBatchLimit, RequestCost: 1,
	}
}

// runGenreClassification classifies batches until the day's limit, then
// waits for the next UTC day. It starts after the startup genre refresh.
func (s *Service) runGenreClassification(ctx context.Context) {
	timer := time.NewTimer(genreClassificationStartDelay)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		timer.Reset(s.runGenreClassificationBatch(ctx))
	}
}

// runGenreClassificationBatch classifies one batch, alternating titles and
// live channels, and returns the delay before the next.
func (s *Service) runGenreClassificationBatch(ctx context.Context) time.Duration {
	g := s.genreClassifier
	modes := []string{genreClassificationModeTitles, genreClassificationModeLive}
	if g.preferLive {
		modes[0], modes[1] = modes[1], modes[0]
	}
	now := time.Now().UTC()
	for _, mode := range modes {
		var input genreClassificationInput
		var keys []string
		var err error
		if mode == genreClassificationModeTitles {
			input, keys, err = s.genreTitleBatch(ctx, now)
		} else {
			input, keys, err = s.genreLiveBatch(ctx)
		}
		if err != nil {
			if !errors.Is(err, context.Canceled) {
				log.Printf("event=genre_classification mode=%s error=%q", mode, redactError(err))
			}
			return genreClassificationRetryDelay
		}
		if len(input.Items) == 0 {
			continue
		}
		retryAfter, err := s.store.reserveMetadataSourceRequest(ctx, g.budget(), now)
		if err != nil {
			log.Printf("event=genre_classification mode=%s error=%q", mode, redactError(err))
			return genreClassificationRetryDelay
		}
		if retryAfter > 0 {
			if day := utcDayStart(now); !g.limitLogged.Equal(day) {
				g.limitLogged = day
				log.Printf("event=genre_classification daily_batch_limit=%d reached next_in=%s",
					g.cfg.DailyBatchLimit, retryAfter.Round(time.Minute))
			}
			return retryAfter
		}
		g.preferLive = mode == genreClassificationModeTitles
		started := time.Now()
		output, err := g.runner.Classify(ctx, input)
		if err != nil {
			_ = s.store.recordMetadataSourceOutcome(context.WithoutCancel(ctx), genreClassificationSource, false, "CLASSIFICATION_FAILED", time.Now())
			log.Printf("event=genre_classification mode=%s items=%d error=%q", mode, len(input.Items), redactError(err))
			return genreClassificationRetryDelay
		}
		output.Items = alignGenreClassification(input, output.Items)
		if mode == genreClassificationModeTitles {
			err = s.storeGenreTitleAnswers(ctx, input, keys, output.Items, time.Now().UTC())
		} else {
			err = s.storeGenreLiveAnswers(ctx, input, keys, output.Items, time.Now().UTC())
		}
		if err != nil {
			log.Printf("event=genre_classification mode=%s items=%d error=%q", mode, len(input.Items), redactError(err))
			return genreClassificationRetryDelay
		}
		_ = s.store.recordMetadataSourceOutcome(ctx, genreClassificationSource, true, "", time.Now())
		unsure := 0
		for _, answer := range output.Items {
			if len(answer.Genres) == 0 {
				unsure++
			}
		}
		log.Printf("event=genre_classification mode=%s items=%d classified=%d unsure=%d unanswered=%d input_tokens=%d output_tokens=%d duration=%s",
			mode, len(input.Items), len(output.Items)-unsure, unsure, len(input.Items)-len(output.Items),
			output.InputTokens, output.OutputTokens, time.Since(started).Round(time.Millisecond))
		return genreClassificationSpacing
	}
	return genreClassificationIdleDelay
}

// genreTitleCandidate is a work whose genres are still unknown and its best
// visible copy.
type genreTitleCandidate struct {
	workID    string
	mediaID   string
	category  string
	createdAt int64
}

// genreTitleBatch picks the next works to classify: genres unknown, no answer
// from this model version, TMDB done with them, best copy unlocked and
// visible; the most popular and most recently added first. keys holds each
// item's work ID.
func (s *Service) genreTitleBatch(ctx context.Context, now time.Time) (genreClassificationInput, []string, error) {
	g := s.genreClassifier
	input := genreClassificationInput{Version: g.version, Mode: genreClassificationModeTitles, BatchTimeout: g.cfg.BatchTimeout}
	pageSize := g.cfg.BatchSize * genreClassificationCandidateBatches
	chosen := make([]genreTitleCandidate, 0, g.cfg.BatchSize)
	for page := 0; page < genreClassificationCandidatePages && len(chosen) < g.cfg.BatchSize; page++ {
		candidates, err := s.store.genreTitleCandidates(ctx, g.version, now, pageSize, page*pageSize)
		if err != nil || len(candidates) == 0 {
			return input, nil, err
		}
		attempted, err := s.store.tmdbEnrichmentFinished(ctx, candidates)
		if err != nil {
			return input, nil, err
		}
		for _, candidate := range candidates {
			old := candidate.createdAt <= now.Add(-genreClassificationMinimumAge).UnixMilli()
			if attempted[candidate.workID] || (!g.tmdbDiscovery && old) {
				chosen = append(chosen, candidate)
				if len(chosen) == g.cfg.BatchSize {
					break
				}
			}
		}
		if len(candidates) < pageSize {
			break
		}
	}
	if len(chosen) == 0 {
		return input, nil, nil
	}
	mediaIDs := make([]string, len(chosen))
	for index, candidate := range chosen {
		mediaIDs[index] = candidate.mediaID
	}
	media, err := s.store.genreClassificationMedia(ctx, mediaIDs)
	if err != nil {
		return input, nil, err
	}
	var targets []vodDetailCacheTarget
	for _, item := range media {
		if item.Type == ContentMovie {
			targets = append(targets, vodDetailCacheTarget{MediaID: item.ID, SourceHash: item.SourceHash})
		}
	}
	details, err := s.store.CachedVODDetailsForMedia(ctx, targets, now)
	if err != nil {
		return input, nil, err
	}
	var keys []string
	for _, candidate := range chosen {
		item, found := media[candidate.mediaID]
		if !found {
			continue
		}
		input.Items = append(input.Items, genreTitleItem(strconv.Itoa(len(input.Items)+1), item, candidate.category, details[item.ID].Details))
		keys = append(keys, candidate.workID)
	}
	return input, keys, nil
}

func (s *Store) genreTitleCandidates(ctx context.Context, version string, now time.Time, limit, offset int) ([]genreTitleCandidate, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT gs.work_key, gs.media_id, COALESCE(c.name, ''), w.created_at
		FROM media_genre_state gs
		JOIN content_works w ON w.work_id=gs.work_key
		JOIN media m ON m.id=gs.media_id
		JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
		LEFT JOIN categories c ON c.provider_id=m.provider_id AND c.type=m.type
			AND c.remote_id=m.category_remote_id AND c.generation=p.generation
		WHERE gs.genres='' AND gs.copy_rank=1 AND m.locked=0 AND m.hidden=0
			AND NOT EXISTS(
				SELECT 1 FROM metadata_facts f
				WHERE f.work_id=gs.work_key AND f.field='genres' AND f.source=? AND f.source_version=?
					AND (f.expires_at IS NULL OR f.expires_at>?)
			)
		ORDER BY w.popularity DESC, m.added_at IS NULL, m.added_at DESC, gs.work_key
		LIMIT ? OFFSET ?`, genreClassificationSource, version, now.UnixMilli(), limit, offset)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var candidates []genreTitleCandidate
	for rows.Next() {
		var candidate genreTitleCandidate
		if err := rows.Scan(&candidate.workID, &candidate.mediaID, &candidate.category, &candidate.createdAt); err != nil {
			return nil, err
		}
		candidates = append(candidates, candidate)
	}
	return candidates, rows.Err()
}

// genreTitleItem is what the model reads about one title: no URL, no
// credential, nothing about the household.
func genreTitleItem(id string, media Media, category string, details VODDetails) genreClassificationItem {
	title := strings.TrimSpace(media.Presentation.DisplayTitle)
	if title == "" {
		title = strings.TrimSpace(media.Name)
	}
	item := genreClassificationItem{
		ID: id, Title: boundedUTF8(title, maximumGenreClassificationText),
		Type:          strings.ToLower(media.Type),
		ProviderGenre: boundedUTF8(firstNonBlank(media.Genre, details.Genre), maximumGenreClassificationText),
		Category:      boundedUTF8(firstNonBlank(category, media.Metadata["xtream:category_names"]), maximumGenreClassificationText),
		Language:      boundedUTF8(media.Metadata["original_language"], maximumGenreClassificationText),
		Country:       boundedUTF8(media.Presentation.Country, maximumGenreClassificationText),
	}
	if name := strings.TrimSpace(media.Name); name != title {
		item.ProviderTitle = boundedUTF8(name, maximumGenreClassificationText)
	}
	switch {
	case media.Year != nil && *media.Year > 0:
		item.Year = *media.Year
	case media.Presentation.Year != nil:
		item.Year = *media.Presentation.Year
	case details.Year != nil:
		item.Year = *details.Year
	}
	plot := strings.Join(strings.Fields(firstNonBlank(media.Plot, details.Plot)), " ")
	if utf8.RuneCountInString(plot) > maximumGenreClassificationPlot {
		plot = string([]rune(plot)[:maximumGenreClassificationPlot])
	}
	item.Plot = plot
	return item
}

// tmdbEnrichmentFinished reports the works whose TMDB enrichment finished
// (matched or not) and is not queued again.
func (s *Store) tmdbEnrichmentFinished(ctx context.Context, candidates []genreTitleCandidate) (map[string]bool, error) {
	byKey := make(map[string]string, len(candidates))
	keys := make([]string, 0, len(candidates))
	for _, candidate := range candidates {
		key := metadataEnrichmentDedupKey(tmdbMetadataSourceName, []string{candidate.workID})
		byKey[key] = candidate.workID
		keys = append(keys, key)
	}
	finished := make(map[string]bool, len(candidates))
	pending := make(map[string]bool)
	for start := 0; start < len(keys); start += mediaGenreWriteBatch {
		batch := keys[start:min(start+mediaGenreWriteBatch, len(keys))]
		rows, err := s.db.QueryContext(ctx, `
			SELECT dedup_key, state FROM workflow_jobs
			WHERE job_type=? AND dedup_key IN (`+placeholders(len(batch))+`)`,
			append([]any{MetadataEnrichmentWorkflowJobType}, stringArguments(batch)...)...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var key string
			var state WorkflowJobState
			if err := rows.Scan(&key, &state); err != nil {
				_ = rows.Close()
				return nil, err
			}
			switch state {
			case WorkflowJobSucceeded, WorkflowJobDead:
				finished[byKey[key]] = true
			default:
				pending[byKey[key]] = true
			}
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	for workID := range pending {
		delete(finished, workID)
	}
	return finished, nil
}

func (s *Store) genreClassificationMedia(ctx context.Context, ids []string) (map[string]Media, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT `+mediaSelectColumns+`
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
		WHERE m.id IN (`+placeholders(len(ids))+`)`, stringArguments(ids)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make(map[string]Media, len(ids))
	for rows.Next() {
		media, err := scanMedia(rows)
		if err != nil {
			return nil, err
		}
		result[media.ID] = media
	}
	return result, rows.Err()
}

// genreFactName is how a genre id is stored in an "ai" genres fact: the
// English name TMDB uses where it has one, so recommendations compare them.
func genreFactName(id string) string {
	if id == "science_fiction" {
		return "Science Fiction"
	}
	return mediaGenreName(id)
}

// storeGenreTitleAnswers stores each answer as the work's "ai" genres fact; an
// empty list records that the model was unsure, so it is not asked again.
func (s *Service) storeGenreTitleAnswers(ctx context.Context, input genreClassificationInput, workIDs []string, answers []genreClassificationAnswer, now time.Time) error {
	byID := make(map[string]string, len(input.Items))
	for index, item := range input.Items {
		byID[item.ID] = workIDs[index]
	}
	expiresAt := now.Add(genreClassificationFactTTL)
	facts := make([]MetadataFact, 0, len(answers))
	for _, answer := range answers {
		names := make([]string, 0, len(answer.Genres))
		for _, id := range answer.Genres {
			names = append(names, genreFactName(id))
		}
		value, err := json.Marshal(names)
		if err != nil {
			return err
		}
		facts = append(facts, MetadataFact{
			WorkID: byID[answer.ID], Field: MetadataGenres, ValueJSON: value,
			Source: genreClassificationSource, SourceVersion: input.Version,
			Confidence: genreClassificationConfidence, ObservedAt: now, ExpiresAt: &expiresAt,
		})
	}
	_, err := s.store.UpsertMetadataFacts(ctx, facts)
	return err
}

// genreLiveBatch picks the next channels to classify: those the live
// directory files under the default genre for want of a rule, without an
// answer from this model version. keys holds each item's channel name key.
func (s *Service) genreLiveBatch(ctx context.Context) (genreClassificationInput, []string, error) {
	g := s.genreClassifier
	input := genreClassificationInput{Version: g.version, Mode: genreClassificationModeLive, BatchTimeout: g.cfg.BatchTimeout}
	directory := s.liveDirectory.Load()
	if directory == nil {
		return input, nil, nil
	}
	var keys []string
	pending := directory.unclassified
	for len(pending) > 0 && len(input.Items) < g.cfg.BatchSize {
		batch := pending[:min(mediaGenreWriteBatch, len(pending))]
		pending = pending[len(batch):]
		arguments := []any{g.version}
		for _, channel := range batch {
			arguments = append(arguments, channel.Key)
		}
		rows, err := s.store.db.QueryContext(ctx, `
			SELECT channel_key FROM live_channel_genres
			WHERE source_version=? AND channel_key IN (`+placeholders(len(batch))+`)`, arguments...)
		if err != nil {
			return input, nil, err
		}
		answered := make(map[string]bool)
		for rows.Next() {
			var key string
			if err := rows.Scan(&key); err != nil {
				_ = rows.Close()
				return input, nil, err
			}
			answered[key] = true
		}
		if err := rows.Close(); err != nil {
			return input, nil, err
		}
		for _, channel := range batch {
			if answered[channel.Key] || len(input.Items) == g.cfg.BatchSize {
				continue
			}
			input.Items = append(input.Items, genreClassificationItem{
				ID: strconv.Itoa(len(input.Items) + 1), Title: boundedUTF8(channel.Name, maximumGenreClassificationText),
				Category: boundedUTF8(channel.Category, maximumGenreClassificationText),
				Region:   boundedUTF8(channel.Region, maximumGenreClassificationText),
			})
			keys = append(keys, channel.Key)
		}
	}
	return input, keys, nil
}

// storeGenreLiveAnswers keeps each channel's answer, "" when the model was
// unsure. The live directory reads them when it is next rebuilt.
func (s *Service) storeGenreLiveAnswers(ctx context.Context, input genreClassificationInput, keys []string, answers []genreClassificationAnswer, now time.Time) error {
	if len(answers) == 0 {
		return nil
	}
	byID := make(map[string]string, len(input.Items))
	for index, item := range input.Items {
		byID[item.ID] = keys[index]
	}
	arguments := make([]any, 0, len(answers)*4)
	for _, answer := range answers {
		genre := ""
		if len(answer.Genres) > 0 {
			genre = answer.Genres[0]
		}
		arguments = append(arguments, byID[answer.ID], genre, input.Version, now.UnixMilli())
	}
	if _, err := s.store.db.ExecContext(ctx, `
		INSERT INTO live_channel_genres(channel_key, genre, source_version, updated_at) VALUES `+
		strings.TrimSuffix(strings.Repeat("(?, ?, ?, ?),", len(answers)), ",")+`
		ON CONFLICT(channel_key) DO UPDATE SET
			genre=excluded.genre, source_version=excluded.source_version, updated_at=excluded.updated_at`,
		arguments...); err != nil {
		return err
	}
	g := s.genreClassifier
	if len(input.Items) < g.cfg.BatchSize || now.Sub(g.liveRebuiltAt) >= genreClassificationLiveRebuild {
		g.liveRebuiltAt = now
		s.queueLiveKindRefresh("genre-classification")
	}
	return nil
}

// liveChannelModelGenres are the genres the model gave channel name keys.
func (s *Store) liveChannelModelGenres(ctx context.Context) (map[string]string, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT channel_key, genre FROM live_channel_genres WHERE genre<>''`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	genres := make(map[string]string)
	for rows.Next() {
		var key, genre string
		if err := rows.Scan(&key, &genre); err != nil {
			return nil, err
		}
		if liveDirectoryGenreKnown(genre) {
			genres[key] = genre
		}
	}
	return genres, rows.Err()
}
