package main

import (
	"crypto/sha1"
	"encoding/hex"
	"log"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// A provider lineup lists one channel many times: "UK: TNT SPORTS 1 ᴴᴰ ◉" in
// a sport category, "VIP: TNT SPORTS 1 ᴿᴬᵂ" in a VIP one, an SD copy, a HEVC
// copy, a 4K collection's copy. 54k live streams hold about 27k channels, and
// most of the rest are pay-per-view slots, dividers and adult streams. The
// live directory is that lineup as a viewer browses it: one entry per
// channel within a country (region), named cleanly, filed under a genre,
// with its copies ranked so the first one plays best. It is rebuilt in memory
// after every live-kind refresh (catalog publish, guide import, startup).

// liveDirectoryStream is one copy of a channel.
type liveDirectoryStream struct {
	MediaID       string
	Key           string
	Name          string // clean display name
	Genre         string
	Kind          string
	Event         bool
	Error         bool
	Locked        bool
	Quality       int
	ListedPicture string
	Picture       string
	Measured      bool
	Hidden        bool
	Varied        bool
	Market        string
	GuideKey      string
	Category      string
	CategorySort  int
	ChannelNumber int
	LogoURL       string
	// GenericLogo marks a logo many different channels share: a package's
	// ("PRIME", "AT&T") rather than the channel's own.
	GenericLogo bool
}

// A logo used by more channels than this belongs to a package, not a channel.
const liveDirectoryGenericLogoChannels = 3

// liveDirectoryChannel is one channel and all of its copies, best first.
type liveDirectoryChannel struct {
	ID               string
	ProviderID       int64
	Region           string
	Key              string
	Name             string
	Genre            string
	Kind             string
	Shopping         bool
	Timeshift        bool
	LogoURL          string
	Streams          []liveDirectoryStream
	GuideStreamID    string
	Prominence       int
	PictureSamples   []string // healthy, visible representative of each known picture tier
	HasUHD           bool
	discoveryRank    int
	discoveryMediaID string
	slotUntil        time.Time
}

type liveDirectory struct {
	Version        string
	BuiltAt        time.Time
	channels       []*liveDirectoryChannel
	discovery      []*liveDirectoryChannel
	sports         map[string][]*liveDirectoryChannel
	scheduledSlots []sportsBroadcast
	byID           map[string]*liveDirectoryChannel
	byMedia        map[string]*liveDirectoryChannel
	coastConflicts map[string]string
	// lists holds each region's channels in browsing order, all genres under
	// liveDirectoryListKey(region, "") and each genre under its own key.
	lists map[string][]*liveDirectoryChannel
	// Counts are split so a viewer can omit shopping channels before paging.
	counts map[liveDirectoryCountKey]map[string]map[string]int
	// unclassified are the channels, once per name key, that no genre rule
	// or model answer files; they show under the default genre meanwhile.
	unclassified []liveDirectoryUnclassified
}

type liveDirectoryCountKey struct {
	providerID int64
	shopping   bool
}

type liveDirectoryUnclassified struct {
	Key      string
	Name     string
	Category string
	Region   string
}

func liveDirectoryListKey(region, genre string) string {
	return region + "\x00" + genre
}

func liveDirectoryChannelID(providerID int64, region, key string) string {
	sum := sha1.Sum([]byte(strconv.FormatInt(providerID, 10) + "|" + region + "|" + key))
	return "lc_" + hex.EncodeToString(sum[:])[:16]
}

// Identity kind preference: a channel with any copy on a real schedule is a
// real channel.
var liveDirectoryKindPreference = map[string]int{
	liveKindLinear: 0, liveKindUnknown: 1, liveKindLoop: 2, liveKindAmbient: 3, liveKindRadio: 4,
}

func liveDirectoryTier(kind string) int {
	switch kind {
	case liveKindLinear:
		return 0
	case liveKindUnknown:
		return 1
	case liveKindLoop, liveKindAmbient:
		return 2
	}
	return 3
}

type liveDirectoryGroupKey struct {
	provider int64
	region   string
	key      string
}

// buildLiveDirectory groups the labelled live channels. It reads nothing but
// its inputs, so it is deterministic for one catalog and guide. modelGenres
// are the genres a language model gave channel name keys no rule files.
func buildLiveDirectory(inputs []liveKindInput, decisions map[string]liveKindDecision, modelGenres map[string]string, now time.Time) *liveDirectory {
	groups := make(map[liveDirectoryGroupKey][]liveDirectoryStream)
	national := liveBBCNationalCopies(inputs, decisions)
	legacyNames := map[liveDirectoryGroupKey]liveDirectoryGroupKey{}
	var order []liveDirectoryGroupKey
	logoKeys := make(map[string]map[string]struct{})
	var unclassified []liveDirectoryUnclassified
	unclassifiedKeys := make(map[string]struct{})
	for _, in := range inputs {
		kind := decisions[in.MediaID].Kind
		if kind == liveKindPlaceholder || kind == liveKindAdult || kind == "" {
			continue
		}
		key := liveDirectoryKey(in.Name)
		if key == "" {
			key = strings.ToLower(strings.TrimSpace(in.Name))
		}
		if key == "" {
			continue
		}
		region := liveDirectoryRegion(in.Category)
		clean := liveDirectoryCleanName(in.Name)
		key, clean = liveDirectoryEdition(region, key, clean, in.GuideKey, national[liveDirectoryGroupKey{in.ProviderID, region, key}])
		listed := liveListedPicture(in.Name, region)
		picture := liveMeasuredPicture(in.VideoWidth, in.VideoHeight)
		stream := liveDirectoryStream{
			ListedPicture: listed, Picture: picture, Measured: picture != "", Hidden: in.Hidden,
			MediaID: in.MediaID, Key: key, Name: clean, Kind: kind, Event: kind == liveKindEvent,
			Error: strings.EqualFold(in.Health, "error"), Locked: in.Locked, Quality: liveDirectoryQualityRank(in.Name),
			Market: liveDirectoryMarket(region, in.Name, in.Category), Varied: in.variedGuide(), GuideKey: in.GuideKey, Category: in.Category,
			CategorySort: in.CategorySort, ChannelNumber: in.ChannelNumber, LogoURL: strings.TrimSpace(in.LogoURL),
		}
		if stream.Picture == "" {
			stream.Picture = listed
		}
		if conflictingGuideEdition(in.Name, in.GuideKey) {
			stream.GuideKey, stream.Varied = "", false
		}
		if !stream.Event {
			stream.Genre = liveDirectoryRuleGenre(clean, in.Category, in.CategoryGroup)
			if stream.Genre == "" {
				stream.Genre = modelGenres[key]
			}
			if stream.Genre == "" {
				stream.Genre = liveGenreEntertainment
				// Loops, ambient and radio channels are filed by their kind.
				_, listed := unclassifiedKeys[key]
				if !listed && kind != liveKindLoop && kind != liveKindAmbient && kind != liveKindRadio {
					unclassifiedKeys[key] = struct{}{}
					unclassified = append(unclassified, liveDirectoryUnclassified{
						Key: key, Name: clean, Category: in.Category,
						Region: liveDirectoryRegionLabel(liveDirectoryRegion(in.Category)).Name,
					})
				}
			}
		}
		if stream.LogoURL != "" {
			keys := logoKeys[stream.LogoURL]
			if keys == nil {
				keys = make(map[string]struct{})
				logoKeys[stream.LogoURL] = keys
			}
			keys[key] = struct{}{}
		}
		group := liveDirectoryGroupKey{in.ProviderID, region, key}
		if _, seen := groups[group]; !seen {
			order = append(order, group)
		}
		groups[group] = append(groups[group], stream)
		if !stream.Event {
			if old := liveDirectoryLegacyKey(in.Name, key); old != "" {
				alias := liveDirectoryGroupKey{in.ProviderID, region, old}
				target, seen := legacyNames[alias]
				if !seen || target == group {
					legacyNames[alias] = group
				} else {
					legacyNames[alias] = liveDirectoryGroupKey{} // ambiguous across current channels
				}
			}
		}
	}

	for _, group := range order {
		streams := groups[group]
		for index := range streams {
			if logo := streams[index].LogoURL; logo != "" && len(logoKeys[logo]) > liveDirectoryGenericLogoChannels {
				streams[index].GenericLogo = true
			}
		}
	}

	// A quality collection's copy ("4K: SKY SPORTS MAIN EVENTS") joins the
	// one country that carries the channel.
	type homeCopies struct {
		group  liveDirectoryGroupKey
		native []liveDirectoryStream
	}
	homes := make(map[[2]string][]homeCopies)
	for _, group := range order {
		if _, floating := liveDirectoryFloatingRegions[group.region]; floating {
			continue
		}
		pair := [2]string{strconv.FormatInt(group.provider, 10), group.key}
		homes[pair] = append(homes[pair], homeCopies{group, groups[group]})
	}
	for _, group := range order {
		if _, floating := liveDirectoryFloatingRegions[group.region]; !floating {
			continue
		}
		candidates := homes[[2]string{strconv.FormatInt(group.provider, 10), group.key}]
		if len(candidates) != 1 {
			continue
		}
		home := candidates[0].group
		var remaining []liveDirectoryStream
		native := candidates[0].native
		for _, copy := range groups[group] {
			if liveDirectoryCollectionCopy(home, native, copy) {
				copy.Market = "" // Its source country has been accounted for by the home.
				groups[home] = append(groups[home], copy)
			} else {
				remaining = append(remaining, copy)
			}
		}
		groups[group] = remaining
	}

	// "Channel" is an optional final word only when the shorter name also
	// exists. Geographic suffixes and words like "Central" are identities.
	for _, group := range order {
		base, ok := strings.CutSuffix(group.key, " channel")
		if !ok || strings.HasSuffix(base, " channel") {
			continue
		}
		home := liveDirectoryGroupKey{group.provider, group.region, base}
		if len(groups[home]) > 0 {
			groups[home] = append(groups[home], groups[group]...)
			delete(groups, group)
		}
	}

	directory := &liveDirectory{
		BuiltAt:        now,
		byID:           make(map[string]*liveDirectoryChannel),
		byMedia:        make(map[string]*liveDirectoryChannel),
		lists:          make(map[string][]*liveDirectoryChannel),
		counts:         make(map[liveDirectoryCountKey]map[string]map[string]int),
		unclassified:   unclassified,
		coastConflicts: liveDirectoryCoastConflicts(groups),
	}
	for _, group := range order {
		streams := groups[group]
		if len(streams) == 0 {
			continue
		}
		regular := directory.browsableStreams(group, streams)

		for _, feed := range liveDirectoryFeeds(regular, group.key) {
			if !slices.ContainsFunc(feed.streams, func(s liveDirectoryStream) bool { return !s.Event }) {
				directory.browsableStreams(group, feed.streams)
				continue
			}
			channel := newLiveDirectoryChannel(group, feed.streams)
			if feed.identity != "" {
				channel.ID = liveDirectoryChannelID(group.provider, group.region, group.key+"\x00"+feed.identity)
				if feed.label != "" {
					channel.Name += " · " + feed.label
				}
			}
			if feed.previousIdentity != feed.identity {
				// Old links to this split still open the same feed. Canonical
				// IDs take precedence when indexed below.
				id := liveDirectoryChannelID(group.provider, group.region, group.key+"\x00"+feed.previousIdentity)
				directory.byID[id] = channel
			}
			directory.channels = append(directory.channels, channel)
		}
	}
	liveDirectoryRegionSpellings(directory.channels)
	slices.SortStableFunc(directory.channels, compareLiveDirectoryChannels)
	version := sha1.New()
	for _, channel := range directory.channels {
		directory.byID[channel.ID] = channel
		samples := make(map[string]liveDirectoryStream)
		for _, stream := range channel.Streams {
			eligible := !stream.Hidden && !stream.Locked && !stream.Error && !stream.Event
			if eligible {
				rank := liveDiscoveryRank(stream)
				if channel.Genre == liveGenreRadio {
					// A radio station's provider may label its static image UHD.
					// Keep its ordinary source order and rank stations by prominence.
					rank = 0
				}
				if channel.discoveryMediaID == "" || rank < channel.discoveryRank {
					channel.discoveryRank, channel.discoveryMediaID = rank, stream.MediaID
				}
			}
			if stream.Picture != "" && eligible {
				old, found := samples[stream.Picture]
				if !found || stream.Measured && !old.Measured {
					samples[stream.Picture] = stream
				}
			}
			directory.byMedia[stream.MediaID] = channel
			version.Write([]byte(stream.MediaID + "|" + stream.Picture))
		}
		for _, tier := range []string{"8K", "4K", "Full HD", "HD", "SD"} {
			if sample, ok := samples[tier]; ok {
				channel.PictureSamples = append(channel.PictureSamples, sample.MediaID)
				if tier == "4K" || tier == "8K" {
					channel.HasUHD = true
				}
			}
		}
		if channel.discoveryMediaID != "" {
			directory.discovery = append(directory.discovery, channel)
			version.Write([]byte("|discover:" + strconv.Itoa(channel.discoveryRank) + ":" + channel.discoveryMediaID))
		}
		if channel.HasUHD {
			version.Write([]byte("|uhd"))
		}
		version.Write([]byte(channel.ID + "|" + channel.Name + "|" + channel.Genre + "|" + channel.LogoURL + "\n"))
		for _, genre := range []string{"", channel.Genre} {
			key := liveDirectoryListKey(channel.Region, genre)
			directory.lists[key] = append(directory.lists[key], channel)
		}
		if channel.Shopping {
			version.Write([]byte("|shopping"))
		}
		bucket := liveDirectoryCountKey{channel.ProviderID, channel.Shopping}
		regions := directory.counts[bucket]
		if regions == nil {
			regions = make(map[string]map[string]int)
			directory.counts[bucket] = regions
		}
		genres := regions[channel.Region]
		if genres == nil {
			genres = make(map[string]int)
			regions[channel.Region] = genres
		}
		if channel.HasUHD && !channel.Streams[0].Locked && !channel.Streams[0].Hidden {
			genres[liveUHDCountKey]++
		}
		genres[""]++
		genres[channel.Genre]++
	}
	// Spelling aliases are detail lookups only. Keep any actual primary
	// tile with that ID, and never guess between two corrected channels.
	for group := range groups {
		if group.region != "UK" || !strings.HasPrefix(group.key, "bbc ") {
			continue
		}
		add := func(key string) { legacyNames[liveDirectoryGroupKey{group.provider, group.region, key}] = group }
		if group.key == "bbc parliament" {
			add("bbc parlament")
		}
		words := strings.SplitN(group.key, " ", 3)
		if len(words) == 3 && liveUKNumberNames[words[1]] != "" {
			for short, full := range liveUKRegionAliases {
				if words[2] == liveDirectoryKey(full) {
					add("bbc " + words[1] + " " + short)
				}
			}
		}
	}
	for alias, target := range legacyNames {
		if target.key == "" {
			continue
		}
		oldID := liveDirectoryChannelID(alias.provider, alias.region, alias.key)
		ch := directory.byID[liveDirectoryChannelID(target.provider, target.region, target.key)]
		if ch != nil && directory.byID[oldID] == nil {
			directory.byID[oldID] = ch
		}
	}
	// Discovery scans the whole lineup before paging. A guide is useful
	// on the tile, but has no bearing on a channel's picture.
	slices.SortFunc(directory.discovery, func(a, b *liveDirectoryChannel) int {
		switch {
		case a.discoveryRank != b.discoveryRank:
			return a.discoveryRank - b.discoveryRank
		case a.Timeshift != b.Timeshift:
			return boolOrder(a.Timeshift)
		case a.Prominence != b.Prominence:
			return b.Prominence - a.Prominence
		case a.Name != b.Name:
			return strings.Compare(a.Name, b.Name)
		default:
			return strings.Compare(a.ID, b.ID)
		}
	})
	mixDiscoveryRegions(directory.discovery)
	for _, ch := range directory.discovery {
		version.Write([]byte(ch.ID))
	}
	directory.buildSportsCollections(inputs, now)
	for _, collection := range sportsCollections {
		for _, ch := range directory.sports[collection.ID] {
			version.Write([]byte(collection.ID + "|" + ch.ID + "|" + ch.Name))
			if ch.Kind == liveKindEvent {
				for _, stream := range ch.Streams {
					version.Write([]byte("|" + stream.MediaID + "|" + stream.Picture))
				}
			}
		}
	}
	directory.Version = hex.EncodeToString(version.Sum(nil))[:12]
	return directory
}

// Give each region a first choice within its genre and picture tier before
// listing its second. Do this before pagination so smaller lineups can appear
// on the first page. Stable sorting preserves prominence within each round.
func mixDiscoveryRegions(channels []*liveDirectoryChannel) {
	type bucket struct {
		provider      int64
		region, genre string
		rank          int
		timeshift     bool
	}
	counts := make(map[bucket]int)
	round := make(map[*liveDirectoryChannel]int, len(channels))
	for _, ch := range channels {
		key := bucket{ch.ProviderID, ch.Region, ch.Genre, ch.discoveryRank, ch.Timeshift}
		round[ch] = counts[key]
		counts[key]++
	}
	slices.SortStableFunc(channels, func(a, b *liveDirectoryChannel) int {
		if a.discoveryRank != b.discoveryRank {
			return a.discoveryRank - b.discoveryRank
		}
		if a.Timeshift != b.Timeshift {
			return boolOrder(a.Timeshift)
		}
		return round[a] - round[b]
	})
}

// Unscheduled event slots are lookup-only: an old favorite still opens its
// exact stream. A numbered PPV listed under multiple categories can still
// have ordinary copies of that same slot.
func (d *liveDirectory) browsableStreams(group liveDirectoryGroupKey, streams []liveDirectoryStream) []liveDirectoryStream {
	if !slices.ContainsFunc(streams, func(s liveDirectoryStream) bool { return s.Event }) {
		return streams
	}
	if strings.Contains(" "+group.key+" ", " ppv ") && liveDirectorySlotNumber.MatchString(group.key) &&
		slices.ContainsFunc(streams, func(s liveDirectoryStream) bool { return !s.Event }) {
		return streams
	}
	regular := make([]liveDirectoryStream, 0, len(streams))
	for i, s := range streams {
		if !s.Event {
			regular = append(regular, s)
			continue
		}
		slot := &liveDirectoryChannel{
			ID:         liveDirectoryChannelID(group.provider, group.region, "event\x00"+s.MediaID),
			ProviderID: group.provider, Region: group.region, Key: s.Key, Name: s.Name, Kind: s.Kind, Genre: "events",
			LogoURL: s.LogoURL, Streams: streams[i : i+1 : i+1],
		}
		if s.GuideKey != "" {
			slot.GuideStreamID = s.MediaID
		}
		d.byID[slot.ID], d.byMedia[s.MediaID] = slot, slot
	}
	return regular
}

func compareLiveDirectoryStreams(a, b liveDirectoryStream) int {
	switch {
	case a.Event != b.Event:
		return boolOrder(a.Event)
	case a.Error != b.Error:
		return boolOrder(a.Error)
	case a.Quality != b.Quality:
		return a.Quality - b.Quality
	case a.Varied != b.Varied:
		return boolOrder(!a.Varied)
	case a.CategorySort != b.CategorySort:
		return a.CategorySort - b.CategorySort
	case a.ChannelNumber != b.ChannelNumber:
		return a.ChannelNumber - b.ChannelNumber
	}
	return strings.Compare(a.MediaID, b.MediaID)
}

// boolOrder sorts false before true.
func boolOrder(value bool) int {
	if value {
		return 1
	}
	return -1
}

func newLiveDirectoryChannel(group liveDirectoryGroupKey, streams []liveDirectoryStream) *liveDirectoryChannel {
	slices.SortStableFunc(streams, compareLiveDirectoryStreams)
	// Pay-per-view slots only travel with a channel that is on otherwise.
	if len(streams) == 0 || streams[0].Event {
		return nil
	}
	channel := &liveDirectoryChannel{
		ID:         liveDirectoryChannelID(group.provider, group.region, group.key),
		ProviderID: group.provider,
		Region:     group.region,
		Key:        group.key,
		Shopping:   liveShoppingName.MatchString(group.key),
		Streams:    streams,
		Kind:       liveKindRadio,
		Timeshift:  strings.HasPrefix(group.key[strings.LastIndex(group.key, " ")+1:], "+"),
	}
	// Prefer the base spelling when a listing adds the optional word "Channel".
	ownName := false
	for _, stream := range streams {
		if !stream.Event && stream.Key == group.key {
			ownName = true
			break
		}
	}
	names := make(map[string]int)
	genres := make(map[string]int)
	categories := make(map[string]struct{})
	for _, stream := range streams {
		categories[stream.Category] = struct{}{}
		if stream.Event {
			continue
		}
		if !ownName || stream.Key == group.key {
			names[stream.Name]++
		}
		if liveShoppingCategory.MatchString(stream.Category) {
			channel.Shopping = true
		}
		genres[stream.Genre]++
		if liveDirectoryKindPreference[stream.Kind] < liveDirectoryKindPreference[channel.Kind] {
			channel.Kind = stream.Kind
		}
	}
	channel.Prominence = len(categories)
	// Most frequent wins; a tie goes to the better copy, met first.
	best := 0
	bestGenre := 0
	for _, stream := range streams {
		if stream.Event {
			continue
		}
		if count := names[stream.Name]; count > best {
			best, channel.Name = count, stream.Name
		}
		if count := genres[stream.Genre]; count > bestGenre {
			bestGenre, channel.Genre = count, stream.Genre
		}
	}
	switch channel.Kind {
	case liveKindLoop, liveKindAmbient:
		channel.Genre = liveGenreLoops
	case liveKindRadio:
		channel.Genre = liveGenreRadio
	}
	if channel.Name == "" {
		channel.Name = strings.TrimSpace(streams[0].Name)
	}
	// The channel's own logo first; a package logo only when no copy has one.
	channel.LogoURL = liveDirectoryLogo(streams, true, false)
	if channel.LogoURL == "" {
		channel.LogoURL = liveDirectoryLogo(streams, false, false)
	}
	if channel.LogoURL == "" {
		channel.LogoURL = liveDirectoryLogo(streams, false, true)
	}
	for _, stream := range streams {
		if stream.Varied {
			channel.GuideStreamID = stream.MediaID
			break
		}
	}
	if channel.GuideStreamID == "" {
		for _, stream := range streams {
			if stream.GuideKey != "" {
				channel.GuideStreamID = stream.MediaID
				break
			}
		}
	}
	return channel
}

// liveDirectoryLogo is the logo most copies use, from real-schedule copies
// when linearOnly, and only the channel's own logos unless allowGeneric.
func liveDirectoryLogo(streams []liveDirectoryStream, linearOnly, allowGeneric bool) string {
	counts := make(map[string]int)
	for _, stream := range streams {
		if stream.LogoURL != "" && (!linearOnly || stream.Kind == liveKindLinear) && (allowGeneric || !stream.GenericLogo) {
			counts[stream.LogoURL]++
		}
	}
	logo, best := "", 0
	for _, stream := range streams {
		if count := counts[stream.LogoURL]; count > best {
			logo, best = stream.LogoURL, count
		}
	}
	return logo
}

// An observed Full HD or better picture leads unverified quality labels.
func liveDiscoveryRank(stream liveDirectoryStream) int {
	tiers := [...]string{"8K", "4K", "Full HD", "HD", "SD"}
	tier := slices.Index(tiers[:], stream.Picture)
	if tier < 0 {
		return 3 + len(tiers)*2
	}
	if stream.Measured && tier < 3 {
		return tier
	}
	if stream.Measured {
		return 3 + tier*2
	}
	return 4 + tier*2
}

// compareLiveDirectoryChannels is browsing order: real channels before
// unknown streams, loops and radio; those with a guide first; time-shifted
// copies after their channels; then the channels most packages carry.
func compareLiveDirectoryChannels(a, b *liveDirectoryChannel) int {
	switch {
	case liveDirectoryTier(a.Kind) != liveDirectoryTier(b.Kind):
		return liveDirectoryTier(a.Kind) - liveDirectoryTier(b.Kind)
	case (a.GuideStreamID == "") != (b.GuideStreamID == ""):
		return boolOrder(a.GuideStreamID == "")
	case a.Timeshift != b.Timeshift:
		return boolOrder(a.Timeshift)
	case a.Prominence != b.Prominence:
		return b.Prominence - a.Prominence
	case a.Streams[0].CategorySort != b.Streams[0].CategorySort:
		return a.Streams[0].CategorySort - b.Streams[0].CategorySort
	case a.Streams[0].ChannelNumber != b.Streams[0].ChannelNumber:
		return a.Streams[0].ChannelNumber - b.Streams[0].ChannelNumber
	case a.ProviderID != b.ProviderID:
		return int(a.ProviderID - b.ProviderID)
	case a.Name != b.Name:
		return strings.Compare(a.Name, b.Name)
	}
	return strings.Compare(a.ID, b.ID)
}

// publishLiveDirectory replaces the served directory.
func (s *Service) publishLiveDirectory(inputs []liveKindInput, decisions map[string]liveKindDecision, modelGenres map[string]string, reason string) {
	started := time.Now()
	directory := buildLiveDirectory(inputs, decisions, modelGenres, started.UTC())
	s.liveDirectory.Store(directory)
	log.Printf("event=live_directory reason=%s channels=%d unclassified=%d version=%s duration=%s",
		reason, len(directory.channels), len(directory.unclassified), directory.Version, time.Since(started).Round(time.Millisecond))
}

type liveDirectorySpellingKey struct {
	provider int64
	region   string
	word     string
}

// liveDirectorySpellingParts splits a display word around the letters that
// a region may spell two ways ("Sports" in "Sports+").
func liveDirectorySpellingParts(word string) (prefix, core, suffix, keyWord string, found bool) {
	start := strings.IndexFunc(word, unicode.IsLetter)
	end := strings.LastIndexFunc(word, unicode.IsLetter)
	if start < 0 {
		return "", "", "", "", false
	}
	_, size := utf8.DecodeRuneInString(word[end:])
	prefix, core, suffix = word[:start], word[start:end+size], word[end+size:]
	if strings.ContainsFunc(core, func(r rune) bool { return !unicode.IsLetter(r) }) {
		return "", "", "", "", false
	}
	keyWord, found = liveDirectorySpellingWords[strings.ToLower(core)]
	return prefix, core, suffix, keyWord, found
}

// liveDirectoryRegionSpellings writes a word that copies spell two ways the
// way most names in the channel's region do, so siblings agree: when most UK
// names say "Sports", "TNT Sport 1" reads "TNT Sports 1" beside "TNT Sports
// 4", while German names keep their "Sky Sport".
func liveDirectoryRegionSpellings(channels []*liveDirectoryChannel) {
	counts := make(map[liveDirectorySpellingKey]map[string]int)
	for _, channel := range channels {
		for _, stream := range channel.Streams {
			if stream.Event {
				continue
			}
			for _, word := range strings.Fields(stream.Name) {
				_, core, _, keyWord, found := liveDirectorySpellingParts(word)
				if !found {
					continue
				}
				key := liveDirectorySpellingKey{channel.ProviderID, channel.Region, keyWord}
				if counts[key] == nil {
					counts[key] = make(map[string]int)
				}
				counts[key][core]++
			}
		}
	}
	chosen := make(map[liveDirectorySpellingKey]string, len(counts))
	for key, spellings := range counts {
		// The spelling (letters, any case) most names use; a tie goes to the
		// longer, fuller word. Then that spelling's most common capitals.
		totals := make(map[string]int)
		for spelling, count := range spellings {
			totals[strings.ToLower(spelling)] += count
		}
		var best string
		for spelling, count := range totals {
			if best == "" || count > totals[best] ||
				count == totals[best] && (len(spelling) > len(best) || len(spelling) == len(best) && spelling < best) {
				best = spelling
			}
		}
		var written string
		for spelling, count := range spellings {
			if strings.ToLower(spelling) != best {
				continue
			}
			if written == "" || count > spellings[written] || count == spellings[written] && spelling < written {
				written = spelling
			}
		}
		chosen[key] = written
	}
	for _, channel := range channels {
		words := strings.Fields(channel.Name)
		changed := false
		for index, word := range words {
			prefix, core, suffix, keyWord, found := liveDirectorySpellingParts(word)
			if !found {
				continue
			}
			spelling := chosen[liveDirectorySpellingKey{channel.ProviderID, channel.Region, keyWord}]
			if spelling != "" && spelling != core {
				words[index], changed = prefix+spelling+suffix, true
			}
		}
		if changed {
			channel.Name = strings.Join(words, " ")
		}
	}
}
