package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	MediaSegmentWorkflowSource         = "media_segments"
	MediaSegmentResolveWorkflowJobType = "media_segments_resolve_season"
	MediaSegmentAnalyzeWorkflowJobType = "media_segments_analyze_season"
	mediaSegmentResolveAlgorithm       = "media-segment-resolve-v2"
	mediaSegmentAnalyzeAlgorithm       = "media-segment-analyze-v1"
)

type MediaSegmentPipeline struct {
	store    *Store
	config   MediaSegmentConfig
	analyzer *mediaSegmentAnalyzerClient
	tmdb     *tmdbExternalIDClient
	now      func() time.Time
}

type mediaSegmentResolveHandler struct{ pipeline *MediaSegmentPipeline }
type mediaSegmentAnalyzeHandler struct{ pipeline *MediaSegmentPipeline }

type mediaSegmentSeasonInput struct {
	SeriesID         string `json:"series_id"`
	SeriesIMDbID     string `json:"series_imdb_id,omitempty"`
	SeriesTMDBID     string `json:"series_tmdb_id,omitempty"`
	SeasonNumber     int    `json:"season_number"`
	EpisodeSetSHA256 string `json:"episode_set_sha256"`
	SkipDBSHA256     string `json:"skipdb_sha256,omitempty"`
}

func NewMediaSegmentPipeline(store *Store, config MediaSegmentConfig) (*MediaSegmentPipeline, error) {
	if store == nil || store.db == nil {
		return nil, errors.New("media segment pipeline store is required")
	}
	if !config.SkipDB.Enabled && !config.Analyzer.Enabled {
		return nil, nil
	}
	pipeline := &MediaSegmentPipeline{store: store, config: config, now: time.Now}
	if config.SkipDB.Enabled && strings.TrimSpace(config.SkipDB.TMDBReadToken) != "" {
		pipeline.tmdb = newTMDBExternalIDClient(config.SkipDB.TMDBReadToken)
	}
	if config.Analyzer.Enabled {
		pipeline.analyzer = newMediaSegmentAnalyzerClient(config.Analyzer)
	}
	return pipeline, nil
}

func (p *MediaSegmentPipeline) Handlers() []WorkflowHandler {
	return []WorkflowHandler{
		mediaSegmentResolveHandler{pipeline: p},
		mediaSegmentAnalyzeHandler{pipeline: p},
	}
}

func (p *MediaSegmentPipeline) EnqueueSeries(ctx context.Context, series Media, episodes []Episode) error {
	if p == nil || len(episodes) == 0 {
		return nil
	}
	snapshotSHA := ""
	if p.config.SkipDB.Enabled {
		snapshot, err := p.store.SkipDBSnapshot(ctx)
		if err != nil {
			return err
		}
		if snapshot != nil {
			snapshotSHA = snapshot.SourceSHA256
		}
	}
	bySeason := make(map[int][]Episode)
	for _, episode := range episodes {
		if episode.SeriesID == series.ID && episode.EpisodeNumber > 0 && episode.SeasonNumber >= 0 {
			bySeason[episode.SeasonNumber] = append(bySeason[episode.SeasonNumber], episode)
		}
	}
	seasons := make([]int, 0, len(bySeason))
	for season := range bySeason {
		seasons = append(seasons, season)
	}
	sort.Ints(seasons)
	imdbID, tmdbID := mediaSegmentSeriesIDs(series)
	for _, season := range seasons {
		input := mediaSegmentSeasonInput{
			SeriesID: series.ID, SeriesIMDbID: imdbID,
			SeriesTMDBID:     tmdbID,
			SeasonNumber:     season,
			EpisodeSetSHA256: mediaSegmentEpisodeSetHash(bySeason[season]),
			SkipDBSHA256:     snapshotSHA,
		}
		_, _, err := p.store.EnqueueWorkflowJob(ctx, EnqueueWorkflowJob{
			JobType: MediaSegmentResolveWorkflowJobType, Source: MediaSegmentWorkflowSource,
			DedupKey: "series:" + series.ID + ":season:" + strconv.Itoa(season),
			Input:    input, AlgorithmVersion: mediaSegmentResolveAlgorithm, MaxAttempts: 8,
		})
		if err != nil {
			return err
		}
	}
	return nil
}

func (h mediaSegmentResolveHandler) JobType() string { return MediaSegmentResolveWorkflowJobType }

func (h mediaSegmentResolveHandler) HandleWorkflowJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	input, err := decodeMediaSegmentSeasonInput(job.InputJSON)
	if err != nil {
		return mediaSegmentWorkflowFailure("INVALID_RESOLVE_INPUT", "media segment resolve input is invalid", true, 0)
	}
	series, episodes, current, err := h.pipeline.loadSeason(ctx, input)
	if err != nil {
		return mediaSegmentWorkflowFailure("PERSISTENCE_ERROR", "media segment season could not be loaded", false, time.Second)
	}
	if series == nil || len(episodes) == 0 {
		return nil
	}
	if !current {
		if err := h.pipeline.EnqueueSeries(ctx, *series, episodes); err != nil {
			return mediaSegmentWorkflowFailure("REQUEUE_ERROR", "current media segment season could not be enqueued", false, time.Second)
		}
		return nil
	}
	imdbID, resolveErr := h.pipeline.resolveSeriesIMDbID(ctx, *series)
	if resolveErr != nil {
		return mediaSegmentIdentityFailure(resolveErr)
	}
	needsAnalyzer := false
	for _, episode := range episodes {
		identity := mediaSegmentIdentity{
			MediaID: episode.ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID,
			SeriesTitle: series.Name, IMDbID: imdbID, SeasonNumber: episode.SeasonNumber,
			EpisodeNumber: episode.EpisodeNumber,
		}
		match := skipDBEpisodeMatch{CoveredTypes: make(map[string]bool)}
		if h.pipeline.config.SkipDB.Enabled && validIMDbID.MatchString(imdbID) {
			duration := int64(0)
			if episode.DurationMS != nil {
				duration = *episode.DurationMS
			}
			match, err = h.pipeline.store.MatchSkipDBEpisode(
				ctx, imdbID, episode.SeasonNumber, episode.EpisodeNumber, duration, h.pipeline.now(),
			)
			if err != nil {
				return mediaSegmentWorkflowFailure("SKIPDB_MATCH_ERROR", "local SkipDB snapshot could not be matched", false, time.Second)
			}
		}
		if h.pipeline.config.SkipDB.Enabled {
			if err := h.pipeline.store.ReplaceMediaSegments(
				ctx, identity, MediaSegmentSourceSkipDB, match.Segments, h.pipeline.now(),
			); err != nil {
				return mediaSegmentWorkflowFailure("PERSISTENCE_ERROR", "SkipDB media segments could not be stored", false, time.Second)
			}
			if err := h.pipeline.store.DeleteMediaSegmentTypes(
				ctx, episode.ID, MediaSegmentSourceIntroSkipper, match.CoveredTypes,
			); err != nil {
				return mediaSegmentWorkflowFailure("PERSISTENCE_ERROR", "superseded analyzed media segments could not be removed", false, time.Second)
			}
		}
		if !match.CoveredTypes[MediaSegmentIntro] || !match.CoveredTypes[MediaSegmentOutro] {
			needsAnalyzer = true
		}
	}
	if needsAnalyzer && h.pipeline.analyzer != nil && len(episodes) >= 2 {
		if _, _, err := h.pipeline.enqueueAnalyzer(ctx, input); err != nil {
			return mediaSegmentWorkflowFailure("ANALYZER_ENQUEUE_ERROR", "private media analyzer could not be enqueued", false, time.Second)
		}
	}
	return nil
}

func (h mediaSegmentAnalyzeHandler) JobType() string { return MediaSegmentAnalyzeWorkflowJobType }

func (h mediaSegmentAnalyzeHandler) HandleWorkflowJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	if h.pipeline.analyzer == nil {
		return nil
	}
	input, err := decodeMediaSegmentSeasonInput(job.InputJSON)
	if err != nil {
		return mediaSegmentWorkflowFailure("INVALID_ANALYZER_INPUT", "media analyzer input is invalid", true, 0)
	}
	series, episodes, current, err := h.pipeline.loadSeason(ctx, input)
	if err != nil {
		return mediaSegmentWorkflowFailure("PERSISTENCE_ERROR", "media analyzer season could not be loaded", false, time.Second)
	}
	if series == nil || len(episodes) < 2 {
		return nil
	}
	if !current {
		if err := h.pipeline.EnqueueSeries(ctx, *series, episodes); err != nil {
			return mediaSegmentWorkflowFailure("REQUEUE_ERROR", "current media analyzer season could not be enqueued", false, time.Second)
		}
		return nil
	}
	imdbID, resolveErr := h.pipeline.resolveSeriesIMDbID(ctx, *series)
	if resolveErr != nil {
		return mediaSegmentIdentityFailure(resolveErr)
	}
	request := analyzerSeasonRequest{
		RequestID: job.InputHash, SeriesID: series.ID, SeriesTitle: series.Name,
		IMDbID: imdbID, SeasonNumber: input.SeasonNumber,
		Episodes: make([]analyzerEpisodeRequest, 0, len(episodes)),
	}
	for _, episode := range episodes {
		duration := int64(0)
		if episode.DurationMS != nil {
			duration = *episode.DurationMS
		}
		request.Episodes = append(request.Episodes, analyzerEpisodeRequest{
			MediaID: episode.ID, EpisodeNumber: episode.EpisodeNumber,
			StreamURL: episode.StreamURL, DurationMS: duration, Headers: episode.Headers,
		})
	}
	results, err := h.pipeline.analyzer.analyzeSeason(ctx, request)
	if err != nil {
		var dependency *mediaSegmentDependencyError
		if errors.As(err, &dependency) {
			return mediaSegmentWorkflowFailure(dependency.Category, dependency.Message,
				dependency.Permanent, dependency.RetryAfter)
		}
		return mediaSegmentWorkflowFailure("ANALYZER_ERROR", "private media analyzer failed", false, time.Second)
	}
	for _, episode := range episodes {
		segments := results[episode.ID]
		if h.pipeline.config.SkipDB.Enabled && validIMDbID.MatchString(imdbID) {
			duration := int64(0)
			if episode.DurationMS != nil {
				duration = *episode.DurationMS
			}
			match, matchErr := h.pipeline.store.MatchSkipDBEpisode(
				ctx, imdbID, episode.SeasonNumber, episode.EpisodeNumber, duration, h.pipeline.now(),
			)
			if matchErr != nil {
				return mediaSegmentWorkflowFailure("SKIPDB_MATCH_ERROR", "local SkipDB coverage could not be checked", false, time.Second)
			}
			filtered := segments[:0]
			for _, segment := range segments {
				if !match.CoveredTypes[strings.ToUpper(segment.Type)] {
					filtered = append(filtered, segment)
				}
			}
			segments = filtered
		}
		identity := mediaSegmentIdentity{
			MediaID: episode.ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID,
			SeriesTitle: series.Name, IMDbID: imdbID, SeasonNumber: episode.SeasonNumber,
			EpisodeNumber: episode.EpisodeNumber,
		}
		if err := h.pipeline.store.ReplaceMediaSegments(
			ctx, identity, MediaSegmentSourceIntroSkipper, segments, h.pipeline.now(),
		); err != nil {
			return mediaSegmentWorkflowFailure("PERSISTENCE_ERROR", "analyzed media segments could not be stored", false, time.Second)
		}
	}
	return nil
}

func (p *MediaSegmentPipeline) enqueueAnalyzer(
	ctx context.Context,
	input mediaSegmentSeasonInput,
) (WorkflowJob, bool, error) {
	return p.store.EnqueueWorkflowJob(ctx, EnqueueWorkflowJob{
		JobType: MediaSegmentAnalyzeWorkflowJobType, Source: MediaSegmentWorkflowSource,
		DedupKey: "series:" + input.SeriesID + ":season:" + strconv.Itoa(input.SeasonNumber),
		Input:    input, AlgorithmVersion: mediaSegmentAnalyzeAlgorithm + ":" + p.config.Analyzer.AlgorithmVersion,
		MaxAttempts: 4,
	})
}

func (p *MediaSegmentPipeline) loadSeason(
	ctx context.Context,
	input mediaSegmentSeasonInput,
) (*Media, []Episode, bool, error) {
	series, err := p.store.MediaByID(ctx, input.SeriesID)
	if err != nil || series == nil {
		return series, nil, false, err
	}
	allEpisodes, err := p.store.EpisodesForSeries(ctx, input.SeriesID)
	if err != nil {
		return nil, nil, false, err
	}
	episodes := make([]Episode, 0, len(allEpisodes))
	for _, episode := range allEpisodes {
		if episode.SeasonNumber == input.SeasonNumber {
			episodes = append(episodes, episode)
		}
	}
	currentSHA := ""
	if p.config.SkipDB.Enabled {
		snapshot, snapshotErr := p.store.SkipDBSnapshot(ctx)
		if snapshotErr != nil {
			return nil, nil, false, snapshotErr
		}
		if snapshot != nil {
			currentSHA = snapshot.SourceSHA256
		}
	}
	imdbID, tmdbID := mediaSegmentSeriesIDs(*series)
	current := mediaSegmentEpisodeSetHash(episodes) == input.EpisodeSetSHA256 &&
		currentSHA == input.SkipDBSHA256 && imdbID == input.SeriesIMDbID && tmdbID == input.SeriesTMDBID
	return series, episodes, current, nil
}

// mediaSegmentSeriesIDs returns the series identities a season job carries.
// A value the job input would reject, such as the provider's TMDB "0", is
// left empty, so the job runs without it instead of failing permanently.
func mediaSegmentSeriesIDs(series Media) (imdbID, tmdbID string) {
	imdbID = strings.TrimSpace(series.ExternalIDs["imdb"])
	if !validIMDbID.MatchString(imdbID) {
		imdbID = ""
	}
	tmdbID = strings.TrimSpace(series.ExternalIDs["tmdb"])
	if !validTMDBID.MatchString(tmdbID) {
		tmdbID = ""
	}
	return imdbID, tmdbID
}

func (p *MediaSegmentPipeline) resolveSeriesIMDbID(ctx context.Context, series Media) (string, error) {
	if imdbID := strings.ToLower(strings.TrimSpace(series.ExternalIDs["imdb"])); validIMDbID.MatchString(imdbID) {
		return imdbID, nil
	}
	tmdbID := strings.TrimSpace(series.ExternalIDs["tmdb"])
	if !validTMDBID.MatchString(tmdbID) {
		return "", nil
	}
	cached, err := p.store.IMDbIDForTMDB(ctx, ContentSeries, tmdbID)
	if err != nil {
		return "", err
	}
	if validIMDbID.MatchString(cached) {
		return cached, nil
	}
	if p.tmdb == nil {
		return "", nil
	}
	imdbID, found, err := p.tmdb.imdbID(ctx, ContentSeries, tmdbID)
	if err != nil || !found {
		return "", err
	}
	if err := p.store.StoreTMDBIMDbMapping(ctx, ContentSeries, tmdbID, imdbID, p.now()); err != nil {
		return "", err
	}
	return imdbID, nil
}

func (p *MediaSegmentPipeline) EnqueueCachedSeriesBackfill(ctx context.Context) (int, error) {
	if p == nil || p.tmdb == nil {
		return 0, nil
	}
	enqueued := 0
	for after := ""; ; {
		seriesIDs, next, err := p.store.cachedEpisodeSeriesPage(ctx, after)
		if err != nil {
			return enqueued, err
		}
		for _, seriesID := range seriesIDs {
			series, err := p.store.MediaByID(ctx, seriesID)
			if err != nil {
				return enqueued, err
			}
			if series == nil || !validTMDBID.MatchString(strings.TrimSpace(series.ExternalIDs["tmdb"])) {
				continue
			}
			episodes, err := p.store.EpisodesForSeries(ctx, seriesID)
			if err != nil {
				return enqueued, err
			}
			if err := p.EnqueueSeries(ctx, *series, episodes); err != nil {
				return enqueued, err
			}
			enqueued++
		}
		if next == "" {
			break
		}
		after = next
		if !waitCatalogBackground(ctx, time.Second) {
			return enqueued, ctx.Err()
		}
	}
	return enqueued, nil
}

func mediaSegmentIdentityFailure(err error) *WorkflowFailure {
	var dependency *mediaSegmentDependencyError
	if errors.As(err, &dependency) {
		return mediaSegmentWorkflowFailure(
			dependency.Category, dependency.Message, dependency.Permanent, dependency.RetryAfter,
		)
	}
	return mediaSegmentWorkflowFailure(
		"PERSISTENCE_ERROR", "media segment external identity could not be resolved", false, time.Second,
	)
}

func decodeMediaSegmentSeasonInput(raw json.RawMessage) (mediaSegmentSeasonInput, error) {
	var input mediaSegmentSeasonInput
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&input); err != nil {
		return input, err
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return input, errors.New("trailing media segment workflow input")
	}
	input.SeriesID = strings.TrimSpace(input.SeriesID)
	input.SeriesIMDbID = strings.TrimSpace(input.SeriesIMDbID)
	input.SeriesTMDBID = strings.TrimSpace(input.SeriesTMDBID)
	if input.SeriesID == "" || len(input.SeriesID) > 256 || input.SeasonNumber < 0 ||
		(input.SeriesIMDbID != "" && !validIMDbID.MatchString(input.SeriesIMDbID)) ||
		(input.SeriesTMDBID != "" && !validTMDBID.MatchString(input.SeriesTMDBID)) ||
		len(input.EpisodeSetSHA256) != 64 ||
		(input.SkipDBSHA256 != "" && len(input.SkipDBSHA256) != 64) {
		return input, errors.New("media segment workflow input is outside bounds")
	}
	return input, nil
}

func mediaSegmentEpisodeSetHash(episodes []Episode) string {
	copyEpisodes := append([]Episode(nil), episodes...)
	sort.Slice(copyEpisodes, func(i, j int) bool {
		if copyEpisodes[i].SeasonNumber != copyEpisodes[j].SeasonNumber {
			return copyEpisodes[i].SeasonNumber < copyEpisodes[j].SeasonNumber
		}
		if copyEpisodes[i].EpisodeNumber != copyEpisodes[j].EpisodeNumber {
			return copyEpisodes[i].EpisodeNumber < copyEpisodes[j].EpisodeNumber
		}
		return copyEpisodes[i].ID < copyEpisodes[j].ID
	})
	hash := sha256.New()
	for _, episode := range copyEpisodes {
		duration := int64(0)
		if episode.DurationMS != nil {
			duration = *episode.DurationMS
		}
		streamIdentity := sha256.New()
		_, _ = io.WriteString(streamIdentity, episode.StreamURL)
		encodedHeaders, _ := json.Marshal(episode.Headers)
		_, _ = streamIdentity.Write(encodedHeaders)
		_, _ = fmt.Fprintf(hash, "%d\x00%d\x00%s\x00%d\x00%x\n",
			episode.SeasonNumber, episode.EpisodeNumber, episode.ID, duration,
			streamIdentity.Sum(nil))
	}
	return hex.EncodeToString(hash.Sum(nil))
}

func mediaSegmentWorkflowFailure(category, message string, permanent bool, retryAfter time.Duration) *WorkflowFailure {
	return &WorkflowFailure{Category: category, Message: message, Permanent: permanent, RetryAfter: retryAfter}
}
