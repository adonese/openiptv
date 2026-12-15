package main

import (
	"context"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"time"
)

const recommendationMovieDetailBatchSize = 300

// mergeCachedMovieDetailFeatures overlays cached movie details on recommendation
// features. A movie listing (get_vod_streams) carries no genre, cast, director
// or release year; those arrive only with the title's details (get_vod_info),
// which the detail cache retains while the listing is unchanged. Catalog
// indexing reads only the listing, so without this a movie shares no content
// feature with anything: it can never be connected to a Because You Watched
// seed or earn a Your Genres slot, and watching movies adds no genre taste.
//
// The values are merged with the indexed ones the way provider copies are, and
// a release year fills only a missing one. Durable metadata facts are applied
// afterwards and still take precedence.
func mergeCachedMovieDetailFeatures(
	ctx context.Context,
	queryer recommendationMetadataQueryer,
	works []RecommendationWorkFeatures,
	now time.Time,
) error {
	indexes := make(map[string][]int)
	workIDs := make([]string, 0)
	for index := range works {
		if !strings.EqualFold(strings.TrimSpace(works[index].MediaType), ContentMovie) {
			continue
		}
		workID := strings.TrimSpace(works[index].WorkID)
		if workID == "" {
			continue
		}
		if _, found := indexes[workID]; !found {
			workIDs = append(workIDs, workID)
		}
		indexes[workID] = append(indexes[workID], index)
	}
	if len(workIDs) == 0 {
		return nil
	}
	sort.Strings(workIDs)
	if now.IsZero() {
		now = time.Now().UTC()
	}
	nowMS, servableFromMS := vodDetailServableBounds(now)
	for start := 0; start < len(workIDs); start += recommendationMovieDetailBatchSize {
		if err := ctx.Err(); err != nil {
			return err
		}
		batch := workIDs[start:min(start+recommendationMovieDetailBatchSize, len(workIDs))]
		arguments := make([]any, 0, len(batch)+2)
		for _, workID := range batch {
			arguments = append(arguments, workID)
		}
		arguments = append(arguments, nowMS, servableFromMS)
		rows, err := queryer.QueryContext(ctx, `
			SELECT co.work_id, c.details_json
			FROM catalog_offerings co
			JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id AND m.type='MOVIE'
			JOIN vod_detail_cache c
				ON c.media_id=m.id AND c.provider_id=m.provider_id AND c.source_hash=m.source_hash
			WHERE co.work_id IN (`+placeholders(len(batch))+`)
				AND (c.stale_until>? OR c.fetched_at>?)
			ORDER BY co.work_id, co.provider_id, co.media_id
		`, arguments...)
		if err != nil {
			return fmt.Errorf("load cached movie details: %w", err)
		}
		for rows.Next() {
			var workID, raw string
			if err := rows.Scan(&workID, &raw); err != nil {
				rows.Close()
				return fmt.Errorf("scan cached movie details: %w", err)
			}
			if len(raw) > maximumVODDetailJSONBytes {
				continue
			}
			var details VODDetails
			if json.Unmarshal([]byte(raw), &details) != nil {
				continue
			}
			details = normalizeVODDetails(details)
			for _, index := range indexes[workID] {
				applyMovieDetailFeatures(&works[index], details)
			}
		}
		if err := rows.Close(); err != nil {
			return fmt.Errorf("iterate cached movie details: %w", err)
		}
	}
	return nil
}

func applyMovieDetailFeatures(work *RecommendationWorkFeatures, details VODDetails) {
	work.Genres = mergedFeatureValues(work.Genres, splitProviderFeatureList(details.Genre))
	work.Cast = mergedFeatureValues(work.Cast, splitProviderFeatureList(details.Cast))
	work.Directors = mergedFeatureValues(work.Directors, splitProviderFeatureList(details.Director))
	if work.Year == 0 && details.Year != nil {
		work.Year = *details.Year
	}
}
