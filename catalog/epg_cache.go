package main

import (
	"container/list"
	"context"
	"errors"
	"log"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"
)

const (
	epgCacheHeader         = "X-OpenIPTV-EPG-Cache"
	staleEPGWarning        = `110 - "Response is stale; upstream EPG request failed"`
	revalidatingEPGWarning = `110 - "Response is stale; revalidating in the background"`
	epgFetchTimeout        = 30 * time.Second
	// A fresh entry lives until its earliest program ends, within these bounds.
	epgCacheMinimumTTL = time.Minute
	epgCacheMaximumTTL = 15 * time.Minute
	// Beyond this age an entry is dropped instead of being served as stale.
	epgCacheMaximumAge = 24 * time.Hour
	// Per-service (per-tenant) memory bound: an LRU over entries and programs.
	maximumEPGCacheEntries        = 4096
	maximumEPGCachePrograms       = 65536
	maximumBackgroundEPGRefreshes = 4
	epgRefreshRetryAfter          = time.Minute
)

type epgCacheKey struct {
	MediaID, SourceHash, Source string
	Limit                       int
}

// epgCacheEntry is immutable once published; readers copy its programs.
type epgCacheEntry struct {
	key        epgCacheKey
	programs   []Program
	fetchedAt  time.Time
	freshUntil time.Time
}

// epgProgramCache is a bounded in-memory LRU of provider EPG responses. It is
// owned by one Service, so tenants never share entries.
type epgProgramCache struct {
	mu       sync.Mutex
	closed   bool
	entries  map[epgCacheKey]*list.Element
	order    list.List // front is most recently used; values are *epgCacheEntry
	programs int
}

func (c *epgProgramCache) get(key epgCacheKey, now time.Time) *epgCacheEntry {
	c.mu.Lock()
	defer c.mu.Unlock()
	element := c.entries[key]
	if element == nil {
		return nil
	}
	entry := element.Value.(*epgCacheEntry)
	if now.Sub(entry.fetchedAt) > epgCacheMaximumAge {
		c.removeLocked(element)
		return nil
	}
	c.order.MoveToFront(element)
	return entry
}

// put stores a provider response unchanged. The TV guide renders a lookback
// window (it starts 1–1.5 h in the past and applies a device EPG offset), so
// programs that have already ended must keep being served.
func (c *epgProgramCache) put(key epgCacheKey, programs []Program, fetchedAt time.Time) {
	kept := append([]Program(nil), programs...)
	entry := &epgCacheEntry{
		key: key, programs: kept, fetchedAt: fetchedAt, freshUntil: epgFreshUntil(kept, fetchedAt),
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed || len(kept) > maximumEPGCachePrograms {
		return
	}
	if c.entries == nil {
		c.entries = make(map[epgCacheKey]*list.Element)
	}
	if element := c.entries[key]; element != nil {
		if element.Value.(*epgCacheEntry).fetchedAt.After(fetchedAt) {
			return // a newer response was already published
		}
		c.removeLocked(element)
	}
	c.entries[key] = c.order.PushFront(entry)
	c.programs += len(kept)
	for len(c.entries) > maximumEPGCacheEntries || c.programs > maximumEPGCachePrograms {
		c.removeLocked(c.order.Back())
	}
}

func (c *epgProgramCache) removeLocked(element *list.Element) {
	entry := element.Value.(*epgCacheEntry)
	c.order.Remove(element)
	delete(c.entries, entry.key)
	c.programs -= len(entry.programs)
}

func (c *epgProgramCache) close() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.closed = true
	c.entries = nil
	c.order.Init()
	c.programs = 0
}

// epgFreshUntil keeps a response until its earliest program ends, so the
// current program is never stale for long, clamped to [1 min, 15 min].
func epgFreshUntil(programs []Program, fetchedAt time.Time) time.Time {
	ttl := epgCacheMaximumTTL
	for _, program := range programs {
		if program.EndAt == nil || !program.EndAt.After(fetchedAt) {
			continue
		}
		ttl = min(ttl, program.EndAt.Sub(fetchedAt))
	}
	return fetchedAt.Add(max(ttl, epgCacheMinimumTTL))
}

// epgHasUnendedProgram reports whether a schedule still covers now or later.
// A stale schedule whose programs have all ended is not worth serving while
// revalidating, so that read waits for the provider (stale stays the fallback).
func epgHasUnendedProgram(programs []Program, now time.Time) bool {
	for _, program := range programs {
		if program.EndAt == nil || program.EndAt.After(now) {
			return true
		}
	}
	return false
}

func epgHasRealUnendedProgram(programs []Program, now time.Time) bool {
	for _, program := range programs {
		if guidePlaceholderTitle.MatchString(strings.TrimSpace(program.Title)) {
			continue
		}
		if program.EndAt == nil || program.EndAt.After(now) {
			return true
		}
	}
	return false
}

// epgProgramsAt is the serve-time view of a channel's programs: ended
// programs are kept (the guide shows past slots), placeholders are dropped
// as servedProgram decides, a timeshifted copy moves by its shift, and
// now_playing is recomputed. The input is never modified.
func epgProgramsAt(media Media, programs []Program, now time.Time) []Program {
	shift := timeshiftOf(media)
	out := make([]Program, 0, len(programs))
	for _, program := range programs {
		program = shiftedProgram(program, shift)
		if !servedProgram(media, program.Title, program.StartAt, program.EndAt, now) {
			continue
		}
		if program.StartAt != nil && program.EndAt != nil {
			program.NowPlaying = !now.Before(*program.StartAt) && now.Before(*program.EndAt)
			// The provider marks a programme archived once it has ended by its
			// skewed clock, so the last hour's are unmarked; none older is
			// (2026-11-05: 0 of 134). Its archive holds what it holds in the guide.
			program.HasArchive = program.HasArchive || archiveHolds(media, *program.StartAt, now)
		}
		out = append(out, program)
	}
	return out
}

func (s *Service) epgProgramLoader(key epgCacheKey, media Media) func(context.Context) ([]Program, error) {
	return func(ctx context.Context) ([]Program, error) {
		programs, err := s.upstream.EPGPrograms(ctx, media, key.Limit, key.Source)
		if err != nil {
			s.reportUpstreamFailure("epg_programs", media.ID, err)
			return nil, err
		}
		if account := s.cachedProviderAccount(ctx); account != nil {
			programs = providerListingTimes(programs, account.location(), time.Now().UTC())
		}
		s.epgPrograms.put(key, programs, time.Now().UTC())
		return programs, nil
	}
}

// loadEPGPrograms fetches and caches one response, sharing a provider call
// between concurrent requests for the same key.
func (s *Service) loadEPGPrograms(ctx context.Context, key epgCacheKey, media Media) ([]Program, error) {
	load := s.epgProgramLoader(key, media)
	programs, err := s.epgCalls.Do(ctx, key, epgFetchTimeout, load)
	if errors.Is(err, errInflightCapacity) {
		// Beyond the shared-call bound, fall back to the direct,
		// request-scoped fetch used before the cache existed.
		ctx, cancel := context.WithTimeout(ctx, epgFetchTimeout)
		defer cancel()
		return load(ctx)
	}
	return programs, err
}

func (s *Service) revalidateEPGPrograms(ctx context.Context, key epgCacheKey, media Media) bool {
	return s.epgRefreshes.start(ctx, key, time.Now(), func(ctx context.Context) error {
		// As with episodes, Service.Close cancels the shared worker first.
		_, err := s.epgCalls.Do(context.WithoutCancel(ctx), key, epgFetchTimeout, s.epgProgramLoader(key, media))
		if providerRefreshInconclusive(ctx, err) {
			return nil
		}
		return err
	})
}

// serveEPGPrograms answers from the per-service cache whenever it can: a
// fresh entry is a hit; a stale one is served while one background refresh
// replaces it; only a miss (or a stale entry whose programs have all ended)
// waits for the provider, and a failed fetch falls back to a stale entry.
func (s *Service) serveEPGPrograms(w http.ResponseWriter, r *http.Request, media Media, source string, limit int) {
	key := epgCacheKey{MediaID: media.ID, SourceHash: media.SourceHash, Source: source, Limit: limit}
	now := time.Now().UTC()
	if s.serveSportsGuidePrograms(w, r, media, limit, now) {
		return
	}
	if s.serveGuidePrograms(w, r, media, key, now) {
		return
	}
	cached := s.epgPrograms.get(key, now)
	if cached != nil {
		programs := epgProgramsAt(media, cached.programs, now)
		if now.Before(cached.freshUntil) {
			if !epgHasRealUnendedProgram(programs, now) && s.serveFallbackGuidePrograms(w, r, media, limit, now) {
				return
			}
			writeEPGPrograms(w, "hit", "", programs)
			return
		}
		if len(cached.programs) == 0 || epgHasUnendedProgram(cached.programs, now) {
			s.revalidateEPGPrograms(r.Context(), key, media)
			if !epgHasRealUnendedProgram(programs, now) && s.serveFallbackGuidePrograms(w, r, media, limit, now) {
				return
			}
			writeEPGPrograms(w, "stale", revalidatingEPGWarning, programs)
			return
		}
	}
	if cached == nil && s.serveFallbackGuidePrograms(w, r, media, limit, now) {
		return
	}
	programs, err := s.loadEPGPrograms(r.Context(), key, media)
	if err != nil {
		if cached != nil {
			writeEPGPrograms(w, "stale", staleEPGWarning, epgProgramsAt(media, cached.programs, time.Now().UTC()))
			return
		}
		if errors.Is(err, errInflightClosed) {
			w.Header().Set("Retry-After", "1")
			writeErrorMessage(w, http.StatusServiceUnavailable, "programs are temporarily unavailable")
			return
		}
		writeUpstreamError(w, "epg_programs", err)
		return
	}
	writeEPGPrograms(w, "miss", "", epgProgramsAt(media, programs, time.Now().UTC()))
}

func writeEPGPrograms(w http.ResponseWriter, cache, warning string, programs []Program) {
	w.Header().Set(epgCacheHeader, cache)
	if warning != "" {
		w.Header().Set("Warning", warning)
	}
	writeJSON(w, http.StatusOK, ListResponse[Program]{Items: programs})
}

// serveGuidePrograms answers from the imported XMLTV guide when one is
// published. The provider's per-channel EPG reads the same guide data, so a
// channel absent from the guide has no programs and never waits on the
// provider. A catch-up channel prefers its per-channel listing, which carries
// the provider's archive flags: a cached listing is served after the guide's
// older history and revalidated, otherwise the guide is served while the
// listing is fetched in the background. Channels that have outlasted the
// available bulk schedule can fall through to the per-channel path.
func (s *Service) serveGuidePrograms(w http.ResponseWriter, r *http.Request, media Media, key epgCacheKey, now time.Time) bool {
	guide := s.publishedGuide(r.Context())
	if guide == nil {
		return false
	}
	var programmes []guideProgramme
	if channelKey := guideChannelKey(media); channelKey != "" && !s.conflictingCoastGuide(media) {
		var err error
		programmes, err = s.store.GuidePrograms(r.Context(), defaultProviderID, guide.Generation, channelKey)
		if err != nil {
			log.Printf("guide read failed media=%s: %v", media.ID, redactError(err))
			return false
		}
	}
	served := guideProgramsForMedia(media, programmes, now)
	hasSchedule := epgHasRealUnendedProgram(served, now)
	if !hasSchedule && guide.refreshDue(now) && !slices.ContainsFunc(served, func(p Program) bool { return p.HasArchive }) {
		// An overdue import cannot establish that this channel still has no
		// listings. Try the normal broadcaster and per-channel sources.
		return false
	}
	if !media.HasCatchup {
		if !hasSchedule && s.serveFallbackGuidePrograms(w, r, media, key.Limit, now) {
			return true
		}
		writeEPGPrograms(w, guideCacheHeaderValue, "", limitPrograms(served, key.Limit, now))
		return true
	}
	cached := s.epgPrograms.get(key, now)
	if cached != nil {
		if !now.Before(cached.freshUntil) {
			s.revalidateEPGPrograms(r.Context(), key, media)
		}
		listing := epgProgramsAt(media, cached.programs, now)
		cache := "hit"
		programs := withGuideHistory(listing, served)
		if !epgHasRealUnendedProgram(listing, now) {
			if !hasSchedule && s.serveFallbackGuidePrograms(w, r, media, key.Limit, now) {
				return true
			}
			// Empty listings can hide both scheduled shows and playable history.
			if hasSchedule || (len(listing) == 0 && len(served) > 0) {
				cache = guideCacheHeaderValue
				programs = withGuideHistory(served, listing)
			}
		}
		writeEPGPrograms(w, cache, "", limitPrograms(programs, key.Limit, now))
		return true
	}
	if !hasSchedule {
		if s.serveFallbackGuidePrograms(w, r, media, key.Limit, now) {
			return true
		}
		if len(programmes) == 0 {
			return false
		}
	}
	s.revalidateEPGPrograms(r.Context(), key, media)
	writeEPGPrograms(w, guideCacheHeaderValue, "", limitPrograms(served, key.Limit, now))
	return true
}

// withGuideHistory puts the guide's programmes that ended before a catch-up
// listing's first one ahead of it. The listing reaches about 3.5 days back,
// while the guide keeps the whole archive window (carryArchiveHistory).
func withGuideHistory(listing, guide []Program) []Program {
	var first *time.Time
	for _, program := range listing {
		if program.StartAt != nil && (first == nil || program.StartAt.Before(*first)) {
			first = program.StartAt
		}
	}
	if first == nil {
		return listing
	}
	var older []Program
	for _, program := range guide {
		if program.EndAt != nil && !program.EndAt.After(*first) {
			older = append(older, program)
		}
	}
	if len(older) == 0 {
		return listing
	}
	return append(older, listing...)
}
