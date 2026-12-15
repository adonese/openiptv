package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"io"
	"log"
	"net/http"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
)

// Display-only TMDB episode metadata. One workflow job covers one provider
// (series, season). TMDB responses are cached by TMDB show, season, and
// language, so every provider offer of the same show shares one fetch.
const (
	EpisodeMetadataWorkflowJobType  = "episode_metadata_season"
	episodeMetadataAlgorithmVersion = "tmdb-episode-metadata-v2"
	// v1 jobs have the same input shape and are processed by the current rules.
	episodeMetadataAlgorithmVersionV1 = "tmdb-episode-metadata-v1"

	tmdbEpisodeFallbackLanguage = "en-US"
	tmdbEpisodeArabicLanguage   = "ar-SA"

	tmdbImageOrigin            = "https://image.tmdb.org/t/p/"
	tmdbEpisodeRowStillSize    = "w300"
	tmdbEpisodeViewerStillSize = "w780"

	episodeMatchDirect     = "DIRECT"
	episodeMatchAbsolute   = "ABSOLUTE"
	episodeMatchYearSeason = "YEAR_SEASON"
	episodeMatchSpecial    = "SPECIAL"

	episodeMetadataRefreshBucket      = 7 * 24 * time.Hour
	episodeMetadataMaximumTTL         = 180 * 24 * time.Hour
	episodeMetadataRecentSeasonTTL    = 30 * 24 * time.Hour
	episodeMetadataRecentSeasonWindow = 60 * 24 * time.Hour
	episodeMetadataSeriesSummaryTTL   = 30 * 24 * time.Hour
	episodeMetadataNegativeTTL        = 7 * 24 * time.Hour
	episodeMetadataMissingRefetchAge  = 24 * time.Hour
	episodeMetadataCredentialPause    = time.Hour

	episodeMetadataMaxAttempts = 8
	// Each attempt performs at most this many TMDB requests. Larger absolute
	// mappings continue in a fresh attempt from the cached responses.
	maximumEpisodeMetadataFetchesPerAttempt = 8
	maximumEpisodeMetadataAbsoluteSeasons   = 30
	maximumProviderEpisodeNumber            = 5000
	maximumEpisodeMetadataSeason            = 9999

	episodeDirectMinimumCoverage = 0.8
	episodeDirectCountTolerance  = 2
	// A cached season is re-fetched early only for a few newly listed episodes
	// just past TMDB's last one, never for absolute or garbage numbering.
	episodeMetadataNewEpisodeWindow = 5
)

const (
	episodeBackfillPhaseWatched = "WATCHED"
	episodeBackfillPhaseRecent  = "RECENT"
	episodeBackfillPhaseRest    = "REST"
	episodeBackfillPhaseDone    = "DONE"

	episodeBackfillTargetQueueDepth = 40
	episodeBackfillPageSize         = 50
	episodeBackfillMaxSeriesPerStep = 200
	episodeBackfillRecentWindow     = 30 * 24 * time.Hour
	episodeBackfillInterval         = 15 * time.Second
)

var errEpisodeMetadataFetchLimit = errors.New("episode metadata fetch limit reached for this attempt")

type EpisodeMetadataPipeline struct {
	store      *Store
	adapter    *TMDBMetadataAdapter
	descriptor MetadataSourceDescriptor
	factTTL    time.Duration
	now        func() time.Time
	fetchLocks [64]sync.Mutex
	// backfillQueueDepth bounds how many season jobs the backfill keeps queued.
	backfillQueueDepth int
	incidents          *IncidentReporter

	breakerMu       sync.Mutex
	suspendedUntil  time.Time
	suspensionNoted bool
}

type episodeMetadataSeasonHandler struct{ pipeline *EpisodeMetadataPipeline }

type episodeMetadataSeasonInput struct {
	SeriesID          string `json:"series_id"`
	SeasonNumber      int    `json:"season_number"`
	SeriesTMDBID      string `json:"series_tmdb_id"`
	EpisodeSetSHA256  string `json:"episode_set_sha256"`
	PreferredLanguage string `json:"preferred_language"`
	RefreshEpochMS    int64  `json:"refresh_epoch_ms"`
	// CacheFirst jobs (backfill and rematch) reuse any unexpired cached TMDB
	// season and fetch only what was never cached, such as a new language.
	CacheFirst bool `json:"cache_first,omitempty"`
}

type episodeMetadataEnqueueOptions struct {
	cacheFirst bool
	// skipComplete leaves out provider seasons whose available episodes are
	// all already linked, so a rematch sweep revisits only unlinked work.
	skipComplete bool
}

// NewEpisodeMetadataPipeline returns nil unless the TMDB master switch and the
// episodes sub-switch are both on.
func NewEpisodeMetadataPipeline(store *Store, cfg TMDBMetadataConfig) (*EpisodeMetadataPipeline, error) {
	if !cfg.EpisodesEnabled() {
		return nil, nil
	}
	adapter, err := NewTMDBMetadataAdapter(cfg)
	if err != nil {
		return nil, err
	}
	return newEpisodeMetadataPipelineWithAdapter(store, cfg, adapter)
}

func newEpisodeMetadataPipelineWithAdapter(
	store *Store,
	cfg TMDBMetadataConfig,
	adapter *TMDBMetadataAdapter,
) (*EpisodeMetadataPipeline, error) {
	if store == nil || store.db == nil {
		return nil, errors.New("episode metadata store is required")
	}
	if adapter == nil {
		return nil, errors.New("episode metadata TMDB adapter is required")
	}
	descriptor := adapter.Descriptor()
	// Budgets are shared with discovery through the same source name, but each
	// episode-metadata HTTP request is reserved individually.
	descriptor.RequestCost = 1
	factTTL := descriptor.FactTTL
	if factTTL <= 0 || factTTL > episodeMetadataMaximumTTL {
		factTTL = episodeMetadataMaximumTTL
	}
	return &EpisodeMetadataPipeline{
		store: store, adapter: adapter, descriptor: descriptor, factTTL: factTTL, now: time.Now,
		backfillQueueDepth: episodeBackfillTargetQueueDepth,
	}, nil
}

func (p *EpisodeMetadataPipeline) Handlers() []WorkflowHandler {
	return []WorkflowHandler{episodeMetadataSeasonHandler{pipeline: p}}
}

// AttemptTimeout bounds one job attempt: a fixed number of TMDB requests plus
// database work.
func episodeMetadataAttemptTimeout(requestTimeout time.Duration) time.Duration {
	if requestTimeout <= 0 {
		requestTimeout = defaultTMDBRequestTimeout
	}
	return time.Duration(maximumEpisodeMetadataFetchesPerAttempt)*requestTimeout + 30*time.Second
}

// EnqueueSeries queues one job per provider season of a TMDB-identified
// series. Identical inputs within the refresh bucket deduplicate in the
// queue, so episode-list refreshes and the backfill sweep can both call it.
func (p *EpisodeMetadataPipeline) EnqueueSeries(ctx context.Context, series Media, episodes []Episode) (int, error) {
	return p.enqueueSeries(ctx, series, episodes, episodeMetadataEnqueueOptions{})
}

func (p *EpisodeMetadataPipeline) enqueueSeries(
	ctx context.Context,
	series Media,
	episodes []Episode,
	options episodeMetadataEnqueueOptions,
) (int, error) {
	if p == nil || len(episodes) == 0 || series.Type != ContentSeries {
		return 0, nil
	}
	if _, loaded := series.ExternalIDs["tmdb"]; !loaded {
		// Some callers (the nightly warmer) pass a projection without catalog
		// metadata. Identity and language come from the current catalog row.
		current, err := p.store.MediaByID(ctx, series.ID)
		if err != nil || current == nil || current.Type != ContentSeries {
			return 0, err
		}
		series = *current
	}
	tmdbID := strings.TrimSpace(series.ExternalIDs["tmdb"])
	if !validTMDBID.MatchString(tmdbID) {
		return 0, nil
	}
	bySeason := make(map[int][]Episode)
	for _, episode := range episodes {
		if episode.SeriesID == series.ID && episode.SeasonNumber >= 0 &&
			episode.SeasonNumber <= maximumEpisodeMetadataSeason && episode.EpisodeNumber >= 0 {
			bySeason[episode.SeasonNumber] = append(bySeason[episode.SeasonNumber], episode)
		}
	}
	seasons := make([]int, 0, len(bySeason))
	for season := range bySeason {
		seasons = append(seasons, season)
	}
	sort.Ints(seasons)
	var coverage map[int]episodeSeasonCoverage
	if options.skipComplete {
		var err error
		if coverage, err = p.store.episodeSeasonLinkCoverage(ctx, series.ID); err != nil {
			return 0, err
		}
	}
	language := episodeMetadataLanguages(series)[0]
	epoch := p.now().UTC().Truncate(episodeMetadataRefreshBucket).UnixMilli()
	inserted := 0
	for _, season := range seasons {
		if covered, found := coverage[season]; found && covered.Episodes > 0 && covered.Linked >= covered.Episodes {
			continue
		}
		_, created, err := p.store.EnqueueWorkflowJob(ctx, EnqueueWorkflowJob{
			JobType: EpisodeMetadataWorkflowJobType, Source: tmdbMetadataSourceName,
			DedupKey: "tmdb-episodes:series:" + series.ID + ":season:" + strconv.Itoa(season),
			Input: episodeMetadataSeasonInput{
				SeriesID: series.ID, SeasonNumber: season, SeriesTMDBID: tmdbID,
				EpisodeSetSHA256:  episodeMetadataEpisodeSetHash(bySeason[season]),
				PreferredLanguage: language, RefreshEpochMS: epoch, CacheFirst: options.cacheFirst,
			},
			AlgorithmVersion: episodeMetadataAlgorithmVersion, MaxAttempts: episodeMetadataMaxAttempts,
		})
		if err != nil {
			return inserted, err
		}
		if created {
			inserted++
		}
	}
	return inserted, nil
}

func (h episodeMetadataSeasonHandler) JobType() string { return EpisodeMetadataWorkflowJobType }

func (h episodeMetadataSeasonHandler) HandleWorkflowJob(ctx context.Context, job WorkflowJob) *WorkflowFailure {
	if version := strings.TrimSpace(job.AlgorithmVersion); version != episodeMetadataAlgorithmVersion &&
		version != episodeMetadataAlgorithmVersionV1 {
		return &WorkflowFailure{Category: "ALGORITHM_MISMATCH", Message: "episode metadata algorithm version changed", Permanent: true}
	}
	input, err := decodeEpisodeMetadataSeasonInput(job.InputJSON)
	if err != nil {
		return &WorkflowFailure{Category: "INVALID_INPUT", Message: "episode metadata input is invalid", Permanent: true}
	}
	return h.pipeline.processSeason(ctx, input)
}

func decodeEpisodeMetadataSeasonInput(raw json.RawMessage) (episodeMetadataSeasonInput, error) {
	var input episodeMetadataSeasonInput
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&input); err != nil {
		return input, err
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return input, errors.New("trailing episode metadata input")
	}
	input.SeriesID = strings.TrimSpace(input.SeriesID)
	if input.SeriesID == "" || len(input.SeriesID) > 256 || input.SeasonNumber < 0 ||
		input.SeasonNumber > maximumEpisodeMetadataSeason || !validTMDBID.MatchString(input.SeriesTMDBID) ||
		len(input.EpisodeSetSHA256) != 64 ||
		(input.PreferredLanguage != tmdbEpisodeFallbackLanguage && input.PreferredLanguage != tmdbEpisodeArabicLanguage) {
		return input, errors.New("episode metadata input is outside bounds")
	}
	return input, nil
}

// episodeMetadataAttempt carries the per-attempt request allowance.
type episodeMetadataAttempt struct {
	pipeline   *EpisodeMetadataPipeline
	ctx        context.Context
	tmdbID     int64
	fetches    int
	cacheFirst bool
}

type episodeMetadataLookup interface {
	season(number int, language string, wantedEpisodes []int) (*tmdbSeasonCache, *WorkflowFailure)
	summary() (*tmdbSeriesSummaryCache, *WorkflowFailure)
}

func (p *EpisodeMetadataPipeline) processSeason(ctx context.Context, input episodeMetadataSeasonInput) *WorkflowFailure {
	if until := p.suspended(); !until.IsZero() {
		return &WorkflowFailure{
			Category: "SOURCE_SUSPENDED", Message: "TMDB requests are paused after a credential rejection",
			RetryAfter: until.Sub(p.now()), Deferred: true,
		}
	}
	series, err := p.store.MediaByID(ctx, input.SeriesID)
	if err != nil {
		return episodeMetadataFailure("PERSISTENCE_ERROR", "episode metadata series could not be loaded")
	}
	if series == nil || series.Type != ContentSeries {
		return nil
	}
	allEpisodes, err := p.store.EpisodesForSeries(ctx, series.ID)
	if err != nil {
		return episodeMetadataFailure("PERSISTENCE_ERROR", "episode metadata season could not be loaded")
	}
	seasonEpisodes := make([]Episode, 0)
	// Highest plausible episode number per provider season, used to check
	// that provider and TMDB split seasons the same way.
	providerSeasons := make(map[int]int)
	for _, episode := range allEpisodes {
		if episode.EpisodeNumber <= maximumProviderEpisodeNumber {
			providerSeasons[episode.SeasonNumber] = max(providerSeasons[episode.SeasonNumber], episode.EpisodeNumber)
		}
		if episode.SeasonNumber == input.SeasonNumber {
			seasonEpisodes = append(seasonEpisodes, episode)
		}
	}
	episodeIDs := make([]string, 0, len(seasonEpisodes))
	for _, episode := range seasonEpisodes {
		episodeIDs = append(episodeIDs, episode.ID)
	}
	tmdbText := strings.TrimSpace(series.ExternalIDs["tmdb"])
	tmdbID, parseErr := strconv.ParseInt(tmdbText, 10, 64)
	if !validTMDBID.MatchString(tmdbText) || parseErr != nil || len(seasonEpisodes) == 0 {
		// The provider withdrew the identity or the season: keep nothing.
		if err := p.store.replaceEpisodeTMDBLinks(ctx, series.ID, input.SeasonNumber, episodeIDs, nil, p.now()); err != nil {
			return episodeMetadataFailure("PERSISTENCE_ERROR", "stale episode metadata links could not be removed")
		}
		return nil
	}
	languages := episodeMetadataLanguages(*series)
	attempt := &episodeMetadataAttempt{pipeline: p, ctx: ctx, tmdbID: tmdbID, cacheFirst: input.CacheFirst}
	lookup := episodeMetadataPrimaryLookup{attempt: attempt, language: languages[0]}
	matches, failure := matchProviderSeason(lookup, input.SeasonNumber, seasonEpisodes, providerSeasons)
	if failure != nil {
		return failure
	}
	numberedMatches := len(matches)
	// Collect every fetched language for the title veto and gap filling.
	byLanguage := make(map[string]map[int]*tmdbSeasonCache, len(languages))
	tmdbSeasons := distinctMatchedTMDBSeasons(matches)
	for index, language := range languages {
		if index > 0 && !episodeMetadataNeedsFallback(matches, byLanguage[languages[0]]) {
			break
		}
		byLanguage[language] = make(map[int]*tmdbSeasonCache, len(tmdbSeasons))
		for _, number := range tmdbSeasons {
			cache, failure := attempt.season(number, language, nil)
			if failure != nil {
				return failure
			}
			if cache != nil && cache.Status == tmdbCacheFound {
				byLanguage[language][number] = cache
			}
		}
	}
	// Provider titles are compared only with TMDB names in the provider's own
	// language. That language is fetched for matching only; display languages
	// stay Arabic-first or English.
	titleLanguages := providerTitleLanguages(*series, seasonEpisodes)
	if hasProviderEpisodeTitles(matches, seasonEpisodes, *series) {
		for _, language := range titleLanguages {
			if _, fetched := byLanguage[language]; fetched {
				continue
			}
			localized := make(map[int]*tmdbSeasonCache, len(tmdbSeasons))
			fetchFailed := false
			for _, number := range tmdbSeasons {
				cache, failure := attempt.season(number, language, nil)
				if failure != nil && failure.Deferred {
					return failure
				}
				if failure != nil {
					// Localized names are optional evidence. Without them these
					// titles are simply not comparable.
					log.Printf("episode metadata localized titles unavailable series=%s season=%d language=%s category=%s",
						series.ID, input.SeasonNumber, language, failure.Category)
					fetchFailed = true
					break
				}
				if cache != nil && cache.Status == tmdbCacheFound {
					localized[number] = cache
				}
			}
			byLanguage[language] = localized
			if fetchFailed {
				break
			}
		}
	}
	matches, veto := applyEpisodeTitleVeto(matches, seasonEpisodes, *series, byLanguage, titleLanguages)
	switch {
	case numberedMatches == 0:
		log.Printf("episode metadata season unmatched series=%s season=%d tmdb_id=%d episodes=%d reason=NUMBERING",
			series.ID, input.SeasonNumber, tmdbID, len(seasonEpisodes))
	case len(matches) == 0:
		log.Printf("episode metadata season unmatched series=%s season=%d tmdb_id=%d episodes=%d reason=TITLE_VETO agreed=%d disagreed=%d",
			series.ID, input.SeasonNumber, tmdbID, len(seasonEpisodes), veto.agreed, veto.disagreed)
	case veto.disagreed > 0 || veto.realigned > 0:
		log.Printf("episode metadata title check series=%s season=%d agreed=%d realigned=%d dropped=%d",
			series.ID, input.SeasonNumber, veto.agreed, veto.realigned, veto.disagreed)
	}
	hash := episodeMetadataEpisodeSetHash(seasonEpisodes)
	byID := make(map[string]Episode, len(seasonEpisodes))
	for _, episode := range seasonEpisodes {
		byID[episode.ID] = episode
	}
	links := make([]episodeTMDBLink, 0, len(matches))
	for _, match := range matches {
		episode := byID[match.EpisodeID]
		links = append(links, episodeTMDBLink{
			EpisodeID: match.EpisodeID, SeriesID: series.ID, SeasonNumber: episode.SeasonNumber,
			EpisodeNumber: episode.EpisodeNumber, TMDBID: tmdbID, TMDBSeason: match.TMDBSeason,
			TMDBEpisode: match.TMDBEpisode, Method: match.Method, Confidence: match.Confidence,
			PreferredLanguage: languages[0], EpisodeSetSHA256: hash,
		})
	}
	if err := p.store.replaceEpisodeTMDBLinks(ctx, series.ID, input.SeasonNumber, episodeIDs, links, p.now()); err != nil {
		log.Printf("episode metadata links store failed series=%s season=%d: %v", series.ID, input.SeasonNumber, redactError(err))
		return episodeMetadataFailure("PERSISTENCE_ERROR", "episode metadata links could not be stored")
	}
	return nil
}

type episodeMetadataPrimaryLookup struct {
	attempt  *episodeMetadataAttempt
	language string
}

func (lookup episodeMetadataPrimaryLookup) season(number int, _ string, wanted []int) (*tmdbSeasonCache, *WorkflowFailure) {
	return lookup.attempt.season(number, lookup.language, wanted)
}

func (lookup episodeMetadataPrimaryLookup) summary() (*tmdbSeriesSummaryCache, *WorkflowFailure) {
	return lookup.attempt.summary()
}

// season returns a fresh cached season, fetching it only when missing,
// expired, or (after a day) missing an episode the provider already lists.
func (a *episodeMetadataAttempt) season(number int, language string, wanted []int) (*tmdbSeasonCache, *WorkflowFailure) {
	p := a.pipeline
	unlock := p.lockFetch(fmt.Sprintf("season:%d:%d:%s", a.tmdbID, number, language))
	defer unlock()
	cached, err := p.store.tmdbSeasonCache(a.ctx, a.tmdbID, number, language)
	if err != nil {
		return nil, episodeMetadataFailure("PERSISTENCE_ERROR", "TMDB season cache could not be read")
	}
	now := p.now().UTC()
	if cached != nil && now.Before(cached.ExpiresAt) {
		if a.cacheFirst || cached.Status != tmdbCacheFound || !seasonListsNewEpisodes(cached, wanted) ||
			now.Sub(cached.FetchedAt) < episodeMetadataMissingRefetchAge {
			return cached, nil
		}
	}
	if failure := a.reserve(); failure != nil {
		return nil, failure
	}
	response, found, fetchErr := p.adapter.TVSeason(a.ctx, a.tmdbID, number, language)
	if fetchErr != nil {
		return nil, p.sourceFailure(a.ctx, fetchErr)
	}
	fetched := tmdbSeasonCache{
		TMDBID: a.tmdbID, SeasonNumber: number, Language: language, Status: tmdbCacheNotFound,
		FetchedAt: now.Truncate(time.Millisecond), ExpiresAt: now.Add(episodeMetadataNegativeTTL).Truncate(time.Millisecond),
	}
	if found {
		fetched.Status = tmdbCacheFound
		fetched.AirDate = validTMDBDate(response.AirDate)
		fetched.Episodes = normalizeTMDBSeasonEpisodes(response)
		fetched.ExpiresAt = now.Add(p.seasonTTL(fetched, now)).Truncate(time.Millisecond)
	}
	if err := p.store.storeTMDBSeasonCache(a.ctx, fetched); err != nil {
		log.Printf("TMDB season cache store failed tmdb_id=%d season=%d: %v", a.tmdbID, number, redactError(err))
		p.recordOutcome(a.ctx, false, "PERSISTENCE_ERROR")
		return nil, episodeMetadataFailure("PERSISTENCE_ERROR", "TMDB season cache could not be stored")
	}
	p.recordOutcome(a.ctx, true, "")
	return &fetched, nil
}

func (a *episodeMetadataAttempt) summary() (*tmdbSeriesSummaryCache, *WorkflowFailure) {
	p := a.pipeline
	unlock := p.lockFetch(fmt.Sprintf("series:%d", a.tmdbID))
	defer unlock()
	cached, err := p.store.tmdbSeriesSummaryCache(a.ctx, a.tmdbID)
	if err != nil {
		return nil, episodeMetadataFailure("PERSISTENCE_ERROR", "TMDB series cache could not be read")
	}
	now := p.now().UTC()
	if cached != nil && now.Before(cached.ExpiresAt) {
		return cached, nil
	}
	if failure := a.reserve(); failure != nil {
		return nil, failure
	}
	response, found, fetchErr := p.adapter.TVSeriesSummary(a.ctx, a.tmdbID)
	if fetchErr != nil {
		return nil, p.sourceFailure(a.ctx, fetchErr)
	}
	fetched := tmdbSeriesSummaryCache{
		TMDBID: a.tmdbID, Status: tmdbCacheNotFound, Seasons: []tmdbSeasonSummary{},
		FetchedAt: now.Truncate(time.Millisecond), ExpiresAt: now.Add(episodeMetadataNegativeTTL).Truncate(time.Millisecond),
	}
	if found {
		fetched.Status = tmdbCacheFound
		fetched.ExpiresAt = now.Add(min(episodeMetadataSeriesSummaryTTL, p.factTTL)).Truncate(time.Millisecond)
		for _, season := range response.Seasons {
			if season.SeasonNumber < 0 || season.SeasonNumber > maximumEpisodeMetadataSeason ||
				season.EpisodeCount < 0 || season.EpisodeCount > 10000 || len(fetched.Seasons) >= 500 {
				continue
			}
			fetched.Seasons = append(fetched.Seasons, tmdbSeasonSummary{
				SeasonNumber: season.SeasonNumber, EpisodeCount: season.EpisodeCount,
				AirDate: validTMDBDate(season.AirDate),
			})
		}
		sort.Slice(fetched.Seasons, func(i, j int) bool {
			return fetched.Seasons[i].SeasonNumber < fetched.Seasons[j].SeasonNumber
		})
	}
	if err := p.store.storeTMDBSeriesSummaryCache(a.ctx, fetched); err != nil {
		log.Printf("TMDB series cache store failed tmdb_id=%d: %v", a.tmdbID, redactError(err))
		p.recordOutcome(a.ctx, false, "PERSISTENCE_ERROR")
		return nil, episodeMetadataFailure("PERSISTENCE_ERROR", "TMDB series cache could not be stored")
	}
	p.recordOutcome(a.ctx, true, "")
	return &fetched, nil
}

// reserve enforces the per-attempt request cap and the shared TMDB budget.
// Budget denials and the per-attempt cap defer the job without consuming a
// retry attempt; cached responses written so far are reused next time.
func (a *episodeMetadataAttempt) reserve() *WorkflowFailure {
	p := a.pipeline
	if a.fetches >= maximumEpisodeMetadataFetchesPerAttempt {
		return &WorkflowFailure{
			Category: "FETCH_LIMIT", Message: errEpisodeMetadataFetchLimit.Error(),
			RetryAfter: time.Second, Deferred: true,
		}
	}
	retryAfter, err := p.store.reserveMetadataSourceRequest(a.ctx, p.descriptor, p.now())
	if err != nil {
		return episodeMetadataFailure("PERSISTENCE_ERROR", "TMDB request budget could not be reserved")
	}
	if retryAfter > 0 {
		return &WorkflowFailure{
			Category: "SOURCE_BUDGET", Message: "TMDB request budget is exhausted",
			RetryAfter: retryAfter, Deferred: true,
		}
	}
	a.fetches++
	return nil
}

func (p *EpisodeMetadataPipeline) sourceFailure(ctx context.Context, err error) *WorkflowFailure {
	failure := classifyMetadataSourceFailure(err)
	var httpError *MetadataSourceHTTPError
	if errors.As(err, &httpError) &&
		(httpError.StatusCode == http.StatusUnauthorized || httpError.StatusCode == http.StatusForbidden) {
		// A rejected credential affects every job. Pause instead of turning the
		// queue into dead letters; jobs consume one attempt per pause.
		p.suspend(episodeMetadataCredentialPause)
		failure.RetryAfter = episodeMetadataCredentialPause
	}
	p.recordOutcome(ctx, false, failure.Category)
	return failure
}

func (p *EpisodeMetadataPipeline) recordOutcome(ctx context.Context, succeeded bool, category string) {
	persistenceCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
	defer cancel()
	if err := p.store.recordMetadataSourceOutcome(
		persistenceCtx, tmdbMetadataSourceName, succeeded, category, p.now(),
	); err != nil {
		log.Printf("TMDB episode metadata outcome could not be recorded: %v", redactError(err))
	}
}

func (p *EpisodeMetadataPipeline) suspend(duration time.Duration) {
	p.breakerMu.Lock()
	defer p.breakerMu.Unlock()
	until := p.now().Add(duration)
	if until.After(p.suspendedUntil) {
		p.suspendedUntil = until
	}
	if !p.suspensionNoted {
		p.suspensionNoted = true
		log.Printf("TMDB rejected the episode metadata credential; pausing TMDB episode requests for %s", duration)
		p.incidents.ReportBackground("tmdb_paused", "TMDB rejected episode metadata credentials (HTTP 401/403); requests paused for "+duration.String())
	}
}

func (p *EpisodeMetadataPipeline) suspended() time.Time {
	p.breakerMu.Lock()
	defer p.breakerMu.Unlock()
	if p.suspendedUntil.IsZero() || !p.now().Before(p.suspendedUntil) {
		p.suspendedUntil = time.Time{}
		p.suspensionNoted = false
		return time.Time{}
	}
	return p.suspendedUntil
}

func (p *EpisodeMetadataPipeline) lockFetch(key string) func() {
	hash := fnv.New32a()
	_, _ = hash.Write([]byte(key))
	mutex := &p.fetchLocks[hash.Sum32()%uint32(len(p.fetchLocks))]
	mutex.Lock()
	return mutex.Unlock
}

// seasonTTL keeps successful responses at most 180 days, and refreshes a
// season that aired recently sooner because its episodes are still changing.
func (p *EpisodeMetadataPipeline) seasonTTL(season tmdbSeasonCache, now time.Time) time.Duration {
	ttl := p.factTTL
	latest := season.AirDate
	for _, episode := range season.Episodes {
		if episode.AirDate > latest {
			latest = episode.AirDate
		}
	}
	if aired, err := time.Parse("2006-01-02", latest); err == nil &&
		aired.After(now.Add(-episodeMetadataRecentSeasonWindow)) {
		ttl = min(ttl, episodeMetadataRecentSeasonTTL)
	}
	if len(season.Episodes) == 0 {
		ttl = min(ttl, episodeMetadataNegativeTTL)
	}
	return ttl
}

func episodeMetadataFailure(category, message string) *WorkflowFailure {
	return &WorkflowFailure{Category: category, Message: message, RetryAfter: time.Second}
}

func normalizeTMDBSeasonEpisodes(response tmdbTVSeason) []tmdbEpisodeCache {
	seen := make(map[int]struct{}, len(response.Episodes))
	episodes := make([]tmdbEpisodeCache, 0, len(response.Episodes))
	for _, source := range response.Episodes {
		if source.EpisodeNumber < 0 || source.EpisodeNumber > 100000 || len(episodes) >= 10000 {
			continue
		}
		if _, duplicate := seen[source.EpisodeNumber]; duplicate {
			continue
		}
		seen[source.EpisodeNumber] = struct{}{}
		episode := tmdbEpisodeCache{
			EpisodeNumber: source.EpisodeNumber, TMDBEpisodeID: max(source.ID, 0),
			Name:     boundedUTF8(strings.Join(strings.Fields(source.Name), " "), 512),
			Overview: boundedUTF8(strings.TrimSpace(source.Overview), 4000),
			AirDate:  validTMDBDate(source.AirDate),
		}
		if validTMDBMetadataImagePath.MatchString(source.StillPath) {
			episode.StillPath = source.StillPath
		}
		if source.Runtime != nil && *source.Runtime >= 1 && *source.Runtime <= 1440 {
			value := *source.Runtime
			episode.RuntimeMinutes = &value
		}
		episodes = append(episodes, episode)
	}
	return sortedTMDBEpisodes(episodes)
}

var validTMDBDatePattern = regexp.MustCompile(`^[0-9]{4}-[0-9]{2}-[0-9]{2}$`)

func validTMDBDate(value string) string {
	value = strings.TrimSpace(value)
	if !validTMDBDatePattern.MatchString(value) {
		return ""
	}
	if _, err := time.Parse("2006-01-02", value); err != nil {
		return ""
	}
	return value
}

// seasonListsNewEpisodes reports whether the provider lists episodes TMDB
// lacks that plausibly aired after the cached copy: missing numbers no more
// than a few past TMDB's last episode. Absolute or garbage provider numbers
// never trigger a refetch.
func seasonListsNewEpisodes(season *tmdbSeasonCache, wanted []int) bool {
	if season == nil || len(wanted) == 0 {
		return false
	}
	present := make(map[int]struct{}, len(season.Episodes))
	maximumCached := 0
	for _, episode := range season.Episodes {
		present[episode.EpisodeNumber] = struct{}{}
		maximumCached = max(maximumCached, episode.EpisodeNumber)
	}
	missing := false
	for _, number := range wanted {
		if number > maximumCached+episodeMetadataNewEpisodeWindow {
			return false
		}
		if _, found := present[number]; !found {
			missing = true
		}
	}
	return missing
}

// episodeMetadataLanguages returns the request order. Arabic-script series
// ask TMDB for Arabic first and fill gaps from English; others use English.
func episodeMetadataLanguages(series Media) []string {
	if arabicTitled(series.Name) || arabicTitled(series.Presentation.DisplayTitle) {
		return []string{tmdbEpisodeArabicLanguage, tmdbEpisodeFallbackLanguage}
	}
	return []string{tmdbEpisodeFallbackLanguage}
}

var (
	// TMDB language tags for provider language prefixes. Spanish and
	// Portuguese editions use either regional translation, so both are tried.
	providerTitleTMDBLanguages = map[string][]string{
		"de": {"de-DE"}, "pl": {"pl-PL"}, "es": {"es-ES", "es-MX"}, "it": {"it-IT"},
		"el": {"el-GR"}, "fr": {"fr-FR"}, "tr": {"tr-TR"}, "nl": {"nl-NL"},
		"pt": {"pt-BR", "pt-PT"}, "ru": {"ru-RU"}, "ja": {"ja-JP"}, "ko": {"ko-KR"},
		"fa": {"fa-IR"}, "he": {"he-IL"}, "hi": {"hi-IN"}, "ur": {"ur-PK"}, "zh": {"zh-CN"},
		"ar": {"ar-SA"}, "en": {"en-US"},
	}
	// Region-only prefixes (for example "GR - ") imply the region's language.
	providerRegionLanguages = map[string]string{
		"GR": "el", "DE": "de", "AT": "de", "CH": "de", "ES": "es", "MX": "es", "IT": "it",
		"FR": "fr", "TR": "tr", "PL": "pl", "NL": "nl", "PT": "pt", "BR": "pt", "RU": "ru",
		"JP": "ja", "KR": "ko", "IR": "fa", "IL": "he", "IN": "hi", "CN": "zh", "AE": "ar",
		"US": "en", "GB": "en", "UK": "en", "CA": "en", "AU": "en",
	}
	providerRegionalTMDBLanguages = map[string]string{
		"es:MX": "es-MX", "es:ES": "es-ES", "pt:BR": "pt-BR", "pt:PT": "pt-PT",
		"de:AT": "de-AT", "de:CH": "de-CH", "fr:CA": "fr-CA",
	}
)

// providerTitleLanguages returns the TMDB languages that provider episode
// titles are written in, from the provider's language or region prefix on the
// series (or, failing that, on an episode). Arabic-script series use Arabic;
// everything else defaults to English.
func providerTitleLanguages(series Media, episodes []Episode) []string {
	if arabicTitled(series.Name) || arabicTitled(series.Presentation.DisplayTitle) {
		return []string{tmdbEpisodeArabicLanguage}
	}
	language, region := providerPrefixLanguage(series.Name)
	for index := 0; language == "" && index < len(episodes) && index < 3; index++ {
		language, region = providerPrefixLanguage(episodes[index].Name)
	}
	if tag, found := providerRegionalTMDBLanguages[language+":"+region]; found {
		return []string{tag}
	}
	if tags, found := providerTitleTMDBLanguages[language]; found {
		return tags
	}
	return []string{tmdbEpisodeFallbackLanguage}
}

func providerPrefixLanguage(name string) (string, string) {
	language, region := "", ""
	for _, tag := range ParseProviderTitle(name).Tags {
		switch {
		case strings.HasPrefix(tag, "LANGUAGE:"):
			token := strings.TrimPrefix(tag, "LANGUAGE:")
			if language == "" {
				language = providerLanguageCodes[token]
			}
			if token == "QC" {
				region = "CA"
			}
		case strings.HasPrefix(tag, "REGION:") && region == "":
			region = strings.TrimPrefix(tag, "REGION:")
		}
	}
	if language == "" {
		language = providerRegionLanguages[region]
	}
	return language, region
}

func hasProviderEpisodeTitles(matches []episodeTMDBMatch, episodes []Episode, series Media) bool {
	names := make(map[string]string, len(episodes))
	for _, episode := range episodes {
		names[episode.ID] = episode.Name
	}
	for _, match := range matches {
		if providerEpisodeRealTitle(names[match.EpisodeID], series) != "" {
			return true
		}
	}
	return false
}

func arabicTitled(value string) bool {
	arabic, other := 0, 0
	for _, r := range value {
		if !unicode.IsLetter(r) {
			continue
		}
		if unicode.Is(unicode.Arabic, r) {
			arabic++
		} else {
			other++
		}
	}
	return arabic >= 2 && arabic >= other
}

func episodeMetadataEpisodeSetHash(episodes []Episode) string {
	sorted := append([]Episode(nil), episodes...)
	sort.Slice(sorted, func(i, j int) bool {
		if sorted[i].SeasonNumber != sorted[j].SeasonNumber {
			return sorted[i].SeasonNumber < sorted[j].SeasonNumber
		}
		if sorted[i].EpisodeNumber != sorted[j].EpisodeNumber {
			return sorted[i].EpisodeNumber < sorted[j].EpisodeNumber
		}
		return sorted[i].ID < sorted[j].ID
	})
	hash := sha256.New()
	for _, episode := range sorted {
		_, _ = fmt.Fprintf(hash, "%d\x00%d\x00%s\x00%s\n",
			episode.SeasonNumber, episode.EpisodeNumber, episode.ID, episode.Name)
	}
	return hex.EncodeToString(hash.Sum(nil))
}

// episodeTMDBMatch maps one provider episode to TMDB coordinates.
type episodeTMDBMatch struct {
	EpisodeID   string
	TMDBSeason  int
	TMDBEpisode int
	Method      string
	Confidence  float64
}

// matchProviderSeason applies the conservative numbering rules. It returns no
// matches whenever the evidence is ambiguous; it never guesses.
// providerSeasons maps every provider season of the series to its highest
// plausible episode number.
func matchProviderSeason(
	lookup episodeMetadataLookup,
	providerSeason int,
	episodes []Episode,
	providerSeasons map[int]int,
) ([]episodeTMDBMatch, *WorkflowFailure) {
	byNumber := make(map[int][]Episode)
	numbers := make([]int, 0, len(episodes))
	for _, episode := range episodes {
		if episode.EpisodeNumber < 1 || episode.EpisodeNumber > maximumProviderEpisodeNumber {
			continue
		}
		if _, seen := byNumber[episode.EpisodeNumber]; !seen {
			numbers = append(numbers, episode.EpisodeNumber)
		}
		byNumber[episode.EpisodeNumber] = append(byNumber[episode.EpisodeNumber], episode)
	}
	if len(numbers) == 0 {
		return nil, nil
	}
	sort.Ints(numbers)
	direct := func(season *tmdbSeasonCache, method string, confidence float64, strict bool) []episodeTMDBMatch {
		if season == nil || season.Status != tmdbCacheFound || !episodeNumbersAlign(numbers, season, strict) {
			return nil
		}
		present := make(map[int]struct{}, len(season.Episodes))
		for _, episode := range season.Episodes {
			present[episode.EpisodeNumber] = struct{}{}
		}
		var matches []episodeTMDBMatch
		for _, number := range numbers {
			if _, found := present[number]; !found {
				continue
			}
			for _, episode := range byNumber[number] {
				matches = append(matches, episodeTMDBMatch{
					EpisodeID: episode.ID, TMDBSeason: season.SeasonNumber, TMDBEpisode: number,
					Method: method, Confidence: confidence,
				})
			}
		}
		return matches
	}

	switch {
	case providerSeason == 0:
		season, failure := lookup.season(0, "", numbers)
		if failure != nil {
			return nil, failure
		}
		return direct(season, episodeMatchSpecial, 0.7, true), nil
	case providerSeason >= 1900 && providerSeason <= 2200:
		summary, failure := lookup.summary()
		if failure != nil || summary == nil || summary.Status != tmdbCacheFound {
			return nil, failure
		}
		candidate := -1
		for _, season := range summary.Seasons {
			if season.SeasonNumber >= 1 && metadataYear(season.AirDate) == providerSeason {
				if candidate >= 0 {
					return nil, nil // Two seasons aired that year: ambiguous.
				}
				candidate = season.SeasonNumber
			}
		}
		if candidate < 0 {
			return nil, nil
		}
		season, failure := lookup.season(candidate, "", numbers)
		if failure != nil {
			return nil, failure
		}
		return direct(season, episodeMatchYearSeason, 0.85, false), nil
	}

	season, failure := lookup.season(providerSeason, "", numbers)
	if failure != nil {
		return nil, failure
	}
	if matches := direct(season, episodeMatchDirect, 0.95, false); len(matches) > 0 {
		return matches, nil
	}
	if tmdbSeasonNumbersAbsolutely(season) && numbers[0] == 1 {
		// TMDB numbers this season absolutely (One Piece style) while the
		// provider restarts at 1: map by position, only when both sides split
		// the show into the same seasons.
		summary, failure := lookup.summary()
		if failure != nil || summary == nil || summary.Status != tmdbCacheFound {
			return nil, failure
		}
		if !seasonPositionsAgree(numbers, season, summary.Seasons, providerSeason, providerSeasons) {
			return nil, nil
		}
		var matches []episodeTMDBMatch
		for _, number := range numbers {
			for _, episode := range byNumber[number] {
				matches = append(matches, episodeTMDBMatch{
					EpisodeID: episode.ID, TMDBSeason: season.SeasonNumber,
					TMDBEpisode: season.Episodes[number-1].EpisodeNumber,
					Method:      episodeMatchAbsolute, Confidence: 0.75,
				})
			}
		}
		return matches, nil
	}
	if !absoluteNumberingEligible(numbers, season, providerSeason, len(providerSeasons)) {
		return nil, nil
	}
	summary, failure := lookup.summary()
	if failure != nil || summary == nil || summary.Status != tmdbCacheFound {
		return nil, failure
	}
	positions, ok := absoluteEpisodePositions(numbers, summary.Seasons)
	if !ok {
		return nil, nil
	}
	seasons := make(map[int]*tmdbSeasonCache)
	for _, number := range numbers {
		target := positions[number]
		if _, loaded := seasons[target.season]; loaded {
			continue
		}
		cache, failure := lookup.season(target.season, "", nil)
		if failure != nil {
			return nil, failure
		}
		// Offsets come from the summary. A season whose episode list disagrees
		// with its summary count makes every later offset suspect.
		if cache == nil || cache.Status != tmdbCacheFound || len(cache.Episodes) != target.count {
			return nil, nil
		}
		seasons[target.season] = cache
	}
	var matches []episodeTMDBMatch
	for _, number := range numbers {
		target := positions[number]
		tmdbEpisode := seasons[target.season].Episodes[target.position-1]
		for _, episode := range byNumber[number] {
			matches = append(matches, episodeTMDBMatch{
				EpisodeID: episode.ID, TMDBSeason: target.season, TMDBEpisode: tmdbEpisode.EpisodeNumber,
				Method: episodeMatchAbsolute, Confidence: 0.8,
			})
		}
	}
	return matches, nil
}

// episodeNumbersAlign is the direct-numbering rule: at least 80% of provider
// episode numbers exist in the TMDB season and the provider does not run more
// than two episodes past TMDB. Strict alignment (specials) requires all.
func episodeNumbersAlign(numbers []int, season *tmdbSeasonCache, strict bool) bool {
	if len(numbers) == 0 || season == nil || len(season.Episodes) == 0 {
		return false
	}
	present := make(map[int]struct{}, len(season.Episodes))
	maximumTMDB := 0
	for _, episode := range season.Episodes {
		present[episode.EpisodeNumber] = struct{}{}
		maximumTMDB = max(maximumTMDB, episode.EpisodeNumber)
	}
	covered := 0
	for _, number := range numbers {
		if _, found := present[number]; found {
			covered++
		}
	}
	maximumProvider := numbers[len(numbers)-1]
	if strict {
		return covered == len(numbers) && maximumProvider <= maximumTMDB
	}
	return float64(covered)/float64(len(numbers)) >= episodeDirectMinimumCoverage &&
		maximumProvider <= maximumTMDB+episodeDirectCountTolerance
}

// absoluteNumberingEligible accepts only strong signals of absolute
// numbering: a single provider season that runs past TMDB's matching season,
// or a later provider season whose numbering starts after TMDB's season ends.
func absoluteNumberingEligible(numbers []int, season *tmdbSeasonCache, providerSeason, providerSeasonCount int) bool {
	if len(numbers) == 0 || providerSeason < 1 {
		return false
	}
	seasonCount := 0
	if season != nil && season.Status == tmdbCacheFound {
		for _, episode := range season.Episodes {
			seasonCount = max(seasonCount, episode.EpisodeNumber)
		}
	}
	minimum, maximum := numbers[0], numbers[len(numbers)-1]
	// Dense numbering only: sparse or garbage numbers never map absolutely.
	if float64(len(numbers)) < 0.5*float64(maximum-minimum+1) {
		return false
	}
	if providerSeasonCount == 1 && maximum > seasonCount+episodeDirectCountTolerance && len(numbers) > seasonCount {
		return true
	}
	return providerSeason > 1 && seasonCount > 0 && minimum > seasonCount
}

// tmdbSeasonNumbersAbsolutely reports a TMDB season whose episode numbers are
// one contiguous run that does not start at 1.
func tmdbSeasonNumbersAbsolutely(season *tmdbSeasonCache) bool {
	if season == nil || season.Status != tmdbCacheFound || len(season.Episodes) == 0 ||
		season.Episodes[0].EpisodeNumber <= 1 {
		return false
	}
	for index, episode := range season.Episodes {
		if episode.EpisodeNumber != season.Episodes[0].EpisodeNumber+index {
			return false
		}
	}
	return true
}

// seasonPositionsAgree accepts positional mapping only when (1) TMDB's
// numbering really continues across its regular seasons, (2) the provider's
// season is dense, starts at 1, and fits inside TMDB's season, and (3) the
// provider splits seasons like TMDB: no provider season is longer than TMDB's,
// and at least one other complete provider season has exactly TMDB's count
// (a lone provider season must match TMDB's count exactly).
func seasonPositionsAgree(
	numbers []int,
	season *tmdbSeasonCache,
	summary []tmdbSeasonSummary,
	providerSeason int,
	providerSeasons map[int]int,
) bool {
	counts := make(map[int]int, len(summary))
	regular := make([]int, 0, len(summary))
	for _, entry := range summary {
		if entry.SeasonNumber >= 1 {
			counts[entry.SeasonNumber] = entry.EpisodeCount
			regular = append(regular, entry.SeasonNumber)
		}
	}
	sort.Ints(regular)
	before := 0
	for index, number := range regular {
		if number != index+1 || counts[number] <= 0 {
			return false
		}
		if number < providerSeason {
			before += counts[number]
		}
	}
	if counts[providerSeason] != len(season.Episodes) || season.Episodes[0].EpisodeNumber != before+1 {
		return false
	}
	maximum := numbers[len(numbers)-1]
	if maximum > len(season.Episodes) || float64(len(numbers)) < 0.5*float64(maximum) {
		return false
	}
	agreeing, others := 0, 0
	for number, providerMaximum := range providerSeasons {
		if number < 1 || number == providerSeason {
			continue
		}
		others++
		count, known := counts[number]
		if !known || providerMaximum > count {
			return false
		}
		if providerMaximum == count {
			agreeing++
		}
	}
	if others == 0 {
		return maximum == len(season.Episodes)
	}
	return agreeing > 0
}

type absoluteEpisodePosition struct {
	season   int
	position int
	count    int
}

// absoluteEpisodePositions concatenates TMDB's regular seasons in order. It
// requires contiguous season numbers from 1 and enough episodes to cover the
// provider's highest number.
func absoluteEpisodePositions(numbers []int, summary []tmdbSeasonSummary) (map[int]absoluteEpisodePosition, bool) {
	regular := make([]tmdbSeasonSummary, 0, len(summary))
	for _, season := range summary {
		if season.SeasonNumber >= 1 {
			regular = append(regular, season)
		}
	}
	sort.Slice(regular, func(i, j int) bool { return regular[i].SeasonNumber < regular[j].SeasonNumber })
	total := 0
	for index, season := range regular {
		if season.SeasonNumber != index+1 || season.EpisodeCount <= 0 {
			return nil, false
		}
		total += season.EpisodeCount
	}
	if len(regular) == 0 || numbers[len(numbers)-1] > total {
		return nil, false
	}
	positions := make(map[int]absoluteEpisodePosition, len(numbers))
	needed := make(map[int]struct{})
	for _, number := range numbers {
		before := 0
		for _, season := range regular {
			if number <= before+season.EpisodeCount {
				positions[number] = absoluteEpisodePosition{
					season: season.SeasonNumber, position: number - before, count: season.EpisodeCount,
				}
				needed[season.SeasonNumber] = struct{}{}
				break
			}
			before += season.EpisodeCount
		}
	}
	if len(needed) > maximumEpisodeMetadataAbsoluteSeasons {
		return nil, false
	}
	return positions, len(positions) == len(numbers)
}

func distinctMatchedTMDBSeasons(matches []episodeTMDBMatch) []int {
	seen := make(map[int]struct{})
	seasons := make([]int, 0, 1)
	for _, match := range matches {
		if _, found := seen[match.TMDBSeason]; !found {
			seen[match.TMDBSeason] = struct{}{}
			seasons = append(seasons, match.TMDBSeason)
		}
	}
	sort.Ints(seasons)
	return seasons
}

// episodeMetadataNeedsFallback reports whether any matched episode lacks a
// usable overview, title, or still in the preferred language.
func episodeMetadataNeedsFallback(matches []episodeTMDBMatch, primary map[int]*tmdbSeasonCache) bool {
	for _, match := range matches {
		episode, found := tmdbEpisodeAt(primary, match.TMDBSeason, match.TMDBEpisode)
		if !found || strings.TrimSpace(episode.Overview) == "" || genericTMDBEpisodeName(episode.Name) ||
			episode.StillPath == "" {
			return true
		}
	}
	return false
}

func tmdbEpisodeAt(seasons map[int]*tmdbSeasonCache, season, number int) (tmdbEpisodeCache, bool) {
	cache := seasons[season]
	if cache == nil {
		return tmdbEpisodeCache{}, false
	}
	index := sort.Search(len(cache.Episodes), func(i int) bool { return cache.Episodes[i].EpisodeNumber >= number })
	if index < len(cache.Episodes) && cache.Episodes[index].EpisodeNumber == number {
		return cache.Episodes[index], true
	}
	return tmdbEpisodeCache{}, false
}

type episodeTitleVeto struct {
	agreed, realigned, disagreed int
}

// applyEpisodeTitleVeto compares real provider titles with TMDB names.
//   - Agreement in any fetched language (same script) confirms the episode
//     (confidence 1.0).
//   - A title that agrees with exactly one other episode of the same TMDB
//     season re-points the link there (provider order differs from TMDB's).
//   - Disagreement counts only against a TMDB name in the provider's own
//     language that is a real translation: an English name never vetoes a
//     German title, and a localized name identical to the English one is
//     treated as untranslated.
//
// If disagreements outnumber confirmations the whole season is rejected (a
// wrong TMDB id or off-by-one numbering); otherwise disagreeing episodes are
// dropped individually.
func applyEpisodeTitleVeto(
	matches []episodeTMDBMatch,
	episodes []Episode,
	series Media,
	byLanguage map[string]map[int]*tmdbSeasonCache,
	titleLanguages []string,
) ([]episodeTMDBMatch, episodeTitleVeto) {
	byID := make(map[string]Episode, len(episodes))
	for _, episode := range episodes {
		byID[episode.ID] = episode
	}
	type verdict int
	const (
		notComparable verdict = iota
		agrees
		disagrees
	)
	verdicts := make([]verdict, len(matches))
	var stats episodeTitleVeto
	for index := range matches {
		match := matches[index]
		providerTitle := providerEpisodeRealTitle(byID[match.EpisodeID].Name, series)
		if providerTitle == "" {
			continue
		}
		script := dominantTitleScript(providerTitle)
		if tmdbTitleAgreesAt(byLanguage, match.TMDBSeason, match.TMDBEpisode, providerTitle, script) {
			verdicts[index] = agrees
			matches[index].Confidence = 1
			stats.agreed++
			continue
		}
		if target, found := uniqueAgreeingTMDBEpisode(byLanguage, match.TMDBSeason, providerTitle, script); found {
			verdicts[index] = agrees
			matches[index].TMDBEpisode = target
			matches[index].Confidence = min(match.Confidence, 0.9)
			stats.realigned++
			continue
		}
		if providerLanguageNameComparable(byLanguage, titleLanguages, match.TMDBSeason, match.TMDBEpisode, script) {
			verdicts[index] = disagrees
			stats.disagreed++
		}
	}
	if stats.disagreed > stats.agreed+stats.realigned {
		return nil, stats
	}
	kept := matches[:0]
	for index, match := range matches {
		if verdicts[index] != disagrees {
			kept = append(kept, match)
		}
	}
	return kept, stats
}

// comparableTMDBName returns a normalized, non-generic TMDB name in the given
// script, or "".
func comparableTMDBName(episode tmdbEpisodeCache, script string) string {
	if genericTMDBEpisodeName(episode.Name) {
		return ""
	}
	name := normalizeEpisodeTitle(episode.Name)
	if name == "" || dominantTitleScript(name) != script {
		return ""
	}
	return name
}

func tmdbTitleAgreesAt(byLanguage map[string]map[int]*tmdbSeasonCache, season, number int, title, script string) bool {
	for _, seasons := range byLanguage {
		episode, found := tmdbEpisodeAt(seasons, season, number)
		if !found {
			continue
		}
		if name := comparableTMDBName(episode, script); name != "" && episodeTitlesAgree(title, name) {
			return true
		}
	}
	return false
}

func uniqueAgreeingTMDBEpisode(byLanguage map[string]map[int]*tmdbSeasonCache, season int, title, script string) (int, bool) {
	agreeing := make(map[int]struct{})
	for _, seasons := range byLanguage {
		cache := seasons[season]
		if cache == nil {
			continue
		}
		for _, episode := range cache.Episodes {
			if name := comparableTMDBName(episode, script); name != "" && episodeTitlesAgree(title, name) {
				agreeing[episode.EpisodeNumber] = struct{}{}
			}
		}
	}
	if len(agreeing) != 1 {
		return 0, false
	}
	for number := range agreeing {
		return number, true
	}
	return 0, false
}

func providerLanguageNameComparable(
	byLanguage map[string]map[int]*tmdbSeasonCache,
	titleLanguages []string,
	season, number int,
	script string,
) bool {
	english, hasEnglish := tmdbEpisodeAt(byLanguage[tmdbEpisodeFallbackLanguage], season, number)
	for _, language := range titleLanguages {
		episode, found := tmdbEpisodeAt(byLanguage[language], season, number)
		if !found {
			continue
		}
		name := comparableTMDBName(episode, script)
		if name == "" {
			continue
		}
		if language != tmdbEpisodeFallbackLanguage && hasEnglish && normalizeEpisodeTitle(english.Name) == name {
			continue // TMDB returned the English title: not a translation.
		}
		return true
	}
	return false
}

var (
	// providerEpisodeAnchors find the episode code; the real title is what
	// follows it, whatever spelling the series part before it uses.
	providerEpisodeAnchors = []*regexp.Regexp{
		regexp.MustCompile(`\bs\s?\d{1,4}\s?e\s?\d{1,5}\b`),
		regexp.MustCompile(`\b\d{1,2}x\d{1,4}\b`),
		regexp.MustCompile(`(^|\s)(episode|episodio|episódio|épisode|folge|odcinek|bölüm|capitulo|capítulo|επεισόδιο|επεισοδιο|ep|e|الحلقه|حلقه)\s*\d+`),
	}
	providerEpisodeCodePatterns = []*regexp.Regexp{
		regexp.MustCompile(`(^|\s)(season|saison|temporada|staffel|sezon|الموسم|موسم)\s*\d+`),
		regexp.MustCompile(`(^|\s)\d+(\s|$)`),
	}
	trailingTitleYear             = regexp.MustCompile(`\s(18|19|20|21)\d{2}$`)
	genericTMDBEpisodeNamePattern = regexp.MustCompile(
		`^(episode|episodio|episódio|épisode|folge|aflevering|odcinek|bölüm|capitulo|capítulo|avsnitt|afsnit|jakso|epizoda|επεισόδιο|επεισοδιο|серия|эпизод|الحلقه|حلقه)\s*\d+$`,
	)
	providerTitleDecorations = map[string]struct{}{
		"multi": {}, "vostfr": {}, "vf": {}, "vo": {}, "dual": {}, "audio": {}, "dubbed": {}, "subbed": {},
	}
)

// providerEpisodeRealTitle returns the normalized title a provider gave an
// episode, or "" when it carries none. When an episode code (S05E07, 5x07,
// "Episode 7") is present, only the text after it counts, so a series part
// spelled differently from the catalog name is never mistaken for a title.
func providerEpisodeRealTitle(name string, series Media) string {
	value := normalizeEpisodeTitle(name)
	anchorEnd := -1
	for _, pattern := range providerEpisodeAnchors {
		for _, location := range pattern.FindAllStringIndex(value, -1) {
			anchorEnd = max(anchorEnd, location[1])
		}
	}
	if anchorEnd >= 0 {
		value = strings.TrimSpace(value[anchorEnd:])
	} else {
		for _, seriesTitle := range []string{series.Name, series.Presentation.DisplayTitle, series.Presentation.CanonicalTitle} {
			prefix := normalizeEpisodeTitle(seriesTitle)
			for _, candidate := range []string{prefix, trailingTitleYear.ReplaceAllString(prefix, "")} {
				if candidate != "" && (value == candidate || strings.HasPrefix(value, candidate+" ")) {
					value = strings.TrimSpace(value[len(candidate):])
				}
			}
		}
		for range 2 {
			for _, pattern := range providerEpisodeCodePatterns {
				value = strings.TrimSpace(pattern.ReplaceAllString(value, " "))
			}
		}
	}
	value = strings.Join(strings.Fields(value), " ")
	decorative := true
	for _, token := range strings.Fields(value) {
		upper := strings.ToUpper(token)
		_, language := providerLanguageCodes[upper]
		_, decoration := providerTitleDecorations[token]
		if !language && !decoration && providerQualityTags[upper] == "" && providerSubtitleTags[upper] == "" &&
			providerSourceTags[upper] == "" && providerServiceTags[upper] == "" {
			decorative = false
			break
		}
	}
	letters := 0
	for _, r := range value {
		if unicode.IsLetter(r) {
			letters++
		}
	}
	if decorative || letters < 3 || value == normalizeEpisodeTitle(series.Name) {
		return ""
	}
	return value
}

func genericTMDBEpisodeName(name string) bool {
	value := normalizeEpisodeTitle(name)
	if value == "" {
		return true
	}
	if _, err := strconv.Atoi(strings.ReplaceAll(value, " ", "")); err == nil {
		return true
	}
	return genericTMDBEpisodeNamePattern.MatchString(value)
}

// normalizeEpisodeTitle lowercases, removes combining marks (including Arabic
// diacritics), folds common Arabic letter variants, and collapses punctuation.
func normalizeEpisodeTitle(value string) string {
	var builder strings.Builder
	spacePending := false
	for _, r := range strings.ToLower(strings.TrimSpace(value)) {
		switch {
		case unicode.Is(unicode.Mn, r) || r == 'ـ':
			continue
		case unicode.IsLetter(r) || unicode.IsDigit(r):
			switch r {
			case 'أ', 'إ', 'آ', 'ٱ':
				r = 'ا'
			case 'ة':
				r = 'ه'
			case 'ى':
				r = 'ي'
			}
			if spacePending && builder.Len() > 0 {
				builder.WriteByte(' ')
			}
			builder.WriteRune(r)
			spacePending = false
		default:
			spacePending = builder.Len() > 0
		}
	}
	return builder.String()
}

func dominantTitleScript(value string) string {
	arabic, latin, other := 0, 0, 0
	for _, r := range value {
		switch {
		case !unicode.IsLetter(r):
		case unicode.Is(unicode.Arabic, r):
			arabic++
		case unicode.Is(unicode.Latin, r):
			latin++
		default:
			other++
		}
	}
	switch {
	case arabic >= latin && arabic >= other && arabic > 0:
		return "arabic"
	case latin >= other && latin > 0:
		return "latin"
	case other > 0:
		return "other"
	}
	return ""
}

// episodeTitlesAgree accepts equality, containment of a meaningful title, or
// at least half of the distinct words in common.
func episodeTitlesAgree(left, right string) bool {
	if left == "" || right == "" {
		return false
	}
	if left == right {
		return true
	}
	shorter, longer := left, right
	if len([]rune(shorter)) > len([]rune(longer)) {
		shorter, longer = longer, shorter
	}
	if len([]rune(shorter)) >= 5 && strings.Contains(" "+longer+" ", " "+shorter+" ") {
		return true
	}
	leftWords := make(map[string]struct{})
	for _, word := range strings.Fields(left) {
		leftWords[word] = struct{}{}
	}
	rightWords := make(map[string]struct{})
	for _, word := range strings.Fields(right) {
		rightWords[word] = struct{}{}
	}
	shared := 0
	for word := range leftWords {
		if _, found := rightWords[word]; found {
			shared++
		}
	}
	union := len(leftWords) + len(rightWords) - shared
	if union > 0 && float64(shared)/float64(union) >= 0.5 {
		return true
	}
	// Spelling variants ("pyjama day" / "pajama day").
	return titleSimilarity(left, right) >= 0.85
}

// titleSimilarity is 1 - normalized Levenshtein distance for titles of at
// least six and at most 200 runes; otherwise 0.
func titleSimilarity(left, right string) float64 {
	a, b := []rune(left), []rune(right)
	if len(a) < 6 || len(b) < 6 || len(a) > 200 || len(b) > 200 {
		return 0
	}
	previous := make([]int, len(b)+1)
	current := make([]int, len(b)+1)
	for j := range previous {
		previous[j] = j
	}
	for i := 1; i <= len(a); i++ {
		current[0] = i
		for j := 1; j <= len(b); j++ {
			cost := 1
			if a[i-1] == b[j-1] {
				cost = 0
			}
			current[j] = min(previous[j]+1, current[j-1]+1, previous[j-1]+cost)
		}
		previous, current = current, previous
	}
	return 1 - float64(previous[len(b)])/float64(max(len(a), len(b)))
}

// episodeTMDBFacts are the cached TMDB values linked to one provider episode.
type episodeTMDBFacts struct {
	SeasonNumber      int
	EpisodeNumber     int
	Method            string
	Confidence        float64
	PreferredLanguage string
	ByLanguage        map[string]tmdbEpisodeCache
}

// resolveEpisodeExternalMetadata is the display policy: provider values win
// whenever present and TMDB fills gaps only, preferred language first.
func resolveEpisodeExternalMetadata(episode *Episode, facts episodeTMDBFacts) {
	if episode == nil || len(facts.ByLanguage) == 0 {
		return
	}
	languages := []string{facts.PreferredLanguage}
	if facts.PreferredLanguage != tmdbEpisodeFallbackLanguage {
		languages = append(languages, tmdbEpisodeFallbackLanguage)
	}
	first := func(value func(tmdbEpisodeCache) bool) (tmdbEpisodeCache, string, bool) {
		for _, language := range languages {
			if candidate, found := facts.ByLanguage[language]; found && value(candidate) {
				return candidate, language, true
			}
		}
		return tmdbEpisodeCache{}, "", false
	}
	metadata := EpisodeExternalMetadata{
		Source: tmdbMetadataSourceName, Attribution: tmdbMetadataAttribution,
		Match: EpisodeExternalMatch{Method: facts.Method, Confidence: facts.Confidence},
	}
	if strings.TrimSpace(episode.Plot) == "" {
		if candidate, language, found := first(func(value tmdbEpisodeCache) bool {
			return strings.TrimSpace(value.Overview) != ""
		}); found {
			episode.Plot = strings.TrimSpace(candidate.Overview)
			metadata.Fields = append(metadata.Fields, EpisodeExternalField{Field: "plot", Language: language})
			metadata.Language = language
		}
	}
	if strings.TrimSpace(episode.ImageURL) == "" {
		if candidate, _, found := first(func(value tmdbEpisodeCache) bool {
			return validTMDBMetadataImagePath.MatchString(value.StillPath)
		}); found {
			episode.ImageURL = tmdbImageOrigin + tmdbEpisodeRowStillSize + candidate.StillPath
			metadata.Fields = append(metadata.Fields, EpisodeExternalField{Field: "image_url"})
			metadata.StillURLs = map[string]string{
				tmdbEpisodeRowStillSize:    tmdbImageOrigin + tmdbEpisodeRowStillSize + candidate.StillPath,
				tmdbEpisodeViewerStillSize: tmdbImageOrigin + tmdbEpisodeViewerStillSize + candidate.StillPath,
				"original":                 tmdbImageOrigin + "original" + candidate.StillPath,
			}
		}
	}
	if episode.DurationMS == nil {
		if candidate, _, found := first(func(value tmdbEpisodeCache) bool {
			return value.RuntimeMinutes != nil && *value.RuntimeMinutes > 0
		}); found {
			duration := int64(*candidate.RuntimeMinutes) * 60_000
			episode.DurationMS = &duration
			metadata.Fields = append(metadata.Fields, EpisodeExternalField{Field: "duration_ms"})
		}
	}
	if candidate, language, found := first(func(value tmdbEpisodeCache) bool {
		return !genericTMDBEpisodeName(value.Name)
	}); found {
		episode.ExternalTitle = candidate.Name
		episode.DisplayTitle = candidate.Name
		metadata.Fields = append(metadata.Fields, EpisodeExternalField{Field: "external_title", Language: language})
		if metadata.Language == "" {
			metadata.Language = language
		}
	}
	if candidate, _, found := first(func(value tmdbEpisodeCache) bool { return value.AirDate != "" }); found {
		episode.AirDate = candidate.AirDate
		metadata.Fields = append(metadata.Fields, EpisodeExternalField{Field: "air_date"})
	}
	if len(metadata.Fields) > 0 {
		episode.ExternalMetadata = &metadata
	}
}

// BackfillStep advances the persisted backfill cursor by at most one bounded
// page of work, keeping no more than a small number of season jobs queued so
// that seasons opened by viewers are not stuck behind the sweep.
func (p *EpisodeMetadataPipeline) BackfillStep(ctx context.Context) (int, error) {
	if p == nil {
		return 0, nil
	}
	state, err := p.store.episodeMetadataBackfillState(ctx)
	if err != nil || !state.Running || state.Phase == episodeBackfillPhaseDone {
		return 0, err
	}
	if !p.suspended().IsZero() {
		return 0, nil
	}
	outstanding, err := p.store.outstandingEpisodeMetadataJobs(ctx)
	if err != nil {
		return 0, err
	}
	room := p.backfillQueueDepth - outstanding
	if room <= 0 {
		return 0, nil
	}
	inserted, scanned := 0, 0
	for inserted < room && scanned < episodeBackfillMaxSeriesPerStep && state.Phase != episodeBackfillPhaseDone {
		page, err := p.store.episodeMetadataBackfillPage(ctx, state, episodeBackfillPageSize)
		if err != nil {
			return inserted, err
		}
		if len(page) == 0 {
			advanceEpisodeBackfillPhase(&state, p.now())
			continue
		}
		for _, candidate := range page {
			added, err := p.enqueueBackfillSeries(ctx, candidate.SeriesID)
			if err != nil {
				_ = p.store.saveEpisodeMetadataBackfillState(ctx, state, p.now())
				return inserted, err
			}
			inserted += added
			scanned++
			state.CursorID, state.CursorTS = candidate.SeriesID, candidate.SortTS
			state.SeriesScanned++
			state.SeasonsEnqueued += int64(added)
			if inserted >= room || scanned >= episodeBackfillMaxSeriesPerStep {
				break
			}
		}
	}
	return inserted, p.store.saveEpisodeMetadataBackfillState(ctx, state, p.now())
}

func (p *EpisodeMetadataPipeline) enqueueBackfillSeries(ctx context.Context, seriesID string) (int, error) {
	series, err := p.store.MediaByID(ctx, seriesID)
	if err != nil || series == nil || series.Hidden || series.Type != ContentSeries ||
		!validTMDBID.MatchString(strings.TrimSpace(series.ExternalIDs["tmdb"])) {
		return 0, err
	}
	episodes, err := p.store.EpisodesForSeries(ctx, series.ID)
	if err != nil {
		return 0, err
	}
	// The sweep doubles as the rematch: fully linked seasons are skipped, and
	// the rest re-run from cached TMDB data, fetching only what was never
	// cached (for example a provider-language season).
	return p.enqueueSeries(ctx, *series, episodes, episodeMetadataEnqueueOptions{cacheFirst: true, skipComplete: true})
}

func advanceEpisodeBackfillPhase(state *episodeMetadataBackfillState, now time.Time) {
	state.CursorID, state.CursorTS = "", 0
	switch state.Phase {
	case episodeBackfillPhaseWatched:
		state.Phase = episodeBackfillPhaseRecent
		state.RecentSince = now.Add(-episodeBackfillRecentWindow).UTC().UnixMilli()
	case episodeBackfillPhaseRecent:
		state.Phase = episodeBackfillPhaseRest
	default:
		state.Phase = episodeBackfillPhaseDone
		state.Running = false
		completed := now.UTC().Truncate(time.Millisecond)
		state.CompletedAt = &completed
	}
}

// EpisodeMetadataBackfillStatus is the operator view returned by the admin
// endpoint and the -episode-metadata-backfill command.
type EpisodeMetadataBackfillStatus struct {
	Enabled         bool             `json:"enabled"`
	Running         bool             `json:"running"`
	Phase           string           `json:"phase"`
	SeriesScanned   int64            `json:"series_scanned"`
	SeasonsEnqueued int64            `json:"seasons_enqueued"`
	StartedAt       *time.Time       `json:"started_at,omitempty"`
	CompletedAt     *time.Time       `json:"completed_at,omitempty"`
	UpdatedAt       *time.Time       `json:"updated_at,omitempty"`
	Counts          map[string]int64 `json:"counts"`
}

const (
	EpisodeBackfillActionStart   = "start"
	EpisodeBackfillActionPause   = "pause"
	EpisodeBackfillActionRestart = "restart"
	EpisodeBackfillActionStatus  = "status"
)

// ApplyEpisodeMetadataBackfillAction changes only the persisted cursor. The
// serving process performs the work while the feature is enabled.
func (s *Store) ApplyEpisodeMetadataBackfillAction(ctx context.Context, action string, now time.Time) error {
	state, err := s.episodeMetadataBackfillState(ctx)
	if err != nil {
		return err
	}
	now = now.UTC().Truncate(time.Millisecond)
	switch action {
	case EpisodeBackfillActionStatus:
		return nil
	case EpisodeBackfillActionStart:
		if state.Phase == episodeBackfillPhaseDone {
			state = episodeMetadataBackfillState{Phase: episodeBackfillPhaseWatched}
		}
		state.Running = true
		if state.StartedAt == nil {
			state.StartedAt = &now
		}
	case EpisodeBackfillActionPause:
		state.Running = false
	case EpisodeBackfillActionRestart:
		state = episodeMetadataBackfillState{Phase: episodeBackfillPhaseWatched, Running: true, StartedAt: &now}
	default:
		return fmt.Errorf("unknown episode metadata backfill action %q", action)
	}
	return s.saveEpisodeMetadataBackfillState(ctx, state, now)
}

func (s *Store) EpisodeMetadataBackfillStatus(ctx context.Context, enabled bool, now time.Time) (EpisodeMetadataBackfillStatus, error) {
	state, err := s.episodeMetadataBackfillState(ctx)
	if err != nil {
		return EpisodeMetadataBackfillStatus{}, err
	}
	counts, err := s.EpisodeMetadataCounts(ctx, now)
	if err != nil {
		return EpisodeMetadataBackfillStatus{}, err
	}
	return EpisodeMetadataBackfillStatus{
		Enabled: enabled, Running: state.Running, Phase: state.Phase,
		SeriesScanned: state.SeriesScanned, SeasonsEnqueued: state.SeasonsEnqueued,
		StartedAt: state.StartedAt, CompletedAt: state.CompletedAt, UpdatedAt: state.UpdatedAt,
		Counts: counts,
	}, nil
}

// runEpisodeMetadataBackfill advances a running backfill until ctx ends.
func runEpisodeMetadataBackfill(ctx context.Context, pipeline *EpisodeMetadataPipeline) {
	step := func() {
		count, err := pipeline.BackfillStep(ctx)
		if err != nil && !errors.Is(err, context.Canceled) {
			log.Printf("episode metadata backfill step failed: %v", redactError(err))
		} else if count > 0 {
			log.Printf("episode metadata backfill enqueued seasons=%d", count)
		}
	}
	step()
	ticker := time.NewTicker(episodeBackfillInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			step()
		}
	}
}

var _ WorkflowHandler = episodeMetadataSeasonHandler{}
