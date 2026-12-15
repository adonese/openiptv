package main

import (
	"container/list"
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	// Everything Home shows is versioned except health and technical badges, so
	// an entry lives until a version changes, bounded only for those.
	homeCacheMaxAge = 30 * time.Minute
	// A response without a recommendation snapshot carries a five-minute
	// expires_at, so it is kept no longer than that.
	homeFallbackCacheMaxAge = 3 * time.Minute
	// Playback heartbeats arrive every 30 to 45 seconds; a quieter minute means
	// the viewer stopped writing and Home can be rebuilt before they return.
	homeRefreshQuiet     = time.Minute
	homeBuildTimeout     = 12 * time.Second
	maximumHomeEntries   = 24
	maximumHomeBytes     = 24 << 20
	maximumHomeWriteKeys = 128
)

var errHomeChanged = errors.New("home changed while it was being built")

type homeWriteKey struct{ subject, profile string }
type homeWriteVersion struct{ epoch, counter uint64 }

// Shared by the root profile registry and its tenant services. Resetting the
// bounded counters advances an epoch so an old build can never match again.
type homeWriteVersions struct {
	mu     sync.Mutex
	epoch  uint64
	writes map[homeWriteKey]uint64
}

func (v *homeWriteVersions) current(key homeWriteKey) homeWriteVersion {
	v.mu.Lock()
	defer v.mu.Unlock()
	return homeWriteVersion{v.epoch, v.writes[key]}
}

func (v *homeWriteVersions) bump(key homeWriteKey) {
	v.mu.Lock()
	defer v.mu.Unlock()
	if _, exists := v.writes[key]; !exists && len(v.writes) >= maximumHomeWriteKeys {
		v.epoch++
		v.writes = nil
	}
	if v.writes == nil {
		v.writes = make(map[homeWriteKey]uint64)
	}
	v.writes[key]++
}

// Invalidate before emitting even an error response: sync may have committed
// earlier items before failing. The deferred call covers handlers with no body.
func (s *Service) serveAccountHomeMutation(w http.ResponseWriter, r *http.Request, scope AccountScope, next http.HandlerFunc) {
	if r.Method == http.MethodGet || r.Method == http.MethodHead {
		next(w, r)
		return
	}
	writer := &homeMutationWriter{ResponseWriter: w, invalidate: func() {
		s.viewerProfileStore.homeWrites.bump(homeWriteKey{scope.Subject, scope.ProfileID})
		s.refreshAccountHomesWhenQuiet(scope)
	}}
	defer writer.changed()
	next(writer, r)
}

type homeMutationWriter struct {
	http.ResponseWriter
	invalidate func()
}

func (w *homeMutationWriter) changed() {
	if w.invalidate != nil {
		w.invalidate()
		w.invalidate = nil
	}
}

func (w *homeMutationWriter) WriteHeader(status int) {
	w.changed()
	w.ResponseWriter.WriteHeader(status)
}

func (w *homeMutationWriter) Write(body []byte) (int, error) {
	w.changed()
	return w.ResponseWriter.Write(body)
}

func (w *homeMutationWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

type accountHomeVersion struct {
	Providers        string
	IdentityEpoch    uint64
	SnapshotID       string
	SnapshotRevision int64
	SnapshotStale    bool
	Writes           homeWriteVersion
}

type accountHomeBuildKey struct {
	Request accountHomeRequestKey
	Version accountHomeVersion
}

type accountHomeCacheEntry struct {
	key            accountHomeRequestKey
	version        accountHomeVersion
	representation accountHomeRepresentation
	builtAt        time.Time
	requestedAt    time.Time
}

// Owned by one Service (one provider tenant). Payloads are immutable.
type accountHomeCache struct {
	mu      sync.Mutex
	entries map[accountHomeRequestKey]*list.Element
	order   list.List
	bytes   int
	// When each viewer's pending post-write rebuild is due.
	refreshDue map[homeWriteKey]time.Time
}

func (c *accountHomeCache) entryLocked(key accountHomeRequestKey) *accountHomeCacheEntry {
	if element := c.entries[key]; element != nil {
		c.order.MoveToFront(element)
		return element.Value.(*accountHomeCacheEntry)
	}
	if c.entries == nil {
		c.entries = make(map[accountHomeRequestKey]*list.Element)
	}
	entry := &accountHomeCacheEntry{key: key}
	c.entries[key] = c.order.PushFront(entry)
	return entry
}

func (c *accountHomeCache) trimLocked() {
	for len(c.entries) > maximumHomeEntries || c.bytes > maximumHomeBytes {
		element := c.order.Back()
		entry := element.Value.(*accountHomeCacheEntry)
		c.bytes -= len(entry.representation.Payload)
		delete(c.entries, entry.key)
		c.order.Remove(element)
	}
}

func (c *accountHomeCache) remember(key accountHomeRequestKey, now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.entryLocked(key).requestedAt = now
	c.trimLocked()
}

func (c *accountHomeCache) get(key accountHomeRequestKey, version accountHomeVersion, now time.Time) (accountHomeRepresentation, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if element := c.entries[key]; element != nil {
		entry := element.Value.(*accountHomeCacheEntry)
		maxAge := homeCacheMaxAge
		if version.SnapshotID == "" {
			maxAge = homeFallbackCacheMaxAge
		}
		if entry.version == version && len(entry.representation.Payload) > 0 && now.Sub(entry.builtAt) < maxAge {
			c.order.MoveToFront(element)
			return entry.representation, true
		}
	}
	return accountHomeRepresentation{}, false
}

func (c *accountHomeCache) put(key accountHomeRequestKey, version accountHomeVersion, representation accountHomeRepresentation, builtAt time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	entry := c.entryLocked(key)
	// An older detached worker must not replace a newer cached representation.
	if entry.builtAt.After(builtAt) {
		return
	}
	c.bytes += len(representation.Payload) - len(entry.representation.Payload)
	entry.version, entry.representation, entry.builtAt = version, representation, builtAt
	c.trimLocked()
}

func (c *accountHomeCache) prewarmKeys(scope AccountScope, now time.Time) []accountHomeRequestKey {
	key := accountHomeRequestKey{Subject: scope.Subject, ProfileID: scope.ProfileID, StorageProfileID: scope.StorageProfileID,
		Limit: homePrewarmFeedLimit, IncludeLocked: true, IsKids: scope.isKids}
	keys := []accountHomeRequestKey{key}
	for _, requested := range c.requestedKeys(scope, now) {
		if requested != key {
			keys = append(keys, requested)
		}
	}
	return keys
}

// requestedKeys lists the Home variants the viewer requested recently.
func (c *accountHomeCache) requestedKeys(scope AccountScope, now time.Time) []accountHomeRequestKey {
	c.mu.Lock()
	defer c.mu.Unlock()
	var keys []accountHomeRequestKey
	for element := c.order.Front(); element != nil; element = element.Next() {
		entry := element.Value.(*accountHomeCacheEntry)
		if entry.key.Subject == scope.Subject && entry.key.ProfileID == scope.ProfileID &&
			entry.key.StorageProfileID == scope.StorageProfileID && now.Sub(entry.requestedAt) < homePrewarmActiveWindow {
			keys = append(keys, entry.key)
		}
	}
	return keys
}

// deferRefresh moves the viewer's rebuild to due and reports whether none was
// pending, in which case the caller schedules one.
func (c *accountHomeCache) deferRefresh(key homeWriteKey, due time.Time) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	_, pending := c.refreshDue[key]
	if c.refreshDue == nil {
		c.refreshDue = make(map[homeWriteKey]time.Time)
	}
	c.refreshDue[key] = due
	return !pending
}

// refreshWait returns how long a later write deferred the viewer's rebuild.
// Zero means it is due now and no longer pending.
func (c *accountHomeCache) refreshWait(key homeWriteKey, now time.Time) time.Duration {
	c.mu.Lock()
	defer c.mu.Unlock()
	if wait := c.refreshDue[key].Sub(now); wait > 0 {
		return wait
	}
	delete(c.refreshDue, key)
	return 0
}

// Epoch polling also warms when a prior request already reconciled progress.
// Mere TTL expiry is left to normal reads.
func (c *accountHomeCache) catalogChanged(key accountHomeRequestKey, version accountHomeVersion) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if element := c.entries[key]; element != nil {
		entry := element.Value.(*accountHomeCacheEntry)
		return len(entry.representation.Payload) == 0 || entry.version.Providers != version.Providers || entry.version.IdentityEpoch != version.IdentityEpoch
	}
	return true
}

func (s *Service) accountHomeVersion(ctx context.Context, key accountHomeRequestKey) (accountHomeVersion, error) {
	version := accountHomeVersion{Writes: s.viewerProfileStore.homeWrites.current(homeWriteKey{key.Subject, key.ProfileID})}
	rows, err := s.store.db.QueryContext(ctx, `SELECT id, generation FROM providers ORDER BY id`)
	if err != nil {
		return version, err
	}
	var providers strings.Builder
	for rows.Next() {
		var id, generation int64
		if err := rows.Scan(&id, &generation); err != nil {
			rows.Close()
			return version, err
		}
		providers.WriteString(strconv.FormatInt(id, 10) + ":" + strconv.FormatInt(generation, 10) + ";")
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return version, err
	}
	version.Providers = providers.String()
	version.IdentityEpoch, err = contentIdentityEpoch(ctx, s.store.db)
	if err != nil {
		return version, err
	}
	snapshot, err := loadActiveRecommendationSnapshotHeader(ctx, s.store.db, key.StorageProfileID, time.Now())
	if errors.Is(err, ErrRecommendationSnapshotNotFound) {
		err = nil
	} else if err == nil {
		version.SnapshotID, version.SnapshotRevision, version.SnapshotStale = snapshot.SnapshotID, snapshot.Revision, snapshot.Stale
	}
	return version, err
}

// refreshAccountHomesWhenQuiet rebuilds the Home variants a viewer recently
// requested once their writes have been quiet for homeRefreshQuiet, so a later
// return to Home is a hit. Reads still compare write versions, so a return
// before the rebuild finishes rebuilds as before.
func (s *Service) refreshAccountHomesWhenQuiet(scope AccountScope) {
	if s.store == nil {
		return
	}
	if s.accountHomes.deferRefresh(homeWriteKey{scope.Subject, scope.ProfileID}, time.Now().Add(homeRefreshQuiet)) {
		time.AfterFunc(homeRefreshQuiet, func() { s.refreshAccountHomesIfQuiet(scope) })
	}
}

func (s *Service) refreshAccountHomesIfQuiet(scope AccountScope) {
	if wait := s.accountHomes.refreshWait(homeWriteKey{scope.Subject, scope.ProfileID}, time.Now()); wait > 0 {
		time.AfterFunc(wait, func() { s.refreshAccountHomesIfQuiet(scope) })
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), homePrewarmTimeout)
	defer cancel()
	started := time.Now()
	keys := s.accountHomes.requestedKeys(scope, started)
	for _, key := range keys {
		if _, _, err := s.loadAccountHome(ctx, key); err != nil {
			if !errors.Is(err, errInflightClosed) {
				log.Printf("event=home_refresh_skipped error=%q", redactError(err))
			}
			return
		}
	}
	if len(keys) > 0 {
		log.Printf("event=home_refresh reason=quiet_writes warmed=%d duration=%q", len(keys), time.Since(started).Round(time.Millisecond))
	}
}

func (s *Service) loadAccountHome(ctx context.Context, key accountHomeRequestKey) (accountHomeRepresentation, bool, error) {
	ctx, cancel := context.WithTimeout(ctx, homeBuildTimeout)
	defer cancel()
	for attempt := 0; attempt < 3; attempt++ {
		version, err := s.accountHomeVersion(ctx, key)
		if err != nil {
			return accountHomeRepresentation{}, false, err
		}
		if representation, hit := s.accountHomes.get(key, version, time.Now()); hit &&
			s.viewerProfileStore.homeWrites.current(homeWriteKey{key.Subject, key.ProfileID}) == version.Writes {
			return representation, true, nil
		}
		representation, err := s.accountHomeCalls.DoFinishing(ctx, accountHomeBuildKey{key, version}, homeBuildTimeout,
			func(ctx context.Context) (accountHomeRepresentation, error) {
				if cached, hit := s.accountHomes.get(key, version, time.Now()); hit {
					return cached, nil
				}
				return s.buildAccountHome(ctx, key, version)
			})
		if errors.Is(err, errHomeChanged) || (err == nil &&
			s.viewerProfileStore.homeWrites.current(homeWriteKey{key.Subject, key.ProfileID}) != version.Writes) {
			continue
		}
		return representation, false, err
	}
	return accountHomeRepresentation{}, false, errHomeChanged
}

func (s *Service) buildAccountHome(ctx context.Context, key accountHomeRequestKey, version accountHomeVersion) (accountHomeRepresentation, error) {
	started := time.Now()
	scope := AccountScope{Subject: key.Subject, ProfileID: key.ProfileID, StorageProfileID: key.StorageProfileID, isKids: key.IsKids}
	feed, err := s.store.AccountFeed(ctx, scope, feedOptions{
		Limit: key.Limit, IncludeLocked: key.IncludeLocked, ContentType: key.ContentType, Layout: key.Layout,
	})
	if err != nil {
		return accountHomeRepresentation{}, err
	}
	loaded := time.Now()
	response := accountHomeLayoutResponse(s.feedWithPlaybackHeaders(feed), time.Now(), key.Layout)
	if s.cfg.Recommendations.ViewingContext && !key.IsKids {
		response.ViewingContextVersion = 1
	}
	if s.store.profileHoldout && feed.SnapshotID != "" {
		response.ExperimentArm = publishedArm(feed.AlgorithmVersion)
	}
	payload, err := json.Marshal(response)
	if err != nil {
		return accountHomeRepresentation{}, err
	}
	if total := time.Since(started); total >= time.Second {
		log.Printf("event=home_timing content_type=%q layout=%q total=%q feed=%q represent=%q bytes=%d",
			key.ContentType, key.Layout, total.Round(time.Millisecond), loaded.Sub(started).Round(time.Millisecond),
			time.Since(loaded).Round(time.Millisecond), len(payload))
	}
	payload = append(payload, '\n')
	etag := accountRepresentationETag(scope, payload)
	if key.Layout != "" {
		etag = accountRepresentationETag(scope, append([]byte("layout="+key.Layout+"\x00content_type="+key.ContentType+"\x00"), payload...))
	}
	representation := accountHomeRepresentation{Payload: payload, ETag: etag}
	current, err := s.accountHomeVersion(ctx, key)
	if err != nil {
		return accountHomeRepresentation{}, err
	}
	if current != version {
		return accountHomeRepresentation{}, errHomeChanged
	}
	// Do not cache continuation-only responses from a hydration failure.
	if feed.SnapshotID == version.SnapshotID {
		s.accountHomes.put(key, version, representation, started)
	}
	return representation, nil
}
