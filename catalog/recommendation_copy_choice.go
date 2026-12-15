package main

import (
	"context"
	"sort"
	"strings"
)

// A title the provider carries in several copies is ranked once (see
// finalizeEditionKeys), but the copy that won the ranking is close to
// arbitrary: production cards showed Persian, German and Greek copies of
// English shows that the household never plays. Once a row is planned, each
// item is shown in the copy from the provider section the viewer plays from
// most (D+, AR-SUBS, 4K-A+, EN...). That is the viewer's own choice of copy,
// not a language guess, and it is the only signal used: the edition order of
// Other versions stays out of recommendations. Without such evidence the
// ranked copy stays. Which titles are recommended does not change.

// recommendationTitleCopies finds a title's copies among the works a profile
// may be recommended, from any one of them: (edition key, work) pairs sorted
// by key.
type recommendationTitleCopies struct {
	keys    []uint64
	indexes []int32
}

func newRecommendationTitleCopies(catalog *recommendationCatalogView, pool []int32, recent, sectionPlays map[string]int) recommendationTitleCopies {
	if len(recent) == 0 && len(sectionPlays) == 0 {
		return recommendationTitleCopies{}
	}
	type pair struct {
		key   uint64
		index int32
	}
	pairs := make([]pair, 0, len(pool))
	for _, index := range pool {
		if key := catalog.entry(index).editionKey; key != 0 {
			pairs = append(pairs, pair{key: key, index: index})
		}
	}
	sort.Slice(pairs, func(i, j int) bool {
		if pairs[i].key != pairs[j].key {
			return pairs[i].key < pairs[j].key
		}
		return pairs[i].index < pairs[j].index
	})
	copies := recommendationTitleCopies{keys: make([]uint64, len(pairs)), indexes: make([]int32, len(pairs))}
	for position, pair := range pairs {
		copies.keys[position], copies.indexes[position] = pair.key, pair.index
	}
	return copies
}

// of returns index followed by the other copies of its title, in index order.
func (c recommendationTitleCopies) of(catalog *recommendationCatalogView, index int32) []int32 {
	result := []int32{index}
	if key := catalog.entry(index).editionKey; key != 0 {
		for position := sort.Search(len(c.keys), func(i int) bool { return c.keys[i] >= key }); position < len(c.keys) && c.keys[position] == key; position++ {
			if sibling := c.indexes[position]; sibling != index {
				result = append(result, sibling)
			}
		}
	}
	return result
}

// spreadRecentCounts gives every copy of a recently shown title the title's
// presentation count, so showing another copy is not a fresh start.
func (c recommendationTitleCopies) spreadRecentCounts(catalog *recommendationCatalogView, recent map[string]int) {
	if len(recent) == 0 {
		return
	}
	shown := make([]string, 0, len(recent))
	for workID := range recent {
		shown = append(shown, workID)
	}
	sort.Strings(shown)
	for _, workID := range shown {
		index, found := catalog.byID[workID]
		if !found {
			continue
		}
		count := recent[workID]
		for _, sibling := range c.of(catalog, index)[1:] {
			siblingID := catalog.entry(sibling).workID
			if recent[siblingID] < count {
				recent[siblingID] = count
			}
		}
	}
}

// recommendationCopySection is a copy's provider section label ("4K-A+",
// "AR-SUBS", "EN"), or "" for an unlabelled title.
func recommendationCopySection(title string) string {
	parts := providerPrefixParts(parseProviderIdentityTitle(title).Prefix)
	for i, part := range parts {
		parts[i] = normalizeProviderToken(part)
	}
	return strings.Join(parts, "-")
}

// recommendationCopyScore orders one title's copies by how often the viewer
// played from each copy's section.
func recommendationCopyScore(title string, plays map[string]int) int {
	if section := recommendationCopySection(title); section != "" {
		return plays[section]
	}
	return 0
}

// Count telemetry attempts by the provider name of their playback target.
// Shared progress alone cannot tell us which copy the viewer chose.
func (s *Store) recommendationPlayedSections(ctx context.Context, behaviors []RecommendationBehavior) (map[string]int, error) {
	var targets []string
	for _, behavior := range behaviors {
		switch behavior.EventType {
		case QualifiedPlay, ProgressEvent, CompletionEvent:
		default:
			continue
		}
		if behavior.PlaybackTarget == "" || strings.HasPrefix(behavior.EventID, "legacy-progress:") ||
			strings.HasPrefix(behavior.EventID, "account-progress:") {
			continue
		}
		targets = append(targets, behavior.PlaybackTarget)
	}
	if len(targets) == 0 {
		return nil, nil
	}
	names, err := s.loadRecommendationNames(ctx, `
		SELECT t.id, m.name FROM targets t
		LEFT JOIN episodes e ON e.id=t.id
		LEFT JOIN catalog_offerings o ON o.offer_id=t.id
		JOIN media m ON m.id=COALESCE(e.series_id, o.media_id, t.id)
	`, targets)
	if err != nil {
		return nil, err
	}
	plays := make(map[string]int)
	for _, target := range targets {
		if section := recommendationCopySection(names[target]); section != "" {
			plays[section]++
		}
	}
	return plays, nil
}

// chooseSnapshotCopies shows each planned item in the viewer's preferred copy
// of its title, judged by the name of the offer each copy would serve. admit
// reports whether copies have a playable offer, which offer then returns.
func (s *Store) chooseSnapshotCopies(
	ctx context.Context,
	rows []plannedSnapshotRow,
	catalog *recommendationCatalogView,
	copies recommendationTitleCopies,
	plays map[string]int,
	admit func(context.Context, []int32) ([]bool, error),
	offer func(workID string) (snapshotOffer, bool),
) error {
	if len(plays) == 0 {
		return nil
	}
	type choice struct {
		row, item int
		copies    []int32
	}
	choices := make([]choice, 0, maximumSnapshotItems)
	candidates := make([]int32, 0, maximumSnapshotItems*4)
	for rowIndex := range rows {
		for itemIndex, item := range rows[rowIndex].Items {
			index, found := catalog.byID[item.Ranked.WorkID]
			if !found {
				continue
			}
			titleCopies := copies.of(catalog, index)
			if len(titleCopies) < 2 {
				continue
			}
			choices = append(choices, choice{row: rowIndex, item: itemIndex, copies: titleCopies})
			candidates = append(candidates, titleCopies[1:]...)
		}
	}
	if len(choices) == 0 {
		return nil
	}
	if _, err := admit(ctx, candidates); err != nil {
		return err
	}
	// Each copy is judged by the offer it would serve, the card's title.
	mediaIDs := make([]string, 0, len(candidates)+len(choices))
	for _, choice := range choices {
		for _, copyIndex := range choice.copies {
			if served, found := offer(catalog.entry(copyIndex).workID); found {
				mediaIDs = append(mediaIDs, served.MediaID)
			}
		}
	}
	names, err := s.loadRecommendationNames(ctx, `SELECT m.id, m.name FROM targets t JOIN media m ON m.id=t.id`, mediaIDs)
	if err != nil {
		return err
	}
	for _, choice := range choices {
		item := &rows[choice.row].Items[choice.item]
		best, bestScore := "", 0
		var bestOffer snapshotOffer
		for _, copyIndex := range choice.copies {
			workID := catalog.entry(copyIndex).workID
			served, found := offer(workID)
			if !found {
				continue
			}
			score := recommendationCopyScore(names[served.MediaID], plays)
			// Ties keep the ranked copy (first), then the lower index.
			if best == "" || score > bestScore {
				best, bestScore, bestOffer = workID, score, served
			}
		}
		if best != "" && best != item.Ranked.WorkID {
			item.Ranked.WorkID = best
			item.Offer = bestOffer
		}
	}
	return nil
}

// loadRecommendationNames supplies the query's target ids in bounded batches.
func (s *Store) loadRecommendationNames(ctx context.Context, query string, ids []string) (map[string]string, error) {
	unique := make([]string, 0, len(ids))
	seen := make(map[string]struct{}, len(ids))
	for _, id := range ids {
		if _, duplicate := seen[id]; duplicate || id == "" {
			continue
		}
		seen[id] = struct{}{}
		unique = append(unique, id)
	}
	names := make(map[string]string, len(unique))
	for start := 0; start < len(unique); start += recommendationMetadataFeatureBatchSize {
		end := min(start+recommendationMetadataFeatureBatchSize, len(unique))
		values := strings.TrimSuffix(strings.Repeat("(?),", end-start), ",")
		rows, err := s.db.QueryContext(ctx, "WITH targets(id) AS (VALUES "+values+") "+query, stringArguments(unique[start:end])...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var id, name string
			if err := rows.Scan(&id, &name); err != nil {
				rows.Close()
				return nil, err
			}
			names[id] = name
		}
		if err := rows.Err(); err != nil {
			rows.Close()
			return nil, err
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	return names, nil
}
