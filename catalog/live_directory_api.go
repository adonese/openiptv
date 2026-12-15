package main

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"log"
	"maps"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"
)

const (
	liveUHDCountKey            = "@uhd"
	liveDirectoryDefaultLimit  = 60
	liveDirectoryMaximumLimit  = 200
	liveDirectoryMaximumLookup = 100
	// A listing names a channel by its best copies; one channel's detail
	// lists the rest.
	liveDirectoryListedStreams = 6
)

type LiveDirectoryRegion struct {
	ID          string         `json:"id"`
	Name        string         `json:"name"`
	Flag        string         `json:"flag,omitempty"`
	UHDChannels int            `json:"uhd_channels,omitempty"`
	Channels    int            `json:"channels"`
	Genres      map[string]int `json:"genres"`
}

type LiveDirectoryResponse struct {
	SportsCollections []liveDirectoryGenre  `json:"sports_collections,omitempty"`
	AllRegions        bool                  `json:"all_regions"`
	Version           string                `json:"version"`
	Regions           []LiveDirectoryRegion `json:"regions"`
	Genres            []liveDirectoryGenre  `json:"genres"`
}

type LiveChannel struct {
	SlotStartAt    *time.Time `json:"slot_start_at,omitempty"`
	ID             string     `json:"id"`
	Name           string     `json:"name"`
	Region         string     `json:"region"`
	Genre          string     `json:"genre"`
	Kind           string     `json:"kind"`
	Shopping       bool       `json:"shopping,omitempty"`
	Timeshift      bool       `json:"timeshift"`
	LogoURL        string     `json:"logo_url,omitempty"`
	GuideMediaID   string     `json:"guide_media_id,omitempty"`
	MatchedMediaID string     `json:"matched_media_id,omitempty"`
	StreamCount    int        `json:"stream_count"`
	Streams        []Media    `json:"streams"`
	Now            *Program   `json:"now"`
	Next           *Program   `json:"next"`
}

type LiveChannelsResponse struct {
	Version    string        `json:"version"`
	Total      int           `json:"total"`
	NextCursor *string       `json:"next_cursor"`
	Items      []LiveChannel `json:"items"`
}

// currentLiveDirectory answers 503 until the first directory is built.
func (s *Service) currentLiveDirectory(w http.ResponseWriter) *liveDirectory {
	directory := s.liveDirectory.Load()
	if directory == nil {
		w.Header().Set("Retry-After", "30")
		writeErrorCode(w, http.StatusServiceUnavailable, "live_directory_unavailable",
			"the live directory is being built; retry shortly")
	}
	return directory
}

// liveDirectoryVisible keeps the channels this request may see: its
// provider, and with include_locked=false a channel whose best copy is not
// locked.
func liveDirectoryVisible(ctx context.Context, includeLocked bool) func(*liveDirectoryChannel) bool {
	return func(channel *liveDirectoryChannel) bool {
		return catalogProviderVisible(ctx, channel.ProviderID) && (includeLocked || !channel.Streams[0].Locked)
	}
}

// liveDirectoryIndex answers GET /v1/live/directory: the regions with their
// channel counts per genre, and the genres in browsing order.
func (s *Service) liveDirectoryIndex(w http.ResponseWriter, r *http.Request) {
	directory := s.currentLiveDirectory(w)
	if directory == nil {
		return
	}
	totals := make(map[string]map[string]int)
	includeShopping := queryBool(r, "include_shopping", true)
	for bucket, regions := range directory.counts {
		if !catalogProviderVisible(r.Context(), bucket.providerID) || bucket.shopping && !includeShopping {
			continue
		}
		for region, genres := range regions {
			sum := totals[region]
			if sum == nil {
				sum = make(map[string]int)
				totals[region] = sum
			}
			for genre, count := range genres {
				sum[genre] += count
			}
		}
	}
	regions := make([]LiveDirectoryRegion, 0, len(totals))
	for code, genres := range totals {
		label := liveDirectoryRegionLabel(code)
		region := LiveDirectoryRegion{ID: code, Name: label.Name, Flag: label.Flag, Channels: genres[""], UHDChannels: genres[liveUHDCountKey], Genres: map[string]int{}}
		for genre, count := range genres {
			if genre != "" && genre != liveUHDCountKey && count > 0 {
				region.Genres[genre] = count
			}
		}
		regions = append(regions, region)
	}
	slices.SortFunc(regions, func(a, b LiveDirectoryRegion) int {
		if a.Channels != b.Channels {
			return b.Channels - a.Channels
		}
		return strings.Compare(a.ID, b.ID)
	})
	var collections []liveDirectoryGenre
	for _, collection := range sportsCollections {
		if slices.ContainsFunc(directory.sports[collection.ID], func(ch *liveDirectoryChannel) bool {
			return catalogProviderVisible(r.Context(), ch.ProviderID)
		}) {
			collections = append(collections, collection)
		}
	}
	writeJSON(w, http.StatusOK, LiveDirectoryResponse{SportsCollections: collections, AllRegions: true, Version: directory.Version, Regions: regions, Genres: liveDirectoryGenres})
}

func encodeLiveDirectoryCursor(version string, offset int) string {
	return base64.RawURLEncoding.EncodeToString([]byte("ld1:" + version + ":" + strconv.Itoa(offset)))
}

func decodeLiveDirectoryCursor(cursor string) (string, int, error) {
	raw, err := base64.RawURLEncoding.DecodeString(cursor)
	if err != nil {
		return "", 0, errors.New("invalid cursor")
	}
	parts := strings.Split(string(raw), ":")
	if len(parts) != 3 || parts[0] != "ld1" {
		return "", 0, errors.New("invalid cursor")
	}
	offset, err := strconv.Atoi(parts[2])
	if err != nil || offset < 0 {
		return "", 0, errors.New("invalid cursor")
	}
	return parts[1], offset, nil
}

// liveDirectoryLookupIDs reads a comma-separated id list, optionally
// repeated, in request order and once each.
func liveDirectoryLookupIDs(values []string, name string) ([]string, error) {
	seen := make(map[string]struct{})
	var ids []string
	for _, value := range values {
		for _, id := range strings.Split(value, ",") {
			id = strings.TrimSpace(id)
			if id == "" {
				continue
			}
			if _, duplicate := seen[id]; duplicate {
				continue
			}
			seen[id] = struct{}{}
			ids = append(ids, id)
		}
	}
	if len(ids) > liveDirectoryMaximumLookup {
		return nil, fmt.Errorf("%s accepts at most %d ids per request", name, liveDirectoryMaximumLookup)
	}
	return ids, nil
}

// liveDirectoryPick is one channel to answer, with the copy a lookup named.
type liveDirectoryPick struct {
	channel        *liveDirectoryChannel
	matched        string
	picturePreview bool
	discovery      bool
}

// liveChannels answers GET /v1/live/channels: one region's channels (or one
// genre of them) in browsing order, or the channels named by ids or by the
// media ids of their copies.
func (s *Service) liveChannels(w http.ResponseWriter, r *http.Request) {
	directory := s.currentLiveDirectory(w)
	if directory == nil {
		return
	}
	query := r.URL.Query()
	picturePreview := queryBool(r, "picture_preview", false)
	includeShopping := queryBool(r, "include_shopping", true)
	uhd := query.Get("quality") == "uhd"
	if query.Get("quality") != "" && !uhd {
		writeErrorMessage(w, http.StatusBadRequest, "unknown picture quality")
		return
	}
	visible := liveDirectoryVisible(r.Context(), queryBool(r, "include_locked", true))
	ids, err := liveDirectoryLookupIDs(query["ids"], "ids")
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	mediaIDs, err := liveDirectoryLookupIDs(query["media_ids"], "media_ids")
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	collection := query.Get("collection")
	if collection != "" && (len(ids)+len(mediaIDs) > 0 || query.Get("genre") != "" || !slices.ContainsFunc(sportsCollections, func(c liveDirectoryGenre) bool { return c.ID == collection })) {
		writeErrorMessage(w, http.StatusBadRequest, "invalid channel collection or incompatible filters")
		return
	}
	if len(ids) > 0 || len(mediaIDs) > 0 {
		var picks []liveDirectoryPick
		seen := make(map[string]struct{})
		add := func(channel *liveDirectoryChannel, matched string) {
			if channel == nil || !visible(channel) || channel.Shopping && !includeShopping {
				return
			}
			if _, duplicate := seen[channel.ID]; duplicate {
				return
			}
			seen[channel.ID] = struct{}{}
			picks = append(picks, liveDirectoryPick{channel: channel, matched: matched, picturePreview: picturePreview})
		}
		for _, id := range ids {
			add(directory.byID[id], "")
		}
		for _, id := range mediaIDs {
			add(directory.byMedia[id], id)
		}
		items := s.liveChannelItems(r.Context(), picks, liveDirectoryListedStreams)
		writeJSON(w, http.StatusOK, LiveChannelsResponse{Version: directory.Version, Total: len(items), Items: items})
		return
	}
	region := strings.ToUpper(strings.TrimSpace(query.Get("region")))
	discover := query.Get("order") == "discovery"
	if order := query.Get("order"); order != "" && !discover {
		writeErrorMessage(w, http.StatusBadRequest, "unknown channel order")
		return
	}
	discover = discover || collection != ""
	if region == "" && !discover {
		writeErrorMessage(w, http.StatusBadRequest, "region, ids, media_ids or discovery order is required")
		return
	}
	genre := strings.ToLower(strings.TrimSpace(query.Get("genre")))
	if genre == "all" {
		genre = ""
	}
	if genre != "" && !liveDirectoryGenreKnown(genre) {
		writeErrorMessage(w, http.StatusBadRequest, "unknown genre")
		return
	}
	limit := min(parseLimit(query.Get("limit"), liveDirectoryDefaultLimit), liveDirectoryMaximumLimit)
	offset := 0
	if cursor := strings.TrimSpace(query.Get("cursor")); cursor != "" {
		version, at, err := decodeLiveDirectoryCursor(cursor)
		if err != nil {
			writeError(w, http.StatusBadRequest, err)
			return
		}
		if version != directory.Version {
			writeErrorCode(w, http.StatusConflict, "stale_cursor", "the live directory changed; reload the first page")
			return
		}
		offset = at
	}
	var listed []*liveDirectoryChannel
	candidates := directory.lists[liveDirectoryListKey(region, genre)]
	if region == "*" {
		region = ""
		candidates = directory.channels
	}
	now := time.Now().UTC()
	if collection == "event-only" && len(directory.scheduledSlots) > 0 && catalogProviderVisible(r.Context(), defaultProviderID) {
		// Use the same cached order as Live sport now. A schedule outage still
		// leaves the original dated feed list available.
		events, _ := s.cachedSportsEvents(r.Context(), now.Add(-sportsEventsDefaultPast), now.Add(sportsEventsDefaultFuture), now, true)
		candidates = directory.eventSlots(events)
	} else if collection != "" {
		candidates = directory.sports[collection]
	} else if discover {
		candidates = directory.discovery
	}
	for _, channel := range candidates {
		if !channel.slotUntil.IsZero() && !channel.slotUntil.After(now) {
			continue
		}
		if channel.Shopping && !includeShopping || genre != "" && channel.Genre != genre {
			continue
		}
		if discover {
			if !catalogProviderVisible(r.Context(), channel.ProviderID) || !channel.matchesDiscovery(region, genre, uhd) {
				continue
			}
		} else if !visible(channel) {
			continue
		}
		if !uhd || channel.HasUHD && (discover || !channel.Streams[0].Hidden) {
			listed = append(listed, channel)
		}
	}
	response := LiveChannelsResponse{Version: directory.Version, Total: len(listed), Items: []LiveChannel{}}
	if offset < len(listed) {
		end := min(offset+limit, len(listed))
		picks := make([]liveDirectoryPick, 0, end-offset)
		for _, channel := range listed[offset:end] {
			picks = append(picks, liveDirectoryPick{channel: channel, picturePreview: picturePreview || uhd || discover, discovery: discover})
		}
		response.Items = s.liveChannelItems(r.Context(), picks, liveDirectoryListedStreams)
		if end < len(listed) {
			next := encodeLiveDirectoryCursor(directory.Version, end)
			response.NextCursor = &next
		}
	}
	writeJSON(w, http.StatusOK, response)
}

// liveChannel answers GET /v1/live/channels/{id} with every copy.
func (s *Service) liveChannel(w http.ResponseWriter, r *http.Request) {
	directory := s.currentLiveDirectory(w)
	if directory == nil {
		return
	}
	channel := directory.byID[r.PathValue("id")]
	if channel == nil || !liveDirectoryVisible(r.Context(), queryBool(r, "include_locked", true))(channel) {
		writeErrorMessage(w, http.StatusNotFound, "live channel not found")
		return
	}
	items := s.liveChannelItems(r.Context(), []liveDirectoryPick{{channel: channel}}, len(channel.Streams))
	if len(items) == 0 {
		writeErrorMessage(w, http.StatusNotFound, "live channel not found")
		return
	}
	writeJSON(w, http.StatusOK, items[0])
}

// liveChannelItems loads each pick's best copies as Media and adds what is
// on now and next. A copy that left the catalog since the directory was
// built is skipped, as is a channel with none left.
func (s *Service) liveChannelItems(ctx context.Context, picks []liveDirectoryPick, streamLimit int) []LiveChannel {
	if len(picks) == 0 {
		return []LiveChannel{}
	}
	shown := make([][]string, len(picks))
	limits := make([]int, len(picks))
	var mediaIDs []string
	for index, pick := range picks {
		var ids []string
		first := pick.matched
		if pick.discovery {
			first = pick.channel.discoveryMediaID
		}
		if first != "" {
			ids = append(ids, first)
		}
		for _, stream := range pick.channel.Streams {
			if len(ids) >= streamLimit {
				break
			}
			if stream.MediaID != first {
				ids = append(ids, stream.MediaID)
			}
		}
		limits[index] = streamLimit
		if pick.picturePreview {
			for _, id := range pick.channel.PictureSamples {
				if !slices.Contains(ids, id) {
					ids = append(ids, id)
					limits[index]++
				}
			}
		}
		shown[index] = ids
		mediaIDs = append(mediaIDs, ids...)
		if guide := pick.channel.GuideStreamID; guide != "" && !slices.Contains(ids, guide) {
			// Loaded only to know whether it is still in the catalog.
			mediaIDs = append(mediaIDs, guide)
		}
	}
	loaded, err := loadCurrentSnapshotMedia(ctx, s.store.db, mediaIDs)
	if err != nil {
		if ctx.Err() == nil {
			log.Printf("event=live_directory_media error=%q", redactError(err))
		}
		return []LiveChannel{}
	}
	// Between rebuilds all preview copies can fail or leave the catalog.
	// Only those rows need a second read to find a healthy alternative.
	var extra []string
	for i, pick := range picks {
		if len(shown[i]) >= len(pick.channel.Streams) || slices.ContainsFunc(shown[i], func(id string) bool {
			m, ok := loaded[id]
			return ok && !strings.EqualFold(m.Health.Status, "error") && (!pick.discovery || discoverableMedia(m))
		}) {
			continue
		}
		seen := make(map[string]bool, len(shown[i]))
		for _, id := range shown[i] {
			seen[id] = true
		}
		for _, stream := range pick.channel.Streams {
			if !seen[stream.MediaID] {
				extra = append(extra, stream.MediaID)
				shown[i] = append(shown[i], stream.MediaID)
			}
		}
	}
	if len(extra) > 0 {
		more, err := loadCurrentSnapshotMedia(ctx, s.store.db, extra)
		if err == nil {
			maps.Copy(loaded, more)
		}
	}
	nowNext := s.liveDirectoryNowNext(ctx, picks, shown)
	items := make([]LiveChannel, 0, len(picks))
	for index, pick := range picks {
		streams := make([]Media, 0, len(shown[index]))
		listed := make(map[string]string, len(shown[index]))
		for _, stream := range pick.channel.Streams {
			listed[stream.MediaID] = stream.ListedPicture
		}
		for _, id := range shown[index] {
			if media, found := loaded[id]; found && (!pick.discovery || discoverableMedia(media)) {
				media.ListedPictureQuality = listed[id]
				if media.LogoURL == "" {
					media.LogoURL = pick.channel.LogoURL
				}
				streams = append(streams, media)
			}
		}
		if len(streams) == 0 {
			continue
		}
		// Health checks run between rebuilds: a copy failing now moves behind
		// the others, after the one a lookup named.
		first := 0
		if pick.matched != "" && streams[0].ID == pick.matched {
			first = 1
		}
		slices.SortStableFunc(streams[first:], func(a, b Media) int {
			aFailing, bFailing := strings.EqualFold(a.Health.Status, "error"), strings.EqualFold(b.Health.Status, "error")
			if aFailing == bFailing {
				return 0
			}
			return boolOrder(aFailing)
		})
		channel := pick.channel
		item := LiveChannel{
			ID: channel.ID, Name: channel.Name, Region: channel.Region, Genre: channel.Genre, Kind: channel.Kind,
			Shopping: channel.Shopping, Timeshift: channel.Timeshift, LogoURL: channel.LogoURL, StreamCount: len(channel.Streams),
			Streams: s.mediaListWithPlaybackHeaders(streams[:min(len(streams), limits[index])]),
		}
		if guide, present := loaded[channel.GuideStreamID]; present && !guide.Locked && !guide.Hidden && channel.GuideStreamID != streams[0].ID {
			item.GuideMediaID = channel.GuideStreamID
		}
		if pick.matched != "" && streams[0].ID == pick.matched {
			item.MatchedMediaID = pick.matched
		}
		if programmes, found := nowNext[index]; found {
			item.Now, item.Next = programmes.Now, programmes.Next
		}
		if !channel.slotUntil.IsZero() {
			start := channel.slotUntil.Add(-sportsEventMatchLength).UTC()
			item.SlotStartAt = &start
		}
		items = append(items, item)
	}
	return items
}

func (ch *liveDirectoryChannel) matchesDiscovery(region, genre string, uhd bool) bool {
	if region != "" && ch.Region != region || genre != "" && ch.Genre != genre {
		return false
	}
	switch ch.Genre {
	case liveGenreRadio:
		return genre == liveGenreRadio && !uhd
	case liveGenreLoops:
		return genre == liveGenreLoops
	default:
		return true
	}
}

func discoverableMedia(media Media) bool {
	return !media.Hidden && !media.Locked && media.Health.OffAirAt == nil && !strings.EqualFold(media.Health.Status, "error")
}

// liveDirectoryNowNext reads what is on each pick's channel from the
// imported guide (its guide copy) and the broadcasters' sports schedules
// (any shown copy), as /v1/media/now-next does. Without a guide the
// channels are listed without programmes.
func (s *Service) liveDirectoryNowNext(ctx context.Context, picks []liveDirectoryPick, shown [][]string) map[int]NowNextItem {
	now := time.Now().UTC()
	out := make(map[int]NowNextItem)
	byGuide := make(map[string]NowNextItem)
	if guide := s.publishedGuide(ctx); guide != nil {
		var guideIDs []string
		for _, pick := range picks {
			if pick.channel.GuideStreamID != "" {
				guideIDs = append(guideIDs, pick.channel.GuideStreamID)
			}
		}
		if len(guideIDs) > 0 {
			schedules, err := s.store.GuideNowNext(ctx, guide.Generation, guideIDs, now)
			if err != nil {
				if !errors.Is(err, context.Canceled) {
					log.Printf("event=live_directory_guide error=%q", redactError(err))
				}
			}
			for _, schedule := range schedules {
				if s.conflictingCoastGuide(schedule.media) {
					continue
				}
				if item, ok := nowNextFor(schedule, now); ok {
					byGuide[item.MediaID] = item
				}
			}
		}
	}
	var sportsIDs []string
	for index, pick := range picks {
		sportsIDs = append(sportsIDs, shown[index]...)
		if pick.channel.GuideStreamID != "" {
			sportsIDs = append(sportsIDs, pick.channel.GuideStreamID)
		}
	}
	var sports map[string]NowNextItem
	var snapshot *sportsGuideSnapshot
	if len(sportsIDs) > 0 {
		snapshot = s.sportsGuide(ctx, now)
		sports = snapshot.nowNext(sportsIDs, now)
	}
	for index, pick := range picks {
		candidates := append(slices.Clone(shown[index]), pick.channel.GuideStreamID)
		provider, listed := byGuide[pick.channel.GuideStreamID]
		if listed {
			out[index] = provider
		}
		for _, id := range candidates {
			item, linked := sports[id]
			if !linked {
				continue
			}
			if snapshot.isFallback(id) {
				if _, chosen := out[index]; !chosen {
					out[index] = item
				}
				continue
			}
			out[index] = item
			break
		}
	}
	return out
}
