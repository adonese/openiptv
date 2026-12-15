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
	"log"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"openiptv/server/iptv-catalog/internal/myanimelist"
)

const (
	AnimeFillerWorkflowSource = "anime_filler"
	animeFillerRefreshJobType = "anime_filler_refresh"
	animeFillerSeriesJobType  = "anime_filler_series"
	animeFillerAniSkipJobType = "anime_filler_aniskip"

	animeFillerAlgorithmVersion  = "anime-filler-v1"
	animeAniSkipAlgorithmVersion = "anime-aniskip-v1"

	// Fetches started per attempt. A started document (for example all pages
	// of one MyAnimeList entry) is always finished, so the cap is soft.
	maximumAnimeSeriesFetchesPerAttempt  = 30
	maximumAnimeAniSkipFetchesPerAttempt = 60
	animeFillerAttemptTimeout            = 30 * time.Minute

	// A job waits this long for a paused source before resolving without it.
	animeSourceMaximumWait   = 72 * time.Hour
	animeSourcePause         = 30 * time.Minute
	animeSourceRejectedPause = 6 * time.Hour
	// Episode links come from the TMDB episode pipeline; let it run first.
	animeTMDBLinkWait   = 10 * time.Minute
	animeSeriesDelay    = 2 * time.Minute
	aniSkipFoundTTL     = 90 * 24 * time.Hour
	aniSkipMissingTTL   = 30 * 24 * time.Hour
	animeRefreshTick    = 6 * time.Hour
	animeRefreshWarmup  = time.Minute
	animeDateTolerance  = 2
	animeMinimumCompare = 3
)

var errAnimeFetchLimit = errors.New("anime source fetch limit reached for this attempt")

type AnimeFillerPipeline struct {
	store     *Store
	config    AnimeFillerConfig
	client    *http.Client
	malRunner myAnimeListRunner
	endpoints animeFillerEndpoints
	now       func() time.Time

	gatesMu sync.Mutex
	gates   map[string]*requestGate
	pauseMu sync.Mutex
	paused  map[string]time.Time
}

type animeFillerRefreshInput struct {
	RefreshEpochMS int64 `json:"refresh_epoch_ms"`
}

type animeFillerSeriesInput struct {
	SeriesID         string `json:"series_id"`
	RefreshEpochMS   int64  `json:"refresh_epoch_ms"`
	EpisodeSetSHA256 string `json:"episode_set_sha256"`
}

func NewAnimeFillerPipeline(store *Store, config AnimeFillerConfig) (*AnimeFillerPipeline, error) {
	if !config.Enabled {
		return nil, nil
	}
	if store == nil || store.db == nil {
		return nil, errors.New("anime filler pipeline store is required")
	}
	runner, err := newTemporalMyAnimeListRunner(config.Temporal)
	if err != nil {
		return nil, err
	}
	return &AnimeFillerPipeline{
		malRunner: runner,
		store:     store, config: config, endpoints: defaultAnimeFillerEndpoints, now: time.Now,
		client: &http.Client{Timeout: config.RequestTimeout},
		gates:  make(map[string]*requestGate), paused: make(map[string]time.Time),
	}, nil
}

func (p *AnimeFillerPipeline) Handlers() []WorkflowHandler {
	return []WorkflowHandler{
		WorkflowHandlerFunc{Type: animeFillerRefreshJobType, Handle: p.handleRefresh},
		WorkflowHandlerFunc{Type: animeFillerSeriesJobType, Handle: p.handleSeries},
		WorkflowHandlerFunc{Type: animeFillerAniSkipJobType, Handle: p.handleAniSkip},
	}
}

func (p *AnimeFillerPipeline) refreshEpoch() int64 {
	return p.now().UTC().Truncate(p.config.RefreshInterval).UnixMilli()
}

// EnqueueRefresh queues the periodic sweep; one per refresh interval runs.
func (p *AnimeFillerPipeline) EnqueueRefresh(ctx context.Context) error {
	if p == nil {
		return nil
	}
	_, _, err := p.store.EnqueueWorkflowJob(ctx, EnqueueWorkflowJob{
		JobType: animeFillerRefreshJobType, Source: AnimeFillerWorkflowSource, DedupKey: "refresh",
		Input: animeFillerRefreshInput{RefreshEpochMS: p.refreshEpoch()}, AlgorithmVersion: animeFillerAlgorithmVersion,
	})
	return err
}

// EnqueueSeries queues label resolution for a populated series that the
// anime mapping knows. Before the mapping's first download it queues the
// sweep instead, which then finds the series.
func (p *AnimeFillerPipeline) EnqueueSeries(ctx context.Context, series Media, episodes []Episode) error {
	if p == nil || series.Type != ContentSeries || len(episodes) == 0 {
		return nil
	}
	if _, loaded := series.ExternalIDs["tmdb"]; !loaded {
		// Some callers pass a projection without catalog identities.
		current, err := p.store.MediaByID(ctx, series.ID)
		if err != nil || current == nil {
			return err
		}
		series = *current
	}
	tmdbID, ok := animeSeriesTMDBID(series)
	if !ok {
		return nil
	}
	mapped, err := p.store.animeTMDBMapped(ctx, tmdbID)
	if err != nil {
		return err
	}
	if !mapped {
		fetch, err := p.store.animeSourceFetch(ctx, AnimeSourceFribb, "anime-list-full")
		if err != nil || fetch != nil {
			return err
		}
		return p.EnqueueRefresh(ctx)
	}
	return p.enqueueSeriesJob(ctx, series.ID, episodes, p.now().Add(animeSeriesDelay))
}

func (p *AnimeFillerPipeline) enqueueSeriesJob(ctx context.Context, seriesID string, episodes []Episode, runAfter time.Time) error {
	own := make([]Episode, 0, len(episodes))
	for _, episode := range episodes {
		if episode.SeriesID == seriesID {
			own = append(own, episode)
		}
	}
	_, _, err := p.store.EnqueueWorkflowJob(ctx, EnqueueWorkflowJob{
		JobType: animeFillerSeriesJobType, Source: AnimeFillerWorkflowSource, DedupKey: "series:" + seriesID,
		Input: animeFillerSeriesInput{
			SeriesID: seriesID, RefreshEpochMS: p.refreshEpoch(),
			EpisodeSetSHA256: episodeMetadataEpisodeSetHash(own),
		},
		AlgorithmVersion: animeFillerAlgorithmVersion, RunAfter: runAfter,
	})
	return err
}

func animeSeriesTMDBID(series Media) (int64, bool) {
	text := strings.TrimSpace(series.ExternalIDs["tmdb"])
	if !validTMDBID.MatchString(text) {
		return 0, false
	}
	id, err := strconv.ParseInt(text, 10, 64)
	return id, err == nil
}

// runAnimeFillerRefresh queues the sweep shortly after startup and then every
// few hours; the queue runs it once per refresh interval.
func runAnimeFillerRefresh(ctx context.Context, pipeline *AnimeFillerPipeline) {
	timer := time.NewTimer(animeRefreshWarmup)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		if err := pipeline.EnqueueRefresh(ctx); err != nil && !errors.Is(err, context.Canceled) {
			log.Printf("anime filler refresh enqueue failed: %v", redactError(err))
		}
		timer.Reset(animeRefreshTick)
	}
}

func decodeAnimeFillerInput(raw json.RawMessage, target any) error {
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(target); err != nil {
		return err
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return errors.New("trailing anime filler workflow input")
	}
	return nil
}

func animeFillerFailure(category, message string) *WorkflowFailure {
	return &WorkflowFailure{Category: category, Message: message, RetryAfter: time.Second}
}

func (p *AnimeFillerPipeline) handleRefresh(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	var input animeFillerRefreshInput
	if err := decodeAnimeFillerInput(job.InputJSON, &input); err != nil {
		return &WorkflowFailure{Category: "INVALID_INPUT", Message: "anime filler refresh input is invalid", Permanent: true}
	}
	attempt := p.newAttempt(ctx, job, maximumAnimeSeriesFetchesPerAttempt)
	if failure := attempt.ensureMappings(); failure != nil {
		return failure
	}
	seriesIDs, err := p.store.animeSeriesIDs(ctx)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime series could not be listed")
	}
	enqueued := 0
	for _, seriesID := range seriesIDs {
		episodes, err := p.store.EpisodesForSeries(ctx, seriesID)
		if err != nil {
			return animeFillerFailure("PERSISTENCE_ERROR", "anime series episodes could not be loaded")
		}
		if err := p.enqueueSeriesJob(ctx, seriesID, episodes, time.Time{}); err != nil {
			return animeFillerFailure("PERSISTENCE_ERROR", "anime series could not be queued")
		}
		enqueued++
	}
	log.Printf("anime filler refresh queued series=%d", enqueued)
	return nil
}

// animeAttempt carries one job attempt's request allowance.
type animeAttempt struct {
	p            *AnimeFillerPipeline
	ctx          context.Context
	fetches      int
	maximum      int
	allowMissing bool
}

func (p *AnimeFillerPipeline) newAttempt(ctx context.Context, job WorkflowJob, maximum int) *animeAttempt {
	return &animeAttempt{
		p: p, ctx: ctx, maximum: maximum,
		allowMissing: !job.CreatedAt.IsZero() && p.now().Sub(job.CreatedAt) > animeSourceMaximumWait,
	}
}

func (a *animeAttempt) begin() error {
	if a.fetches >= a.maximum {
		return errAnimeFetchLimit
	}
	return nil
}

// get performs one spaced request to a source unless that source is paused.
// A failure other than "not found" pauses the source for every job.
func (a *animeAttempt) get(source, rawURL, accept string, maximum int64) ([]byte, bool, error) {
	p := a.p
	if until := p.pausedUntil(source); !until.IsZero() {
		return nil, false, &animeSourceError{Source: source, Message: "paused", RetryAfter: until.Sub(p.now())}
	}
	if err := p.gate(source).wait(a.ctx, p.now); err != nil {
		return nil, false, err
	}
	a.fetches++
	body, found, err := animeSourceGet(a.ctx, p.client, source, rawURL, accept, maximum)
	var sourceErr *animeSourceError
	if errors.As(err, &sourceErr) {
		pause := animeSourcePause
		switch {
		case strings.HasSuffix(sourceErr.Message, "HTTP 401") || strings.HasSuffix(sourceErr.Message, "HTTP 403"):
			pause = animeSourceRejectedPause
		case sourceErr.RetryAfter > 0:
			pause = min(max(sourceErr.RetryAfter, time.Minute), animeSourceRejectedPause)
		}
		p.pause(source, pause)
		sourceErr.RetryAfter = pause
		log.Printf("anime source unavailable source=%s error=%q pause=%s", source, sourceErr.Message, pause)
	}
	return body, found, err
}

func (p *AnimeFillerPipeline) gate(source string) *requestGate {
	p.gatesMu.Lock()
	defer p.gatesMu.Unlock()
	gate := p.gates[source]
	if gate == nil {
		gate = &requestGate{interval: animeSourceRequestSpacing[source]}
		p.gates[source] = gate
	}
	return gate
}

func (p *AnimeFillerPipeline) pause(source string, duration time.Duration) {
	p.pauseMu.Lock()
	defer p.pauseMu.Unlock()
	if until := p.now().Add(duration); until.After(p.paused[source]) {
		p.paused[source] = until
	}
}

func (p *AnimeFillerPipeline) pausedUntil(source string) time.Time {
	p.pauseMu.Lock()
	defer p.pauseMu.Unlock()
	until := p.paused[source]
	if until.IsZero() || !p.now().Before(until) {
		delete(p.paused, source)
		return time.Time{}
	}
	return until
}

// fetchFailure turns a fetch error into the job outcome: the per-attempt cap
// and a paused source defer the job without spending a retry.
func fetchFailure(err error) *WorkflowFailure {
	var sourceErr *animeSourceError
	switch {
	case errors.Is(err, errMyAnimeListPending):
		return &WorkflowFailure{Category: "WORKFLOW_PENDING", Message: err.Error(), RetryAfter: time.Minute, Deferred: true}
	case errors.Is(err, errAnimeFetchLimit):
		return &WorkflowFailure{Category: "FETCH_LIMIT", Message: err.Error(), RetryAfter: time.Second, Deferred: true}
	case errors.As(err, &sourceErr):
		return &WorkflowFailure{
			Category: "SOURCE_PAUSED", Message: "anime source " + sourceErr.Source + " is unavailable",
			RetryAfter: max(sourceErr.RetryAfter, time.Minute), Deferred: true,
		}
	default:
		return animeFillerFailure("SOURCE_ERROR", "anime source request failed")
	}
}

func (a *animeAttempt) fresh(fetch *animeSourceFetch) bool {
	return fetch != nil && a.p.now().Before(fetch.ExpiresAt)
}

func (a *animeAttempt) ledger(fetchedAt time.Time, status, detail string, ttl time.Duration) animeSourceFetch {
	fetchedAt = fetchedAt.UTC().Truncate(time.Millisecond)
	return animeSourceFetch{Status: status, Detail: detail, FetchedAt: fetchedAt, ExpiresAt: fetchedAt.Add(ttl)}
}

// usable decides what to do after a failed refresh: stale data is used, a
// missing document waits for the source unless the job has waited too long.
// It returns nil to continue without fresh data.
func (a *animeAttempt) usable(err error, stale *animeSourceFetch, what string) *WorkflowFailure {
	if stale != nil || (a.allowMissing && !errors.Is(err, errAnimeFetchLimit) && a.ctx.Err() == nil) {
		log.Printf("anime source refresh skipped document=%s stale=%t: %v", what, stale != nil, redactError(err))
		return nil
	}
	return fetchFailure(err)
}

func (a *animeAttempt) ensureMappings() *WorkflowFailure {
	p := a.p
	fetch, err := p.store.animeSourceFetch(a.ctx, AnimeSourceFribb, "anime-list-full")
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime mapping ledger could not be read")
	}
	if a.fresh(fetch) {
		return nil
	}
	fetchErr := a.begin()
	var body []byte
	found := false
	if fetchErr == nil {
		body, found, fetchErr = a.get(AnimeSourceFribb, p.endpoints.Fribb, "application/json", maximumFribbResponseBytes)
	}
	if fetchErr == nil && !found {
		fetchErr = &animeSourceError{Source: AnimeSourceFribb, Message: "anime list is missing"}
	}
	var mappings []animeMapping
	if fetchErr == nil {
		mappings, fetchErr = parseFribbAnimeList(body)
	}
	if fetchErr != nil {
		if fetch != nil {
			log.Printf("anime mapping refresh failed; using the cached mapping: %v", redactError(fetchErr))
			return nil
		}
		return fetchFailure(fetchErr)
	}
	if err := p.store.replaceAnimeMappings(a.ctx, mappings,
		a.ledger(p.now(), tmdbCacheFound, "", p.config.RefreshInterval)); err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime mapping could not be stored")
	}
	log.Printf("anime mapping refreshed entries=%d", len(mappings))
	return nil
}

func (a *animeAttempt) ensureFillerShows() ([]animeFillerShow, *WorkflowFailure) {
	p := a.p
	fetch, err := p.store.animeSourceFetch(a.ctx, AnimeSourceAnimeFillerList, "shows")
	if err != nil {
		return nil, animeFillerFailure("PERSISTENCE_ERROR", "AnimeFillerList ledger could not be read")
	}
	if !a.fresh(fetch) {
		fetchErr := a.begin()
		var body []byte
		found := false
		if fetchErr == nil {
			body, found, fetchErr = a.get(AnimeSourceAnimeFillerList,
				strings.TrimRight(p.endpoints.AnimeFillerList, "/")+"/shows", "text/html", maximumAnimePageBytes)
		}
		var shows []animeFillerShow
		if fetchErr == nil {
			if shows = parseAnimeFillerShows(body); !found || len(shows) == 0 {
				fetchErr = &animeSourceError{Source: AnimeSourceAnimeFillerList, Message: "show index is empty"}
			}
		}
		if fetchErr != nil {
			if failure := a.usable(fetchErr, fetch, "animefillerlist:shows"); failure != nil {
				return nil, failure
			}
		} else if err := p.store.replaceAnimeFillerShows(a.ctx, shows,
			a.ledger(p.now(), tmdbCacheFound, "", p.config.RefreshInterval)); err != nil {
			return nil, animeFillerFailure("PERSISTENCE_ERROR", "AnimeFillerList shows could not be stored")
		}
	}
	shows, err := p.store.animeFillerShows(a.ctx)
	if err != nil {
		return nil, animeFillerFailure("PERSISTENCE_ERROR", "AnimeFillerList shows could not be read")
	}
	return shows, nil
}

// ensureEpisodes returns a cached source document, refreshing it first when
// it expired. fetchDocument returns the episodes, the ledger detail, and
// found=false for a document the source does not have.
func (a *animeAttempt) ensureEpisodes(
	source, key string,
	fetchDocument func() ([]animeSourceEpisode, string, bool, error),
) (map[int]animeSourceEpisode, string, *WorkflowFailure) {
	p := a.p
	fetch, err := p.store.animeSourceFetch(a.ctx, source, key)
	if err != nil {
		return nil, "", animeFillerFailure("PERSISTENCE_ERROR", "anime source ledger could not be read")
	}
	if !a.fresh(fetch) {
		fetchErr := a.begin()
		var episodes []animeSourceEpisode
		detail := ""
		found := false
		if fetchErr == nil {
			episodes, detail, found, fetchErr = fetchDocument()
		}
		if fetchErr != nil {
			if source == AnimeSourceMyAnimeList && (a.ctx.Err() != nil || errors.Is(fetchErr, errMyAnimeListPending)) {
				return nil, "", fetchFailure(fetchErr)
			}
			if failure := a.usable(fetchErr, fetch, source+":"+key); failure != nil {
				return nil, "", failure
			}
		} else {
			status := tmdbCacheFound
			if !found || len(episodes) == 0 {
				status, episodes = tmdbCacheNotFound, nil
			}
			fetch = &animeSourceFetch{}
			*fetch = a.ledger(p.now(), status, detail, p.config.RefreshInterval)
			if err := p.store.replaceAnimeSourceEpisodes(a.ctx, source, key, episodes, *fetch); err != nil {
				return nil, "", animeFillerFailure("PERSISTENCE_ERROR", "anime source episodes could not be stored")
			}
		}
	}
	if fetch == nil {
		return nil, "", nil
	}
	episodes, err := p.store.animeSourceEpisodes(a.ctx, source, key)
	if err != nil {
		return nil, "", animeFillerFailure("PERSISTENCE_ERROR", "anime source episodes could not be read")
	}
	if len(episodes) == 0 {
		episodes = nil
	}
	return episodes, fetch.Detail, nil
}

func (a *animeAttempt) ensureMyAnimeList(malID int64) (map[int]animeSourceEpisode, []string, *WorkflowFailure) {
	episodes, detail, failure := a.ensureEpisodes(AnimeSourceMyAnimeList, strconv.FormatInt(malID, 10),
		func() ([]animeSourceEpisode, string, bool, error) {
			source := a.p.config.MyAnimeListSource
			if until := a.p.pausedUntil(AnimeSourceMyAnimeList); !until.IsZero() {
				return nil, "", false, &animeSourceError{Source: AnimeSourceMyAnimeList, Message: "paused", RetryAfter: until.Sub(a.p.now())}
			}
			id := fmt.Sprintf("anime-mal-%d-%d-%s", malID, a.p.refreshEpoch(), source)
			result, err := a.p.malRunner.Fetch(a.ctx, id, myanimelist.Input{
				MALID: malID, Source: source, RequestTimeout: a.p.config.RequestTimeout,
			})
			a.fetches += max(1, result.Pages)
			if err != nil {
				var unavailable *animeSourceError
				if errors.As(err, &unavailable) {
					a.p.pause(AnimeSourceMyAnimeList, unavailable.RetryAfter)
					log.Printf("anime source unavailable source=%s workflow=%s pause=%s", unavailable.Source, id, unavailable.RetryAfter)
				}
				return nil, "", false, err
			}
			encoded, _ := json.Marshal(result.Titles)
			log.Printf("anime MyAnimeList fetched workflow=%s source=%s episodes=%d", id, result.Source, len(result.Episodes))
			return result.Episodes, string(encoded), len(result.Episodes) > 0, nil
		})
	var titles []string
	if detail != "" {
		_ = json.Unmarshal([]byte(detail), &titles)
	}
	return episodes, titles, failure
}

func (a *animeAttempt) ensureAnimeFillerShow(slug string) (map[int]animeSourceEpisode, *WorkflowFailure) {
	episodes, _, failure := a.ensureEpisodes(AnimeSourceAnimeFillerList, slug,
		func() ([]animeSourceEpisode, string, bool, error) {
			body, found, err := a.get(AnimeSourceAnimeFillerList,
				strings.TrimRight(a.p.endpoints.AnimeFillerList, "/")+"/shows/"+slug, "text/html", maximumAnimePageBytes)
			if err != nil || !found {
				return nil, "", false, err
			}
			episodes := parseAnimeFillerEpisodes(body)
			if len(episodes) == 0 {
				log.Printf("AnimeFillerList show page has no episode rows slug=%s", slug)
			}
			return episodes, "", true, nil
		})
	return episodes, failure
}

func (p *AnimeFillerPipeline) handleSeries(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	var input animeFillerSeriesInput
	if err := decodeAnimeFillerInput(job.InputJSON, &input); err != nil ||
		strings.TrimSpace(input.SeriesID) == "" || len(input.SeriesID) > 512 {
		return &WorkflowFailure{Category: "INVALID_INPUT", Message: "anime filler series input is invalid", Permanent: true}
	}
	return p.processSeries(ctx, job, input.SeriesID)
}

func (p *AnimeFillerPipeline) processSeries(ctx context.Context, job WorkflowJob, seriesID string) *WorkflowFailure {
	unlabel := func(status animeSeriesStatus) *WorkflowFailure {
		status.SeriesID = seriesID
		if err := p.store.replaceAnimeSeriesLabels(ctx, status, nil, p.now()); err != nil {
			return animeFillerFailure("PERSISTENCE_ERROR", "anime labels could not be cleared")
		}
		if status.Status != "" {
			log.Printf("anime filler series unlabelled series=%s status=%s reason=%q", seriesID, status.Status, status.Reason)
		}
		return nil
	}
	series, err := p.store.MediaByID(ctx, seriesID)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime series could not be loaded")
	}
	if series == nil || series.Type != ContentSeries {
		return unlabel(animeSeriesStatus{})
	}
	tmdbID, ok := animeSeriesTMDBID(*series)
	if !ok {
		return unlabel(animeSeriesStatus{})
	}
	attempt := p.newAttempt(ctx, job, maximumAnimeSeriesFetchesPerAttempt)
	if failure := attempt.ensureMappings(); failure != nil {
		return failure
	}
	mappings, err := p.store.animeMappingsForTMDB(ctx, tmdbID)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime mapping could not be read")
	}
	if len(mappings) == 0 {
		return unlabel(animeSeriesStatus{})
	}
	episodes, err := p.store.EpisodesForSeries(ctx, seriesID)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime series episodes could not be loaded")
	}
	seasonSet := make(map[int]struct{})
	for _, episode := range episodes {
		seasonSet[episode.SeasonNumber] = struct{}{}
	}
	providerSeasons := make([]int, 0, len(seasonSet))
	for season := range seasonSet {
		providerSeasons = append(providerSeasons, season)
	}
	sort.Ints(providerSeasons)
	pending, err := p.store.outstandingTMDBEpisodeJobs(ctx, seriesID, providerSeasons)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "TMDB episode jobs could not be checked")
	}
	if pending && !attempt.allowMissing {
		return &WorkflowFailure{
			Category: "WAITING_FOR_TMDB", Message: "TMDB episode matching is still queued",
			RetryAfter: animeTMDBLinkWait, Deferred: true,
		}
	}
	allLinks, err := p.store.animeEpisodeLinks(ctx, seriesID)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime episode links could not be loaded")
	}
	links := allLinks[:0]
	for _, link := range allLinks {
		if link.TMDBID == tmdbID && link.TMDBSeason >= 1 {
			links = append(links, link)
		}
	}
	status := animeSeriesStatus{TMDBID: tmdbID}
	if len(links) == 0 {
		status.Status, status.Reason = animeSeriesNoLinks, "no provider episode is linked to a regular TMDB season"
		return unlabel(status)
	}
	seasons, err := p.loadAnimeTMDBSeasons(ctx, tmdbID, links)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "TMDB seasons could not be read")
	}
	summary, err := p.store.tmdbSeriesSummaryCache(ctx, tmdbID)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "TMDB series summary could not be read")
	}
	var summarySeasons []tmdbSeasonSummary
	if summary != nil && summary.Status == tmdbCacheFound {
		summarySeasons = summary.Seasons
	}
	numbering := make(map[int]map[int]animeNumber)
	var reasons []string
	for _, season := range linkedTMDBSeasons(links) {
		numbers, reason := animeSeasonNumbers(mappings, season, seasons, summarySeasons)
		if reason != "" {
			reasons = append(reasons, fmt.Sprintf("season %d: %s", season, reason))
		}
		numbering[season] = numbers
	}
	sources := make(map[int64]*animeEntrySources)
	var shows []animeFillerShow
	showsLoaded := false
	for _, malID := range neededMALIDs(links, numbering) {
		mal, titles, failure := attempt.ensureMyAnimeList(malID)
		if failure != nil {
			return failure
		}
		entry := &animeEntrySources{mal: mal}
		if !showsLoaded {
			if shows, failure = attempt.ensureFillerShows(); failure != nil {
				return failure
			}
			showsLoaded = true
		}
		if slug, matched := matchAnimeFillerShow(shows, titles); matched {
			if entry.afl, failure = attempt.ensureAnimeFillerShow(slug); failure != nil {
				return failure
			}
		} else if len(titles) > 0 {
			reasons = append(reasons, fmt.Sprintf("MAL %d: no unique AnimeFillerList title match", malID))
		}
		sources[malID] = entry
	}
	resolution := resolveAnimeLabels(links, numbering, seasons, sources)
	reasons = append(reasons, resolution.Reasons...)
	status.Reason = strings.Join(reasons, "; ")
	switch {
	case len(resolution.Labels) > 0:
		status.Status = animeSeriesLabelled
		status.Labelled = len(resolution.Labels)
		for _, label := range resolution.Labels {
			if label.Skippable {
				status.Skippable++
			}
		}
	case resolution.SourcesPresent:
		status.Status = animeSeriesUnvalidated
	default:
		status.Status = animeSeriesNoSources
	}
	status.SeriesID = seriesID
	if err := p.store.replaceAnimeSeriesLabels(ctx, status, resolution.Labels, p.now()); err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "anime labels could not be stored")
	}
	log.Printf("anime filler series resolved series=%s tmdb_id=%d status=%s labelled=%d skippable=%d reason=%q",
		seriesID, tmdbID, status.Status, status.Labelled, status.Skippable, status.Reason)
	if p.config.AniSkip && len(resolution.Labels) > 0 {
		if err := p.enqueueAniSkip(ctx, seriesID, resolution.Labels); err != nil {
			return animeFillerFailure("PERSISTENCE_ERROR", "AniSkip job could not be queued")
		}
	}
	return nil
}

// loadAnimeTMDBSeasons reads every linked TMDB season, plus the earlier
// regular seasons whose lengths number a season that restarts at 1.
func (p *AnimeFillerPipeline) loadAnimeTMDBSeasons(
	ctx context.Context,
	tmdbID int64,
	links []animeEpisodeLink,
) (map[int]*tmdbSeasonCache, error) {
	language := links[0].PreferredLanguage
	seasons := make(map[int]*tmdbSeasonCache)
	load := func(number int) error {
		if _, loaded := seasons[number]; loaded {
			return nil
		}
		cache, err := p.store.animeTMDBSeason(ctx, tmdbID, number, language)
		seasons[number] = cache
		return err
	}
	for _, season := range linkedTMDBSeasons(links) {
		if err := load(season); err != nil {
			return nil, err
		}
		if cache := seasons[season]; season > 1 && cache != nil && !tmdbSeasonNumbersAbsolutely(cache) {
			for earlier := 1; earlier < season; earlier++ {
				if err := load(earlier); err != nil {
					return nil, err
				}
			}
		}
	}
	return seasons, nil
}

func linkedTMDBSeasons(links []animeEpisodeLink) []int {
	seen := make(map[int]struct{})
	var seasons []int
	for _, link := range links {
		if _, duplicate := seen[link.TMDBSeason]; !duplicate {
			seen[link.TMDBSeason] = struct{}{}
			seasons = append(seasons, link.TMDBSeason)
		}
	}
	sort.Ints(seasons)
	return seasons
}

// animeNumber is an episode's number inside one MyAnimeList entry, which is
// the number MyAnimeList, AnimeFillerList, and AniSkip use.
type animeNumber struct {
	MALID  int64
	Number int
}

// animeEntriesForSeason picks the MyAnimeList entries that number one TMDB
// season: entries scoped to that season, otherwise the show's single
// unscoped TV or ONA entry. Anything else is ambiguous.
func animeEntriesForSeason(mappings []animeMapping, season int) []animeMapping {
	var scoped, whole []animeMapping
	for _, mapping := range mappings {
		switch {
		case mapping.TMDBSeason != nil && *mapping.TMDBSeason == season:
			scoped = append(scoped, mapping)
		case mapping.TMDBSeason == nil && (mapping.Type == "TV" || mapping.Type == "ONA"):
			whole = append(whole, mapping)
		}
	}
	if len(scoped) > 0 {
		sort.Slice(scoped, func(i, j int) bool { return scoped[i].TMDBOffset < scoped[j].TMDBOffset })
		return scoped
	}
	if len(whole) == 1 {
		return whole
	}
	return nil
}

// animeSeasonNumbers maps every TMDB episode of one regular season to its
// MyAnimeList entry and number, keyed by TMDB episode number:
//   - a season-scoped entry numbers by position in the season after its offset;
//   - a whole-show entry uses TMDB's number when TMDB numbers the season
//     absolutely (One Piece), otherwise earlier seasons' lengths plus the
//     episode number.
func animeSeasonNumbers(
	mappings []animeMapping,
	season int,
	seasons map[int]*tmdbSeasonCache,
	summary []tmdbSeasonSummary,
) (map[int]animeNumber, string) {
	cache := seasons[season]
	if cache == nil || cache.Status != tmdbCacheFound || len(cache.Episodes) == 0 {
		return nil, "TMDB season is not cached"
	}
	entries := animeEntriesForSeason(mappings, season)
	if len(entries) == 0 {
		return nil, "no single MyAnimeList entry covers it"
	}
	numbers := make(map[int]animeNumber, len(cache.Episodes))
	if entries[0].TMDBSeason != nil {
		for index, episode := range cache.Episodes {
			position := index + 1
			chosen := -1
			for candidate, entry := range entries {
				if entry.TMDBOffset < position {
					chosen = candidate
				}
			}
			if chosen >= 0 {
				numbers[episode.EpisodeNumber] = animeNumber{
					MALID: entries[chosen].MALID, Number: position - entries[chosen].TMDBOffset,
				}
			}
		}
		return numbers, ""
	}
	before := 0
	if season > 1 && !tmdbSeasonNumbersAbsolutely(cache) {
		var known bool
		if before, known = animeEpisodesBefore(season, seasons, summary); !known {
			return nil, "earlier TMDB season lengths are unknown"
		}
	}
	for _, episode := range cache.Episodes {
		if number := before + episode.EpisodeNumber; number >= 1 && number <= maximumAnimeEpisodeNumber {
			numbers[episode.EpisodeNumber] = animeNumber{MALID: entries[0].MALID, Number: number}
		}
	}
	return numbers, ""
}

// animeEpisodesBefore counts the episodes of regular seasons 1..season-1,
// from cached season lists when all are cached, otherwise TMDB's summary.
func animeEpisodesBefore(season int, seasons map[int]*tmdbSeasonCache, summary []tmdbSeasonSummary) (int, bool) {
	total := 0
	complete := true
	for number := 1; number < season; number++ {
		cache := seasons[number]
		if cache == nil || cache.Status != tmdbCacheFound || len(cache.Episodes) == 0 {
			complete = false
			break
		}
		total += len(cache.Episodes)
	}
	if complete {
		return total, true
	}
	counts := make(map[int]int, len(summary))
	for _, entry := range summary {
		counts[entry.SeasonNumber] = entry.EpisodeCount
	}
	total = 0
	for number := 1; number < season; number++ {
		if counts[number] <= 0 {
			return 0, false
		}
		total += counts[number]
	}
	return total, true
}

func neededMALIDs(links []animeEpisodeLink, numbering map[int]map[int]animeNumber) []int64 {
	seen := make(map[int64]struct{})
	var ids []int64
	for _, link := range links {
		if number, found := numbering[link.TMDBSeason][link.TMDBEpisode]; found {
			if _, duplicate := seen[number.MALID]; !duplicate {
				seen[number.MALID] = struct{}{}
				ids = append(ids, number.MALID)
			}
		}
	}
	sort.Slice(ids, func(i, j int) bool { return ids[i] < ids[j] })
	return ids
}

type animeEntrySources struct {
	mal map[int]animeSourceEpisode
	afl map[int]animeSourceEpisode
}

type animeResolution struct {
	Labels         []animeEpisodeLabel
	Reasons        []string
	SourcesPresent bool
}

type animeGroupKey struct {
	MALID  int64
	Season int
}

// resolveAnimeLabels validates each source's numbering against TMDB air dates
// per (MyAnimeList entry, TMDB season) and labels provider episodes from the
// sources that passed. A source passes for a group when at least 90% of at
// least three comparable episodes aired within two days of TMDB's date.
func resolveAnimeLabels(
	links []animeEpisodeLink,
	numbering map[int]map[int]animeNumber,
	seasons map[int]*tmdbSeasonCache,
	sources map[int64]*animeEntrySources,
) animeResolution {
	var resolution animeResolution
	for _, entry := range sources {
		if len(entry.mal) > 0 || len(entry.afl) > 0 {
			resolution.SourcesPresent = true
		}
	}
	type tally struct{ compared, agreed int }
	tallies := make(map[animeGroupKey]map[string]*tally)
	for season, numbers := range numbering {
		cache := seasons[season]
		if cache == nil {
			continue
		}
		for _, episode := range cache.Episodes {
			number, found := numbers[episode.EpisodeNumber]
			entry := sources[number.MALID]
			if !found || entry == nil {
				continue
			}
			key := animeGroupKey{MALID: number.MALID, Season: season}
			if tallies[key] == nil {
				tallies[key] = map[string]*tally{AnimeSourceMyAnimeList: {}, AnimeSourceAnimeFillerList: {}}
			}
			for source, rows := range map[string]map[int]animeSourceEpisode{
				AnimeSourceMyAnimeList: entry.mal, AnimeSourceAnimeFillerList: entry.afl,
			} {
				row, listed := rows[number.Number]
				if !listed || row.Aired == "" || episode.AirDate == "" {
					continue
				}
				days, ok := animeDateDistance(row.Aired, episode.AirDate)
				if !ok {
					continue
				}
				tallies[key][source].compared++
				if days <= animeDateTolerance {
					tallies[key][source].agreed++
				}
			}
		}
	}
	validated := make(map[animeGroupKey]map[string]bool, len(tallies))
	keys := make([]animeGroupKey, 0, len(tallies))
	for key := range tallies {
		keys = append(keys, key)
	}
	sort.Slice(keys, func(i, j int) bool {
		if keys[i].Season != keys[j].Season {
			return keys[i].Season < keys[j].Season
		}
		return keys[i].MALID < keys[j].MALID
	})
	for _, key := range keys {
		validated[key] = make(map[string]bool, 2)
		for _, source := range []string{AnimeSourceAnimeFillerList, AnimeSourceMyAnimeList} {
			counts := tallies[key][source]
			rows := sources[key.MALID].afl
			if source == AnimeSourceMyAnimeList {
				rows = sources[key.MALID].mal
			}
			if len(rows) == 0 {
				continue
			}
			if counts.compared >= animeMinimumCompare && counts.agreed*10 >= counts.compared*9 {
				validated[key][source] = true
				continue
			}
			resolution.Reasons = append(resolution.Reasons, fmt.Sprintf(
				"season %d MAL %d %s: %d of %d air dates agree", key.Season, key.MALID, source, counts.agreed, counts.compared))
		}
	}
	for _, link := range links {
		number, found := numbering[link.TMDBSeason][link.TMDBEpisode]
		if !found {
			continue
		}
		key := animeGroupKey{MALID: number.MALID, Season: link.TMDBSeason}
		entry := sources[number.MALID]
		if entry == nil {
			continue
		}
		afl, mal := "", ""
		if row, listed := entry.afl[number.Number]; listed && validated[key][AnimeSourceAnimeFillerList] {
			afl = row.Kind
		}
		if row, listed := entry.mal[number.Number]; listed && validated[key][AnimeSourceMyAnimeList] {
			mal = row.Kind
		}
		kind, skippable, labelSources, ok := combineAnimeFillerKinds(afl, mal)
		if !ok {
			continue
		}
		resolution.Labels = append(resolution.Labels, animeEpisodeLabel{
			EpisodeID: link.EpisodeID, SeasonNumber: link.SeasonNumber, EpisodeNumber: link.EpisodeNumber,
			MALID: number.MALID, AbsoluteNumber: number.Number, Kind: kind, Skippable: skippable,
			Sources: labelSources,
		})
	}
	return resolution
}

func animeDateDistance(left, right string) (int, bool) {
	a, errA := time.Parse("2006-01-02", left)
	b, errB := time.Parse("2006-01-02", right)
	if errA != nil || errB != nil {
		return 0, false
	}
	days := int(a.Sub(b).Hours() / 24)
	if days < 0 {
		days = -days
	}
	return days, true
}

// combineAnimeFillerKinds is contract rule B3. afl and mal are the kinds the
// validated sources give, or "" when a source has nothing for the episode.
func combineAnimeFillerKinds(afl, mal string) (string, bool, []string, bool) {
	switch {
	case afl == "" && mal == "":
		return "", false, nil, false
	case afl == "":
		return mal, false, []string{AnimeSourceMyAnimeList}, true
	case mal == "":
		return afl, false, []string{AnimeSourceAnimeFillerList}, true
	}
	both := []string{AnimeSourceAnimeFillerList, AnimeSourceMyAnimeList}
	switch {
	case afl == AnimeFillerFiller && mal == AnimeFillerFiller:
		return AnimeFillerFiller, true, both, true
	case mal == AnimeFillerRecap && (afl == AnimeFillerFiller || afl == AnimeFillerRecap):
		return AnimeFillerRecap, true, both, true
	default:
		// Mixed, anime canon, canon, and any disagreement show AnimeFillerList's kind.
		return afl, false, both, true
	}
}

type animeAniSkipInput struct {
	SeriesID       string `json:"series_id"`
	RefreshEpochMS int64  `json:"refresh_epoch_ms"`
	TargetsSHA256  string `json:"targets_sha256"`
}

func (p *AnimeFillerPipeline) enqueueAniSkip(ctx context.Context, seriesID string, labels []animeEpisodeLabel) error {
	hash := sha256.New()
	for _, label := range labels {
		_, _ = fmt.Fprintf(hash, "%s\x00%d\x00%d\x00%s\n", label.EpisodeID, label.MALID, label.AbsoluteNumber,
			strings.Join(label.Sources, ","))
	}
	_, _, err := p.store.EnqueueWorkflowJob(ctx, EnqueueWorkflowJob{
		JobType: animeFillerAniSkipJobType, Source: AnimeFillerWorkflowSource, DedupKey: "series:" + seriesID,
		Input: animeAniSkipInput{
			SeriesID: seriesID, RefreshEpochMS: p.refreshEpoch(), TargetsSHA256: hex.EncodeToString(hash.Sum(nil)),
		},
		AlgorithmVersion: animeAniSkipAlgorithmVersion,
	})
	return err
}

// handleAniSkip fetches AniSkip timestamps for every episode whose number
// MyAnimeList confirmed, then stores them as segments once all are cached.
func (p *AnimeFillerPipeline) handleAniSkip(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	var input animeAniSkipInput
	if err := decodeAnimeFillerInput(job.InputJSON, &input); err != nil ||
		strings.TrimSpace(input.SeriesID) == "" || len(input.SeriesID) > 512 {
		return &WorkflowFailure{Category: "INVALID_INPUT", Message: "AniSkip input is invalid", Permanent: true}
	}
	series, err := p.store.MediaByID(ctx, input.SeriesID)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "AniSkip series could not be loaded")
	}
	if series == nil {
		return nil
	}
	targets, err := p.store.animeAniSkipTargets(ctx, series.ID)
	if err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "AniSkip targets could not be loaded")
	}
	attempt := p.newAttempt(ctx, job, maximumAnimeAniSkipFetchesPerAttempt)
	intervals := make(map[string][]aniSkipInterval, len(targets))
	for _, target := range targets {
		key := fmt.Sprintf("%d:%d", target.MALID, target.AbsoluteNumber)
		if _, loaded := intervals[key]; loaded {
			continue
		}
		values, failure := attempt.ensureAniSkip(target.MALID, target.AbsoluteNumber, key)
		if failure != nil {
			return failure
		}
		intervals[key] = values
	}
	keep := make([]string, 0, len(targets))
	for _, target := range targets {
		duration := int64(0)
		if target.Episode.DurationMS != nil {
			duration = *target.Episode.DurationMS
		}
		segments := aniSkipSegments(intervals[fmt.Sprintf("%d:%d", target.MALID, target.AbsoluteNumber)], duration)
		identity := mediaSegmentIdentity{
			MediaID: target.Episode.ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID,
			SeriesTitle: series.Name, SeasonNumber: target.Episode.SeasonNumber,
			EpisodeNumber: target.Episode.EpisodeNumber,
		}
		if err := p.store.ReplaceMediaSegments(ctx, identity, MediaSegmentSourceAniSkip, segments, p.now()); err != nil {
			log.Printf("AniSkip segments rejected episode=%s: %v", target.Episode.ID, redactError(err))
			if err := p.store.ReplaceMediaSegments(ctx, identity, MediaSegmentSourceAniSkip, nil, p.now()); err != nil {
				return animeFillerFailure("PERSISTENCE_ERROR", "AniSkip segments could not be stored")
			}
		}
		keep = append(keep, target.Episode.ID)
	}
	if err := p.store.deleteStaleAniSkipSegments(ctx, series.ID, keep); err != nil {
		return animeFillerFailure("PERSISTENCE_ERROR", "stale AniSkip segments could not be removed")
	}
	return nil
}

func (a *animeAttempt) ensureAniSkip(malID int64, number int, key string) ([]aniSkipInterval, *WorkflowFailure) {
	p := a.p
	fetch, err := p.store.animeSourceFetch(a.ctx, AnimeSourceAniSkip, key)
	if err != nil {
		return nil, animeFillerFailure("PERSISTENCE_ERROR", "AniSkip ledger could not be read")
	}
	if !a.fresh(fetch) {
		fetchErr := a.begin()
		var body []byte
		found := false
		if fetchErr == nil {
			body, found, fetchErr = a.get(AnimeSourceAniSkip, aniSkipURL(p.endpoints.AniSkip, malID, number),
				"application/json", maximumAnimeJSONBytes)
		}
		var values []aniSkipInterval
		if fetchErr == nil && found {
			if values, err = parseAniSkip(body); err != nil {
				fetchErr = &animeSourceError{Source: AnimeSourceAniSkip, Message: err.Error()}
			}
		}
		if fetchErr != nil {
			if failure := a.usable(fetchErr, fetch, "aniskip:"+key); failure != nil {
				return nil, failure
			}
		} else {
			status, ttl := tmdbCacheNotFound, aniSkipMissingTTL
			if len(values) > 0 {
				status, ttl = tmdbCacheFound, aniSkipFoundTTL
			}
			encoded, _ := json.Marshal(values)
			fetch = &animeSourceFetch{}
			*fetch = a.ledger(p.now(), status, string(encoded), ttl)
			if err := p.store.storeAnimeSourceFetch(a.ctx, AnimeSourceAniSkip, key, *fetch); err != nil {
				return nil, animeFillerFailure("PERSISTENCE_ERROR", "AniSkip result could not be stored")
			}
		}
	}
	if fetch == nil || fetch.Status != tmdbCacheFound {
		return nil, nil
	}
	var values []aniSkipInterval
	if err := json.Unmarshal([]byte(fetch.Detail), &values); err != nil {
		return nil, nil
	}
	return values, nil
}
