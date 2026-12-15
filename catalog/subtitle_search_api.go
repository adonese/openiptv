package main

import (
	"context"
	"database/sql"
	"errors"
	"io"
	"log"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	subtitleSearchTypeMovie   = "movie"
	subtitleSearchTypeEpisode = "episode"

	// Background preparation leaves the account's last downloads to the viewer.
	subtitleSearchPrepareReserve  = 8
	subtitleSearchDownloadTimeout = 60 * time.Second

	// A fresh download must be a file a search offered for that title.
	subtitleSearchOfferTTL      = 24 * time.Hour
	subtitleSearchOfferedTitles = 4096
	// Uncached searches one account may send upstream per window.
	subtitleSearchAccountSearches = 30
	subtitleSearchAccountWindow   = 10 * time.Minute
	// A charged download that could not be read is not tried again for this
	// long; one whose file fetch failed, for an hour. Both count toward the
	// account's daily limit.
	subtitleSearchUnreadableRetry = 30 * 24 * time.Hour
	subtitleSearchFetchRetry      = time.Hour
)

var (
	errSubtitleFileNotOffered            = errors.New("that subtitle file was not offered for this title")
	errSubtitleSearchNeedsMovieOrEpisode = errors.New("subtitle search needs a movie or an episode")
	errSubtitleSearchNoTitle             = errors.New("the media has no title to search by")
)

// SubtitleSearchIdentity is the work the catalog searched OpenSubtitles for.
// For an episode the title, year and ids are its series'.
type SubtitleSearchIdentity struct {
	Type      string `json:"type"`
	Title     string `json:"title"`
	Year      int    `json:"year,omitempty"`
	Season    *int   `json:"season,omitempty"`
	Episode   *int   `json:"episode,omitempty"`
	IMDbID    string `json:"imdb_id,omitempty"`
	TMDBID    int64  `json:"tmdb_id,omitempty"`
	RuntimeMS int64  `json:"runtime_ms,omitempty"`
}

type subtitleSearchResponse struct {
	Identity SubtitleSearchIdentity `json:"identity"`
	Items    []SubtitleSearchItem   `json:"items"`
}

type subtitleSearchService struct {
	cfg    SubtitleSearchConfig
	store  *Store
	client *openSubtitlesClient
	cache  *subtitleSearchCache
	now    func() time.Time

	// quota serializes the daily-limit check with the download it admits and
	// guards everything below it.
	quota sync.Mutex
	// reserved counts each account's downloads in flight.
	reserved map[string]int
	// unsaved holds downloads OpenSubtitles charged that were not saved
	// (an unreadable file, say), so they still count toward the limit.
	unsaved map[string][]time.Time
	// remaining is OpenSubtitles' last reported download count for the
	// catalog's account, valid until remainingUntil.
	remaining      int
	remainingUntil time.Time

	turnsMu sync.Mutex
	turns   map[int64]chan struct{}
	waiters map[int64]int

	// offered holds, per media id, the files searches offered and their
	// languages: a download is checked against it, and the decoder charset
	// comes from it, never from the client.
	offerMu sync.Mutex
	offered map[string]subtitleOffer

	// searchFlights collapses identical searches in flight; searchCalls are
	// each account's recent upstream searches.
	searchMu      sync.Mutex
	searchFlights map[string]*subtitleSearchFlight
	searchCalls   map[string][]time.Time
}

type subtitleOffer struct {
	at    time.Time
	files map[int64]string
}

type subtitleSearchFlight struct {
	done  chan struct{}
	items []SubtitleSearchItem
	err   error
}

func newSubtitleSearchService(cfg SubtitleSearchConfig, store *Store, client *http.Client) *subtitleSearchService {
	if cfg.DailyLimit <= 0 {
		cfg.DailyLimit = 40
	}
	if cfg.SearchCacheTTL <= 0 {
		cfg.SearchCacheTTL = 6 * time.Hour
	}
	return &subtitleSearchService{
		cfg: cfg, store: store, client: newOpenSubtitlesClient(cfg.OpenSubtitles, client),
		cache: newSubtitleSearchCache(cfg.SearchCacheTTL), now: time.Now,
		reserved: make(map[string]int), unsaved: make(map[string][]time.Time),
		turns: make(map[int64]chan struct{}), waiters: make(map[int64]int),
		offered: make(map[string]subtitleOffer), searchFlights: make(map[string]*subtitleSearchFlight),
		searchCalls: make(map[string][]time.Time),
	}
}

// search answers from the cache, joins an identical search in flight, or
// sends one upstream within the account's budget.
func (s *subtitleSearchService) search(ctx context.Context, subject string, identity SubtitleSearchIdentity, languages []string, prepare bool) ([]SubtitleSearchItem, error) {
	query := openSubtitlesSearchParameters(identity, languages).Encode()
	if items, ok := s.cache.get(query, s.now()); ok {
		return items, nil
	}
	s.searchMu.Lock()
	flight := s.searchFlights[query]
	if flight == nil {
		if wait := s.searchBudgetLocked(subject); wait > 0 {
			s.searchMu.Unlock()
			return nil, subtitleSearchFailure(errSubtitleSearchRateLimited, wait, "account search limit")
		}
		flight = &subtitleSearchFlight{done: make(chan struct{})}
		s.searchFlights[query] = flight
		go s.runSearch(query, identity.Type, prepare, flight)
	}
	s.searchMu.Unlock()
	select {
	case <-flight.done:
		return flight.items, flight.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// runSearch does one upstream search for everyone waiting on it; a viewer who
// stops waiting doesn't cancel it for the others.
func (s *subtitleSearchService) runSearch(query, kind string, prepare bool, flight *subtitleSearchFlight) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	started := s.now()
	items, err := s.client.search(ctx, query)
	if err != nil {
		log.Printf("event=subtitle_search_failed operation=search type=%s prepare=%t error=%q", kind, prepare, redactError(err))
	} else {
		s.cache.put(query, items, s.now())
		log.Printf("event=subtitle_search type=%s prepare=%t items=%d duration_ms=%d", kind, prepare, len(items), s.now().Sub(started).Milliseconds())
	}
	s.searchMu.Lock()
	delete(s.searchFlights, query)
	s.searchMu.Unlock()
	flight.items, flight.err = items, err
	close(flight.done)
}

// searchBudgetLocked records one upstream search for the account, or says how
// long it must wait.
func (s *subtitleSearchService) searchBudgetLocked(subject string) time.Duration {
	now := s.now()
	since := now.Add(-subtitleSearchAccountWindow)
	var recent []time.Time
	for _, at := range s.searchCalls[subject] {
		if at.After(since) {
			recent = append(recent, at)
		}
	}
	if len(recent) >= subtitleSearchAccountSearches {
		s.searchCalls[subject] = recent
		return recent[0].Add(subtitleSearchAccountWindow).Sub(now)
	}
	s.searchCalls[subject] = append(recent, now)
	if len(s.searchCalls) > 4096 {
		for key, calls := range s.searchCalls {
			if len(calls) == 0 || !calls[len(calls)-1].After(since) {
				delete(s.searchCalls, key)
			}
		}
	}
	return 0
}

// offer records the files a search showed for a title, with their languages.
func (s *subtitleSearchService) offer(mediaID string, items []SubtitleSearchItem) {
	s.offerMu.Lock()
	defer s.offerMu.Unlock()
	now := s.now()
	entry, ok := s.offered[mediaID]
	if !ok || now.Sub(entry.at) > subtitleSearchOfferTTL {
		entry = subtitleOffer{files: make(map[int64]string)}
	}
	entry.at = now
	for _, item := range items {
		if len(entry.files) >= 1024 {
			break
		}
		language := normalizeSubtitleLanguage(item.Language)
		if !subtitleSearchLanguagePattern.MatchString(language) {
			language = "und"
		}
		entry.files[item.FileID] = language
	}
	s.offered[mediaID] = entry
	if len(s.offered) > subtitleSearchOfferedTitles {
		oldest, at := "", now
		for key, value := range s.offered {
			if value.at.Before(at) {
				oldest, at = key, value.at
			}
		}
		delete(s.offered, oldest)
	}
}

func (s *subtitleSearchService) offeredLanguage(mediaID string, fileID int64) (string, bool) {
	s.offerMu.Lock()
	defer s.offerMu.Unlock()
	entry, ok := s.offered[mediaID]
	if !ok || s.now().Sub(entry.at) > subtitleSearchOfferTTL {
		return "", false
	}
	language, ok := entry.files[fileID]
	return language, ok
}

// fileLanguage ties a file to its title: a file a search offered for it, or
// found by searching again (after a restart, or a choice made on another
// device). The language comes from OpenSubtitles' listing.
func (s *subtitleSearchService) fileLanguage(ctx context.Context, subject, mediaID string, fileID int64, hint string, prepare bool) (string, error) {
	if language, ok := s.offeredLanguage(mediaID, fileID); ok {
		return language, nil
	}
	identity, err := s.store.subtitleSearchIdentity(ctx, mediaID)
	if err != nil {
		return "", err
	}
	var languages []string
	if hint != "" && hint != "und" {
		languages = []string{hint}
	}
	items, err := s.search(ctx, subject, identity, languages, prepare)
	if err != nil {
		return "", err
	}
	s.offer(mediaID, items)
	if language, ok := s.offeredLanguage(mediaID, fileID); ok {
		return language, nil
	}
	return "", errSubtitleFileNotOffered
}

// file returns a saved file, or downloads, normalizes and saves one that a
// search offered for the title. hint is the viewer's language for it, used
// only to search again; the charset follows OpenSubtitles' listing.
func (s *subtitleSearchService) file(ctx context.Context, subject, mediaID string, fileID int64, hint string, prepare bool) (string, error) {
	if content, ok, err := s.store.SubtitleSearchFile(ctx, fileID); err != nil || ok {
		return content, err
	}
	if err := s.failedBefore(ctx, fileID); err != nil {
		return "", err
	}
	language, err := s.fileLanguage(ctx, subject, mediaID, fileID, hint, prepare)
	if err != nil {
		return "", err
	}
	// Concurrent requests for one file spend one download: later ones wait
	// and then find it saved.
	release, err := s.fileTurn(ctx, fileID)
	if err != nil {
		return "", err
	}
	defer release()
	if content, ok, err := s.store.SubtitleSearchFile(ctx, fileID); err != nil || ok {
		return content, err
	}
	if err := s.failedBefore(ctx, fileID); err != nil {
		return "", err
	}
	if err := s.checkUpstreamQuota(prepare); err != nil {
		return "", err
	}
	done, err := s.admit(ctx, subject)
	if err != nil {
		return "", err
	}
	// The download is charged as soon as OpenSubtitles issues the link, so it
	// finishes and is saved even if the viewer stops waiting.
	work, cancel := context.WithTimeout(context.WithoutCancel(ctx), subtitleSearchDownloadTimeout)
	defer cancel()
	content, charged, saved, err := s.download(work, subject, fileID, language)
	done(charged && !saved)
	return content, err
}

func (s *subtitleSearchService) download(ctx context.Context, subject string, fileID int64, language string) (content string, charged, saved bool, err error) {
	started := s.now()
	defer func() {
		if err != nil {
			log.Printf("event=subtitle_search_failed operation=download file_id=%d charged=%t error=%q", fileID, charged, redactError(err))
		}
	}()
	download, err := s.client.requestDownload(ctx, fileID)
	// A refused download (quota, or a 429 on /download) pauses fresh downloads
	// until the reset. A throttled login only makes this request wait.
	if errors.Is(err, errSubtitleSearchQuota) ||
		errors.Is(err, errSubtitleSearchRateLimited) && !errors.Is(err, errOpenSubtitlesLoginLimited) {
		err = s.pauseDownloads(err)
	}
	if err != nil {
		// Charged with no usable link (an unsafe one, say): counted and not tried again for an hour.
		return "", download.charged, download.charged && s.rememberFailure(ctx, subject, fileID, "fetch", subtitleSearchFetchRetry), err
	}
	if download.remainingSeen {
		s.noteRemaining(download.remaining, download.resetAt)
	}
	payload, err := s.client.fetchFile(ctx, download.link)
	if err != nil {
		return "", true, s.rememberFailure(ctx, subject, fileID, "fetch", subtitleSearchFetchRetry), err
	}
	cues, err := decodeSubtitlePayload(payload, download.fileName, language)
	if err != nil {
		return "", true, s.rememberFailure(ctx, subject, fileID, "unreadable", subtitleSearchUnreadableRetry), err
	}
	content = formatSubRip(cues)
	if len(content) > maximumServedSubtitleFileBytes {
		return "", true, s.rememberFailure(ctx, subject, fileID, "too_large", subtitleSearchUnreadableRetry), errSubtitleFileTooLarge
	}
	saved, saveErr := s.store.SaveSubtitleSearchFile(ctx, subtitleSearchFile{
		FileID: fileID, Language: language, FileName: download.fileName, Content: content,
		RequestedBy: subject, FetchedAt: s.now(),
	})
	if saveErr != nil {
		// The viewer still gets the file this download paid for.
		log.Printf("event=subtitle_search_save_failed file_id=%d error=%q", fileID, redactError(saveErr))
	}
	log.Printf("event=subtitle_search_download file_id=%d language=%s cues=%d bytes=%d remaining=%s duration_ms=%d",
		fileID, language, len(cues), len(content), s.remainingLabel(), s.now().Sub(started).Milliseconds())
	return content, true, saved, nil
}

// rememberFailure saves a charged download that gave no file, so it counts
// toward the account's limit and is not tried again before retry passes.
// It reports whether the row was saved.
func (s *subtitleSearchService) rememberFailure(ctx context.Context, subject string, fileID int64, reason string, retry time.Duration) bool {
	now := s.now()
	err := s.store.SaveSubtitleSearchFileFailure(ctx, subtitleSearchFileFailure{FileID: fileID, Reason: reason,
		RequestedBy: subject, FailedAt: now, RetryAt: now.Add(retry)})
	if err != nil {
		log.Printf("event=subtitle_search_failure_save_failed file_id=%d error=%q", fileID, redactError(err))
	}
	return err == nil
}

// failedBefore refuses a file whose last charged download gave nothing,
// until its retry time.
func (s *subtitleSearchService) failedBefore(ctx context.Context, fileID int64) error {
	failure, found, err := s.store.SubtitleSearchFileFailure(ctx, fileID)
	if err != nil || !found {
		return err
	}
	now := s.now()
	if !failure.RetryAt.After(now) {
		return nil
	}
	switch failure.Reason {
	case "unreadable":
		return errSubtitleFileUnsupported
	case "too_large":
		return errSubtitleFileTooLarge
	}
	return subtitleSearchFailure(errSubtitleSearchUnavailable, failure.RetryAt.Sub(now), "the last download of this file failed")
}

func (s *subtitleSearchService) fileTurn(ctx context.Context, fileID int64) (func(), error) {
	s.turnsMu.Lock()
	turn := s.turns[fileID]
	if turn == nil {
		turn = make(chan struct{}, 1)
		s.turns[fileID] = turn
	}
	s.waiters[fileID]++
	s.turnsMu.Unlock()
	leave := func() {
		s.turnsMu.Lock()
		if s.waiters[fileID]--; s.waiters[fileID] == 0 {
			delete(s.waiters, fileID)
			delete(s.turns, fileID)
		}
		s.turnsMu.Unlock()
	}
	select {
	case turn <- struct{}{}:
		return func() { <-turn; leave() }, nil
	case <-ctx.Done():
		leave()
		return nil, ctx.Err()
	}
}

// admit reserves one fresh download against the account's rolling 24-hour
// limit. done(unsaved) ends the reservation; unsaved marks a charged download
// the table does not record.
func (s *subtitleSearchService) admit(ctx context.Context, subject string) (func(unsaved bool), error) {
	s.quota.Lock()
	defer s.quota.Unlock()
	since := s.now().Add(-24 * time.Hour)
	saved, err := s.store.SubtitleSearchFilesFetchedSince(ctx, subject, since)
	if err != nil {
		return nil, err
	}
	recent := s.unsaved[subject][:0]
	for _, at := range s.unsaved[subject] {
		if at.After(since) {
			recent = append(recent, at)
		}
	}
	if len(recent) == 0 {
		delete(s.unsaved, subject)
	} else {
		s.unsaved[subject] = recent
	}
	if saved+len(recent)+s.reserved[subject] >= s.cfg.DailyLimit {
		return nil, subtitleSearchFailure(errSubtitleSearchDailyLimit, time.Hour, "")
	}
	s.reserved[subject]++
	return func(unsaved bool) {
		s.quota.Lock()
		defer s.quota.Unlock()
		if s.reserved[subject]--; s.reserved[subject] <= 0 {
			delete(s.reserved, subject)
		}
		if unsaved {
			s.unsaved[subject] = append(s.unsaved[subject], s.now())
		}
	}, nil
}

// noteRemaining keeps OpenSubtitles' download count until its reset time,
// or for an hour when it gave none. A count of zero pauses fresh downloads.
func (s *subtitleSearchService) noteRemaining(remaining int, resetAt time.Time) {
	s.quota.Lock()
	defer s.quota.Unlock()
	now := s.now()
	if !resetAt.After(now) {
		resetAt = now.Add(time.Hour)
	}
	s.remaining, s.remainingUntil = max(remaining, 0), resetAt
}

// pauseDownloads turns OpenSubtitles refusing a download for quota into a
// pause until its reset time, else its Retry-After, else an hour.
func (s *subtitleSearchService) pauseDownloads(err error) error {
	now := s.now()
	until := now.Add(time.Hour)
	var failure *subtitleSearchError
	if errors.As(err, &failure) {
		switch {
		case failure.resetAt.After(now):
			until = failure.resetAt
		case failure.retryAfter > 0:
			until = now.Add(failure.retryAfter)
		}
	}
	s.noteRemaining(0, until)
	return &subtitleSearchError{kind: errSubtitleSearchQuota, retryAfter: until.Sub(now), detail: err.Error(), resetAt: until}
}

// checkUpstreamQuota refuses a fresh download while OpenSubtitles' quota is
// spent, without asking it again, and a background one while few remain.
func (s *subtitleSearchService) checkUpstreamQuota(prepare bool) error {
	s.quota.Lock()
	defer s.quota.Unlock()
	now := s.now()
	if !now.Before(s.remainingUntil) {
		return nil
	}
	wait := s.remainingUntil.Sub(now)
	switch {
	case s.remaining <= 0:
		return subtitleSearchFailure(errSubtitleSearchQuota, wait, "paused until the quota resets")
	case prepare && s.remaining <= subtitleSearchPrepareReserve:
		return subtitleSearchFailure(errSubtitleSearchPrepareDeferred, wait, "")
	}
	return nil
}

func (s *subtitleSearchService) remainingLabel() string {
	s.quota.Lock()
	defer s.quota.Unlock()
	if !s.now().Before(s.remainingUntil) {
		return "unknown"
	}
	return strconv.Itoa(s.remaining)
}

func (s *Service) subtitleSearchAvailable(w http.ResponseWriter) bool {
	if s.subtitleSearch == nil {
		w.Header().Set("Retry-After", "3600")
		writeErrorCode(w, http.StatusServiceUnavailable, "subtitle_search_not_configured", errSubtitleSearchNotConfigured.Error())
		return false
	}
	return true
}

func (s *Service) accountSubtitleSearch(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleSearchAvailable(w) {
		return
	}
	query := r.URL.Query()
	mediaID, err := subtitleSearchMediaID(query)
	var languages string
	if err == nil {
		languages, err = singleSubtitleSearchQuery(query, "languages")
	}
	var prepare bool
	if err == nil {
		prepare, err = subtitleSearchPurpose(query)
	}
	if err != nil {
		writeErrorMessage(w, http.StatusBadRequest, err.Error())
		return
	}
	identity, err := s.store.subtitleSearchIdentity(r.Context(), mediaID)
	if err != nil {
		writeSubtitleSearchError(w, err)
		return
	}
	items, err := s.subtitleSearch.search(r.Context(), scope.Subject, identity, strings.Split(languages, ","), prepare)
	if err != nil {
		writeSubtitleSearchError(w, err)
		return
	}
	s.subtitleSearch.offer(mediaID, items)
	writeJSON(w, http.StatusOK, subtitleSearchResponse{Identity: identity, Items: items})
}

func (s *Service) accountSubtitleFile(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleSearchAvailable(w) {
		return
	}
	fileID, err := strconv.ParseInt(r.PathValue("file_id"), 10, 64)
	if err != nil || fileID <= 0 || strings.HasPrefix(r.PathValue("file_id"), "+") {
		writeErrorMessage(w, http.StatusBadRequest, "file_id must be a positive integer")
		return
	}
	query := r.URL.Query()
	mediaID, err := subtitleSearchMediaID(query)
	var language string
	if err == nil {
		language, err = subtitleSearchFileLanguage(query)
	}
	var prepare bool
	if err == nil {
		prepare, err = subtitleSearchPurpose(query)
	}
	if err != nil {
		writeErrorMessage(w, http.StatusBadRequest, err.Error())
		return
	}
	if _, err := s.store.subtitleSearchTarget(r.Context(), mediaID); err != nil {
		writeSubtitleSearchError(w, err)
		return
	}
	content, err := s.subtitleSearch.file(r.Context(), scope.Subject, mediaID, fileID, language, prepare)
	if err == nil && len(content) > maximumServedSubtitleFileBytes {
		err = errSubtitleFileTooLarge
	}
	if err != nil {
		writeSubtitleSearchError(w, err)
		return
	}
	w.Header().Set("Content-Type", "application/x-subrip; charset=utf-8")
	w.Header().Set("Content-Length", strconv.Itoa(len(content)))
	w.WriteHeader(http.StatusOK)
	_, _ = io.WriteString(w, content)
}

func subtitleSearchMediaID(query url.Values) (string, error) {
	mediaID, err := singleSubtitleSearchQuery(query, "media_id")
	if err == nil && (mediaID == "" || len(mediaID) > 512 || strings.Contains(mediaID, "/")) {
		err = errors.New("media_id is required")
	}
	return mediaID, err
}

// subtitleSearchFileLanguage is the language the viewer chose the file in; it
// picks the charset of a file that is not Unicode. Without one the file is
// saved as undetermined ("und") and read as Western European.
func subtitleSearchFileLanguage(query url.Values) (string, error) {
	language, err := singleSubtitleSearchQuery(query, "language")
	if language = normalizeSubtitleLanguage(language); err == nil && language == "" {
		return "und", nil
	}
	if err == nil && !subtitleSearchLanguagePattern.MatchString(language) {
		err = errors.New("language must be a language tag such as ar or pt-br")
	}
	return language, err
}

// subtitleSearchPurpose reports purpose=prepare, a background request that
// must not spend the account's last downloads.
func subtitleSearchPurpose(query url.Values) (bool, error) {
	purpose, err := singleSubtitleSearchQuery(query, "purpose")
	if err == nil && purpose != "" && purpose != "prepare" {
		err = errors.New("purpose must be prepare when given")
	}
	return purpose == "prepare", err
}

func singleSubtitleSearchQuery(query url.Values, name string) (string, error) {
	if values := query[name]; len(values) > 1 {
		return "", errors.New(name + " must be specified once")
	}
	return strings.TrimSpace(query.Get(name)), nil
}

func writeSubtitleSearchError(w http.ResponseWriter, err error) {
	retry := func(fallback time.Duration) {
		var failure *subtitleSearchError
		if errors.As(err, &failure) && failure.retryAfter > 0 {
			fallback = failure.retryAfter
		}
		seconds := int64(min(max(fallback, time.Second), 24*time.Hour) / time.Second)
		w.Header().Set("Retry-After", strconv.FormatInt(seconds, 10))
	}
	switch {
	case errors.Is(err, ErrSubtitlePreferenceMediaNotFound):
		writeErrorMessage(w, http.StatusNotFound, "media not found")
	case errors.Is(err, ErrUnsupportedSubtitleMediaType), errors.Is(err, errSubtitleSearchNeedsMovieOrEpisode):
		writeErrorMessage(w, http.StatusUnprocessableEntity, errSubtitleSearchNeedsMovieOrEpisode.Error())
	case errors.Is(err, errSubtitleSearchNoTitle):
		writeErrorMessage(w, http.StatusUnprocessableEntity, errSubtitleSearchNoTitle.Error())
	case errors.Is(err, errSubtitleFileUnsupported):
		writeErrorMessage(w, http.StatusUnprocessableEntity, errSubtitleFileUnsupported.Error())
	case errors.Is(err, errSubtitleFileNotOffered):
		writeErrorCode(w, http.StatusNotFound, "subtitle_file_not_offered", errSubtitleFileNotOffered.Error())
	case errors.Is(err, errSubtitleFileNotFound):
		writeErrorMessage(w, http.StatusNotFound, errSubtitleFileNotFound.Error())
	case errors.Is(err, errSubtitleFileTooLarge):
		writeErrorMessage(w, http.StatusRequestEntityTooLarge, errSubtitleFileTooLarge.Error())
	case errors.Is(err, errSubtitleSearchDailyLimit):
		retry(time.Hour)
		writeErrorCode(w, http.StatusTooManyRequests, "subtitle_download_limit", errSubtitleSearchDailyLimit.Error())
	case errors.Is(err, errSubtitleSearchPrepareDeferred):
		retry(time.Hour)
		writeErrorCode(w, http.StatusTooManyRequests, "subtitle_prepare_deferred", errSubtitleSearchPrepareDeferred.Error())
	case errors.Is(err, errSubtitleSearchQuota):
		retry(time.Hour)
		writeErrorCode(w, http.StatusTooManyRequests, "opensubtitles_quota", errSubtitleSearchQuota.Error())
	case errors.Is(err, errSubtitleSearchRateLimited):
		retry(time.Minute)
		writeErrorMessage(w, http.StatusTooManyRequests, errSubtitleSearchRateLimited.Error())
	case errors.Is(err, errSubtitleSearchLoginRejected):
		retry(time.Hour)
		writeErrorCode(w, http.StatusServiceUnavailable, "opensubtitles_login_rejected", errSubtitleSearchLoginRejected.Error())
	case errors.Is(err, errOpenSubtitlesUnauthorized):
		// Refused even with a fresh login: the catalog's key or account, never the viewer's session.
		retry(time.Hour)
		writeErrorCode(w, http.StatusServiceUnavailable, "opensubtitles_unauthorized", errOpenSubtitlesUnauthorized.Error())
	case errors.Is(err, errSubtitleSearchUnavailable):
		// An upstream 401 is the catalog's key, not the viewer's session.
		retry(30 * time.Second)
		writeErrorMessage(w, http.StatusServiceUnavailable, errSubtitleSearchUnavailable.Error())
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}

// subtitleSearchTarget admits a movie or an episode the account can see.
func (s *Store) subtitleSearchTarget(ctx context.Context, mediaID string) (progressTarget, error) {
	target, err := s.resolveSubtitlePreferenceTarget(ctx, mediaID)
	if err == nil && target.MediaType != ContentMovie && target.MediaType != MediaTypeEpisode {
		err = errSubtitleSearchNeedsMovieOrEpisode
	}
	return target, err
}

// subtitleSearchIdentity resolves what to search for from the catalog, never
// from the client, so a player cannot spend searches on unrelated titles.
func (s *Store) subtitleSearchIdentity(ctx context.Context, mediaID string) (SubtitleSearchIdentity, error) {
	target, err := s.subtitleSearchTarget(ctx, mediaID)
	if err != nil {
		return SubtitleSearchIdentity{}, err
	}
	var identity SubtitleSearchIdentity
	var runtime *int64
	if target.MediaType == ContentMovie {
		movie, err := s.MediaByID(ctx, mediaID)
		if err != nil {
			return SubtitleSearchIdentity{}, err
		}
		if movie == nil {
			return SubtitleSearchIdentity{}, ErrSubtitlePreferenceMediaNotFound
		}
		identity, runtime = subtitleSearchWorkIdentity(*movie), movie.DurationMS
		identity.Type = subtitleSearchTypeMovie
	} else {
		episode, err := s.EpisodeByID(ctx, mediaID)
		if err != nil {
			return SubtitleSearchIdentity{}, err
		}
		if episode == nil {
			return SubtitleSearchIdentity{}, ErrSubtitlePreferenceMediaNotFound
		}
		series, err := s.MediaByID(ctx, episode.SeriesID)
		if err != nil {
			return SubtitleSearchIdentity{}, err
		}
		if series != nil {
			identity = subtitleSearchWorkIdentity(*series)
		} else {
			identity.Title = ParseProviderTitle(episode.SeriesName).DisplayTitle
		}
		identity.Type, runtime = subtitleSearchTypeEpisode, episode.DurationMS
		if episode.SeasonNumber >= 0 {
			identity.Season = intPointer(episode.SeasonNumber)
		}
		if episode.EpisodeNumber >= 0 {
			identity.Episode = intPointer(episode.EpisodeNumber)
		}
	}
	if runtime != nil && *runtime > 0 {
		identity.RuntimeMS = *runtime
	}
	if identity.Title == "" {
		return SubtitleSearchIdentity{}, errSubtitleSearchNoTitle
	}
	return identity, nil
}

func subtitleSearchWorkIdentity(media Media) SubtitleSearchIdentity {
	identity := SubtitleSearchIdentity{Title: strings.TrimSpace(media.Presentation.DisplayTitle)}
	if identity.Title == "" {
		identity.Title = strings.TrimSpace(media.Name)
	}
	year := media.Presentation.Year
	if year == nil {
		year = media.Year
	}
	if year != nil && *year >= 1870 && *year <= 2200 {
		identity.Year = *year
	}
	imdbID, tmdbID := mediaSegmentSeriesIDs(media)
	identity.IMDbID = imdbID
	identity.TMDBID, _ = strconv.ParseInt(tmdbID, 10, 64)
	return identity
}

type subtitleSearchFile struct {
	FileID      int64
	Language    string
	FileName    string
	Content     string
	RequestedBy string
	FetchedAt   time.Time
}

func (s *Store) SubtitleSearchFile(ctx context.Context, fileID int64) (string, bool, error) {
	var content string
	err := s.db.QueryRowContext(ctx, `SELECT content FROM subtitle_search_files WHERE file_id=?`, fileID).Scan(&content)
	if errors.Is(err, sql.ErrNoRows) {
		return "", false, nil
	}
	return content, err == nil, err
}

// SaveSubtitleSearchFile keeps the first saved copy of a file and reports
// whether this call saved it.
func (s *Store) SaveSubtitleSearchFile(ctx context.Context, file subtitleSearchFile) (bool, error) {
	result, err := s.db.ExecContext(ctx, `
		INSERT INTO subtitle_search_files(file_id, language, file_name, content, byte_count, requested_by, fetched_at)
		VALUES(?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(file_id) DO NOTHING`,
		file.FileID, file.Language, cleanSubtitleFileName(file.FileName), file.Content, len(file.Content),
		file.RequestedBy, file.FetchedAt.UnixMilli())
	if err != nil {
		return false, err
	}
	inserted, err := result.RowsAffected()
	return inserted == 1, err
}

// SubtitleSearchFilesFetchedSince counts the fresh downloads an account made.
func (s *Store) SubtitleSearchFilesFetchedSince(ctx context.Context, subject string, since time.Time) (int, error) {
	var saved, failed int
	err := s.db.QueryRowContext(ctx,
		`SELECT COUNT(*) FROM subtitle_search_files WHERE requested_by=? AND fetched_at>=?`,
		subject, since.UnixMilli()).Scan(&saved)
	if err == nil {
		err = s.db.QueryRowContext(ctx,
			`SELECT COUNT(*) FROM subtitle_search_file_failures WHERE requested_by=? AND failed_at>=?`,
			subject, since.UnixMilli()).Scan(&failed)
	}
	return saved + failed, err
}

type subtitleSearchFileFailure struct {
	FileID      int64
	Reason      string
	RequestedBy string
	FailedAt    time.Time
	RetryAt     time.Time
}

func (s *Store) SaveSubtitleSearchFileFailure(ctx context.Context, failure subtitleSearchFileFailure) error {
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO subtitle_search_file_failures(file_id, reason, requested_by, failed_at, retry_at)
		VALUES(?, ?, ?, ?, ?)
		ON CONFLICT(file_id) DO UPDATE SET reason=excluded.reason, requested_by=excluded.requested_by,
			failed_at=excluded.failed_at, retry_at=excluded.retry_at`,
		failure.FileID, failure.Reason, failure.RequestedBy, failure.FailedAt.UnixMilli(), failure.RetryAt.UnixMilli())
	return err
}

func (s *Store) SubtitleSearchFileFailure(ctx context.Context, fileID int64) (subtitleSearchFileFailure, bool, error) {
	var failure subtitleSearchFileFailure
	var failedAt, retryAt int64
	err := s.db.QueryRowContext(ctx, `SELECT reason, requested_by, failed_at, retry_at FROM subtitle_search_file_failures WHERE file_id=?`,
		fileID).Scan(&failure.Reason, &failure.RequestedBy, &failedAt, &retryAt)
	if errors.Is(err, sql.ErrNoRows) {
		return failure, false, nil
	}
	failure.FileID, failure.FailedAt, failure.RetryAt = fileID, time.UnixMilli(failedAt), time.UnixMilli(retryAt)
	return failure, err == nil, err
}

func cleanSubtitleFileName(name string) string {
	name = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return -1
		}
		return r
	}, strings.ToValidUTF8(name, ""))
	for len(name) > 255 {
		_, size := utf8.DecodeLastRuneInString(name)
		name = name[:len(name)-size]
	}
	return name
}
