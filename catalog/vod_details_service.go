package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"strings"
	"time"
)

const (
	vodDetailCacheHeader              = "X-OpenIPTV-Detail-Cache"
	revalidatingVODWarning            = `110 - "Response is stale; revalidating in the background"`
	unavailableVODWarning             = `199 - "Base media returned; VOD detail enrichment is unavailable"`
	maximumListOverlayPlotBytes       = 1536
	maximumConcurrentVODDetailFetches = 2
	maximumPendingVODDetailCalls      = 32
)

var (
	errVODDetailCapacity = errors.New("VOD detail request capacity reached")
	errVODDetailClosed   = errors.New("VOD detail service is closing")
)

// vodDetailCall provides a small, dependency-free singleflight keyed by both
// the stable offer media ID and catalog source hash. A repurposed offer cannot
// join an in-flight request for the previous catalog object.
type vodDetailCall struct {
	done   chan struct{}
	ctx    context.Context
	cancel context.CancelFunc
	entry  cachedVODDetails
	err    error
}

func (s *Service) refreshVODDetails(ctx context.Context, media Media) (cachedVODDetails, error) {
	return s.refreshVODDetailsWithSlots(ctx, media, s.vodDetailFetchSlots, false)
}

func (s *Service) refreshVODDetailsInBatch(ctx context.Context, media Media) (cachedVODDetails, error) {
	return s.refreshVODDetailsWithSlots(ctx, media, s.vodDetailBatchSlots, false)
}

func (s *Service) refreshVODDetailsWithSlots(
	ctx context.Context,
	media Media,
	fetchSlots chan struct{},
	recheckMiss bool,
) (cachedVODDetails, error) {
	if err := ctx.Err(); err != nil {
		return cachedVODDetails{}, err
	}
	key := media.ID + "\x00" + media.SourceHash
	s.vodDetailMu.Lock()
	// The caller can leave while waiting for admission. Recheck under the
	// lock before joining or starting work that outlives this request.
	if err := ctx.Err(); err != nil {
		s.vodDetailMu.Unlock()
		return cachedVODDetails{}, err
	}
	if s.vodDetailClosed {
		s.vodDetailMu.Unlock()
		return cachedVODDetails{}, errVODDetailClosed
	}
	if s.vodDetailCalls == nil {
		s.vodDetailCalls = make(map[string]*vodDetailCall)
	}
	if call := s.vodDetailCalls[key]; call != nil {
		s.vodDetailMu.Unlock()
		select {
		case <-call.done:
			return call.entry, call.err
		case <-ctx.Done():
			return cachedVODDetails{}, ctx.Err()
		}
	}
	if len(s.vodDetailCalls) >= maximumPendingVODDetailCalls {
		s.vodDetailMu.Unlock()
		return cachedVODDetails{}, errVODDetailCapacity
	}
	// Bound the whole lifetime, including goroutine scheduling and queue time.
	// Preserve tracing values while allowing one TV caller to leave without
	// canceling another caller or abandoning a useful cache fill.
	workerCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.vodDetailTimeout)
	call := &vodDetailCall{done: make(chan struct{}), ctx: workerCtx, cancel: cancel}
	s.vodDetailCalls[key] = call
	s.vodDetailWG.Add(1)
	go s.runVODDetailCall(key, call, media, fetchSlots, recheckMiss)
	s.vodDetailMu.Unlock()

	select {
	case <-call.done:
		return call.entry, call.err
	case <-ctx.Done():
		return cachedVODDetails{}, ctx.Err()
	}
}

func (s *Service) runVODDetailCall(
	key string,
	call *vodDetailCall,
	media Media,
	fetchSlots chan struct{},
	recheckMiss bool,
) {
	defer s.vodDetailWG.Done()
	defer call.cancel()
	defer func() {
		s.vodDetailMu.Lock()
		if s.vodDetailCalls[key] == call {
			delete(s.vodDetailCalls, key)
		}
		close(call.done)
		s.vodDetailMu.Unlock()
	}()
	// Another request may have filled the cache after the HTTP handler saw a
	// miss and before this caller became the next singleflight leader.
	if recheckMiss {
		now := time.Now().UTC()
		cached, err := s.store.CachedVODDetails(call.ctx, media.ID, media.SourceHash, now)
		if err != nil {
			call.err = err
			return
		}
		if cached != nil && cached.fresh(now) {
			call.entry = *cached
			return
		}
	}
	// The bounded fetch outlives any one HTTP request so a canceled TV client
	// cannot poison another request already waiting on the same provider call.
	// Its deadline starts before the global concurrency slot is acquired, so
	// queue time cannot extend the five-second detail budget.
	call.entry, call.err = s.fetchAndCacheVODDetails(call.ctx, media, fetchSlots, s.vodDetailTimeout)
}

func (s *Service) closeVODDetailCalls() {
	// Admission and WaitGroup.Add share this lock. Closing admission before
	// Wait prevents new work from racing with teardown of the tenant store.
	s.vodDetailMu.Lock()
	s.vodDetailClosed = true
	for _, call := range s.vodDetailCalls {
		call.cancel()
	}
	s.vodDetailMu.Unlock()
	s.vodDetailWG.Wait()
}

// Foreground singleflight uses its own lifetime above. Maintenance passes its
// window context so both provider I/O and persistence stop at the cutoff.
func (s *Service) fetchAndCacheVODDetails(ctx context.Context, media Media, fetchSlots chan struct{}, timeout time.Duration) (cachedVODDetails, error) {
	detailsCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	select {
	case fetchSlots <- struct{}{}:
		defer func() { <-fetchSlots }()
	case <-detailsCtx.Done():
		return cachedVODDetails{}, wrapUpstreamTransportError("get_vod_info", detailsCtx.Err())
	}
	details, err := s.upstream.VODDetails(detailsCtx, media.RemoteID)
	if err == nil {
		return s.store.PutVODDetails(
			detailsCtx, media, details, time.Now().UTC(), s.vodDetailFreshFor, s.vodDetailStaleFor,
		)
	}
	return cachedVODDetails{}, err
}

func mergeVODDetails(media *Media, details VODDetails) {
	if media == nil {
		return
	}
	details = normalizeVODDetails(details)
	if details.Plot != "" {
		media.Plot = details.Plot
	}
	if details.RuntimeMS != nil {
		value := *details.RuntimeMS
		media.DurationMS = &value
	}
	if details.PosterURL != "" {
		media.LogoURL = details.PosterURL
	}
	if len(details.BackdropURLs) > 0 {
		media.BackdropURL = details.BackdropURLs[0]
	}
	if details.Genre != "" {
		media.Genre = details.Genre
	}
	if details.Cast != "" {
		media.Cast = details.Cast
	}
	if details.Director != "" {
		media.Director = details.Director
	}
	if details.ReleaseDate != "" {
		media.ReleaseDate = details.ReleaseDate
	}
	if details.Year != nil {
		value := *details.Year
		media.Year = &value
	}
	if details.Rating != nil {
		value := *details.Rating
		media.Rating = &value
	}
	if details.TechnicalInfo != nil {
		copy := *details.TechnicalInfo
		if details.TechnicalInfo.SizeBytes != nil {
			sizeBytes := *details.TechnicalInfo.SizeBytes
			copy.SizeBytes = &sizeBytes
		}
		media.TechnicalInfo = &copy
	}
	if media.Metadata == nil {
		media.Metadata = make(map[string]string)
	}
	if details.Trailer != "" {
		media.Metadata["trailer"] = details.Trailer
	}
	for key, value := range details.ExternalIDs {
		if strings.TrimSpace(value) != "" {
			media.Metadata[key+"_id"] = value
		}
	}
	// Detail overlays may add a year, rating or external ID. The listing already
	// resolved the work title against the selected copy in its read snapshot.
	title := media.Presentation.DisplayTitle
	populateMediaDerived(media)
	if title != "" {
		media.Presentation.DisplayTitle = title
	}
	fillMediaGenreDisplay(media)
}

// mergeVODListOverlay keeps search/browse pages compact. Full plot, cast,
// director, genre, and release-date values remain available from the focused
// detail endpoint; a tile only needs a short synopsis and compact facts.
func mergeVODListOverlay(media *Media, details VODDetails) {
	compact := VODDetails{
		Plot: details.Plot, RuntimeMS: details.RuntimeMS, PosterURL: details.PosterURL,
		Trailer: details.Trailer, Year: details.Year, Rating: details.Rating,
		ExternalIDs: details.ExternalIDs, TechnicalInfo: details.TechnicalInfo,
	}
	compact.Plot = boundedUTF8(compact.Plot, maximumListOverlayPlotBytes)
	if len(details.BackdropURLs) > 0 {
		compact.BackdropURLs = details.BackdropURLs[:1]
	}
	mergeVODDetails(media, compact)
}

func (s *Service) overlayCachedVODDetails(ctx context.Context, items []Media) {
	targets := make([]vodDetailCacheTarget, 0, len(items))
	for index := range items {
		if items[index].Type == ContentMovie {
			targets = append(targets, vodDetailCacheTarget{
				MediaID: items[index].ID, SourceHash: items[index].SourceHash,
			})
		}
	}
	if len(targets) == 0 {
		return
	}
	entries, err := s.store.CachedVODDetailsForMedia(ctx, targets, time.Now().UTC())
	if err != nil {
		log.Printf("VOD detail list overlay failed error=%q", redactError(err))
		if isTransientStorageError(err) {
			s.reportStorageContention("vod_detail_cache_overlay", "/v1/media", 0, 0, err)
		}
		return
	}
	for index := range items {
		if entry, found := entries[items[index].ID]; found {
			mergeVODListOverlay(&items[index], entry.Details)
		}
	}
}

// serveMovieDetail never waits on the provider when any usable cache entry
// exists: a fresh entry is a hit, and an expired one inside its stale window
// is served at once while one bounded background refresh replaces it. Only a
// movie with no usable entry waits, within the five-second detail budget.
func (s *Service) serveMovieDetail(w http.ResponseWriter, r *http.Request, media *Media) {
	now := time.Now().UTC()
	cached, cacheErr := s.store.CachedVODDetails(r.Context(), media.ID, media.SourceHash, now)
	if cacheErr != nil {
		log.Printf("VOD detail cache read failed media_id=%q error=%q", media.ID, redactError(cacheErr))
		if isTransientStorageError(cacheErr) {
			s.reportStorageContention("vod_detail_cache_read", "/v1/media/{media_id}", 0, 0, cacheErr)
		}
		w.Header().Set(vodDetailCacheHeader, "unavailable")
		w.Header().Set("Warning", unavailableVODWarning)
		s.writeMediaDetail(w, r, media)
		return
	}
	if cached != nil {
		if cached.fresh(now) {
			w.Header().Set(vodDetailCacheHeader, "hit")
		} else {
			s.revalidateVODDetails(r.Context(), *media)
			w.Header().Set(vodDetailCacheHeader, "stale")
			w.Header().Set("Warning", revalidatingVODWarning)
		}
		mergeVODDetails(media, cached.Details)
		s.writeMediaDetail(w, r, media)
		return
	}

	entry, refreshErr := s.refreshVODDetailsWithSlots(r.Context(), *media, s.vodDetailFetchSlots, true)
	if refreshErr == nil {
		mergeVODDetails(media, entry.Details)
		w.Header().Set(vodDetailCacheHeader, "miss")
		s.writeMediaDetail(w, r, media)
		return
	}
	s.reportVODDetailRefreshFailure(media.ID, refreshErr)

	// Metadata enrichment is optional. Keep the established detail contract
	// usable even when a provider is unavailable and no stale cache exists.
	w.Header().Set(vodDetailCacheHeader, "unavailable")
	w.Header().Set("Warning", unavailableVODWarning)
	s.writeMediaDetail(w, r, media)
}

func (s *Service) reportVODDetailRefreshFailure(mediaID string, err error) {
	var upstreamErr *UpstreamError
	if errors.As(err, &upstreamErr) {
		s.reportUpstreamFailure("vod_details", mediaID, err)
		return
	}
	log.Printf("VOD detail refresh failed media_id=%q error=%q", mediaID, redactError(err))
	if isTransientStorageError(err) {
		s.reportStorageContention("vod_detail_cache_write", "/v1/media/{media_id}", 0, 0, err)
	}
}

// revalidateVODDetails starts the shared detail singleflight without making
// the request wait for it. The refresh keeps the foreground fetch slots and
// five-second budget; only one revalidation runs at a time, so at least one
// slot stays free for movies that have no cache at all.
func (s *Service) revalidateVODDetails(ctx context.Context, media Media) bool {
	key := media.ID + "\x00" + media.SourceHash
	return s.vodDetailRefreshes.start(ctx, key, time.Now(), func(ctx context.Context) error {
		// The provider call itself is tracked and cancelled by closeVODDetailCalls.
		_, err := s.refreshVODDetails(ctx, media)
		if providerRefreshInconclusive(ctx, err) {
			return nil
		}
		s.reportVODDetailRefreshFailure(media.ID, err)
		s.requestDurableProviderRefresh(ctx, "vod_details", media)
		return err
	})
}
