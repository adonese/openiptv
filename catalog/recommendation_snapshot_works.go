package main

import (
	"context"
	"sort"
	"time"
)

// recommendationHistoryWorkLimit bounds how many works that have left the
// catalog are read back for taste. The catalog index covers everything still
// offered.
const recommendationHistoryWorkLimit = 1000

// snapshotWorkLookup answers what one profile build needs to know about a
// work: from the catalog index, or for a work that has left the catalog, from
// the viewer's history.
type snapshotWorkLookup struct {
	catalog *recommendationCatalogView
	history map[string]RecommendationWorkFeatures
	request RecommendationSnapshotBuildRequest
}

func (w snapshotWorkLookup) featuresOf(workID string) (string, []normalizedFeature, bool) {
	if index, found := w.catalog.byID[workID]; found {
		return w.catalog.mediaType(index), w.catalog.features(index), true
	}
	if work, found := w.history[workID]; found {
		return work.MediaType, recommendationFeatures(work), true
	}
	return "", nil, false
}

func (w snapshotWorkLookup) kidsEligible(workID string) bool {
	if index, found := w.catalog.byID[workID]; found {
		visible, locked := w.catalog.visible(index, w.request.ProviderIDs, false)
		return visible && !locked && w.catalog.entry(index).kidsEligible
	}
	if work, found := w.history[workID]; found {
		return kidsRecommendationEligible(work)
	}
	return false
}

// seed returns a work with Hidden and Locked describing whether it may name a
// Because You Watched row for this build.
func (w snapshotWorkLookup) seed(workID string) (RecommendationWorkFeatures, bool) {
	if index, found := w.catalog.byID[workID]; found {
		work := w.catalog.work(index)
		visible, locked := w.catalog.visible(index, w.request.ProviderIDs, w.request.IncludeLocked)
		work.Hidden, work.Locked = !visible, locked
		return work, true
	}
	work, found := w.history[workID]
	return work, found
}

func (w snapshotWorkLookup) editionKey(workID string) uint64 {
	if index, found := w.catalog.byID[workID]; found {
		return w.catalog.entry(index).editionKey
	}
	if work, found := w.history[workID]; found {
		return w.catalog.resolvedEditionKey(work)
	}
	return 0
}

// Keep one seed per title, preferring a copy that may name a row, then
// weight and work id. A current negative verdict on any copy rules it out.
func (w snapshotWorkLookup) collapseSeedEditions(profile TasteProfile) {
	seeds := make([]string, 0, len(profile.SeedWeights))
	visible := make(map[string]bool, len(profile.SeedWeights))
	for workID, weight := range profile.SeedWeights {
		if weight > 0 {
			seeds = append(seeds, workID)
			if index, found := w.catalog.byID[workID]; found {
				visible[workID], _ = w.catalog.visible(index, w.request.ProviderIDs, w.request.IncludeLocked)
			}
		}
	}
	sort.Slice(seeds, func(i, j int) bool {
		if visible[seeds[i]] != visible[seeds[j]] {
			return visible[seeds[i]]
		}
		left, right := profile.SeedWeights[seeds[i]], profile.SeedWeights[seeds[j]]
		if left != right {
			return left > right
		}
		return seeds[i] < seeds[j]
	})
	unavailable := make(map[uint64]bool, len(seeds))
	for workID := range profile.SuppressedWorkID {
		if key := w.editionKey(workID); key != 0 {
			unavailable[key] = true
		}
	}
	for _, workID := range seeds {
		key := w.editionKey(workID)
		if unavailable[key] {
			delete(profile.SeedWeights, workID)
			continue
		}
		if key != 0 {
			unavailable[key] = true
		}
	}
}

// pool returns every catalog work the profile may be recommended: offered
// visibly in scope, allowed for kids when the profile is, and not already
// watched, started, turned down, or another edition of one of those.
func (w snapshotWorkLookup) pool(ctx context.Context, profile TasteProfile, kids bool) ([]int32, error) {
	excludedEditions := make(map[uint64]bool)
	exclude := func(workID string) {
		if key := w.editionKey(workID); key != 0 {
			excludedEditions[key] = true
		}
	}
	for workID, weight := range profile.SeedWeights {
		if weight > 0 {
			exclude(workID)
		}
	}
	for workID := range profile.WatchedWorkID {
		exclude(workID)
	}
	for workID := range profile.SuppressedWorkID {
		exclude(workID)
	}
	pool := make([]int32, 0, len(w.catalog.works))
	for index := range w.catalog.works {
		if index&4095 == 0 {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
		}
		entry := w.catalog.entry(int32(index))
		if visible, _ := w.catalog.visible(int32(index), w.request.ProviderIDs, w.request.IncludeLocked); !visible {
			continue
		}
		if kids && !entry.kidsEligible {
			continue
		}
		if profile.SeedWeights[entry.workID] > 0 {
			continue
		}
		if _, suppressed := profile.SuppressedWorkID[entry.workID]; suppressed {
			continue
		}
		if _, watched := profile.WatchedWorkID[entry.workID]; watched {
			continue
		}
		if excludedEditions[entry.editionKey] {
			continue
		}
		pool = append(pool, int32(index))
	}
	return pool, nil
}

// loadRecommendationHistoryWorks reads the works the viewer has history with
// that are not in the catalog index, most recently used first. They still
// shape taste, but cannot be recommended or name a row.
func (s *Store) loadRecommendationHistoryWorks(
	ctx context.Context,
	catalog *recommendationCatalogView,
	behaviors []RecommendationBehavior,
	now time.Time,
) (map[string]RecommendationWorkFeatures, error) {
	ordered := append([]RecommendationBehavior(nil), behaviors...)
	sort.SliceStable(ordered, func(i, j int) bool {
		if !ordered[i].OccurredAt.Equal(ordered[j].OccurredAt) {
			return ordered[i].OccurredAt.After(ordered[j].OccurredAt)
		}
		return ordered[i].EventID > ordered[j].EventID
	})
	missing := make([]string, 0)
	seen := make(map[string]struct{})
	for _, behavior := range ordered {
		if len(missing) >= recommendationHistoryWorkLimit {
			break
		}
		if behavior.WorkID == "" || behavior.EventType == RecommendationExposure ||
			behavior.EventType == PlaybackStart || behavior.EventType == PlaybackFailure {
			continue
		}
		if _, found := catalog.byID[behavior.WorkID]; found {
			continue
		}
		if _, duplicate := seen[behavior.WorkID]; duplicate {
			continue
		}
		seen[behavior.WorkID] = struct{}{}
		missing = append(missing, behavior.WorkID)
	}
	works, err := s.loadRecommendationWorkFeatures(ctx, s.db, missing, now)
	if err != nil {
		return nil, err
	}
	for workID, work := range works {
		work.Active, work.Hidden, work.Locked = true, true, true
		works[workID] = work
	}
	return works, nil
}

// hydrateSnapshotRows replaces each planned item's ranking fields with the
// work's full features (title, genres, attributions) for publishing and the
// AI reranker, and returns those works together with the profile's strongest
// seeds, which the reranker describes.
func (s *Store) hydrateSnapshotRows(
	ctx context.Context,
	rows []plannedSnapshotRow,
	profile TasteProfile,
	history map[string]RecommendationWorkFeatures,
	now time.Time,
) (map[string]RecommendationWorkFeatures, error) {
	workIDs := make([]string, 0, maximumSnapshotItems+recommendationAISeedLimit)
	for _, row := range rows {
		for _, item := range row.Items {
			workIDs = append(workIDs, item.Ranked.WorkID)
		}
	}
	seeds := strongestRecommendationSeeds(profile, recommendationAISeedLimit)
	for _, workID := range seeds {
		if _, found := history[workID]; !found {
			workIDs = append(workIDs, workID)
		}
	}
	loaded, err := s.loadRecommendationWorkFeatures(ctx, s.db, workIDs, now)
	if err != nil {
		return nil, err
	}
	for rowIndex := range rows {
		for itemIndex := range rows[rowIndex].Items {
			item := &rows[rowIndex].Items[itemIndex]
			if work, found := loaded[item.Ranked.WorkID]; found {
				item.Features = work
			}
			item.Features.Active = true
			item.Features.Hidden, item.Features.Locked = item.Offer.Health.Hidden, item.Offer.Health.Locked
		}
	}
	for _, workID := range seeds {
		if work, found := history[workID]; found {
			loaded[workID] = work
		}
	}
	return loaded, nil
}

// strongestRecommendationSeeds orders seeds as the AI reranker does: by
// weight, ties by work id.
func strongestRecommendationSeeds(profile TasteProfile, limit int) []string {
	type weightedSeed struct {
		workID string
		weight float64
	}
	seeds := make([]weightedSeed, 0, len(profile.SeedWeights))
	for workID, weight := range profile.SeedWeights {
		if weight > 0 {
			seeds = append(seeds, weightedSeed{workID: workID, weight: weight})
		}
	}
	sort.Slice(seeds, func(i, j int) bool {
		if seeds[i].weight != seeds[j].weight {
			return seeds[i].weight > seeds[j].weight
		}
		return seeds[i].workID < seeds[j].workID
	})
	result := make([]string, 0, min(limit, len(seeds)))
	for _, seed := range seeds[:min(limit, len(seeds))] {
		result = append(result, seed.workID)
	}
	return result
}
