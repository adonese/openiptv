package main

import (
	"context"
	"database/sql"
	"sort"
	"strings"

	"golang.org/x/text/language"
	"golang.org/x/text/language/display"
)

// feedLayoutBrowse shapes a library tab that shows only recommendation rows:
// Continue watching, one Because you watched <seed> row, Top picks, Explore,
// New, original-language rows, then Popular. It never pages.
const feedLayoutBrowse = "browse"

const (
	maximumBrowseSeedRows      = 1
	minimumBrowseSeedRowItems  = 4
	maximumBrowseSeedLookups   = 8
	maximumBrowseLanguageRows  = 3
	minimumBrowseLanguageItems = 4
	browseLanguageSectionID    = "language:"
)

// browseRankedRow is one snapshot row after read-time reconciliation, with
// every eligible item in rank order (not only the first page).
type browseRankedRow struct {
	kind  RecommendationRowKind
	items []FeedItem
}

func browseRowItems(rows []browseRankedRow, kind RecommendationRowKind) []FeedItem {
	for _, row := range rows {
		if row.kind == kind {
			return row.items
		}
	}
	return nil
}

func browseWorkKey(item FeedItem) string {
	if item.CanonicalWorkID != "" {
		return item.CanonicalWorkID
	}
	return item.MediaID
}

// browseSeedCandidates returns, in best-rank order, the Because You Watched
// seeds that have enough eligible items for their own row.
func browseSeedCandidates(rows []browseRankedRow) []string {
	order, counts := browseSeedGroups(browseRowItems(rows, RowBecauseYouWatched))
	result := make([]string, 0, maximumBrowseSeedLookups)
	for _, seed := range order {
		if counts[seed] >= minimumBrowseSeedRowItems {
			result = append(result, seed)
			if len(result) == maximumBrowseSeedLookups {
				break
			}
		}
	}
	return result
}

func browseSeedGroups(items []FeedItem) ([]string, map[string]int) {
	order := make([]string, 0, 8)
	counts := make(map[string]int, 8)
	for _, item := range items {
		seed := item.ReasonParameters["seed_work_id"]
		if seed == "" {
			continue
		}
		if counts[seed] == 0 {
			order = append(order, seed)
		}
		counts[seed]++
	}
	return order, counts
}

// shapeBrowseSections builds the browse rows that follow Continue watching.
// Items are already reconciled (visibility, suppression, playback, content
// type, Continue watching works). Each work appears at most once.
func shapeBrowseSections(
	rows []browseRankedRow,
	contentType string,
	limit int,
	seedTitles map[string]string,
) []FeedSection {
	shown := make(map[string]struct{}, limit*8)
	sections := make([]FeedSection, 0, 10)
	take := func(items []FeedItem) []FeedItem {
		result := make([]FeedItem, 0, min(limit, len(items)))
		for _, item := range items {
			if len(result) == limit {
				break
			}
			key := browseWorkKey(item)
			if _, duplicate := shown[key]; duplicate {
				continue
			}
			shown[key] = struct{}{}
			result = append(result, item)
		}
		return result
	}
	add := func(id, title string, items []FeedItem) {
		if items = take(items); len(items) > 0 {
			sections = append(sections, FeedSection{ID: id, Title: title, Items: items})
		}
	}

	// Because you watched <seed>: one seed with enough items and a resolvable
	// title, the one with the best-ranked item. A second seed row made the tab
	// read as two lists of near repeats before any other kind of pick.
	// Other seeds' items follow Top picks' own.
	becauseWatched := browseRowItems(rows, RowBecauseYouWatched)
	seedOrder, seedCounts := browseSeedGroups(becauseWatched)
	placedSeeds := make(map[string]struct{}, maximumBrowseSeedRows)
	for _, seed := range seedOrder {
		if len(placedSeeds) == maximumBrowseSeedRows {
			break
		}
		title := seedTitles[seed]
		if seedCounts[seed] < minimumBrowseSeedRowItems || title == "" {
			continue
		}
		placedSeeds[seed] = struct{}{}
		items := make([]FeedItem, 0, seedCounts[seed])
		for _, item := range becauseWatched {
			if item.ReasonParameters["seed_work_id"] != seed {
				continue
			}
			item.ReasonParameters = copyStringMap(item.ReasonParameters)
			item.ReasonParameters["seed_title"] = title
			items = append(items, item)
		}
		add(strings.ToLower(string(RowBecauseYouWatched))+":"+seed, "Because you watched "+title, items)
	}
	leftovers := make([]FeedItem, 0, len(becauseWatched))
	for _, item := range becauseWatched {
		if _, placed := placedSeeds[item.ReasonParameters["seed_work_id"]]; !placed {
			leftovers = append(leftovers, item)
		}
	}

	yourGenres := browseRowItems(rows, RowYourGenres)
	if len(yourGenres) > 0 {
		add(strings.ToLower(string(RowYourGenres)), "Top picks for you", append(append([]FeedItem(nil), yourGenres...), leftovers...))
	} else {
		add(strings.ToLower(string(RowBecauseYouWatched)), "Picked for you", leftovers)
	}
	// With taste to depart from, discovery comes right after the personal
	// rows instead of below more of the same taste.
	explore := func() {
		add(strings.ToLower(string(RowExplore)), "Explore something different", browseRowItems(rows, RowExplore))
	}
	warm := len(becauseWatched) > 0 || len(yourGenres) > 0
	if warm {
		explore()
	}

	newTitle := "New for you"
	switch contentType {
	case ContentSeries:
		newTitle = "New series for you"
	case ContentMovie:
		newTitle = "New movies for you"
	}
	add(strings.ToLower(string(RowNewForYou)), newTitle, browseRowItems(rows, RowNewForYou))

	for _, group := range browseLanguageGroups(rows, shown) {
		add(browseLanguageSectionID+group.code, browseLanguageTitle(group.name, contentType), group.items)
	}

	if !warm {
		explore()
	}
	add(strings.ToLower(string(RowDiversePopular)), "Popular around the world", browseRowItems(rows, RowDiversePopular))
	return sections
}

type browseLanguageGroup struct {
	code, name string
	items      []FeedItem
}

// browseLanguageGroups groups every eligible ranked item not already shown by
// its original language. Items are compared by rank, then row, so each row's
// best picks count equally. English is excluded: it is the default catalog
// language, not a discovery dimension.
func browseLanguageGroups(rows []browseRankedRow, shown map[string]struct{}) []browseLanguageGroup {
	type rankedItem struct {
		item           FeedItem
		rank, rowIndex int
	}
	candidates := make([]rankedItem, 0, 256)
	for rowIndex, row := range rows {
		for position, item := range row.items {
			if _, duplicate := shown[browseWorkKey(item)]; duplicate {
				continue
			}
			rank := position
			if item.Rank != nil {
				rank = *item.Rank
			}
			candidates = append(candidates, rankedItem{item: item, rank: rank, rowIndex: rowIndex})
		}
	}
	sort.SliceStable(candidates, func(i, j int) bool {
		if candidates[i].rank != candidates[j].rank {
			return candidates[i].rank < candidates[j].rank
		}
		return candidates[i].rowIndex < candidates[j].rowIndex
	})
	groups := make([]*browseLanguageGroup, 0, 8)
	byCode := make(map[string]*browseLanguageGroup, 8)
	grouped := make(map[string]struct{}, len(candidates))
	for _, candidate := range candidates {
		key := browseWorkKey(candidate.item)
		if _, duplicate := grouped[key]; duplicate {
			continue
		}
		code, name := browseOriginalLanguage(candidate.item.Discovery)
		if code == "" || code == "en" {
			continue
		}
		grouped[key] = struct{}{}
		group := byCode[code]
		if group == nil {
			group = &browseLanguageGroup{code: code, name: name}
			byCode[code] = group
			groups = append(groups, group)
		}
		group.items = append(group.items, candidate.item)
	}
	result := make([]browseLanguageGroup, 0, maximumBrowseLanguageRows)
	for _, group := range groups {
		if len(group.items) >= minimumBrowseLanguageItems {
			result = append(result, *group)
			if len(result) == maximumBrowseLanguageRows {
				break
			}
		}
	}
	return result
}

// browseOriginalLanguage returns a lowercase ISO 639-1 code and its English
// name, using the locale-shelf normalization. Unknown codes are skipped.
func browseOriginalLanguage(discovery *RecommendationDiscoveryMetadata) (string, string) {
	if discovery == nil {
		return "", ""
	}
	value := normalizeSemanticShelfValue(SemanticShelfOriginalLanguage, discovery.OriginalLanguage)
	if value == "" {
		return "", ""
	}
	base, err := language.ParseBase(value)
	if err != nil {
		return "", ""
	}
	code := base.String()
	name := display.English.Languages().Name(base)
	if len(code) != 2 || name == "" {
		return "", ""
	}
	return code, name
}

func browseLanguageTitle(name, contentType string) string {
	switch contentType {
	case ContentSeries:
		return name + " series"
	case ContentMovie:
		return name + " movies"
	default:
		return name + " picks"
	}
}

// loadBrowseSeedTitles resolves each seed work's clean display title. A seed
// with a locked copy has no title unless locked content was requested, so a
// row title never names locked content.
func loadBrowseSeedTitles(
	ctx context.Context,
	queryer sqlQueryer,
	seedWorkIDs []string,
	includeLocked bool,
) (map[string]string, error) {
	result := make(map[string]string, len(seedWorkIDs))
	if len(seedWorkIDs) == 0 {
		return result, nil
	}
	arguments := make([]any, len(seedWorkIDs))
	for index, workID := range seedWorkIDs {
		arguments[index] = workID
	}
	rows, err := queryer.QueryContext(ctx, `
		SELECT w.work_id, w.display_title,
			(SELECT f.value_json FROM metadata_facts f WHERE f.work_id=w.work_id AND `+tmdbTitleFactOrder+`),
				(`+englishEditionSelect+`w.work_id AND co.provider_id=?),
			CASE WHEN EXISTS (
				SELECT 1 FROM catalog_offerings co
				JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id
				LEFT JOIN categories c
					ON c.provider_id=m.provider_id AND c.type=m.type
					AND c.remote_id=m.category_remote_id AND c.generation=m.generation
				WHERE co.work_id=w.work_id AND (m.locked<>0 OR COALESCE(c.locked, 0)<>0)
			) THEN 1 ELSE 0 END
		FROM content_works w
		WHERE w.work_id IN (`+placeholders(len(seedWorkIDs))+`)
	`, append([]any{defaultProviderID}, arguments...)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var workID, displayTitle string
		var workTitle, englishEdition sql.NullString
		var locked int
		if err := rows.Scan(&workID, &displayTitle, &workTitle, &englishEdition, &locked); err != nil {
			return nil, err
		}
		if locked != 0 && !includeLocked {
			continue
		}
		if title := resolvedDisplayTitle(workTitle.String, englishEdition.String, ParseProviderTitle(displayTitle).DisplayTitle); title != "" {
			result[workID] = title
		}
	}
	return result, rows.Err()
}
