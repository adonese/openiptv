package main

import (
	"context"
	"database/sql"
	"errors"
	"sort"
)

func deduplicateContinuationVersions(ctx context.Context, queryer sqlQueryer, scope *AccountScope, items []FeedItem) ([]FeedItem, error) {
	type candidate struct {
		item     FeedItem
		identity contentIdentity
		universe []contentIdentity
		original bool
		active   bool
	}
	candidates := make([]candidate, 0, len(items))
	for _, item := range items {
		id := item.MediaID
		if item.ParentSeries != nil {
			id = item.ParentSeries.ID
		}
		identity, err := contentIdentityByID(ctx, queryer, id)
		if errors.Is(err, sql.ErrNoRows) {
			// Legacy orphaned series remain individual until identity is known.
			identity = contentIdentity{MediaID: id}
		} else if err != nil {
			return nil, err
		}
		universe, err := exactWorkCandidates(ctx, queryer, identity)
		if err != nil {
			return nil, err
		}
		original := false
		if origin, err := progressOrigin(ctx, queryer, scope, item.sourceEventID); err == nil {
			original = origin.MediaID == item.MediaID || item.ParentSeries != nil && origin.ParentSeriesID == item.ParentSeries.ID
		} else if !errors.Is(err, sql.ErrNoRows) {
			return nil, err
		}
		active := item.Media != nil && item.Media.Active || item.ParentSeries != nil && item.ParentSeries.Active
		candidates = append(candidates, candidate{item: item, identity: identity, universe: universe, original: original, active: active})
	}
	sort.SliceStable(candidates, func(i, j int) bool {
		left, right := candidates[i], candidates[j]
		if left.item.LastEngagedAt != nil && right.item.LastEngagedAt != nil && !left.item.LastEngagedAt.Equal(*right.item.LastEngagedAt) {
			return left.item.LastEngagedAt.After(*right.item.LastEngagedAt)
		}
		if left.item.sourceEventID != right.item.sourceEventID {
			return left.item.sourceEventID > right.item.sourceEventID
		}
		if left.active != right.active {
			return left.active
		}
		if left.original != right.original {
			return left.original
		}
		return left.item.ID < right.item.ID
	})
	chosen := make([]candidate, 0, len(candidates))
	for _, candidate := range candidates {
		duplicate := false
		for _, previous := range chosen {
			if previous.identity.MediaID == candidate.identity.MediaID || sameExactWork(previous.identity, candidate.identity, previous.universe) {
				duplicate = true
				break
			}
		}
		if !duplicate {
			chosen = append(chosen, candidate)
		}
	}
	result := make([]FeedItem, 0, len(chosen))
	for _, candidate := range chosen {
		result = append(result, candidate.item)
	}
	return result, nil
}
