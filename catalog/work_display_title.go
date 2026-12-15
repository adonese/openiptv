package main

import (
	"encoding/json"
	"strings"
	"unicode"
)

// Resolve through the accepted offering for this media ID. After an upstream
// ID is reused, the previous work can remain in catalog_offerings during review.
const acceptedTitleWork = "(idx.state='INDEXED' OR (idx.state='DIRTY' AND idx.observed_source_hash=idx.indexed_source_hash))"

const tmdbTitleFactOrder = `f.field='title' AND f.source='tmdb' AND f.confidence>=0.90
	ORDER BY f.confidence DESC, f.observed_at DESC, f.source_record_id LIMIT 1`

// Before enrichment, an explicitly English edition can already name the
// work. Both media IDs must still belong to the accepted work. Conflicting
// English listings, stale generations and locked editions supply no name.
const englishEditionSelect = `SELECT CASE WHEN MIN(en.name)=MAX(en.name) THEN MIN(en.name) END
	FROM catalog_offerings co
	JOIN recommendation_catalog_index_state candidate ON candidate.provider_id=co.provider_id
		AND candidate.media_id=co.media_id AND candidate.work_id=co.work_id
	JOIN media en ON en.id=co.media_id AND en.provider_id=co.provider_id
	JOIN providers ep ON ep.id=en.provider_id AND ep.generation=en.generation
	LEFT JOIN categories ec ON ec.provider_id=en.provider_id AND ec.type=en.type
		AND ec.remote_id=en.category_remote_id AND ec.generation=en.generation
	WHERE substr(en.name,1,5)='EN - ' AND en.hidden=0 AND en.locked=0
	AND COALESCE(ec.hidden,0)=0 AND COALESCE(ec.locked,0)=0
	AND (candidate.state='INDEXED' OR (candidate.state='DIRTY' AND candidate.observed_source_hash=candidate.indexed_source_hash))
	AND co.work_id=`

const acceptedMediaWork = ` FROM recommendation_catalog_index_state idx WHERE idx.provider_id=m.provider_id AND idx.media_id=m.id AND ` + acceptedTitleWork
const mediaWorkTitleColumn = `CASE WHEN m.type IN ('MOVIE','SERIES') THEN (
	SELECT (SELECT f.value_json FROM metadata_facts f WHERE f.work_id=idx.work_id AND ` + tmdbTitleFactOrder + `)` + acceptedMediaWork + `
) END,
CASE WHEN m.type IN ('MOVIE','SERIES') THEN (
	SELECT (` + englishEditionSelect + `idx.work_id AND co.provider_id=idx.provider_id)` + acceptedMediaWork + `
) END`

func resolvedDisplayTitle(factJSON, editionName, providerTitle string) string {
	// TMDB may return the original script when no translation exists.
	// Numeric titles such as "1917" are usable.
	usable := func(title string) bool {
		return title != "" && (latinTitled(title) || !strings.ContainsFunc(title, unicode.IsLetter))
	}
	var fact string
	if factJSON != "" && json.Unmarshal([]byte(factJSON), &fact) == nil {
		if title := strings.TrimSpace(fact); usable(title) {
			return title
		}
	}
	if strings.HasPrefix(editionName, "EN - ") {
		edition := Media{Type: ContentMovie, Name: editionName}
		populateMediaDerived(&edition)
		if title := edition.Presentation.DisplayTitle; usable(title) {
			return title
		}
	}
	return providerTitle
}
