package main

import (
	"context"
	"database/sql"
	"fmt"
	"log"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// The recommendation catalog index holds every movie and series that has a
// current catalog offering, with the same merged features a snapshot ranks on
// (provider listing, cached movie details, resolved metadata). One index
// serves every profile build, so a build ranks the whole catalog without
// reading it again.
//
// The index decides which works exist and what they are about. Whether a
// work can be played right now (current offer, visibility, lock, health) is
// checked against the database when the work is ranked, so an older index can
// miss a newly added title but never recommends one that cannot be played.

const (
	// recommendationCatalogIndexMaxAge bounds how long metadata and movie
	// details that arrived after a build can wait to reach rankings. An older
	// index keeps serving while its replacement builds.
	recommendationCatalogIndexMaxAge = 3 * time.Hour
	// recommendationCatalogIndexBuildLimit bounds one build, independent of
	// whichever request first needed it.
	recommendationCatalogIndexBuildLimit = 20 * time.Minute
	recommendationCatalogIndexPageSize   = 2000
	// recommendationCatalogChangeRebuild is how many changed works a build
	// overlays before a full rebuild absorbs them in the background. The
	// three-hourly rebuild absorbs a steady trickle; this bounds a burst, such
	// as first enriching a catalog, without rebuilding every half hour.
	recommendationCatalogChangeRebuild = 20000
)

type recommendationCatalogIndexCache struct {
	mu       sync.Mutex
	current  *recommendationCatalog
	revision uint64
	building *recommendationCatalogIndexBuild
	// The change log records works and media whose features changed (movie
	// details, metadata facts or overrides), each with the sequence number of
	// its latest change. A build overlays the changes its index has not seen.
	changeSequence uint64
	changedWorks   map[string]uint64
	changedMedia   map[string]uint64
	// loadForTest replaces the database load in tests.
	loadForTest func(context.Context, string) (*recommendationCatalog, error)
}

type recommendationCatalogIndexBuild struct {
	done     chan struct{}
	key      string
	revision uint64
	// changeSequence is the change log position when the build started. Every
	// change up to it is committed before the build reads, so it is included.
	changeSequence uint64
	catalog        *recommendationCatalog
	err            error
}

// invalidateRecommendationCatalogIndex records that catalog membership
// changed. Builds that need a current catalog wait for a rebuild that started
// after this call.
func (s *Store) invalidateRecommendationCatalogIndex() {
	cache := &s.recommendationCatalogIndex
	cache.mu.Lock()
	cache.revision++
	cache.mu.Unlock()
}

// recommendationCatalogChanges are feature changes an index has not absorbed.
type recommendationCatalogChanges struct {
	workIDs  []string
	mediaIDs []string
}

// noteRecommendationCatalogChange records works or media whose ranking
// features changed. Call it after the change commits.
func (s *Store) noteRecommendationCatalogChange(workIDs, mediaIDs []string) {
	cache := &s.recommendationCatalogIndex
	cache.mu.Lock()
	defer cache.mu.Unlock()
	if cache.changedWorks == nil {
		cache.changedWorks, cache.changedMedia = make(map[string]uint64), make(map[string]uint64)
	}
	for _, workID := range workIDs {
		if workID != "" {
			cache.changeSequence++
			cache.changedWorks[workID] = cache.changeSequence
		}
	}
	for _, mediaID := range mediaIDs {
		if mediaID != "" {
			cache.changeSequence++
			cache.changedMedia[mediaID] = cache.changeSequence
		}
	}
	if cache.current != nil && len(cache.changedWorks)+len(cache.changedMedia) >= recommendationCatalogChangeRebuild {
		s.startRecommendationCatalogIndexBuildLocked(cache.current.key)
	}
}

// changesAfterLocked lists the logged changes newer than sequence.
func (c *recommendationCatalogIndexCache) changesAfterLocked(sequence uint64) recommendationCatalogChanges {
	var changes recommendationCatalogChanges
	for workID, changed := range c.changedWorks {
		if changed > sequence {
			changes.workIDs = append(changes.workIDs, workID)
		}
	}
	for mediaID, changed := range c.changedMedia {
		if changed > sequence {
			changes.mediaIDs = append(changes.mediaIDs, mediaID)
		}
	}
	sort.Strings(changes.workIDs)
	sort.Strings(changes.mediaIDs)
	return changes
}

// The startup coordinator waits for this read before starting job consumers.
func (s *Store) prewarmRecommendationCatalogIndex(ctx context.Context) {
	if _, _, err := s.recommendationCatalogIndexFor(ctx, false); err != nil && ctx.Err() == nil {
		log.Printf("recommendation catalog index prewarm failed: %v", redactError(err))
	}
}

// recommendationCatalogIndexFor returns the shared index and the feature
// changes it has not absorbed yet. With current set it reflects every catalog
// generation and invalidation seen before the call, waiting for a rebuild when
// needed. Without it, any existing index will do and an outdated one is
// refreshed in the background.
func (s *Store) recommendationCatalogIndexFor(
	ctx context.Context,
	current bool,
) (*recommendationCatalog, recommendationCatalogChanges, error) {
	key, err := s.recommendationCatalogIndexKey(ctx)
	if err != nil {
		return nil, recommendationCatalogChanges{}, err
	}
	cache := &s.recommendationCatalogIndex
	for {
		cache.mu.Lock()
		existing := cache.current
		upToDate := existing != nil && existing.key == key && existing.revision == cache.revision
		if upToDate && time.Since(existing.builtAt) < recommendationCatalogIndexMaxAge {
			changes := cache.changesAfterLocked(existing.changeSequence)
			cache.mu.Unlock()
			return existing, changes, nil
		}
		if existing != nil && (upToDate || !current) {
			s.startRecommendationCatalogIndexBuildLocked(key)
			changes := cache.changesAfterLocked(existing.changeSequence)
			cache.mu.Unlock()
			return existing, changes, nil
		}
		build := s.startRecommendationCatalogIndexBuildLocked(key)
		cache.mu.Unlock()
		select {
		case <-build.done:
		case <-ctx.Done():
			return nil, recommendationCatalogChanges{}, ctx.Err()
		}
		if build.err != nil {
			return nil, recommendationCatalogChanges{}, build.err
		}
		// A build that started before this caller's generation or
		// invalidation does not count; the loop then waits for the next.
	}
}

// startRecommendationCatalogIndexBuildLocked returns the build in progress, or
// starts one. Only one build runs at a time; a caller that needs a newer one
// waits for the running build and asks again.
func (s *Store) startRecommendationCatalogIndexBuildLocked(key string) *recommendationCatalogIndexBuild {
	cache := &s.recommendationCatalogIndex
	if cache.building != nil {
		return cache.building
	}
	build := &recommendationCatalogIndexBuild{
		done: make(chan struct{}), key: key, revision: cache.revision, changeSequence: cache.changeSequence,
	}
	cache.building = build
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), recommendationCatalogIndexBuildLimit)
		defer cancel()
		started := time.Now()
		load := s.loadRecommendationCatalogIndex
		if cache.loadForTest != nil {
			load = cache.loadForTest
		}
		catalog, err := load(ctx, key)
		if err == nil {
			catalog.key, catalog.revision, catalog.builtAt = key, build.revision, time.Now()
			catalog.changeSequence = build.changeSequence
			log.Printf("recommendation catalog index built: works=%d features=%d elapsed=%s",
				len(catalog.works), len(catalog.dictionary.features), time.Since(started).Round(time.Millisecond))
		} else {
			log.Printf("recommendation catalog index build failed: %v", redactError(err))
		}
		cache.mu.Lock()
		build.catalog, build.err = catalog, err
		if err == nil {
			cache.current = catalog
			// Changes the new index has read no longer need an overlay.
			for workID, changed := range cache.changedWorks {
				if changed <= build.changeSequence {
					delete(cache.changedWorks, workID)
				}
			}
			for mediaID, changed := range cache.changedMedia {
				if changed <= build.changeSequence {
					delete(cache.changedMedia, mediaID)
				}
			}
		}
		cache.building = nil
		cache.mu.Unlock()
		close(build.done)
	}()
	return build
}

// recommendationCatalogIndexKey identifies the catalog generations an index
// was built from.
func (s *Store) recommendationCatalogIndexKey(ctx context.Context) (string, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id, generation FROM providers ORDER BY id`)
	if err != nil {
		return "", err
	}
	defer rows.Close()
	var key strings.Builder
	for rows.Next() {
		var providerID, generation int64
		if err := rows.Scan(&providerID, &generation); err != nil {
			return "", err
		}
		key.WriteString(strconv.FormatInt(providerID, 10))
		key.WriteByte(':')
		key.WriteString(strconv.FormatInt(generation, 10))
		key.WriteByte(',')
	}
	return key.String(), rows.Err()
}

func (s *Store) loadRecommendationCatalogIndex(ctx context.Context, _ string) (*recommendationCatalog, error) {
	visibility, err := s.loadRecommendationCatalogVisibility(ctx)
	if err != nil {
		return nil, fmt.Errorf("load recommendation catalog offerings: %w", err)
	}
	catalog := newRecommendationCatalog(len(visibility))
	after := ""
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		rows, err := s.db.QueryContext(ctx, `
			SELECT work_id, display_title, media_type, genres_json, tags_json, cast_json, directors_json,
				creators_json, language, country, identity_year, franchise, collection_name,
				rating, popularity, added_at, editorial
			FROM content_works
			WHERE work_id > ?
			ORDER BY work_id
			LIMIT ?
		`, after, recommendationCatalogIndexPageSize)
		if err != nil {
			return nil, fmt.Errorf("load recommendation catalog works: %w", err)
		}
		page := make([]RecommendationWorkFeatures, 0, recommendationCatalogIndexPageSize)
		if err := scanSnapshotWorkRows(rows, &page, make(map[string]struct{})); err != nil {
			return nil, fmt.Errorf("scan recommendation catalog works: %w", err)
		}
		if len(page) == 0 {
			break
		}
		after = page[len(page)-1].WorkID
		offered := page[:0]
		for _, work := range page {
			if _, found := visibility[work.WorkID]; found {
				offered = append(offered, work)
			}
		}
		if err := mergeCachedMovieDetailFeatures(ctx, s.db, offered, time.Now()); err != nil {
			return nil, err
		}
		if err := mergeRecommendationMetadataFeatures(ctx, s.db, offered, time.Now(), MetadataResolutionPolicy{}); err != nil {
			return nil, err
		}
		for _, work := range offered {
			index := catalog.add(work, recommendationFeatures(work), visibility[work.WorkID])
			catalog.works[index].kidsEligible = kidsRecommendationEligible(work)
		}
	}
	catalog.finalizeEditionKeys()
	return catalog, nil
}

// loadRecommendationCatalogVisibility reads, for every work with a current
// indexed offering, which providers offer it visibly, unlocked or locked.
func (s *Store) loadRecommendationCatalogVisibility(ctx context.Context) (map[string][]recommendationCatalogVisibility, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT co.work_id, co.provider_id,
			m.hidden, m.locked, COALESCE(c.hidden, 0), COALESCE(c.locked, 0)
		FROM catalog_offerings co
		JOIN recommendation_catalog_index_state index_state
			ON index_state.provider_id=co.provider_id
			AND index_state.media_id=co.media_id
			AND index_state.state='INDEXED'
			AND index_state.work_id=co.work_id
			AND index_state.offer_id=co.offer_id
		JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id
		JOIN providers p ON p.id=co.provider_id AND m.generation=p.generation
		LEFT JOIN categories c
			ON c.provider_id=m.provider_id AND c.type=m.type
			AND c.remote_id=m.category_remote_id AND c.generation=p.generation
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make(map[string][]recommendationCatalogVisibility)
	for rows.Next() {
		var workID string
		var providerID int64
		var mediaHidden, mediaLocked, categoryHidden, categoryLocked int
		if err := rows.Scan(&workID, &providerID, &mediaHidden, &mediaLocked, &categoryHidden, &categoryLocked); err != nil {
			return nil, err
		}
		visible := mediaHidden == 0 && categoryHidden == 0
		locked := mediaLocked != 0 || categoryLocked != 0
		entries := result[workID]
		position := -1
		for index := range entries {
			if entries[index].providerID == providerID {
				position = index
				break
			}
		}
		if position < 0 {
			entries = append(entries, recommendationCatalogVisibility{providerID: providerID})
			position = len(entries) - 1
		}
		entries[position].unlocked = entries[position].unlocked || (visible && !locked)
		entries[position].locked = entries[position].locked || (visible && locked)
		result[workID] = entries
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	for workID, entries := range result {
		sort.Slice(entries, func(i, j int) bool { return entries[i].providerID < entries[j].providerID })
		result[workID] = entries
	}
	return result, nil
}

// loadRecommendationWorkFeatures reads works with the merged features a
// snapshot ranks on. Works no longer in the catalog are omitted.
func (s *Store) loadRecommendationWorkFeatures(
	ctx context.Context,
	queryer interface {
		QueryContext(context.Context, string, ...any) (*sql.Rows, error)
	},
	workIDs []string,
	now time.Time,
) (map[string]RecommendationWorkFeatures, error) {
	works := make([]RecommendationWorkFeatures, 0, len(workIDs))
	seen := make(map[string]struct{}, len(workIDs))
	const batchSize = 300
	for start := 0; start < len(workIDs); start += batchSize {
		end := min(start+batchSize, len(workIDs))
		rows, err := queryer.QueryContext(ctx, `
			SELECT work_id, display_title, media_type, genres_json, tags_json, cast_json, directors_json,
				creators_json, language, country, identity_year, franchise, collection_name,
				rating, popularity, added_at, editorial
			FROM content_works
			WHERE work_id IN (`+placeholders(end-start)+`)
			ORDER BY work_id
		`, stringArguments(workIDs[start:end])...)
		if err != nil {
			return nil, err
		}
		if err := scanSnapshotWorkRows(rows, &works, seen); err != nil {
			return nil, err
		}
	}
	if err := mergeCachedMovieDetailFeatures(ctx, queryer, works, now); err != nil {
		return nil, err
	}
	if err := mergeRecommendationMetadataFeatures(ctx, queryer, works, now, MetadataResolutionPolicy{}); err != nil {
		return nil, err
	}
	result := make(map[string]RecommendationWorkFeatures, len(works))
	for _, work := range works {
		result[work.WorkID] = work
	}
	return result, nil
}

// recommendationCatalogViewFor returns this build's view of the catalog: the
// shared index with fresh features for every work changed since it was built.
func (s *Store) recommendationCatalogViewFor(
	ctx context.Context,
	catalog *recommendationCatalog,
	changes recommendationCatalogChanges,
	now time.Time,
) (*recommendationCatalogView, error) {
	view := newRecommendationCatalogView(catalog)
	workIDs := append([]string(nil), changes.workIDs...)
	for start := 0; start < len(changes.mediaIDs); start += 300 {
		end := min(start+300, len(changes.mediaIDs))
		rows, err := s.db.QueryContext(ctx, `
			SELECT DISTINCT work_id FROM catalog_offerings WHERE media_id IN (`+placeholders(end-start)+`)
		`, stringArguments(changes.mediaIDs[start:end])...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var workID string
			if err := rows.Scan(&workID); err != nil {
				rows.Close()
				return nil, err
			}
			workIDs = append(workIDs, workID)
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	inCatalog := workIDs[:0]
	seen := make(map[string]struct{}, len(workIDs))
	for _, workID := range workIDs {
		if _, found := catalog.byID[workID]; !found {
			continue
		}
		if _, duplicate := seen[workID]; duplicate {
			continue
		}
		seen[workID] = struct{}{}
		inCatalog = append(inCatalog, workID)
	}
	if len(inCatalog) == 0 {
		return view, nil
	}
	fresh, err := s.loadRecommendationWorkFeatures(ctx, s.db, inCatalog, now)
	if err != nil {
		return nil, err
	}
	for _, workID := range inCatalog {
		if work, found := fresh[workID]; found {
			view.replace(catalog.byID[workID], work)
		}
	}
	return view, nil
}
