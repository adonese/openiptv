package webapp

import (
	"bytes"
	"crypto/sha256"
	"embed"
	"fmt"
	"html"
	"html/template"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"

	"openiptv/server/iptv-catalog/internal/titlesearch"
)

//go:embed templates/*.html templates/components/*.html templates/pages/*.html static/*
var assets embed.FS

type Renderer struct {
	pages     map[string]*template.Template
	assetURLs map[string]string
}

var renderBufferPool = sync.Pool{New: func() any { return new(bytes.Buffer) }}

func NewRenderer() (*Renderer, error) {
	entries, err := fs.ReadDir(assets, "templates/pages")
	if err != nil {
		return nil, err
	}
	assetURLs := make(map[string]string)
	staticEntries, err := fs.ReadDir(assets, "static")
	if err != nil {
		return nil, err
	}
	for _, entry := range staticEntries {
		if entry.IsDir() {
			continue
		}
		body, err := fs.ReadFile(assets, "static/"+entry.Name())
		if err != nil {
			return nil, fmt.Errorf("fingerprint static asset %s: %w", entry.Name(), err)
		}
		digest := sha256.Sum256(body)
		assetURLs[entry.Name()] = fmt.Sprintf("/static/%s?v=%x", url.PathEscape(entry.Name()), digest[:6])
	}
	assetURL := func(name string) string { return assetURLs[name] }
	functions := template.FuncMap{
		"duration": humanDuration, "join": strings.Join,
		"lower": func(value any) string { return strings.ToLower(fmt.Sprint(value)) }, "asset": assetURL,
		"playerSegments": playerSegments,
		"stateView": func(icon, title, body, href, action string, secondary ...string) StateView {
			view := StateView{Icon: icon, Title: title, Body: body, Href: href, Action: action}
			if len(secondary) == 2 {
				view.SecondHref, view.SecondAction = secondary[0], secondary[1]
			}
			return view
		},
		"kindLabel":      kindLabel,
		"categoryGroups": categoryGroups,
	}
	pages := make(map[string]*template.Template, len(entries))
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".html") {
			continue
		}
		name := strings.TrimSuffix(entry.Name(), ".html")
		parsed, err := template.New(name).Funcs(functions).ParseFS(
			assets, "templates/base.html", "templates/components/*.html", "templates/pages/"+entry.Name(),
		)
		if err != nil {
			return nil, fmt.Errorf("parse %s: %w", name, err)
		}
		pages[name] = parsed
	}
	return &Renderer{pages: pages, assetURLs: assetURLs}, nil
}

func (r *Renderer) Asset(name string) string { return r.assetURLs[name] }

func (r *Renderer) Render(w http.ResponseWriter, request *http.Request, page string, data PageData) error {
	started := time.Now()
	view := r.pages[page]
	if view == nil {
		err := fmt.Errorf("unknown page %q", page)
		observeRender(request.Context(), started, err)
		return err
	}
	buffer := renderBufferPool.Get().(*bytes.Buffer)
	buffer.Reset()
	defer renderBufferPool.Put(buffer)
	templateName := "base"
	data.SamsungTV = isSamsungTV(request.UserAgent())
	if strings.EqualFold(request.Header.Get("HX-Request"), "true") {
		templateName = "content"
		// The type picker is the only filter that changes the available
		// categories. Avoid re-sending hundreds of options on every keystroke.
		if page == "browse" && request.Header.Get("HX-Target") == "browse-results-shell" &&
			request.Header.Get("X-OpenIPTV-Results-Only") == "true" {
			templateName = "browse-results"
		}
		if page == "browse" {
			w.Header().Add("Vary", "HX-Target, X-OpenIPTV-Results-Only")
		}
		_, _ = buffer.WriteString("<title>" + html.EscapeString(data.Title) + " · OpenIPTV</title>")
	}
	if err := view.ExecuteTemplate(buffer, templateName, data); err != nil {
		observeRender(request.Context(), started, err)
		return err
	}
	observeRender(request.Context(), started, nil)
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Add("Vary", "HX-Request")
	w.Header().Set("Content-Length", strconv.Itoa(buffer.Len()))
	if data.Status != 0 {
		w.WriteHeader(data.Status)
	}
	_, err := buffer.WriteTo(w)
	return err
}

func StaticHandler() (http.Handler, error) {
	root, err := fs.Sub(assets, "static")
	if err != nil {
		return nil, err
	}
	return http.FileServerFS(root), nil
}

// Reuse the page after viewer and category filtering. Completion needs no
// additional fetch per keystroke, including for signed-out catalog previews.
func browseSuggestions(active, input string, values url.Values, cards []Card) []NavItem {
	key := func(s string) string { return strings.ReplaceAll(titlesearch.Normalize(s), " ", "") }
	if len([]rune(key(input))) < 2 {
		return nil
	}
	needle := titlesearch.New(input)
	seen := map[string]bool{key(input): true}
	type match struct {
		title string
		score int
	}
	var matches []match
	for _, card := range cards {
		if card.Locked || len([]rune(card.Title)) > 160 {
			continue
		}
		k := key(card.Title)
		if k == "" || seen[k] {
			continue
		}
		seen[k] = true
		if score := needle.Score(card.Title); score > 0 {
			matches = append(matches, match{card.Title, score})
		}
	}
	sort.SliceStable(matches, func(i, j int) bool { return matches[i].score > matches[j].score })
	query := cloneValues(values)
	var links []NavItem
	for _, m := range matches[:min(len(matches), 4)] {
		query.Set("q", m.title)
		links = append(links, NavItem{Label: m.title, Href: "/" + active + "?" + query.Encode()})
	}
	return links
}

func mediaCard(media Media, favorite bool, progress *PlaybackState, image, csrf string) Card {
	// A card carries one short line in the TV's order (year · genre), or how much is left.
	subtitle := cardMeta(media)
	if media.Type == ContentLive && media.ChannelNumber != nil {
		subtitle = fmt.Sprintf("Channel %d", *media.ChannelNumber)
	}
	if progress != nil && progress.DurationMS > progress.PositionMS && progress.PositionMS > 0 && media.Type != ContentLive {
		left := progress.DurationMS - progress.PositionMS
		subtitle = metaDuration(&left) + " left"
	}
	percent := 0
	if progress != nil && progress.DurationMS > 0 {
		percent = int(progress.PositionMS * 100 / progress.DurationMS)
		if percent > 100 {
			percent = 100
		}
	}
	href := "/media/" + url.PathEscape(media.ID)
	detailsHref := ""
	if media.Type == ContentLive {
		href = "/watch/" + url.PathEscape(media.ID)
		detailsHref = "/media/" + url.PathEscape(media.ID)
	} else if media.Type == ContentEpisode {
		href = "/watch/" + url.PathEscape(media.ID)
	}
	card := Card{
		ID: media.ID, Title: media.Title(), Monogram: titleMonogram(media.Title()), Subtitle: subtitle, Kind: media.Type,
		PreviewMetadata: previewMetadata(media, subtitle), PreviewPlot: previewPlot(media.Plot),
		Href: href, DetailsHref: detailsHref, Image: image,
		Tone: stableTone(media.ID), Progress: percent, Favorite: favorite,
		Locked: media.Locked, VIP: media.IsVIP, Health: media.Health.Status,
		CSRF: csrf,
	}
	if csrf != "" && (media.Type == ContentLive || media.Type == ContentMovie || media.Type == ContentSeries) {
		card.FavoriteURL = "/actions/favorite/" + url.PathEscape(media.ID)
	}
	if csrf != "" && media.Type == ContentLive {
		card.HideURL = "/actions/hide/" + url.PathEscape(media.ID)
	}
	return card
}

func mediaYear(media Media) *int {
	if media.Year != nil && *media.Year > 0 {
		return media.Year
	}
	if media.Presentation.Year != nil && *media.Presentation.Year > 0 {
		return media.Presentation.Year
	}
	return nil
}

func cardMeta(media Media) string {
	parts := make([]string, 0, 2)
	if year := mediaYear(media); year != nil {
		parts = append(parts, strconv.Itoa(*year))
	}
	if genre := metaGenres(media.Genre, 1); genre != "" {
		parts = append(parts, genre)
	}
	return strings.Join(parts, " · ")
}

// Use the same bounded media page; moving selection never fetches details or playback.
// The preview line reads like the TV's: Movie · 2019 · 1 h 42 min · Drama, Crime.
func previewMetadata(media Media, subtitle string) string {
	parts := []string{kindLabel(media.Type)}
	switch media.Type {
	case ContentLive, ContentEpisode:
		if subtitle != "" {
			parts = append(parts, subtitle)
		}
	default:
		if year := mediaYear(media); year != nil {
			parts = append(parts, strconv.Itoa(*year))
		}
	}
	if duration := metaDuration(media.DurationMS); duration != "" && media.Type != ContentLive {
		parts = append(parts, duration)
	}
	if genres := metaGenres(media.Genre, 2); genres != "" && media.Type != ContentEpisode {
		parts = append(parts, genres)
	}
	return strings.Join(parts, " · ")
}

func previewPlot(plot string) string {
	text := []rune(strings.Join(strings.Fields(plot), " "))
	if len(text) > 320 {
		return string(text[:319]) + "…"
	}
	return string(text)
}

func feedCard(item FeedItem, favorite bool, image func(Media) string, csrf string) (Card, bool) {
	if item.Media != nil {
		if !item.Media.Active || item.Media.Hidden || item.Media.Locked {
			return Card{}, false
		}
		card := mediaCard(*item.Media, favorite, item.Progress, image(*item.Media), csrf)
		card.Reason = item.Reason
		return card, true
	}
	if item.Episode != nil {
		if item.ParentSeries == nil || !item.ParentSeries.Active || item.ParentSeries.Hidden || item.ParentSeries.Locked {
			return Card{}, false
		}
		episode := item.Episode
		media := Media{
			ID: episode.ID, Type: ContentEpisode, Name: episode.Name,
			LogoURL: episode.ImageURL, StreamURL: episode.StreamURL, Headers: episode.Headers,
			Plot: episode.Plot, DurationMS: episode.DurationMS,
		}
		card := mediaCard(media, favorite, item.Progress, image(media), csrf)
		card.Subtitle = fmt.Sprintf("%s · S%02d E%02d", episode.SeriesName, episode.SeasonNumber, episode.EpisodeNumber)
		card.PreviewMetadata = previewMetadata(media, card.Subtitle)
		card.Href += "?series=" + url.QueryEscape(episode.SeriesID)
		seriesID := episode.SeriesID
		if seriesID == "" {
			seriesID = item.ParentSeries.ID
		}
		if seriesID != "" {
			card.DetailsHref = "/media/" + url.PathEscape(seriesID)
		}
		if card.FavoriteURL != "" {
			card.FavoriteURL += "?series=" + url.QueryEscape(episode.SeriesID)
		}
		card.Reason = item.Reason
		return card, true
	}
	return Card{}, false
}

func homeRails(home HomeResponse, favorites, hidden map[string]bool, allowLive bool, image func(Media) string, csrf string) []Rail {
	rails := make([]Rail, 0, min(len(home.Sections), 6))
	for _, section := range home.Sections {
		if len(rails) == 6 {
			break
		}
		cards := make([]Card, 0, min(len(section.Items), 10))
		for _, item := range section.Items {
			if len(cards) == 10 {
				break
			}
			card, ok := feedCard(item, favorites[item.MediaID], image, csrf)
			if ok && !card.Locked && !hidden[card.ID] && (allowLive || card.Kind != ContentLive) {
				if item.DeliveryID != "" && item.ID != "" {
					card.Activity = &feedActivity{MediaID: card.ID, ItemID: item.ID, DeliveryID: item.DeliveryID,
						CanonicalWorkID: item.CanonicalWorkID, OfferID: item.OfferID, SnapshotID: item.SnapshotID,
						SectionID: section.ID, ModelVersion: item.AlgorithmVersion, RowIndex: item.RowIndex, Rank: item.Rank}
					if card.Kind == ContentMovie || card.Kind == ContentSeries {
						card.Activity.Open = "details_open"
					}
				}
				cards = append(cards, card)
			}
		}
		if len(cards) > 0 {
			href := ""
			switch strings.ToLower(section.ID) {
			case "live":
				href = "/live"
			case "movie", "movies":
				href = "/movies"
			case "series":
				href = "/series"
			case "favorites":
				href = "/favorites"
			}
			rails = append(rails, Rail{ID: section.ID, Title: section.Title, Href: href, Cards: cards, NextCursor: section.NextCursor})
		}
	}
	return rails
}

func mediaCards(items []Media, favorites map[string]bool, image func(Media) string, csrf string) []Card {
	cards := make([]Card, 0, len(items))
	for _, media := range items {
		if media.Hidden || media.Locked || !media.Active {
			continue
		}
		cards = append(cards, mediaCard(media, favorites[media.ID], nil, image(media), csrf))
	}
	return cards
}

const eagerBrowseArtworkCount = 6

// prioritizeBrowseArtwork eagerly discovers only the first desktop row. Home
// rails and all later browse artwork stay lazy so initial navigation does not
// compete with images that are outside the viewport.
func prioritizeBrowseArtwork(cards []Card) {
	for index := range cards[:min(len(cards), eagerBrowseArtworkCount)] {
		cards[index].ImageEager = true
	}
}

const episodePageSize = 40

func playbackPercent(progress *PlaybackState) int {
	if progress == nil || progress.Removed {
		return 0
	}
	if progress.Completed {
		return 100
	}
	if progress.DurationMS <= 0 || progress.PositionMS <= 0 {
		return 0
	}
	percent := int(progress.PositionMS * 100 / progress.DurationMS)
	if percent > 100 {
		return 100
	}
	return percent
}

func episodeWatchHref(seriesID, episodeID string, season int, includeSeason bool, page int) string {
	href := "/watch/" + url.PathEscape(episodeID) + "?series=" + url.QueryEscape(seriesID)
	if includeSeason && season >= 0 {
		href += "&season=" + strconv.Itoa(season)
	}
	if page > 1 {
		href += "&episode_page=" + strconv.Itoa(page)
	}
	return href
}

func episodeNavLabel(episode Episode) string {
	code := ""
	if episode.SeasonNumber > 0 || episode.EpisodeNumber > 0 {
		code = fmt.Sprintf("S%d E%d", episode.SeasonNumber, episode.EpisodeNumber)
	}
	name := strings.TrimSpace(episode.Name)
	if code == "" {
		return name
	}
	if name == "" {
		return code
	}
	return code + " · " + name
}

func sortEpisodes(items []Episode) []Episode {
	sorted := append([]Episode(nil), items...)
	sort.SliceStable(sorted, func(i, j int) bool {
		if sorted[i].SeasonNumber == sorted[j].SeasonNumber {
			return sorted[i].EpisodeNumber < sorted[j].EpisodeNumber
		}
		return sorted[i].SeasonNumber < sorted[j].SeasonNumber
	})
	return sorted
}

func episodeNeighbors(items []Episode, currentID string, providerID int64, checkProvider bool) (*Episode, int, *Episode, int) {
	filtered := make([]Episode, 0, len(items))
	for _, episode := range items {
		if checkProvider && episode.ProviderID != providerID {
			continue
		}
		filtered = append(filtered, episode)
	}
	sorted := sortEpisodes(filtered)
	index := -1
	for i, episode := range sorted {
		if episode.ID == currentID {
			index = i
			break
		}
	}
	if index < 0 {
		return nil, 0, nil, 0
	}
	pageOf := func(pos int) int {
		season := sorted[pos].SeasonNumber
		offset := 0
		for i := 0; i < pos; i++ {
			if sorted[i].SeasonNumber == season {
				offset++
			}
		}
		return offset/episodePageSize + 1
	}
	var prev, next *Episode
	var prevPage, nextPage int
	if index > 0 {
		copyPrev := sorted[index-1]
		prev, prevPage = &copyPrev, pageOf(index-1)
	}
	if index+1 < len(sorted) {
		copyNext := sorted[index+1]
		next, nextPage = &copyNext, pageOf(index+1)
	}
	return prev, prevPage, next, nextPage
}

func episodeViews(items []Episode, image func(Media) string) []EpisodeView {
	return episodeViewsWithContext(items, 0, false, 1, nil, image)
}

func episodeViewsWithContext(items []Episode, season int, includeSeason bool, page int, progress map[string]PlaybackState, image func(Media) string) []EpisodeView {
	sorted := sortEpisodes(items)
	views := make([]EpisodeView, 0, len(sorted))
	for _, episode := range sorted {
		var percent int
		if state, ok := progress[episode.ID]; ok {
			percent = playbackPercent(&state)
		}
		views = append(views, EpisodeView{
			ID: episode.ID, Title: episode.Name,
			Number: episode.EpisodeNumber, Meta: episodeMeta(episode),
			Plot: episode.Plot, Image: image(Media{ID: episode.ID, LogoURL: episode.ImageURL, StreamURL: episode.StreamURL, Headers: episode.Headers}),
			Href:     episodeWatchHref(episode.SeriesID, episode.ID, season, includeSeason, page),
			Progress: percent,
		})
	}
	return views
}

func episodePageViews(items []Episode, seriesID, rawSeason, rawPage string, image func(Media) string) ([]EpisodeView, []int, int, string, string) {
	views, seasons, selected, _, previous, next := episodePageViewsWithProgress(items, seriesID, rawSeason, rawPage, nil, image)
	return views, seasons, selected, previous, next
}

func episodePageViewsWithProgress(items []Episode, seriesID, rawSeason, rawPage string, progress map[string]PlaybackState, image func(Media) string) ([]EpisodeView, []int, int, int, string, string) {
	seasonSet := make(map[int]struct{})
	for _, episode := range items {
		seasonSet[episode.SeasonNumber] = struct{}{}
	}
	seasons := make([]int, 0, len(seasonSet))
	for season := range seasonSet {
		seasons = append(seasons, season)
	}
	sort.Ints(seasons)
	if len(seasons) == 0 {
		return nil, nil, 0, 0, "", ""
	}
	selected, err := strconv.Atoi(rawSeason)
	if err != nil {
		selected = seasons[0]
	}
	if _, ok := seasonSet[selected]; !ok {
		selected = seasons[0]
	}
	seasonEpisodes := make([]Episode, 0, len(items))
	for _, episode := range items {
		if episode.SeasonNumber == selected {
			seasonEpisodes = append(seasonEpisodes, episode)
		}
	}
	sort.SliceStable(seasonEpisodes, func(left, right int) bool {
		return seasonEpisodes[left].EpisodeNumber < seasonEpisodes[right].EpisodeNumber
	})
	page, err := strconv.Atoi(rawPage)
	maximumPage := (len(seasonEpisodes) + episodePageSize - 1) / episodePageSize
	if err != nil || page < 1 || page > maximumPage {
		page = 1
	}
	start := (page - 1) * episodePageSize
	end := min(start+episodePageSize, len(seasonEpisodes))
	pageURL := func(wanted int) string {
		return "/media/" + url.PathEscape(seriesID) + "?season=" + strconv.Itoa(selected) + "&episode_page=" + strconv.Itoa(wanted) + "#episodes"
	}
	previous, next := "", ""
	if page > 1 {
		previous = pageURL(page - 1)
	}
	if end < len(seasonEpisodes) {
		next = pageURL(page + 1)
	}
	return episodeViewsWithContext(seasonEpisodes[start:end], selected, true, page, progress, image), seasons, selected, page, previous, next
}

const ungroupedCategoryFoldThreshold = 40

func categoryGroups(categories []Category, active string, contentType ContentType) []CategoryGroup {
	if len(categories) == 0 {
		return nil
	}
	if active == "search" && contentType == "" {
		order := []struct {
			kind  ContentType
			label string
		}{
			{ContentLive, "Live TV"},
			{ContentMovie, "Movies"},
			{ContentSeries, "Series"},
		}
		buckets := make(map[ContentType][]Category, 3)
		var other []Category
		for _, category := range categories {
			switch category.Type {
			case ContentLive, ContentMovie, ContentSeries:
				buckets[category.Type] = append(buckets[category.Type], category)
			default:
				other = append(other, category)
			}
		}
		if len(buckets) == 0 {
			return groupCategoriesByLabelOrAlpha(categories)
		}
		groups := make([]CategoryGroup, 0, len(buckets)+1)
		for _, entry := range order {
			if items := buckets[entry.kind]; len(items) > 0 {
				groups = append(groups, CategoryGroup{Label: entry.label, Categories: items})
			}
		}
		if len(other) > 0 {
			groups = append(groups, CategoryGroup{Label: "Other", Categories: other})
		}
		return groups
	}
	return groupCategoriesByLabelOrAlpha(categories)
}

func categoryGroupLabel(category Category) string {
	if name := strings.TrimSpace(category.GroupName); name != "" {
		return name
	}
	if prefix := strings.TrimSpace(category.Prefix); prefix != "" {
		return prefix
	}
	return ""
}

func groupCategoriesByLabelOrAlpha(categories []Category) []CategoryGroup {
	byKey := make(map[string]int)
	var named []CategoryGroup
	var other []Category
	for _, category := range categories {
		label := categoryGroupLabel(category)
		if label == "" {
			other = append(other, category)
			continue
		}
		key := strings.ToLower(label)
		index, exists := byKey[key]
		if !exists {
			index = len(named)
			byKey[key] = index
			named = append(named, CategoryGroup{Label: label})
		}
		named[index].Categories = append(named[index].Categories, category)
	}
	if len(named) == 0 {
		if len(categories) < ungroupedCategoryFoldThreshold {
			return []CategoryGroup{{Categories: categories}}
		}
		return groupCategoriesAlphabetically(categories)
	}
	sort.SliceStable(named, func(i, j int) bool {
		left, right := strings.ToLower(named[i].Label), strings.ToLower(named[j].Label)
		if left == right {
			return named[i].Label < named[j].Label
		}
		return left < right
	})
	if len(other) > 0 {
		named = append(named, CategoryGroup{Label: "Other", Categories: other})
	}
	return named
}

func groupCategoriesAlphabetically(categories []Category) []CategoryGroup {
	byLabel := make(map[string]int)
	var groups []CategoryGroup
	var symbols []Category
	for _, category := range categories {
		label := ""
		for _, r := range strings.TrimSpace(category.Label()) {
			if unicode.IsLetter(r) {
				label = string(unicode.ToUpper(r))
			}
			break
		}
		if label == "" {
			symbols = append(symbols, category)
			continue
		}
		index, exists := byLabel[label]
		if !exists {
			index = len(groups)
			byLabel[label] = index
			groups = append(groups, CategoryGroup{Label: label})
		}
		groups[index].Categories = append(groups[index].Categories, category)
	}
	sort.SliceStable(groups, func(i, j int) bool { return groups[i].Label < groups[j].Label })
	if len(symbols) > 0 {
		groups = append(groups, CategoryGroup{Label: "#", Categories: symbols})
	}
	return groups
}

func programViews(items []Program, location *time.Location) []ProgramView {
	views := make([]ProgramView, 0, len(items))
	for _, program := range items {
		label := "Time unavailable"
		if program.StartAt != nil && program.EndAt != nil {
			label = program.StartAt.In(location).Format("15:04") + "–" + program.EndAt.In(location).Format("15:04")
		}
		state := "upcoming"
		if program.NowPlaying {
			state = "now"
		} else if program.EndAt != nil && program.EndAt.Before(time.Now()) {
			state = "past"
		}
		views = append(views, ProgramView{Title: program.Title, Time: label, Description: program.Description, State: state})
	}
	return views
}

func providerViews(items []Provider) []ProviderView {
	views := make([]ProviderView, 0, len(items))
	for _, provider := range items {
		views = append(views, ProviderView{
			ID: provider.ID, DisplayName: provider.DisplayName, Kind: provider.Kind,
			Endpoint: safeEndpointLabel(provider.Secret.Endpoint), Revision: provider.Revision,
			Updated: provider.UpdatedAt.Format("2 Jan 2006"),
		})
	}
	return views
}

// providerKindLabel names a provider type as the Add form does, never as a raw enum.
func providerKindLabel(kind string) string {
	switch kind {
	case "xtream":
		return "Xtream"
	case "m3u":
		return "M3U playlist"
	case "jellyfin":
		return "Jellyfin"
	case "emby":
		return "Emby"
	case "stalker":
		return "Stalker portal"
	case "catalog_server":
		return "Catalog server"
	case "generic", "":
		return "Provider"
	}
	return "Provider"
}

func safeEndpointLabel(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Host == "" || (parsed.Scheme != "http" && parsed.Scheme != "https") {
		return "Configured endpoint"
	}
	return parsed.Scheme + "://" + parsed.Host
}

func titleMonogram(title string) string {
	var words []string
	var firstWord string
	fields := strings.Fields(title)
	for _, word := range fields {
		if len(fields) > 1 && (strings.EqualFold(word, "a") || strings.EqualFold(word, "an") || strings.EqualFold(word, "the")) {
			continue
		}
		for _, character := range word {
			if unicode.IsLetter(character) || unicode.IsDigit(character) {
				if len(words) == 0 {
					firstWord = word
				}
				words = append(words, string(unicode.ToUpper(character)))
				break
			}
		}
		if len(words) == 2 {
			break
		}
	}
	if len(words) == 0 {
		return "•"
	}
	if len(words) == 1 {
		firstSeen := false
		for _, character := range firstWord {
			if unicode.IsLetter(character) || unicode.IsDigit(character) {
				if firstSeen {
					return words[0] + string(unicode.ToUpper(character))
				}
				firstSeen = true
			}
		}
	}
	return strings.Join(words, "")
}

func stableTone(value string) int {
	result := 0
	for _, character := range value {
		result = (result*31 + int(character)) % 6
	}
	return result
}

// episodeMeta reads "Episode 3 · 45 min"; the number is left out when the title already says it.
func episodeMeta(episode Episode) string {
	parts := make([]string, 0, 2)
	if number := fmt.Sprintf("Episode %d", episode.EpisodeNumber); episode.EpisodeNumber > 0 && !strings.EqualFold(strings.TrimSpace(episode.Name), number) {
		parts = append(parts, number)
	}
	if duration := metaDuration(episode.DurationMS); duration != "" {
		parts = append(parts, duration)
	}
	return strings.Join(parts, " · ")
}

// kindLabel names a content type the way the TV does.
func kindLabel(kind ContentType) string {
	switch kind {
	case ContentLive:
		return "Live TV"
	case ContentMovie:
		return "Movie"
	case ContentSeries:
		return "Series"
	case ContentEpisode:
		return "Episode"
	}
	return ""
}

// metaDuration matches the TV's format.duration: "45 min", "1 h", "1 h 23 min".
func metaDuration(value *int64) string {
	if value == nil || *value <= 0 {
		return ""
	}
	total := max(1, int((time.Duration(*value)*time.Millisecond+30*time.Second)/time.Minute))
	if total < 60 {
		return fmt.Sprintf("%d min", total)
	}
	if total%60 == 0 {
		return fmt.Sprintf("%d h", total/60)
	}
	return fmt.Sprintf("%d h %d min", total/60, total%60)
}

// metaGenres matches the TV's format.genres: at most max distinct genres from free text.
func metaGenres(text string, maximum int) string {
	seen := make(map[string]bool)
	var out []string
	for _, part := range strings.FieldsFunc(text, func(r rune) bool { return r == ',' || r == '/' || r == '|' || r == ';' }) {
		name := strings.TrimSpace(part)
		key := strings.ToLower(name)
		if name == "" || seen[key] {
			continue
		}
		seen[key] = true
		out = append(out, name)
		if len(out) >= maximum {
			break
		}
	}
	return strings.Join(out, ", ")
}

func humanDuration(value *int64) string {
	if value == nil || *value <= 0 {
		return ""
	}
	duration := time.Duration(*value) * time.Millisecond
	if duration >= time.Hour {
		return fmt.Sprintf("%dh %02dm", int(duration.Hours()), int(duration.Minutes())%60)
	}
	return fmt.Sprintf("%dm", int(duration.Minutes()))
}

func executeTo(writer io.Writer, view *template.Template, name string, data any) error {
	return view.ExecuteTemplate(writer, name, data)
}
