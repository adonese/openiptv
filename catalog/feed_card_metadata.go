package main

import (
	"context"
	"encoding/json"
	"strings"
	"unicode"
)

const maximumFeedCardGenres = 3

// feedCardFacts are the English TMDB card fields stored for a work. TMDB
// details use en-US.
type feedCardFacts struct {
	overview string
	backdrop string
	rating   float64
	genres   []string
}

// normalizeFeedCardMetadata keeps a recommendation card's plot and genre in
// one language. A feed item's media is the selected provider copy, whose plot
// and genre may come from an Arabic, Albanian or Greek category even for an
// English title. Only the card fields change; the copy chosen for playback
// does not. It reads the stored facts for every card in one query.
func normalizeFeedCardMetadata(ctx context.Context, queryer sqlQueryer, sections []FeedSection) error {
	workIDs := make([]string, 0, 64)
	seen := make(map[string]struct{}, 64)
	for _, section := range sections {
		for _, item := range section.Items {
			if item.Media == nil || item.CanonicalWorkID == "" {
				continue
			}
			if _, duplicate := seen[item.CanonicalWorkID]; duplicate {
				continue
			}
			seen[item.CanonicalWorkID] = struct{}{}
			workIDs = append(workIDs, item.CanonicalWorkID)
		}
	}
	if len(workIDs) == 0 {
		return nil
	}
	facts, err := loadFeedCardFacts(ctx, queryer, workIDs)
	if err != nil {
		return err
	}
	for sectionIndex := range sections {
		for itemIndex := range sections[sectionIndex].Items {
			item := &sections[sectionIndex].Items[itemIndex]
			if item.Media == nil || item.CanonicalWorkID == "" {
				continue
			}
			normalizeFeedCardMedia(item.Media, facts[item.CanonicalWorkID])
		}
	}
	return nil
}

func loadFeedCardFacts(ctx context.Context, queryer sqlQueryer, workIDs []string) (map[string]feedCardFacts, error) {
	arguments := make([]any, len(workIDs))
	for index, workID := range workIDs {
		arguments[index] = workID
	}
	// The (work_id, field, ...) index serves this lookup; the source is checked
	// below so the planner never prefers the (source, ...) index, which would
	// scan every TMDB fact. Expired facts still hold the right English text
	// until their refresh replaces them.
	rows, err := queryer.QueryContext(ctx, `
		SELECT work_id, field, source, value_json, confidence, observed_at
		FROM metadata_facts
		WHERE work_id IN (`+placeholders(len(workIDs))+`) AND field IN ('plot', 'genres', 'backdrop_url', 'rating')
	`, arguments...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	type best struct {
		value      string
		confidence float64
		observedAt int64
	}
	chosen := make(map[[2]string]best, len(workIDs)*2)
	for rows.Next() {
		var workID, field, source string
		var candidate best
		if err := rows.Scan(&workID, &field, &source, &candidate.value, &candidate.confidence, &candidate.observedAt); err != nil {
			return nil, err
		}
		if source != tmdbMetadataSourceName {
			continue
		}
		key := [2]string{workID, field}
		if current, found := chosen[key]; found && (current.confidence > candidate.confidence ||
			current.confidence == candidate.confidence && current.observedAt >= candidate.observedAt) {
			continue
		}
		chosen[key] = candidate
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	result := make(map[string]feedCardFacts, len(workIDs))
	for key, value := range chosen {
		facts := result[key[0]]
		switch MetadataField(key[1]) {
		case MetadataPlot:
			var overview string
			if json.Unmarshal([]byte(value.value), &overview) == nil {
				facts.overview = strings.TrimSpace(overview)
			}
		case MetadataBackdropURL:
			_ = json.Unmarshal([]byte(value.value), &facts.backdrop)
		case MetadataRating:
			_ = json.Unmarshal([]byte(value.value), &facts.rating)
		case MetadataGenres:
			var genres []string
			if json.Unmarshal([]byte(value.value), &genres) == nil {
				facts.genres = genres
			}
		}
		result[key[0]] = facts
	}
	return result, nil
}

func normalizeFeedCardMedia(media *Media, facts feedCardFacts) {
	title := strings.TrimSpace(media.Presentation.DisplayTitle)
	if title == "" {
		title = media.Name
	}
	if media.BackdropURL == "" {
		media.BackdropURL = facts.backdrop
	}
	if rating := displayRating(facts.rating, "TMDB"); rating != nil {
		media.Presentation.Rating = rating
	}
	// An Arabic original can have an English display title and an Arabic synopsis.
	plotTitle := title
	if latinTitled(title) && arabicTitled(media.Presentation.CanonicalTitle) && arabicTitled(media.Plot) {
		plotTitle = ParseProviderTitle(media.Name).DisplayTitle
	}
	media.Plot = feedCardPlot(facts.overview, media.Plot, plotTitle)
	media.Genre = feedCardGenre(media.Genres, facts.genres, media.Genre, title)
}

// feedCardPlot prefers the English overview unless the title is Arabic, whose
// audience reads the provider's Arabic plot. A Latin title never shows a plot
// in another script; an empty plot is better than a mismatched one.
func feedCardPlot(overview, providerPlot, displayTitle string) string {
	if overview != "" && !arabicTitled(displayTitle) {
		return overview
	}
	if latinTitled(displayTitle) && predominantlyNonLatin(providerPlot) {
		return ""
	}
	return providerPlot
}

// feedCardGenre shows the work's resolved genres ("Comedy / Drama"), which
// are TMDB's when it has them. Before they are resolved it shows up to three
// English TMDB genres, else tidies the provider genre, and drops it when a
// Latin title would show a genre in another script (for example Greek).
func feedCardGenre(resolved, tmdbGenres []string, providerGenre, displayTitle string) string {
	if genre := mediaGenreDisplay(resolved); genre != "" {
		return genre
	}
	if genre := joinFeedCardGenres(tmdbGenres, maximumFeedCardGenres, true); genre != "" {
		return genre
	}
	parts := strings.FieldsFunc(providerGenre, func(r rune) bool {
		return r == ',' || r == ';' || r == '|' || r == '/'
	})
	genre := joinFeedCardGenres(parts, 0, false)
	if latinTitled(displayTitle) && predominantlyNonLatin(genre) {
		return ""
	}
	return genre
}

func joinFeedCardGenres(values []string, maximum int, titleCase bool) string {
	parts := make([]string, 0, len(values))
	seen := make(map[string]struct{}, len(values))
	for _, value := range values {
		value = strings.Join(strings.Fields(value), " ")
		if value == "" {
			continue
		}
		if titleCase {
			value = titleCaseGenre(value)
		}
		key := strings.ToLower(value)
		if _, duplicate := seen[key]; duplicate {
			continue
		}
		seen[key] = struct{}{}
		parts = append(parts, value)
		if maximum > 0 && len(parts) == maximum {
			break
		}
	}
	return strings.Join(parts, " / ")
}

// titleCaseGenre upper-cases the first letter of each space- or hyphen-
// separated word and keeps the rest, so "sci-fi & fantasy" and
// "Sci-Fi & Fantasy" both read "Sci-Fi & Fantasy" and "TV Movie" stays.
func titleCaseGenre(value string) string {
	var builder strings.Builder
	builder.Grow(len(value))
	startOfWord := true
	for _, r := range value {
		if startOfWord && unicode.IsLetter(r) {
			builder.WriteRune(unicode.ToUpper(r))
			startOfWord = false
			continue
		}
		builder.WriteRune(r)
		startOfWord = r == ' ' || r == '-'
	}
	return builder.String()
}
