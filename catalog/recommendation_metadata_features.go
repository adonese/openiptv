package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"time"
)

const recommendationMetadataFeatureBatchSize = 300

const recommendationMetadataFeatureFieldsSQL = `
	'genres', 'tags', 'cast', 'director', 'creator', 'year', 'runtime_ms',
	'language', 'country', 'franchise', 'collection', 'rating', 'popularity'
`

var recommendationMetadataFeatureFields = []MetadataField{
	MetadataGenres, MetadataTags, MetadataCast, MetadataDirector, MetadataCreator,
	MetadataYear, MetadataRuntimeMS, MetadataLanguage, MetadataCountry,
	MetadataFranchise, MetadataCollection, MetadataRating, MetadataPopularity,
}

type recommendationMetadataQueryer interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
}

// mergeRecommendationMetadataFeatures overlays resolved, durable metadata on
// the in-memory features used to build a snapshot. It never updates the
// provider-owned media table or the canonical content_works baseline.
func mergeRecommendationMetadataFeatures(
	ctx context.Context,
	queryer recommendationMetadataQueryer,
	works []RecommendationWorkFeatures,
	now time.Time,
	policy MetadataResolutionPolicy,
) error {
	if len(works) == 0 {
		return nil
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	now = now.UTC().Truncate(time.Millisecond)

	workIndexes := make(map[string][]int, len(works))
	workIDs := make([]string, 0, len(works))
	for index := range works {
		workID := strings.TrimSpace(works[index].WorkID)
		if workID == "" {
			return fmt.Errorf("recommendation metadata features: work_id is required")
		}
		if _, found := workIndexes[workID]; !found {
			workIDs = append(workIDs, workID)
		}
		workIndexes[workID] = append(workIndexes[workID], index)
	}
	sort.Strings(workIDs)

	for start := 0; start < len(workIDs); start += recommendationMetadataFeatureBatchSize {
		end := min(start+recommendationMetadataFeatureBatchSize, len(workIDs))
		batch := workIDs[start:end]
		facts, err := loadRecommendationMetadataFacts(ctx, queryer, batch, now)
		if err != nil {
			return err
		}
		overrides, err := loadRecommendationMetadataOverrides(ctx, queryer, batch, now)
		if err != nil {
			return err
		}
		tmdbIDs, err := loadRecommendationTMDBIDs(ctx, queryer, batch)
		if err != nil {
			return err
		}
		for workID, tmdbID := range tmdbIDs {
			for _, index := range workIndexes[workID] {
				works[index].TMDBID = tmdbID
			}
		}
		for _, workID := range batch {
			resolved, err := ResolveMetadataFacts(workID, facts[workID], overrides[workID], now, policy)
			if err != nil {
				return fmt.Errorf("resolve recommendation metadata for work %s: %w", workID, err)
			}
			for _, index := range workIndexes[workID] {
				if err := applyResolvedRecommendationMetadata(&works[index], resolved); err != nil {
					return fmt.Errorf("apply recommendation metadata for work %s: %w", workID, err)
				}
			}
		}
	}
	return nil
}

func loadRecommendationMetadataFacts(
	ctx context.Context,
	queryer recommendationMetadataQueryer,
	workIDs []string,
	now time.Time,
) (map[string][]MetadataFact, error) {
	if len(workIDs) == 0 {
		return map[string][]MetadataFact{}, nil
	}
	query := recommendationMetadataFactsQuery(len(workIDs))
	arguments := make([]any, 0, len(workIDs)+2)
	for _, workID := range workIDs {
		arguments = append(arguments, workID)
	}
	arguments = append(arguments, now.UnixMilli(), now.UnixMilli())
	rows, err := queryer.QueryContext(ctx, query, arguments...)
	if err != nil {
		return nil, fmt.Errorf("load recommendation metadata facts: %w", err)
	}
	defer rows.Close()

	result := make(map[string][]MetadataFact, len(workIDs))
	for rows.Next() {
		var fact MetadataFact
		var rawValue string
		var observedAt int64
		var expiresAt sql.NullInt64
		if err := rows.Scan(
			&fact.WorkID, &fact.Field, &rawValue, &fact.Source, &fact.SourceRecordID,
			&fact.SourceVersion, &fact.Confidence, &observedAt, &expiresAt, &fact.Attribution,
		); err != nil {
			return nil, fmt.Errorf("scan recommendation metadata fact: %w", err)
		}
		fact.ValueJSON = json.RawMessage(rawValue)
		fact.ObservedAt = time.UnixMilli(observedAt).UTC()
		if expiresAt.Valid {
			value := time.UnixMilli(expiresAt.Int64).UTC()
			fact.ExpiresAt = &value
		}
		result[fact.WorkID] = append(result[fact.WorkID], fact)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate recommendation metadata facts: %w", err)
	}
	return result, nil
}

func loadRecommendationMetadataOverrides(
	ctx context.Context,
	queryer recommendationMetadataQueryer,
	workIDs []string,
	now time.Time,
) (map[string][]MetadataOverride, error) {
	if len(workIDs) == 0 {
		return map[string][]MetadataOverride{}, nil
	}
	query := recommendationMetadataOverridesQuery(len(workIDs))
	arguments := make([]any, 0, len(workIDs)+1)
	for _, workID := range workIDs {
		arguments = append(arguments, workID)
	}
	arguments = append(arguments, now.UnixMilli())
	rows, err := queryer.QueryContext(ctx, query, arguments...)
	if err != nil {
		return nil, fmt.Errorf("load recommendation metadata overrides: %w", err)
	}
	defer rows.Close()

	result := make(map[string][]MetadataOverride, len(workIDs))
	for rows.Next() {
		var override MetadataOverride
		var rawValue string
		var updatedAt int64
		if err := rows.Scan(
			&override.WorkID, &override.Field, &rawValue, &updatedAt, &override.UpdatedBy,
		); err != nil {
			return nil, fmt.Errorf("scan recommendation metadata override: %w", err)
		}
		override.ValueJSON = json.RawMessage(rawValue)
		override.UpdatedAt = time.UnixMilli(updatedAt).UTC()
		result[override.WorkID] = append(result[override.WorkID], override)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate recommendation metadata overrides: %w", err)
	}
	return result, nil
}

// Prefer the smallest valid external id. Fall back to snapshots only when
// every offer of the work has the same valid id, including missing snapshots
// as empty ids in the agreement check.
func loadRecommendationTMDBIDs(ctx context.Context, queryer recommendationMetadataQueryer, workIDs []string) (map[string]string, error) {
	result := make(map[string]string, len(workIDs))
	readIDs := func(query string, ids []string) error {
		rows, err := queryer.QueryContext(ctx, query, stringArguments(ids)...)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var workID, id string
			if err := rows.Scan(&workID, &id); err != nil {
				return err
			}
			id = strings.TrimSpace(id)
			if validTMDBID.MatchString(id) && (result[workID] == "" || id < result[workID]) {
				result[workID] = id
			}
		}
		return rows.Err()
	}
	for start := 0; start < len(workIDs); start += recommendationMetadataFeatureBatchSize {
		batch := workIDs[start:min(start+recommendationMetadataFeatureBatchSize, len(workIDs))]
		if err := readIDs(recommendationTMDBIDsQuery(len(batch)), batch); err != nil {
			return nil, fmt.Errorf("load recommendation external TMDB ids: %w", err)
		}
		var missing []string
		for _, workID := range batch {
			if result[workID] == "" {
				missing = append(missing, workID)
			}
		}
		if len(missing) == 0 {
			continue
		}
		if err := readIDs(`
			SELECT o.work_id, MIN(TRIM(COALESCE(s.tmdb_id, '')))
			FROM catalog_offerings o LEFT JOIN content_identity_snapshots s ON s.media_id=o.media_id
			WHERE o.work_id IN (`+placeholders(len(missing))+`) GROUP BY o.work_id
			HAVING MIN(TRIM(COALESCE(s.tmdb_id, ''))) = MAX(TRIM(COALESCE(s.tmdb_id, '')))
		`, missing); err != nil {
			return nil, fmt.Errorf("load recommendation snapshot TMDB ids: %w", err)
		}
	}
	return result, nil
}

func recommendationTMDBIDsQuery(workCount int) string {
	return `
		SELECT work_id, external_id
		FROM content_work_external_identities
		WHERE work_id IN (` + placeholders(workCount) + `) AND source='tmdb'
	`
}

func recommendationMetadataFactsQuery(workCount int) string {
	return `
		SELECT work_id, field, value_json, source, source_record_id, source_version,
			confidence, observed_at, expires_at, attribution
		FROM metadata_facts
		WHERE work_id IN (` + placeholders(workCount) + `)
			AND field IN (` + recommendationMetadataFeatureFieldsSQL + `)
			AND observed_at<=?
			AND (expires_at IS NULL OR expires_at>?)
	`
}

func recommendationMetadataOverridesQuery(workCount int) string {
	return `
		SELECT work_id, field, value_json, updated_at, updated_by
		FROM metadata_overrides
		WHERE work_id IN (` + placeholders(workCount) + `)
			AND field IN (` + recommendationMetadataFeatureFieldsSQL + `)
			AND updated_at<=?
	`
}

func applyResolvedRecommendationMetadata(
	work *RecommendationWorkFeatures,
	resolved map[MetadataField]ResolvedMetadataValue,
) error {
	updated := *work
	for _, field := range recommendationMetadataFeatureFields {
		value, found := resolved[field]
		if !found {
			continue
		}
		if err := validateMetadataFieldValue(field, value.ValueJSON); err != nil {
			return err
		}
		switch field {
		case MetadataGenres, MetadataTags, MetadataCast, MetadataDirector, MetadataCreator:
			values, err := decodeRecommendationMetadataStrings(value.ValueJSON)
			if err != nil {
				return err
			}
			switch field {
			case MetadataGenres:
				// The genre model records an empty list when it is unsure;
				// that keeps the provider's genres.
				if len(values) > 0 {
					updated.Genres = normalizeRecommendationMetadataTaxonomy(values)
				}
			case MetadataTags:
				updated.Tags = normalizeRecommendationMetadataTaxonomy(values)
			case MetadataCast:
				updated.Cast = boundedFeatureValues(values)
			case MetadataDirector:
				updated.Directors = boundedFeatureValues(values)
			case MetadataCreator:
				updated.Creators = boundedFeatureValues(values)
			}
		case MetadataYear:
			var year int
			if err := json.Unmarshal(value.ValueJSON, &year); err != nil {
				return invalidMetadataPersistencef("year must be a JSON integer")
			}
			updated.Year = year
		case MetadataRuntimeMS:
			var runtimeMS int64
			if err := json.Unmarshal(value.ValueJSON, &runtimeMS); err != nil {
				return invalidMetadataPersistencef("runtime_ms must be a JSON integer")
			}
			updated.RuntimeMS = runtimeMS
		case MetadataLanguage:
			text, err := decodeRecommendationMetadataString(value.ValueJSON)
			if err != nil {
				return err
			}
			updated.Language = normalizeCanonicalLanguage(text)
		case MetadataCountry:
			text, err := decodeRecommendationMetadataString(value.ValueJSON)
			if err != nil {
				return err
			}
			updated.Country = normalizeFeatureScalar(text)
		case MetadataFranchise:
			text, err := decodeRecommendationMetadataString(value.ValueJSON)
			if err != nil {
				return err
			}
			updated.Franchise = normalizeFeatureScalar(text)
		case MetadataCollection:
			text, err := decodeRecommendationMetadataString(value.ValueJSON)
			if err != nil {
				return err
			}
			updated.Collection = normalizeFeatureScalar(text)
		case MetadataRating:
			var rating float64
			if err := json.Unmarshal(value.ValueJSON, &rating); err != nil {
				return invalidMetadataPersistencef("rating must be a JSON number")
			}
			updated.Rating = rating
		case MetadataPopularity:
			var popularity float64
			if err := json.Unmarshal(value.ValueJSON, &popularity); err != nil {
				return invalidMetadataPersistencef("popularity must be a JSON number")
			}
			updated.Popularity = popularity
		}
		if attribution := strings.TrimSpace(value.Attribution); attribution != "" {
			updated.Attributions = mergedAttributions(updated.Attributions, attribution)
		}
	}
	*work = updated
	return nil
}

func mergedAttributions(current []string, additions ...string) []string {
	seen := make(map[string]struct{}, len(current)+len(additions))
	result := make([]string, 0, len(current)+len(additions))
	for _, values := range [][]string{current, additions} {
		for _, raw := range values {
			value := strings.Join(strings.Fields(strings.TrimSpace(raw)), " ")
			if value == "" || len(value) > 512 {
				continue
			}
			key := strings.ToLower(value)
			if _, duplicate := seen[key]; duplicate {
				continue
			}
			seen[key] = struct{}{}
			result = append(result, value)
		}
	}
	sort.SliceStable(result, func(i, j int) bool {
		return strings.ToLower(result[i]) < strings.ToLower(result[j])
	})
	return result
}

func decodeRecommendationMetadataStrings(value json.RawMessage) ([]string, error) {
	var decoded any
	if err := json.Unmarshal(value, &decoded); err != nil {
		return nil, invalidMetadataPersistencef("metadata string collection contains invalid JSON")
	}
	switch typed := decoded.(type) {
	case string:
		return []string{typed}, nil
	case []any:
		result := make([]string, 0, len(typed))
		for _, item := range typed {
			text, ok := item.(string)
			if !ok {
				return nil, invalidMetadataPersistencef("metadata string collection contains a non-string value")
			}
			result = append(result, text)
		}
		return result, nil
	default:
		return nil, invalidMetadataPersistencef("metadata string collection has an invalid shape")
	}
}

func decodeRecommendationMetadataString(value json.RawMessage) (string, error) {
	var result string
	if err := json.Unmarshal(value, &result); err != nil {
		return "", invalidMetadataPersistencef("metadata scalar must be a JSON string")
	}
	return result, nil
}

func normalizeRecommendationMetadataTaxonomy(values []string) []string {
	result := NormalizeTaxonomyValues(values...)
	bounded := result[:0]
	for _, value := range result {
		if len(value) <= 256 {
			bounded = append(bounded, value)
		}
	}
	if len(bounded) > maximumCanonicalFeatureValues {
		bounded = bounded[:maximumCanonicalFeatureValues]
	}
	return bounded
}
