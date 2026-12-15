package main

import (
	"context"
	"database/sql"
	"maps"
	"slices"
	"sort"
	"strings"
	"time"
	"unicode"

	"golang.org/x/text/language"
	"golang.org/x/text/language/display"
)

const (
	minimumSemanticShelfItems = 2
	maximumSemanticShelfCount = 36
)

const (
	SemanticShelfGenre            = "GENRE"
	SemanticShelfOriginalLanguage = "ORIGINAL_LANGUAGE"
	SemanticShelfOriginCountry    = "ORIGIN_COUNTRY"
)

type snapshotMediaVisibility struct {
	hidden bool
	locked bool
}

type snapshotOfferingTuple struct {
	workID     string
	mediaID    string
	providerID int64
	health     RecommendationOfferHealth
}

type materializedFeedSection struct {
	ID       string
	Title    string
	Items    []MaterializedRecommendationItem
	Semantic *SemanticShelfDescriptor
}

func buildMaterializedRecommendationFeed(
	ctx context.Context,
	queryer sqlQueryer,
	options feedOptions,
	continuation []FeedItem,
	snapshot MaterializedRecommendationSnapshot,
) ([]FeedSection, error) {
	options, kids, err := effectiveRecommendationFeedOptions(ctx, queryer, options)
	if err != nil {
		return nil, err
	}
	rawSections := materializedRecommendationFeedSections(snapshot, options.ContentType)
	mediaIDs := make([]string, 0, maximumSnapshotItems)
	seenMediaIDs := make(map[string]struct{}, maximumSnapshotItems)
	rowIndexByItemID := make(map[string]int, maximumSnapshotItems)
	sourceSectionByItemID := make(map[string]string, maximumSnapshotItems)
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			rowIndexByItemID[item.ItemID] = row.RowIndex
			sourceSectionByItemID[item.ItemID] = strings.ToLower(string(row.Kind))
			if _, seen := seenMediaIDs[item.MediaID]; seen {
				continue
			}
			seenMediaIDs[item.MediaID] = struct{}{}
			mediaIDs = append(mediaIDs, item.MediaID)
		}
	}
	timing := newFeedTiming(options.ContentType)
	timing.event = "recommendation_hydration_timing"
	defer timing.logIfSlow()
	mediaByID, err := loadCurrentSnapshotMedia(ctx, queryer, mediaIDs)
	if err != nil {
		return nil, err
	}
	timing.mark("media")
	visibilityByID, err := loadSnapshotMediaVisibility(ctx, queryer, mediaIDs)
	if err != nil {
		return nil, err
	}
	timing.mark("visibility")
	offeringByID, err := loadCurrentSnapshotOfferings(ctx, queryer, options.ProfileID, mediaIDs)
	if err != nil {
		return nil, err
	}
	timing.mark("offerings")
	healthNow := time.Now().UTC()
	suppressed, err := loadSuppressedRecommendationSubjects(ctx, queryer, options.ProfileID)
	if err != nil {
		return nil, err
	}
	timing.mark("suppressed")
	excludedSubjects, err := loadEngagedRecommendationSubjects(ctx, queryer, options)
	if err != nil {
		return nil, err
	}
	maps.Copy(excludedSubjects, suppressed)
	timing.mark("engaged")
	tmdbByWork, err := loadSnapshotWorkTMDBIDs(ctx, queryer, snapshot)
	if err != nil {
		return nil, err
	}
	timing.mark("tmdb_ids")
	excludedMedia := make(map[string]struct{}, len(continuation))
	continuationMediaIDs := make([]string, 0, len(continuation))
	for _, item := range continuation {
		mediaID := item.MediaID
		if item.ParentSeries != nil {
			mediaID = item.ParentSeries.ID
		} else if item.Media != nil {
			mediaID = item.Media.ID
		}
		if mediaID == "" {
			continue
		}
		excludedMedia[mediaID] = struct{}{}
		continuationMediaIDs = append(continuationMediaIDs, mediaID)
	}
	excludedWorks, err := loadCanonicalWorkIDsForMedia(ctx, queryer, continuationMediaIDs)
	if err != nil {
		return nil, err
	}
	timing.mark("continuation_works")

	// A default recommendation feed presents the ranked, globally distinct rows.
	// Taxonomy projections repeat those same works without an additional taste
	// signal. Retain them only for cursors already issued to older clients.
	selected := make([]materializedFeedSection, 0, len(snapshot.Rows))
	for _, section := range rawSections {
		if section.Semantic == nil {
			selected = append(selected, section)
		}
	}
	startOffset := 0
	if cursor := options.RecommendationCursor; !cursor.isZero() {
		selected = nil
		for _, section := range rawSections {
			if section.ID == cursor.SectionID {
				selected = []materializedFeedSection{section}
				break
			}
		}
		if len(selected) == 0 || cursor.Offset >= len(selected[0].Items) {
			return nil, &StaleRecommendationCursorError{}
		}
		startOffset = cursor.Offset
	}

	reconcile := func(materialized MaterializedRecommendationItem, sectionID string) (FeedItem, bool) {
		if _, excluded := excludedMedia[materialized.MediaID]; excluded {
			return FeedItem{}, false
		}
		if _, excluded := excludedWorks[materialized.CanonicalWorkID]; excluded {
			return FeedItem{}, false
		}
		if recommendationItemSuppressed(materialized, excludedSubjects) {
			return FeedItem{}, false
		}
		media, found := mediaByID[materialized.MediaID]
		if !found || media.ProviderID != materialized.ProviderID || media.Hidden {
			return FeedItem{}, false
		}
		work := RecommendationWorkFeatures{
			Title: media.Name, MediaType: media.Type, TMDBID: tmdbByWork[materialized.CanonicalWorkID],
		}
		if kids {
			work.Genres = splitProviderFeatureList(media.Genre)
			work.Tags = splitProviderFeatureList(firstMetadataValue(media.Metadata, "tags", "keywords"))
			work.Locked = media.Locked
			if materialized.Discovery != nil {
				work.Genres = append(work.Genres, materialized.Discovery.Genres...)
			}
			if !kidsRecommendationEligible(work) {
				return FeedItem{}, false
			}
		}
		if media.Year != nil {
			work.Year = *media.Year
		}
		if excludedRecommendationEdition(excludedSubjects, work) {
			return FeedItem{}, false
		}
		if options.ContentType != "" && media.Type != options.ContentType {
			return FeedItem{}, false
		}
		offering, found := offeringByID[materialized.OfferID]
		if !found || offering.workID != materialized.CanonicalWorkID ||
			offering.mediaID != materialized.MediaID || offering.providerID != materialized.ProviderID {
			return FeedItem{}, false
		}
		// The builder's health rule, applied again at read time: an offer that
		// fails repeatedly after publication leaves the feed before the next
		// build. Visibility and locking are reconciled separately below.
		if !RecommendationOfferEligible(offering.health, true, healthNow) {
			return FeedItem{}, false
		}
		visibility := visibilityByID[materialized.MediaID]
		if visibility.hidden || (!options.IncludeLocked && (media.Locked || visibility.locked)) {
			return FeedItem{}, false
		}
		mediaCopy := media
		rowIndex := rowIndexByItemID[materialized.ItemID]
		rank := materialized.Rank
		sourceSectionID := sourceSectionByItemID[materialized.ItemID]
		if sourceSectionID == "" {
			sourceSectionID = sectionID
		}
		return FeedItem{
			ID: materialized.ItemID, MediaID: materialized.MediaID,
			ProviderID: materialized.ProviderID, Kind: media.Type,
			ContinuationType: "START", Reason: recommendationReasonText(materialized.ReasonCode),
			Media: &mediaCopy, CanonicalWorkID: materialized.CanonicalWorkID,
			OfferID: materialized.OfferID, DeliveryID: materialized.DeliveryID,
			SnapshotID: snapshot.SnapshotID, AlgorithmVersion: snapshot.ModelVersion,
			RowIndex: &rowIndex, Rank: &rank, ReasonCode: string(materialized.ReasonCode),
			ReasonParameters: copyStringMap(materialized.ReasonParams),
			AllowedActions:   append([]string(nil), materialized.AllowedActions...),
			Discovery:        copyRecommendationDiscoveryMetadata(materialized.Discovery),
			SourceSectionID:  sourceSectionID,
		}, true
	}

	if options.Layout == feedLayoutBrowse {
		rows := make([]browseRankedRow, 0, len(snapshot.Rows))
		for _, row := range snapshot.Rows {
			sectionID := strings.ToLower(string(row.Kind))
			items := make([]FeedItem, 0, len(row.Items))
			for _, materialized := range row.Items {
				if item, eligible := reconcile(materialized, sectionID); eligible {
					items = append(items, item)
				}
			}
			rows = append(rows, browseRankedRow{kind: row.Kind, items: items})
		}
		seedTitles, err := loadBrowseSeedTitles(ctx, queryer, browseSeedCandidates(rows), options.IncludeLocked)
		if err != nil {
			return nil, err
		}
		timing.mark("seed_titles")
		sections := shapeBrowseSections(rows, options.ContentType, options.Limit, seedTitles)
		if err := normalizeFeedCardMetadata(ctx, queryer, sections); err != nil {
			return nil, err
		}
		timing.mark("card_metadata")
		return sections, nil
	}

	sections := make([]FeedSection, 0, len(selected))
	for _, raw := range selected {
		items := make([]FeedItem, 0, min(options.Limit, len(raw.Items)-startOffset))
		nextOffset := 0
		for position := startOffset; position < len(raw.Items); position++ {
			item, eligible := reconcile(raw.Items[position], raw.ID)
			if !eligible {
				continue
			}
			if len(items) == options.Limit {
				nextOffset = position
				break
			}
			items = append(items, item)
		}
		if len(items) == 0 && options.RecommendationCursor.isZero() {
			continue
		}
		section := FeedSection{ID: raw.ID, Title: raw.Title, Items: items, Semantic: raw.Semantic}
		if nextOffset > 0 {
			section.NextCursor = encodeRecommendationCursor(snapshot.SnapshotID, raw.ID, nextOffset, options)
		}
		sections = append(sections, section)
		startOffset = 0
	}
	if err := normalizeFeedCardMetadata(ctx, queryer, sections); err != nil {
		return nil, err
	}
	timing.mark("card_metadata")
	return sections, nil
}

// effectiveRecommendationFeedOptions applies the viewer's policy to a
// recommendation request. A kids profile never receives locked recommendations,
// whatever include_locked says, so the page a cursor continues and the binding
// that validates it both use these options rather than the raw request.
func effectiveRecommendationFeedOptions(
	ctx context.Context,
	queryer sqlQueryer,
	options feedOptions,
) (feedOptions, bool, error) {
	kids, err := viewerProfileIsKids(ctx, queryer, options.ProfileID)
	if err != nil {
		return options, false, err
	}
	if kids {
		options.IncludeLocked = false
	}
	return options, kids, nil
}

func materializedRecommendationFeedSections(
	snapshot MaterializedRecommendationSnapshot,
	contentType string,
) []materializedFeedSection {
	sections := make([]materializedFeedSection, 0, len(snapshot.Rows)+maximumSemanticShelfCount)
	for _, row := range snapshot.Rows {
		sections = append(sections, materializedFeedSection{
			ID: strings.ToLower(string(row.Kind)), Title: row.Title, Items: row.Items,
		})
	}

	type semanticGroup struct {
		descriptor SemanticShelfDescriptor
		items      []MaterializedRecommendationItem
		firstSeen  int
	}
	groups := make(map[string]*semanticGroup)
	nextGroupOrder := 0
	add := func(dimension, value, mediaType string, item MaterializedRecommendationItem) {
		value = normalizeSemanticShelfValue(dimension, value)
		mediaType = strings.ToUpper(strings.TrimSpace(mediaType))
		if value == "" || (mediaType != ContentMovie && mediaType != ContentSeries) ||
			(contentType != "" && mediaType != contentType) {
			return
		}
		key := mediaType + "\x00" + dimension + "\x00" + value
		group := groups[key]
		if group == nil {
			group = &semanticGroup{descriptor: SemanticShelfDescriptor{
				Dimension: dimension, Value: value, ContentType: mediaType,
			}, firstSeen: nextGroupOrder}
			nextGroupOrder++
			groups[key] = group
		}
		group.items = append(group.items, item)
	}
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			if item.Discovery == nil {
				continue
			}
			for _, genre := range item.Discovery.Genres {
				add(SemanticShelfGenre, genre, item.Discovery.MediaType, item)
			}
			add(SemanticShelfOriginalLanguage, item.Discovery.OriginalLanguage, item.Discovery.MediaType, item)
			add(SemanticShelfOriginCountry, item.Discovery.OriginCountry, item.Discovery.MediaType, item)
		}
	}
	ordered := make([]*semanticGroup, 0, len(groups))
	for _, group := range groups {
		if len(group.items) >= minimumSemanticShelfItems {
			ordered = append(ordered, group)
		}
	}
	sort.Slice(ordered, func(i, j int) bool {
		left, right := ordered[i], ordered[j]
		if semanticDimensionOrder(left.descriptor.Dimension) != semanticDimensionOrder(right.descriptor.Dimension) {
			return semanticDimensionOrder(left.descriptor.Dimension) < semanticDimensionOrder(right.descriptor.Dimension)
		}
		if left.descriptor.ContentType != right.descriptor.ContentType {
			return left.descriptor.ContentType < right.descriptor.ContentType
		}
		if len(left.items) != len(right.items) {
			return len(left.items) > len(right.items)
		}
		if left.firstSeen != right.firstSeen {
			return left.firstSeen < right.firstSeen
		}
		return left.descriptor.Value < right.descriptor.Value
	})
	// Quotas are per content type. This prevents a large movie taxonomy from
	// consuming every shelf slot before series groups are considered (or vice
	// versa) while keeping the overall maximum at 36.
	limits := map[string]int{
		SemanticShelfGenre: 8, SemanticShelfOriginalLanguage: 4, SemanticShelfOriginCountry: 6,
	}
	selected := ordered[:0]
	counts := make(map[string]int, len(limits))
	for _, group := range ordered {
		quotaKey := group.descriptor.Dimension + "\x00" + group.descriptor.ContentType
		if counts[quotaKey] >= limits[group.descriptor.Dimension] {
			continue
		}
		selected = append(selected, group)
		counts[quotaKey]++
	}
	ordered = selected
	if len(ordered) > maximumSemanticShelfCount {
		ordered = ordered[:maximumSemanticShelfCount]
	}
	for _, group := range ordered {
		descriptor := group.descriptor
		sections = append(sections, materializedFeedSection{
			ID:    stableIdentifier("semantic", descriptor.ContentType, descriptor.Dimension, descriptor.Value),
			Title: semanticShelfTitle(descriptor), Items: group.items, Semantic: &descriptor,
		})
	}
	return sections
}

func normalizeSemanticShelfValue(dimension, value string) string {
	value = strings.Join(strings.Fields(strings.TrimSpace(value)), " ")
	switch dimension {
	case SemanticShelfGenre:
		return normalizeFeatureScalar(value)
	case SemanticShelfOriginalLanguage:
		return normalizeCanonicalLanguage(value)
	case SemanticShelfOriginCountry:
		return normalizeDiscoveryOriginCountry(value)
	}
	return ""
}

func normalizeDiscoveryOriginCountry(value string) string {
	value = strings.ToUpper(strings.Join(strings.Fields(strings.TrimSpace(value)), " "))
	aliases := map[string]string{
		"ARGENTINA": "AR", "BRAZIL": "BR", "CANADA": "CA", "CHINA": "CN",
		"EGYPT": "EG", "FRANCE": "FR", "INDIA": "IN", "IRAN": "IR",
		"ITALY": "IT", "JAPAN": "JP", "MEXICO": "MX", "SOUTH KOREA": "KR",
		"SPAIN": "ES", "TURKEY": "TR", "UNITED ARAB EMIRATES": "AE",
		"UNITED KINGDOM": "GB", "UNITED STATES": "US",
	}
	if alias := aliases[value]; alias != "" {
		return alias
	}
	if len(value) == 2 && value[0] >= 'A' && value[0] <= 'Z' && value[1] >= 'A' && value[1] <= 'Z' {
		return value
	}
	return ""
}

func semanticDimensionOrder(value string) int {
	switch value {
	case SemanticShelfOriginalLanguage:
		return 0
	case SemanticShelfOriginCountry:
		return 1
	case SemanticShelfGenre:
		return 2
	default:
		return 3
	}
}

func semanticShelfTitle(descriptor SemanticShelfDescriptor) string {
	switch descriptor.Dimension {
	case SemanticShelfGenre:
		return displaySemanticWords(descriptor.Value)
	case SemanticShelfOriginalLanguage:
		base, err := language.ParseBase(descriptor.Value)
		if err == nil {
			name := display.English.Languages().Name(base)
			if name != "" {
				return name + " Picks"
			}
		}
		return strings.ToUpper(descriptor.Value) + " Picks"
	case SemanticShelfOriginCountry:
		region, err := language.ParseRegion(descriptor.Value)
		if err == nil {
			name := display.English.Regions().Name(region)
			if name != "" {
				return "From " + name
			}
		}
		return "From " + descriptor.Value
	default:
		return "Discover"
	}
}

func displaySemanticWords(value string) string {
	words := strings.Fields(value)
	for index, word := range words {
		runes := []rune(word)
		if len(runes) > 0 {
			runes[0] = unicode.ToUpper(runes[0])
		}
		words[index] = string(runes)
	}
	return strings.Join(words, " ")
}

func copyRecommendationDiscoveryMetadata(value *RecommendationDiscoveryMetadata) *RecommendationDiscoveryMetadata {
	if value == nil {
		return nil
	}
	copy := *value
	copy.Genres = append([]string{}, value.Genres...)
	copy.Attributions = append([]string{}, value.Attributions...)
	if value.AddedAt != nil {
		addedAt := *value.AddedAt
		copy.AddedAt = &addedAt
	}
	return &copy
}

// loadCurrentSnapshotOfferings reads every served offer's current identity
// tuple and health in one query. Health uses the same sources as the
// snapshot builder: the viewer's own playback outcomes when the profile keeps
// personal offer health, otherwise the shared offering outcomes, plus the
// stream probe.
func loadCurrentSnapshotOfferings(
	ctx context.Context,
	queryer sqlQueryer,
	profileID string,
	mediaIDs []string,
) (map[string]snapshotOfferingTuple, error) {
	result := make(map[string]snapshotOfferingTuple, len(mediaIDs))
	if len(mediaIDs) == 0 {
		return result, nil
	}
	scopedHealth, err := profileHasPersonalOfferHealth(ctx, queryer, profileID)
	if err != nil {
		return nil, err
	}
	query, arguments := currentSnapshotOfferingsQuery(profileID, mediaIDs, scopedHealth)
	rows, err := queryer.QueryContext(ctx, query, arguments...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var offerID string
		var tuple snapshotOfferingTuple
		var checkedAt, successAt, failureAt sql.NullInt64
		if err := rows.Scan(
			&offerID, &tuple.workID, &tuple.mediaID, &tuple.providerID,
			&tuple.health.ProbeStatus, &checkedAt, &tuple.health.ConsecutiveProbeFailures,
			&successAt, &failureAt, &tuple.health.ConsecutivePlaybackFailures,
		); err != nil {
			return nil, err
		}
		if !catalogProviderVisible(ctx, tuple.providerID) {
			continue
		}
		tuple.health.Active = true
		if checkedAt.Valid {
			tuple.health.ProbeCheckedAt = time.UnixMilli(checkedAt.Int64).UTC()
		}
		if successAt.Valid {
			tuple.health.LastPlaybackSuccessAt = time.UnixMilli(successAt.Int64).UTC()
		}
		if failureAt.Valid {
			tuple.health.LastPlaybackFailureAt = time.UnixMilli(failureAt.Int64).UTC()
		}
		result[offerID] = tuple
	}
	return result, rows.Err()
}

func currentSnapshotOfferingsQuery(profileID string, mediaIDs []string, scopedHealth bool) (string, []any) {
	healthColumns := "co.last_playback_success_at, co.last_playback_failure_at, co.consecutive_playback_failures"
	healthJoin := ""
	if scopedHealth {
		healthColumns = "ph.last_success_at, ph.last_failure_at, COALESCE(ph.consecutive_failures, 0)"
		healthJoin = "LEFT JOIN profile_offer_health ph ON ph.offer_id=co.offer_id AND ph.profile_id=?"
	}
	query, arguments := snapshotMediaIDQuery(`
		SELECT co.offer_id, co.work_id, co.media_id, co.provider_id,
			COALESCE(sc.status, 'unknown'), sc.checked_at, COALESCE(sc.consecutive_failures, 0),
			`+healthColumns+`
		FROM catalog_offerings co
		JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id
		JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
		JOIN recommendation_catalog_index_state index_state
			ON index_state.provider_id=co.provider_id
			AND index_state.media_id=co.media_id
			AND index_state.work_id=co.work_id
			AND index_state.offer_id=co.offer_id
			AND (
				index_state.state='INDEXED'
				OR (
					index_state.state='DIRTY'
					AND index_state.observed_source_hash=index_state.indexed_source_hash
				)
			)
		LEFT JOIN stream_checks sc ON sc.media_id=co.media_id
		`+healthJoin+`
		WHERE co.media_id IN (`, mediaIDs)
	if scopedHealth {
		arguments = append([]any{profileID}, arguments...)
	}
	return query, arguments
}

func loadCurrentSnapshotMedia(ctx context.Context, queryer sqlQueryer, mediaIDs []string) (map[string]Media, error) {
	result := make(map[string]Media, len(mediaIDs))
	if len(mediaIDs) == 0 {
		return result, nil
	}
	query, arguments := snapshotMediaIDQuery(`
		SELECT `+mediaSelectColumns+`
		FROM media m
		JOIN providers p ON p.id=m.provider_id AND m.generation=p.generation
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
		WHERE m.id IN (`, mediaIDs)
	rows, err := queryer.QueryContext(ctx, query, arguments...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		media, err := scanMedia(rows)
		if err != nil {
			return nil, err
		}
		if !catalogProviderVisible(ctx, media.ProviderID) {
			continue
		}
		result[media.ID] = media
	}
	return result, rows.Err()
}

func loadSnapshotMediaVisibility(
	ctx context.Context,
	queryer sqlQueryer,
	mediaIDs []string,
) (map[string]snapshotMediaVisibility, error) {
	result := make(map[string]snapshotMediaVisibility, len(mediaIDs))
	if len(mediaIDs) == 0 {
		return result, nil
	}
	query, arguments := snapshotMediaIDQuery(`
		SELECT m.id, m.hidden, m.locked, COALESCE(c.hidden, 0), COALESCE(c.locked, 0)
		FROM media m
		JOIN providers p ON p.id=m.provider_id AND m.generation=p.generation
		LEFT JOIN categories c
			ON c.provider_id=m.provider_id AND c.type=m.type
			AND c.remote_id=m.category_remote_id AND c.generation=p.generation
		WHERE m.id IN (`, mediaIDs)
	rows, err := queryer.QueryContext(ctx, query, arguments...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var mediaID string
		var mediaHidden, mediaLocked, categoryHidden, categoryLocked int
		if err := rows.Scan(&mediaID, &mediaHidden, &mediaLocked, &categoryHidden, &categoryLocked); err != nil {
			return nil, err
		}
		result[mediaID] = snapshotMediaVisibility{
			hidden: mediaHidden != 0 || categoryHidden != 0,
			locked: mediaLocked != 0 || categoryLocked != 0,
		}
	}
	return result, rows.Err()
}

func loadSuppressedRecommendationSubjects(
	ctx context.Context,
	queryer sqlQueryer,
	profileID string,
) (map[string]struct{}, error) {
	// Resolve only competing taste preferences in SQL; favorites and positive
	// rating rows never cross into the request-time Go serving path. The stored
	// snapshot remains unchanged while the latest explicit suppression applies.
	// Already Watched is independent of ratings but resolves to its canonical
	// work the same way, so marking one provider edition covers the others.
	// A preference recorded against an episode applies to its series.
	rows, err := queryer.QueryContext(ctx, `
		WITH preferences AS (
			SELECT subject_type, subject_id, canonical_work_id, offer_id, media_id,
				feedback_type AS preference, event_at, source_event_id
			FROM recommendation_feedback
			WHERE profile_id=? AND active=1
				AND feedback_type IN ('NOT_INTERESTED', 'MORE_LIKE_THIS', 'ALREADY_WATCHED')
			UNION ALL
			SELECT subject_type, subject_id, canonical_work_id, offer_id, media_id,
				rating AS preference, event_at, source_event_id
			FROM recommendation_ratings WHERE profile_id=?
		), resolved AS (
			SELECT p.*, COALESCE(NULLIF(p.canonical_work_id, ''), oo.work_id, om.work_id, os.work_id, '') AS work_id
			FROM preferences p
			LEFT JOIN catalog_offerings oo ON oo.offer_id=p.offer_id
			LEFT JOIN catalog_offerings om ON om.media_id=p.media_id
			LEFT JOIN episodes episode ON episode.id=p.media_id
			LEFT JOIN catalog_offerings os ON os.media_id=episode.series_id
		), latest AS (
			SELECT *, ROW_NUMBER() OVER (
				PARTITION BY CASE WHEN work_id<>'' THEN 'WORK:' || work_id ELSE subject_type || ':' || subject_id END
				ORDER BY event_at DESC, source_event_id DESC
			) AS preference_rank FROM resolved
			WHERE preference<>'ALREADY_WATCHED'
		), suppressed AS (
			SELECT subject_id, work_id, offer_id, media_id FROM latest
			WHERE preference_rank=1 AND preference IN ('NOT_INTERESTED', 'not_my_thing')
			UNION ALL
			SELECT subject_id, work_id, offer_id, media_id FROM resolved
			WHERE preference='ALREADY_WATCHED'
		)
		SELECT s.subject_id, s.media_id, s.work_id, s.offer_id,
			COALESCE(w.display_title, ''), COALESCE(w.media_type, ''), COALESCE(w.identity_year, 0)
		FROM suppressed s LEFT JOIN content_works w ON w.work_id=s.work_id
	`, profileID, profileID)
	if err != nil {
		return nil, err
	}
	return readRecommendationSubjects(ctx, queryer, rows)
}

// Reconcile against durable playback, not just the limited Continue Watching
// page. Completion removes that page's entry, but must not make it discoverable
// again. A started series belongs in Continue Watching even after its final
// cached episode; another provider edition is not a new recommendation. A
// completed episode counts for its series, as it does for the snapshot builder.
func loadEngagedRecommendationSubjects(ctx context.Context, queryer sqlQueryer, options feedOptions) (map[string]struct{}, error) {
	table, scope := "playback_progress", ""
	arguments := []any{}
	if options.AccountScope != nil {
		table, scope = "account_playback_progress", " AND pp.subject_id=? AND pp.profile_id=?"
		arguments = append(arguments, options.AccountScope.Subject, options.AccountScope.ProfileID)
	} else if options.ProfileID != "" && options.ProfileID != defaultProfileID {
		// Named profiles must never inherit household playback.
		scope = " AND 1=0"
	}
	arguments = append(arguments, options.ProfileID)
	// Read media only for a title without a content work. Each catalog publish rewrites
	// every media row, so joining it for every played title made the first home read
	// after a publish fetch hundreds of cold pages. COALESCE evaluates these lazily.
	rows, err := queryer.QueryContext(ctx, `
		SELECT '', played.media_id, COALESCE(co.work_id, ''), COALESCE(co.offer_id, ''),
			COALESCE(w.display_title, (SELECT m.name FROM media m WHERE m.id=played.media_id), ''),
			COALESCE(w.media_type, (SELECT m.type FROM media m WHERE m.id=played.media_id), ''),
			COALESCE(w.identity_year, (SELECT m.year FROM media m WHERE m.id=played.media_id), 0)
		FROM (
			SELECT DISTINCT CASE WHEN pp.media_type='EPISODE' AND pp.parent_series_id<>''
				THEN pp.parent_series_id ELSE pp.media_id END AS media_id
			FROM `+table+` pp
			WHERE pp.removed=0 AND (pp.completed=1 OR pp.position_ms>=30000)`+scope+`
		) played
		LEFT JOIN catalog_offerings co ON co.media_id=played.media_id
		LEFT JOIN content_works w ON w.work_id=co.work_id
		UNION
		SELECT '', COALESCE(episode.series_id, ie.media_id), w.work_id,
			COALESCE(oo.offer_id, om.offer_id, os.offer_id, ''),
			w.display_title, w.media_type, w.identity_year
		FROM interaction_events ie
		LEFT JOIN catalog_offerings oo ON oo.offer_id=ie.offer_id
		LEFT JOIN catalog_offerings om ON om.media_id=ie.media_id
		LEFT JOIN episodes episode ON episode.id=ie.media_id
		LEFT JOIN catalog_offerings os ON os.media_id=episode.series_id
		JOIN content_works w ON w.work_id=COALESCE(NULLIF(ie.canonical_work_id, ''), oo.work_id, om.work_id, os.work_id)
		WHERE ie.profile_id=? AND ie.event_type='completion'
	`, arguments...)
	if err != nil {
		return nil, err
	}
	return readRecommendationSubjects(ctx, queryer, rows)
}

// Keep direct subject ids as well as the title/year and TMDB signatures of
// played or explicitly suppressed works, so another copy is excluded too.
func readRecommendationSubjects(ctx context.Context, queryer sqlQueryer, rows *sql.Rows) (map[string]struct{}, error) {
	defer rows.Close()
	result := make(map[string]struct{})
	workTypes := make(map[string]string)
	for rows.Next() {
		var subjectID, mediaID, workID, offerID string
		var work RecommendationWorkFeatures
		if err := rows.Scan(&subjectID, &mediaID, &workID, &offerID, &work.Title, &work.MediaType, &work.Year); err != nil {
			return nil, err
		}
		for _, id := range []string{subjectID, mediaID, workID, offerID} {
			if id != "" {
				result[id] = struct{}{}
			}
		}
		if signature := recommendationEditionSignature(work); signature != "" {
			result["edition:"+signature] = struct{}{}
		}
		if workID != "" {
			workTypes[workID] = work.MediaType
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return result, addRecommendationExternalSignatures(ctx, queryer, result, workTypes)
}

func addRecommendationExternalSignatures(ctx context.Context, queryer sqlQueryer, subjects map[string]struct{}, workTypes map[string]string) error {
	ids, err := loadRecommendationTMDBIDs(ctx, queryer, slices.Collect(maps.Keys(workTypes)))
	if err != nil {
		return err
	}
	for workID, id := range ids {
		if signature := recommendationExternalEditionSignature(RecommendationWorkFeatures{MediaType: workTypes[workID], TMDBID: id}); signature != "" {
			subjects["edition:"+signature] = struct{}{}
		}
	}
	return nil
}

func excludedRecommendationEdition(subjects map[string]struct{}, work RecommendationWorkFeatures) bool {
	for _, signature := range []string{recommendationEditionSignature(work), recommendationExternalEditionSignature(work)} {
		if signature == "" {
			continue
		}
		if _, found := subjects["edition:"+signature]; found {
			return true
		}
	}
	return false
}

// loadSnapshotWorkTMDBIDs returns the TMDB id of every work in the snapshot
// that has one, for matching played copies of the same title.
func loadSnapshotWorkTMDBIDs(
	ctx context.Context,
	queryer sqlQueryer,
	snapshot MaterializedRecommendationSnapshot,
) (map[string]string, error) {
	workIDs := make([]string, 0, maximumSnapshotItems)
	seen := make(map[string]struct{}, maximumSnapshotItems)
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			if _, duplicate := seen[item.CanonicalWorkID]; duplicate || item.CanonicalWorkID == "" {
				continue
			}
			seen[item.CanonicalWorkID] = struct{}{}
			workIDs = append(workIDs, item.CanonicalWorkID)
		}
	}
	return loadRecommendationTMDBIDs(ctx, queryer, workIDs)
}

func loadCanonicalWorkIDsForMedia(
	ctx context.Context,
	queryer sqlQueryer,
	mediaIDs []string,
) (map[string]struct{}, error) {
	result := make(map[string]struct{})
	if len(mediaIDs) == 0 {
		return result, nil
	}
	query, arguments := snapshotMediaIDQuery(`
		SELECT work_id FROM catalog_offerings WHERE media_id IN (`, mediaIDs)
	rows, err := queryer.QueryContext(ctx, query, arguments...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var workID string
		if err := rows.Scan(&workID); err != nil {
			return nil, err
		}
		result[workID] = struct{}{}
	}
	return result, rows.Err()
}

func snapshotMediaIDQuery(prefix string, mediaIDs []string) (string, []any) {
	arguments := make([]any, len(mediaIDs))
	for index, mediaID := range mediaIDs {
		arguments[index] = mediaID
	}
	return prefix + strings.TrimSuffix(strings.Repeat("?,", len(mediaIDs)), ",") + `)`, arguments
}

func recommendationItemSuppressed(item MaterializedRecommendationItem, suppressed map[string]struct{}) bool {
	for _, value := range []string{item.CanonicalWorkID, item.OfferID, item.MediaID} {
		if _, found := suppressed[value]; found {
			return true
		}
	}
	return false
}

func recommendationReasonText(code RecommendationReasonCode) string {
	switch code {
	case ReasonBecauseYouWatched:
		return "Inspired by your viewing history"
	case ReasonBecauseGenre:
		return "Based on genres you watch"
	case ReasonSharedCast:
		return "With cast you have enjoyed"
	case ReasonTopInGenre:
		return "Top pick in a genre you watch"
	case ReasonNewForYou:
		return "A recent release to discover"
	case ReasonHiddenGem:
		return "Highly rated and less familiar"
	case ReasonExplore:
		return "A different pick to explore"
	case ReasonDiversePopular:
		return "Popular picks across your catalog"
	default:
		return "Recommended from your catalog"
	}
}

func copyStringMap(values map[string]string) map[string]string {
	if len(values) == 0 {
		return map[string]string{}
	}
	result := make(map[string]string, len(values))
	for key, value := range values {
		result[key] = value
	}
	return result
}
