package main

import (
	"context"
	"log"
	"net/http"
	"regexp"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"

	"golang.org/x/text/unicode/norm"
)

// The sports guide holds broadcaster schedules for major sports channels the
// provider guide lacks (beIN SPORTS MENA, Alkass), written by the Temporal
// worker into sports_guide_programmes. A row names the broadcaster's channel
// and the provider regions (category prefixes) whose channels carry it; the
// catalog links each row to every offer of that channel in those regions.
// Linked channels take their now/next and programs from it: for beIN the
// provider guide is either empty or three hours late (measured 2026-11-07).
const (
	sportsGuideRefresh          = 5 * time.Minute
	sportsGuideMaximumAge       = 36 * time.Hour
	sportsGuideKeepPast         = 30 * time.Hour
	sportsGuideKeepFuture       = 8 * 24 * time.Hour
	sportsGuideCacheHeader      = "sports-guide"
	broadcasterGuideCacheHeader = "broadcaster-guide"
)

type sportsGuideProgramme struct {
	Source      string
	ChannelName string
	Regions     []string
	StartAt     time.Time
	EndAt       time.Time
	Title       string
	Competition string
	Live        bool
	Fallback    bool
}

// sportsGuideChannelRef names one broadcaster channel of one source.
type sportsGuideChannelRef struct {
	Source      string
	ChannelName string
	Fallback    bool
}

// sportsLinkedChannel is a provider live channel and what its guide needs.
type sportsLinkedChannel struct {
	guideLiveChannel
	media Media
}

type sportsGuideSnapshot struct {
	builtAt    time.Time
	programmes map[sportsGuideChannelRef][]sportsGuideProgramme
	channels   map[sportsGuideChannelRef][]sportsLinkedChannel
	byMedia    map[string]sportsGuideChannelRef
}

type sportsGuideCache struct {
	mu       sync.Mutex
	buildMu  sync.Mutex
	building bool
	snapshot *sportsGuideSnapshot
}

// sportsChannelWord folds the spellings of one name part.
var sportsChannelWord = map[string]string{
	"one": "1", "two": "2", "three": "3", "four": "4", "five": "5", "six": "6", "seven": "7",
	"eight": "8", "nine": "9", "ten": "10", "extra": "xtra", "en": "english", "eng": "english",
	"fr": "french", "france": "french", "francais": "french",
}

// Words that do not tell offers of one channel apart.
var sportsChannelNoise = map[string]struct{}{
	"sport": {}, "sports": {}, "tv": {}, "channel": {}, "nm": {}, "mena": {}, "event": {}, "events": {},
	"only": {}, "live": {}, "exclusive": {},
}

var sportsChannelUHD = map[string]struct{}{"4k": {}, "uhd": {}, "2160p": {}, "3840p": {}}

// sportsChannelKey identifies a broadcaster channel across the provider's
// offers and the broadcaster's own spelling: "NM: beIN SP⚽RTS 3 XTRA ᴿᴬᵂ" and
// "beIN SPORTS XTRA 3" share a key, as do "NM: AL KASS THREE ᴴᴰ" and
// "Alkass 3". A brand's dedicated UHD channel ("4K: BEIN 4K ᵁᴴᴰ (EVENT ONLY)")
// keeps its 4K mark, unlike a numbered channel's 4K offer.
func sportsChannelKey(name string) string {
	// The Spanish distributor calls the Movistar feeds M+ and some copies
	// spell LaLiga as two words. Keep HDR and numbered feeds distinct.
	normalized := strings.ToLower(norm.NFKC.String(name))
	normalized = strings.ReplaceAll(normalized, "m+ laliga", "movistar laliga")
	normalized = strings.ReplaceAll(normalized, "dazn la liga", "dazn laliga")
	if strings.Contains(normalized, "movistar laliga") {
		normalized = strings.TrimSuffix(strings.TrimSpace(normalized), "( solo eventos)")
	}
	_, words := channelNameParts(normalized)
	tokens := make([]string, 0, len(words))
	uhd, numbered := false, false
	for index := 0; index < len(words); index++ {
		word := words[index]
		if word == "al" && index+1 < len(words) && words[index+1] == "kass" {
			word, index = "alkass", index+1
		}
		if folded := sportsChannelWord[word]; folded != "" {
			word = folded
		}
		if _, found := sportsChannelUHD[word]; found {
			uhd = true
			continue
		}
		if _, quality := channelQualityWord[word]; quality || word == "low" || word == "ultra" {
			continue
		}
		if _, noise := sportsChannelNoise[word]; noise {
			continue
		}
		if isFootballNumber(word) {
			numbered = true
		}
		tokens = append(tokens, word)
	}
	if len(tokens) == 0 {
		return ""
	}
	// Sky Sports Main Event is simulcast in UHD. A dedicated Sky UHD event
	// service has a different name and keeps its own guide identity.
	mainEvent := strings.Contains(normalized, "sky sports main event")
	if uhd && !numbered && !mainEvent {
		tokens = append(tokens, "4k")
	}
	sort.Strings(tokens)
	return strings.Join(tokens, "")
}

// An unlabelled offer may advertise an audio edition only in XMLTV. Prefer
// the matching broadcaster feed. The name-only schedule is a fallback if
// neither the broadcaster nor XMLTV supplies an edition schedule.
func sportsMediaLink(region, name, guide string, wanted map[string]struct{}) (link string, checkXMLTV bool) {
	base := sportsGuideLinkKey(region, sportsChannelKey(name))
	_, listed := wanted[base]
	stem, _, _ := strings.Cut(liveDirectoryGuideIdentity(guide), ".")
	for _, tag := range []struct{ suffix, language string }{{"en", "English"}, {"ar", "Arabic"}, {"fr", "French"}} {
		root, tagged := strings.CutSuffix(stem, tag.suffix)
		if !tagged || root != strings.ReplaceAll(liveDirectoryKey(name), " ", "") {
			continue
		}
		edition := sportsGuideLinkKey(region, sportsChannelKey(name+" "+tag.language))
		if _, ok := wanted[edition]; ok {
			return edition, false
		}
		if listed {
			return base, true
		}
	}
	if listed {
		return base, false
	}
	return "", false
}

// sportsCategoryRegion is a provider category's region prefix ("AR| BEIN
// SPORTS ᴺᴹ ⚽" is "AR").
func sportsCategoryRegion(category string) string {
	region, _, found := strings.Cut(norm.NFKC.String(category), "|")
	if !found {
		return ""
	}
	return strings.ToUpper(strings.TrimSpace(region))
}

func sportsGuideLinkKey(region, channelKey string) string { return region + "\x00" + channelKey }

func fallbackGuideLinkKey(region, channelKey string) string {
	return "fallback\x00" + region + "\x00" + channelKey
}

// fallbackChannelKey keeps word order, timeshift offsets (+1), glued "+" and
// distinguishing words ("live", "sport", "tv", "channel") that sportsChannelKey
// drops, so non-sports editions never collide ("Mezzo" vs "Mezzo Live",
// "Sky News" vs "Sky Sports News", "ITV4" vs "ITV 4 +1").
func fallbackChannelKey(name string, stripPrefix bool) string {
	key := strings.Join(liveDirectoryKeyTokens(name, stripPrefix), " ")
	switch key {
	case "tv2000":
		return "tv 2000"
	case "radio bremen tv":
		return "radio bremen"
	}
	return key
}

var fallbackRegionLanguage = map[string]string{
	"UK": "en", "IE": "en", "US": "en", "CA": "en", "AU": "en", "NZ": "en",
	"ES": "es", "FR": "fr", "DE": "de", "IT": "it", "PT": "pt", "AR": "ar",
}

var fallbackLanguageTags = []struct{ suffix, language string }{
	{"en", "english"}, {"ar", "arabic"}, {"fr", "french"},
	{"es", "spanish"}, {"de", "german"}, {"it", "italian"}, {"pt", "portuguese"},
}

var spanishOtherGuideEdition = regexp.MustCompile(`\b(?:loops?|bucles?|eventos?|int|intl|internacional(?:es)?|international|time[- ]?shifts?)\b`)

// The directory key drops package prefixes and event marks. Check those before
// treating the Spanish listing "24H TVE" as Movistar's domestic "24 Horas".
func spanish24HorasAlias(name, category, guideID string) bool {
	name, category = liveKindFold(name), liveKindFold(category)
	tag, _, tagged := strings.Cut(name, ":")
	if (tagged && strings.TrimSpace(tag) != "es") || liveDirectoryEventMark.MatchString(name) {
		return false
	}
	if liveKindRadioWord.MatchString(category) || liveKindEventCategory.MatchString(category) || liveKindLoopCategory(category) ||
		spanishOtherGuideEdition.MatchString(category) || liveDirectoryTimeshift.MatchString(category) {
		return false
	}
	if guideID == "" {
		return true
	}
	// An explicit ID for either spelling must identify the domestic service.
	stem, country, _ := strings.Cut(liveDirectoryGuideIdentity(guideID), ".")
	base := strings.TrimSuffix(stem, "es")
	return (country == "" || country == "es") && (base == "24htve" || base == "24horas")
}

// Tivify and Avatel list domestic Clan TVE as "Clan". The directory key
// removes the package tag and event marks, so check the original labels.
func spanishClanAlias(name, category, guideID string) bool {
	name = liveKindFold(name)
	if liveDirectoryEventMark.MatchString(name) || (guideID != "" && !strings.EqualFold(guideID, "ClanTVE.es")) {
		return false
	}
	tag, _, _ := strings.Cut(name, ":")
	_, pkg, _ := strings.Cut(liveKindFold(category), "|")
	switch strings.TrimSpace(pkg) {
	case "tivify", "tivify hd":
		return strings.TrimSpace(tag) == "es"
	case "avatel", "avatel raw":
		return strings.TrimSpace(tag) == "av"
	}
	return false
}

// Avatel writes Warner TV without a space. Match the Spanish package and
// edition before assigning the domestic schedule to either spelling.
func spanishWarnerTVMatches(category, name, key, guideID string) bool {
	category, name = liveKindFold(category), liveKindFold(name)
	if liveDirectoryEventMark.MatchString(name) || liveKindEventCategory.MatchString(category) || liveKindRadioWord.MatchString(category) ||
		liveKindLoopName(category) || spanishOtherGuideEdition.MatchString(category) || liveDirectoryTimeshift.MatchString(category) {
		return false
	}
	tag, _, tagged := strings.Cut(name, ":")
	if key == "warnertv" {
		_, pkg, _ := strings.Cut(category, "|")
		pkg = strings.TrimSpace(pkg)
		if strings.TrimSpace(tag) != "av" || (pkg != "avatel" && pkg != "avatel raw") {
			return false
		}
	} else if tagged {
		switch strings.TrimSpace(tag) {
		case "es", "tv", "go", "m+", "av":
		default:
			return false
		}
	}
	if guideID == "" {
		return true
	}
	stem, country, _ := strings.Cut(liveDirectoryGuideIdentity(guideID), ".")
	return (country == "" || country == "es") && (stem == "warnertv" || stem == "warnertves")
}

// The directory key strips source tags. For Sky's three national cinema
// services, keep an explicit foreign tag or edition-specific XMLTV ID apart.
func ukCinemaEditionMatches(key, name, guideID string) bool {
	var skyStem string
	switch key {
	case "sky cinema animation":
		skyStem = "skyanimation"
	case "sky cinema family":
		skyStem = "skyfamily"
	case "sky cinema thriller":
		skyStem = "skythriller"
	default:
		return true
	}
	name = liveKindFold(name)
	tag, _, tagged := strings.Cut(name, ":")
	if (tagged && strings.TrimSpace(tag) != "uk") || liveDirectoryEventMark.MatchString(name) {
		return false
	}
	if guideID == "" {
		return true
	}
	stem, country, _ := strings.Cut(liveDirectoryGuideIdentity(guideID), ".")
	if country != "" && country != "uk" && country != "gb" {
		return false
	}
	// Sky's own three service names omit "Cinema". Accept that spelling in
	// the guide ID only after the full catalog channel name matched.
	stem = strings.TrimSuffix(stem, "en")
	return stem == strings.ReplaceAll(key, " ", "") || stem == skyStem
}

var italianCinemaOtherEdition = regexp.MustCompile(`\b(?:edt|time[- ]?shift(?:ed|s)?|regional[ei]?|international|internazional[ei])\b`)

// The catalog name key drops prefixes and event marks. A shifted or foreign
// copy can also be identified only by its category or XMLTV ID.
func italianCinemaEditionMatches(category, name, compact, guideID string) bool {
	category, name = liveKindFold(category), liveKindFold(name)
	tag, _, tagged := strings.Cut(name, ":")
	if (tagged && strings.TrimSpace(tag) != "it") || liveDirectoryEventMark.MatchString(name) ||
		italianCinemaOtherEdition.MatchString(category) || liveDirectoryTimeshift.MatchString(category) {
		return false
	}
	if guideID == "" {
		return true
	}
	stem, country, _ := strings.Cut(liveDirectoryGuideIdentity(guideID), ".")
	return (country == "" || country == "it") && strings.TrimSuffix(stem, "it") == compact
}

// fallbackMediaLink matches a live channel to a non-sports broadcaster edition
// strictly within its region. Offers carrying a usable XMLTV id always require
// an XMLTV lookup so real provider schedules are never overwritten.
func fallbackMediaLink(category, name, guide string, wanted map[string]struct{}) (link string, checkXMLTV bool) {
	region := sportsCategoryRegion(category)
	if len(wanted) == 0 || region == "" {
		return "", false
	}
	key := fallbackChannelKey(name, true)
	if key == "" {
		return "", false
	}
	guideID := guideChannelKey(Media{Name: name, EPGChannelID: guide})
	needsXMLTV := guideID != ""
	compact := strings.ReplaceAll(key, " ", "")
	stem, _, _ := strings.Cut(liveDirectoryGuideIdentity(guide), ".")
	for _, tag := range fallbackLanguageTags {
		root, tagged := strings.CutSuffix(stem, tag.suffix)
		if !tagged || root != compact {
			continue
		}
		edition := fallbackGuideLinkKey(region, key+" "+tag.language)
		if _, ok := wanted[edition]; ok {
			return edition, needsXMLTV
		}
		// Never attach a region's default-language edition to an offer whose
		// XMLTV id explicitly identifies another language.
		if expected := fallbackRegionLanguage[region]; expected != "" && tag.suffix != expected {
			return "", false
		}
	}
	if region == "ES" && key == "24h tve" && spanish24HorasAlias(name, category, guideID) {
		key = "24 horas"
	}
	if region == "ES" && (key == "warner tv" || key == "warnertv") {
		if !spanishWarnerTVMatches(category, name, key, guideID) {
			return "", false
		}
		key = "warner tv"
	}
	base := fallbackGuideLinkKey(region, key)
	if _, ok := wanted[base]; ok {
		if region == "IT" && (key == "canale 20" || key == "cine 34") && !italianCinemaEditionMatches(category, name, compact, guideID) {
			return "", false
		}
		if region == "UK" && !ukCinemaEditionMatches(key, name, guideID) {
			return "", false
		}
		return base, needsXMLTV
	}
	if region == "ES" && key == "clan" && spanishClanAlias(name, category, guideID) {
		alias := fallbackGuideLinkKey(region, "clan tve")
		if _, ok := wanted[alias]; ok {
			return alias, needsXMLTV
		}
	}
	return "", false
}

// SportsGuideProgrammes reads the stored sports guide in a window, from
// sources refreshed recently enough to trust.
func (s *Store) SportsGuideProgrammes(ctx context.Context, from, to, freshAfter time.Time) ([]sportsGuideProgramme, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT source, channel_name, regions, start_at, end_at, title, competition, live, fallback
		FROM sports_guide_programmes
		WHERE end_at>? AND start_at<? AND observed_at>=?
		ORDER BY source, channel_name, start_at`,
		from.UnixMilli(), to.UnixMilli(), freshAfter.UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []sportsGuideProgramme
	for rows.Next() {
		var programme sportsGuideProgramme
		var regions string
		var startAt, endAt int64
		if err := rows.Scan(&programme.Source, &programme.ChannelName, &regions, &startAt, &endAt,
			&programme.Title, &programme.Competition, &programme.Live, &programme.Fallback); err != nil {
			return nil, err
		}
		for _, region := range strings.Split(regions, ",") {
			if region = strings.TrimSpace(region); region != "" {
				programme.Regions = append(programme.Regions, region)
			}
		}
		programme.StartAt, programme.EndAt = time.UnixMilli(startAt).UTC(), time.UnixMilli(endAt).UTC()
		out = append(out, programme)
	}
	return out, rows.Err()
}

// sportsRegionChannels returns the visible live channels in the regions'
// categories, keyed by region and broadcaster channel key.
func (s *Store) sportsRegionChannels(ctx context.Context, regions []string, sportsWanted, fallbackWanted map[string]struct{}, skipXMLTV func(Media) bool, now time.Time) (map[string][]sportsLinkedChannel, error) {
	out := make(map[string][]sportsLinkedChannel)
	if len(regions) == 0 {
		return out, nil
	}
	clauses := make([]string, 0, len(regions))
	args := []any{defaultProviderID}
	for _, region := range regions {
		clauses = append(clauses, "c.name LIKE ?")
		args = append(args, region+"|%")
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT m.id, m.remote_id, m.name, m.logo_url, m.epg_channel_id, m.channel_number,
			m.has_catchup, m.catchup_days, c.name,
			COALESCE(c.group_sort_order, 999), COALESCE(c.sort_order, 999999)
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		JOIN categories c
			ON c.provider_id=m.provider_id AND c.generation=p.generation
			AND c.type=m.type AND c.remote_id=m.category_remote_id
		WHERE m.provider_id=? AND m.type='LIVE' AND m.generation=p.generation
			AND m.hidden=0 AND m.locked=0 AND c.hidden=0 AND c.locked=0
			AND (`+strings.Join(clauses, " OR ")+`)`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	fallback := map[string][]sportsLinkedChannel{}
	var checkIDs []string
	for rows.Next() {
		var channel sportsLinkedChannel
		var hasCatchup, catchupDays int
		var categoryName string
		if err := rows.Scan(&channel.ID, &channel.RemoteID, &channel.Name, &channel.LogoURL, &channel.GuideKey,
			&channel.ChannelNumber, &hasCatchup, &catchupDays, &categoryName,
			&channel.GroupSort, &channel.CategorySort); err != nil {
			return nil, err
		}
		if strings.HasPrefix(strings.TrimSpace(channel.Name), "#") {
			continue // a section separator row, not a channel
		}
		region := sportsCategoryRegion(categoryName)
		link, checkXMLTV := sportsMediaLink(region, channel.Name, channel.GuideKey, sportsWanted)
		if link == "" {
			// ARD's Bremen listing is the regional TV station. An explicitly
			// labelled audio service must keep its own schedule.
			if region == "DE" && liveKindRadioWord.MatchString(categoryName) && fallbackChannelKey(channel.Name, true) == "radio bremen" {
				continue
			}
			link, checkXMLTV = fallbackMediaLink(categoryName, channel.Name, channel.GuideKey, fallbackWanted)
		}
		if link == "" {
			continue
		}
		channel.media = Media{
			ID: channel.ID, RemoteID: channel.RemoteID, Type: ContentLive, Name: channel.Name,
			EPGChannelID: channel.GuideKey, HasCatchup: hasCatchup != 0, CatchupDays: catchupDays,
		}
		if checkXMLTV {
			fallback[link] = append(fallback[link], channel)
			checkIDs = append(checkIDs, channel.ID)
		} else {
			out[link] = append(out[link], channel)
		}
	}
	if err := rows.Err(); err != nil || len(checkIDs) == 0 {
		return out, err
	}
	// Only the small set of ambiguous offers needs an XMLTV lookup.
	guide, err := s.GuideStatus(ctx, defaultProviderID)
	if err != nil {
		return nil, err
	}
	hasXMLTV := map[string]bool{}
	if guide != nil {
		for ids := range slices.Chunk(checkIDs, maximumNowNextIDs) {
			schedules, err := s.GuideNowNext(ctx, guide.Generation, ids, now)
			if err != nil {
				return nil, err
			}
			for _, schedule := range schedules {
				if skipXMLTV != nil && skipXMLTV(schedule.media) {
					continue
				}
				_, hasXMLTV[schedule.media.ID] = nowNextFor(schedule, now)
			}
		}
	}
	for link, channels := range fallback {
		for _, channel := range channels {
			if !hasXMLTV[channel.ID] {
				out[link] = append(out[link], channel)
			}
		}
	}
	return out, nil
}

// sportsGuide returns the current snapshot. The first read builds it; later
// reads keep serving it while one background rebuild replaces it every few
// minutes. A failed rebuild keeps the previous snapshot.
func (s *Service) sportsGuide(ctx context.Context, now time.Time) *sportsGuideSnapshot {
	cache := &s.sportsGuideCache
	cache.mu.Lock()
	current := cache.snapshot
	if current != nil {
		if now.Sub(current.builtAt) >= sportsGuideRefresh && !cache.building {
			cache.building = true
			go s.rebuildSportsGuide()
		}
		cache.mu.Unlock()
		return current
	}
	cache.mu.Unlock()
	cache.buildMu.Lock()
	defer cache.buildMu.Unlock()
	cache.mu.Lock()
	current = cache.snapshot
	cache.mu.Unlock()
	if current != nil {
		return current
	}
	built, err := s.buildSportsGuide(ctx, now)
	if err != nil {
		log.Printf("sports guide unavailable: %v", redactError(err))
		return nil
	}
	cache.mu.Lock()
	cache.snapshot = built
	cache.mu.Unlock()
	return built
}

func (s *Service) rebuildSportsGuide() {
	cache := &s.sportsGuideCache
	defer func() {
		cache.mu.Lock()
		cache.building = false
		cache.mu.Unlock()
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	built, err := s.buildSportsGuide(ctx, time.Now().UTC())
	if err != nil {
		log.Printf("sports guide refresh failed: %v", redactError(err))
		return
	}
	cache.mu.Lock()
	cache.snapshot = built
	cache.mu.Unlock()
}

func (s *Service) buildSportsGuide(ctx context.Context, now time.Time) (*sportsGuideSnapshot, error) {
	programmes, err := s.store.SportsGuideProgrammes(ctx, now.Add(-sportsGuideKeepPast), now.Add(sportsGuideKeepFuture), now.Add(-sportsGuideMaximumAge))
	if err != nil {
		return nil, err
	}
	snapshot := &sportsGuideSnapshot{
		builtAt:    now,
		programmes: make(map[sportsGuideChannelRef][]sportsGuideProgramme),
		channels:   make(map[sportsGuideChannelRef][]sportsLinkedChannel),
		byMedia:    make(map[string]sportsGuideChannelRef),
	}
	regionSet := make(map[string]struct{})
	refRegions := make(map[sportsGuideChannelRef][]string)
	for _, programme := range programmes {
		ref := sportsGuideChannelRef{Source: programme.Source, ChannelName: programme.ChannelName, Fallback: programme.Fallback}
		snapshot.programmes[ref] = append(snapshot.programmes[ref], programme)
		refRegions[ref] = programme.Regions
		for _, region := range programme.Regions {
			regionSet[region] = struct{}{}
		}
	}
	if len(snapshot.programmes) == 0 {
		return snapshot, nil
	}
	regions := make([]string, 0, len(regionSet))
	for region := range regionSet {
		regions = append(regions, region)
	}
	sort.Strings(regions)
	sportsWanted := make(map[string]struct{})
	fallbackWanted := make(map[string]struct{})
	for ref, regions := range refRegions {
		if ref.Fallback {
			key := fallbackChannelKey(ref.ChannelName, false)
			if key == "" {
				continue
			}
			for _, region := range regions {
				fallbackWanted[fallbackGuideLinkKey(region, key)] = struct{}{}
			}
			continue
		}
		key := sportsChannelKey(ref.ChannelName)
		if key == "" {
			continue
		}
		for _, region := range regions {
			sportsWanted[sportsGuideLinkKey(region, key)] = struct{}{}
		}
	}
	byLink, err := s.store.sportsRegionChannels(ctx, regions, sportsWanted, fallbackWanted, s.conflictingCoastGuide, now)
	if err != nil {
		return nil, err
	}
	refs := make([]sportsGuideChannelRef, 0, len(refRegions))
	for ref := range refRegions {
		refs = append(refs, ref)
	}
	sort.Slice(refs, func(i, j int) bool {
		if refs[i].Fallback != refs[j].Fallback {
			return !refs[i].Fallback // authoritative sports overrides precede fill-only guides
		}
		if refs[i].Source != refs[j].Source {
			return refs[i].Source < refs[j].Source
		}
		return refs[i].ChannelName < refs[j].ChannelName
	})
	for _, ref := range refs {
		var key string
		if ref.Fallback {
			key = fallbackChannelKey(ref.ChannelName, false)
		} else {
			key = sportsChannelKey(ref.ChannelName)
		}
		if key == "" {
			continue
		}
		for _, region := range refRegions[ref] {
			link := sportsGuideLinkKey(region, key)
			if ref.Fallback {
				link = fallbackGuideLinkKey(region, key)
			}
			for _, channel := range byLink[link] {
				if _, linked := snapshot.byMedia[channel.ID]; linked {
					continue // the first source wins
				}
				snapshot.byMedia[channel.ID] = ref
				snapshot.channels[ref] = append(snapshot.channels[ref], channel)
			}
		}
	}
	return snapshot, nil
}

// sportsGuideTitle splits beIN's "Everton vs Coventry City - English Premier
// League 2026/2027" into the programme and its context.
func sportsGuideTitle(title string) (string, string) {
	head, tail, found := strings.Cut(title, " - ")
	head, tail = strings.TrimSpace(head), strings.TrimSpace(tail)
	if !found || head == "" || tail == "" {
		return strings.TrimSpace(title), ""
	}
	return head, tail
}

// guideProgrammes converts one channel's broadcaster guide rows to guide rows.
// Generic non-sports fallback sources keep the publisher's full title intact
// rather than splitting on beIN's " - " match/competition separator.
func (programmes sportsGuideRows) guideProgrammes(channelKey string, fallback bool) []guideProgramme {
	out := make([]guideProgramme, 0, len(programmes))
	for _, programme := range programmes {
		if fallback {
			out = append(out, guideProgramme{
				ChannelKey: channelKey, StartAt: programme.StartAt, EndAt: programme.EndAt,
				Title: strings.TrimSpace(programme.Title),
			})
			continue
		}
		title, detail := sportsGuideTitle(programme.Title)
		parts := make([]string, 0, 3)
		if programme.Live {
			parts = append(parts, "Live")
		}
		if detail != "" {
			parts = append(parts, detail)
		} else if programme.Competition != "" && !strings.EqualFold(programme.Competition, title) {
			parts = append(parts, programme.Competition)
		}
		out = append(out, guideProgramme{
			ChannelKey: channelKey, StartAt: programme.StartAt, EndAt: programme.EndAt,
			Title: title, Description: strings.Join(parts, " · "),
		})
	}
	return out
}

type sportsGuideRows []sportsGuideProgramme

func (snapshot *sportsGuideSnapshot) isFallback(id string) bool {
	if snapshot == nil {
		return false
	}
	ref, linked := snapshot.byMedia[id]
	return linked && ref.Fallback
}

// programsFor returns a linked channel's schedule as API programs.
func (snapshot *sportsGuideSnapshot) programsFor(media Media, now time.Time) ([]Program, bool) {
	if snapshot == nil {
		return nil, false
	}
	ref, linked := snapshot.byMedia[media.ID]
	if !linked {
		return nil, false
	}
	channelKey := guideChannelKey(media)
	if ref.Fallback {
		// Scope fallback ids to publisher and edition so distinct publishers
		// never collide with each other or with XMLTV keys, and an explicit
		// "+1" broadcaster service is never double-shifted by timeshiftOf.
		channelKey = "broadcaster:" + ref.Source + ":" + ref.ChannelName
		media.EPGChannelID = channelKey
	} else if channelKey == "" {
		channelKey = "sports:" + ref.Source + ":" + ref.ChannelName
	}
	return guideProgramsForMedia(media, sportsGuideRows(snapshot.programmes[ref]).guideProgrammes(channelKey, ref.Fallback), now), true
}

// linkedMedia returns the media a snapshot links, with catch-up fields from
// the channel index, so callers holding only an id can build programs.
func (snapshot *sportsGuideSnapshot) linkedMedia(id string) (Media, bool) {
	if snapshot == nil {
		return Media{}, false
	}
	ref, linked := snapshot.byMedia[id]
	if !linked {
		return Media{}, false
	}
	for _, channel := range snapshot.channels[ref] {
		if channel.ID == id {
			return channel.media, true
		}
	}
	return Media{}, false
}

// sportsNowNext answers now/next for linked ids.
func (snapshot *sportsGuideSnapshot) nowNext(ids []string, now time.Time) map[string]NowNextItem {
	out := make(map[string]NowNextItem)
	for _, id := range ids {
		media, linked := snapshot.linkedMedia(id)
		if !linked {
			continue
		}
		programs, _ := snapshot.programsFor(media, now)
		item := NowNextItem{MediaID: id}
		for _, program := range programs {
			program := program
			switch {
			case item.Now == nil && item.Next == nil && program.NowPlaying:
				item.Now = &program
			case item.Next == nil && program.StartAt != nil && program.StartAt.After(now):
				item.Next = &program
			}
		}
		if item.Now != nil || item.Next != nil {
			out[id] = item
		}
	}
	return out
}

// serveSportsGuidePrograms answers /programs for an authoritative sports guide
// channel. The broadcaster's own schedule wins over the provider guide and its
// per-channel listing.
func (s *Service) serveSportsGuidePrograms(w http.ResponseWriter, r *http.Request, media Media, limit int, now time.Time) bool {
	snapshot := s.sportsGuide(r.Context(), now)
	if snapshot.isFallback(media.ID) {
		return false
	}
	programs, linked := snapshot.programsFor(media, now)
	if !linked || len(programs) == 0 {
		return false
	}
	writeEPGPrograms(w, sportsGuideCacheHeader, "", limitPrograms(programs, limit, now))
	return true
}

// serveFallbackGuidePrograms answers /programs from a non-sports broadcaster
// schedule only after the provider guide has no real unended programmes.
func (s *Service) serveFallbackGuidePrograms(w http.ResponseWriter, r *http.Request, media Media, limit int, now time.Time) bool {
	snapshot := s.sportsGuide(r.Context(), now)
	if !snapshot.isFallback(media.ID) {
		return false
	}
	programs, linked := snapshot.programsFor(media, now)
	if !linked || len(programs) == 0 {
		return false
	}
	writeEPGPrograms(w, broadcasterGuideCacheHeader, "", limitPrograms(programs, limit, now))
	return true
}
