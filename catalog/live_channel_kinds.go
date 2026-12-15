package main

import (
	"context"
	"database/sql"
	"fmt"
	"log"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"golang.org/x/text/unicode/norm"
)

// Large provider lineups list far more than broadcast channels: "24/7" loops
// of one show, streaming libraries dressed as channels ("NETFLIX SERIES 4K",
// "PRIME: BAYWATCH"), relax scenery, radio, and pay-per-view slots that only
// carry a match now and then. Live recommendations need to tell them apart, and
// no provider field says which is which. The catalog therefore labels every
// live channel after each publish and guide import, from evidence that only the
// whole catalog has: a channel with a varied published schedule (or another copy
// of it with one) is a real channel; a channel named after a series or film in
// this catalog's library, inside a shows or free-streaming category, replays it.
// Clients use the label; nothing is hidden from browsing or search.
const (
	liveKindLinear      = "linear"
	liveKindEvent       = "event"
	liveKindLoop        = "loop"
	liveKindAmbient     = "ambient"
	liveKindRadio       = "radio"
	liveKindAdult       = "adult"
	liveKindPlaceholder = "placeholder"
	liveKindUnknown     = "unknown"
)

var liveChannelKinds = []string{
	liveKindLinear, liveKindEvent, liveKindLoop, liveKindAmbient,
	liveKindRadio, liveKindAdult, liveKindPlaceholder, liveKindUnknown,
}

// liveKindSelectColumn follows liveOffAirSelectColumn in mediaSelectColumns.
const liveKindSelectColumn = `CASE WHEN m.type='LIVE' THEN (SELECT lk.kind FROM live_channel_kinds lk WHERE lk.media_id=m.id) END`

// A schedule with at least this many programmes and distinct titles is a real
// channel's. A guide that repeats one title ("LaLiga TV", "No information") is
// neither evidence of a real channel nor of a loop.
const (
	liveKindVariedProgrammes = 4
	liveKindVariedTitles     = 3
)

// A category is a loop category when its decided members are overwhelmingly
// loops; its undecided members then are too. "CINEMA TV SHOWS" lists 313 shows,
// most named after library series, and some under names the library lacks.
const (
	liveKindCategoryMinimumLoops  = 10
	liveKindCategoryMaximumLinear = 2
	liveKindCategoryLoopShare     = 0.8
	liveKindRefreshTimeout        = 5 * time.Minute
	liveKindWriteBatch            = 400
	liveKindTitleMinimumRunes     = 4
)

var (
	liveKindDivider     = regexp.MustCompile(`^\s*(#{2,}|[=*★~]{3,})`)
	liveKindEmptySlot   = regexp.MustCompile(`(?i)\bno\s+event\b|^\s*end(ed)?\s*\|`)
	liveKindNotLoop     = regexp.MustCompile(`(?i)\bnot\s*24\s*/\s*7`)
	liveKindLoopToken   = regexp.MustCompile(`(?i)(^|[^\d/])(24\s*/\s*7|7\s*/\s*24)($|[^\d/])|\b24-7\b|\bnon-?stop\b|\bmarathon\b`)
	liveKindSeason      = regexp.MustCompile(`(?i)\b(sezon|season|saison|staffel|temporada|stagione)\s*\d|\bs\d{1,2}\b`)
	liveKindAmbientWord = regexp.MustCompile(`(?i)\b(relax|fireplace|aquarium|ambient|ambience|slow\s*tv|screensaver|scenic|lofi|lo-fi)\b`)
	liveKindRadioWord   = regexp.MustCompile(`(?i)\b(radio|radyo|fm)\b`)
	liveKindScreenWord  = regexp.MustCompile(`(?i)\b(tv|tele|télé|televizija|television|televisión|televizyon|channel|kanal)\b`)
	liveKindAdultWord   = regexp.MustCompile(`(?i)\b(adult|adults|xxx)\b|18\+`)
	// Services without linear channels of their own: a "channel" named after
	// one replays its library.
	liveKindOnDemand = regexp.MustCompile(`(?i)\bnetflix\b|\bdisney\s*(\+|plus\b)|\bapple\s*(tv\s*)?(\+|plus\b)|\bhulu\b|` +
		`\bhbo\s*max\b|\bparamount\s*(\+|plus\b)|\bshahid\b|\biplayer\s*series\b|\bstarzplay\b|\bosn\s*\+|` +
		`\bcinemania\b|\bprime\s*video\b|\bviu\b|\bwatch\s*it\b|\bcrunchyroll\b|\btod\s*tv\b|^\s*cm\s`)
	// Free ad-supported services mix real stations with single-show channels.
	liveKindFreeStreaming = regexp.MustCompile(`(?i)\b(tubi|pluto|roku|plex|samsung\s*tv\s*plus|rakuten|freevee|xumo|prime)\b|^\s*rk\s*:`)
	liveKindShowsCategory = regexp.MustCompile(`(?i)\b(tv\s*shows|series|serie|seriale|diziler|dizi|ondemand|on\s*demand|filme|films?|movies|cinema\s*tv)\b`)
	liveKindEventCategory = regexp.MustCompile(`(?i)\bppv\b|\bevents?\b|\(event`)
	liveKindEventName     = regexp.MustCompile(`(?i)\(\s*(live[-\s]*)?event|event\s*only`)
	liveKindSport         = regexp.MustCompile(`(?i)\b(sport|sports|football|soccer|nfl|nba|nhl|mlb|milb|ufc|wwe|epl|uefa|f1|formula|` +
		`racing|tennis|golf|cricket|rugby|boxing|dazn|espn|bein|bundesliga|laliga|liga|serie\s*a|ligue|premier\s*league|` +
		`champions|ncaa|btn)\b`)
	liveKindMatchName = regexp.MustCompile(`(?i)\bvs?\.?\s|\s@\s|\d{1,2}:\d{2}`)
	// A source tag ends at the first colon: "UK:", "MT-VIP:", "C+:", "AT&T:".
	liveKindSourceTag    = regexp.MustCompile(`^\s*[^:|]{1,12}:\s*`)
	liveKindQualityToken = regexp.MustCompile(`^(\d{3,4}p|\d{2,3}fps|h26[45]|hq|ultra|dolby|audio|backup|multi|nm)$`)
)

type liveKindInput struct {
	MediaID    string
	RemoteID   string
	ProviderID int64
	Name       string
	Category   string
	GuideKey   string
	Programmes int
	Titles     int
	// Read for the live directory (live_directory.go); the classifier
	// ignores them.
	CatalogSync   int64
	CategoryGroup string
	CategorySort  int
	LogoURL       string
	ChannelNumber int
	HasCatchup    bool
	Locked        bool
	Health        string
	Hidden        bool
	VideoWidth    int
	VideoHeight   int
}

type liveKindDecision struct {
	Kind   string
	Reason string
}

func liveKindFold(value string) string {
	return strings.ToLower(norm.NFKC.String(value))
}

func liveKindLoopName(folded string) bool {
	return !liveKindNotLoop.MatchString(folded) && liveKindLoopToken.MatchString(folded)
}

func (in liveKindInput) variedGuide() bool {
	return in.Programmes >= liveKindVariedProgrammes && in.Titles >= liveKindVariedTitles
}

// liveKindTitleKey is a channel or library title reduced to its words, without
// a channel's source prefix ("PRIME:") or quality labels ("4K", "ᴿᴬᵂ").
func liveKindTitleKey(words []string) string {
	kept := make([]string, 0, len(words))
	for _, word := range words {
		if _, quality := channelQualityWord[word]; !quality {
			kept = append(kept, word)
		}
	}
	key := strings.Join(kept, " ")
	if len([]rune(strings.ReplaceAll(key, " ", ""))) < liveKindTitleMinimumRunes {
		return ""
	}
	return key
}

// liveKindChannelWords are a channel name's words after its source tag.
func liveKindChannelWords(name string) []string {
	folded := liveKindFold(strings.ReplaceAll(name, "⚽", "o"))
	return normalizedFootballWords(liveKindSourceTag.ReplaceAllString(folded, ""))
}

func liveKindChannelTitleKey(name string) string {
	return liveKindTitleKey(liveKindChannelWords(name))
}

// liveKindBaseName names one broadcaster channel across its copies: "UK: TNT
// SPORTS 1 ᴴᴰ ◉", "VIP: TNT SPORTS 1 ᴿᴬᵂ ⁵⁰ FPS" and "C+: TNT SPORTS 1 (720P)"
// are all "tnt sport 1".
func liveKindBaseName(name string) string {
	words := liveKindChannelWords(name)
	base := make([]string, 0, len(words))
	for _, word := range words {
		if _, quality := channelQualityWord[word]; quality || liveKindQualityToken.MatchString(word) {
			continue
		}
		if word == "sports" {
			word = "sport"
		}
		base = append(base, word)
	}
	return strings.Join(base, " ")
}

func liveKindLibraryTitleKey(name string) string {
	return liveKindTitleKey(normalizedFootballWords(parseProviderIdentityTitle(name).CanonicalTitle))
}

// liveKindVariedBaseNames are the channels that publish a varied schedule
// under some copy. Another copy without a guide ("FR: TV5 4K" beside an "FR:
// TV5" with one) is the same real channel.
func liveKindVariedBaseNames(inputs []liveKindInput) map[string]struct{} {
	varied := make(map[string]struct{})
	for _, in := range inputs {
		if !in.variedGuide() || liveKindLoopName(liveKindFold(in.Name)) {
			continue
		}
		if base := liveKindBaseName(in.Name); base != "" {
			varied[base] = struct{}{}
		}
	}
	return varied
}

// classifyLiveChannel decides one channel from its own name, category and
// guide, the catalog's real channels, and the library titles found among live
// channel names. Earlier rules are the more specific evidence.
func classifyLiveChannel(in liveKindInput, varied, libraryTitles map[string]struct{}) liveKindDecision {
	name, category := liveKindFold(in.Name), liveKindFold(in.Category)
	bare := strings.Join(liveKindChannelWords(in.Name), " ")
	sport := liveKindSport.MatchString(category) || liveKindSport.MatchString(name)
	switch {
	case liveKindDivider.MatchString(in.Name) || liveKindEmptySlot.MatchString(name):
		return liveKindDecision{liveKindPlaceholder, "divider-or-empty-slot"}
	case liveKindAdultWord.MatchString(category):
		return liveKindDecision{liveKindAdult, "adult-category"}
	case liveKindRadioWord.MatchString(category):
		return liveKindDecision{liveKindRadio, "radio-category"}
	// Joyn and Prime list the regional TV service as simply "Radio Bremen".
	// The broadcaster's audio stations have their own names.
	case liveKindRadioWord.MatchString(name) && liveDirectoryRegion(in.Category) == "DE" &&
		fallbackChannelKey(in.Name, true) == "radio bremen":
		return liveKindDecision{liveKindLinear, "regional-tv-service"}
	case in.GuideKey == "" && liveKindRadioWord.MatchString(name) && !liveKindScreenWord.MatchString(name):
		return liveKindDecision{liveKindRadio, "radio-name"}
	case liveKindLoopName(name):
		// A PPV listing can name a sporting marathon or advertise 24/7 coverage
		// while its title still identifies a specific match or scheduled start.
		if sport && liveKindEventCategory.MatchString(category) && liveKindMatchName.MatchString(name) {
			return liveKindDecision{liveKindEvent, "event-slot"}
		}
		return liveKindDecision{liveKindLoop, "24/7-name"}
	case in.variedGuide():
		return liveKindDecision{liveKindLinear, "varied-guide"}
	}
	// Another copy's schedule outranks the category: "AR| 24/7 ᴺᴹ" lists the
	// real Sky Cinema channels.
	if base := liveKindBaseName(in.Name); base != "" {
		if _, found := varied[base]; found {
			return liveKindDecision{liveKindLinear, "copy-has-varied-guide"}
		}
	}
	switch {
	// "24/7 CINEMA PPV" and "24/7 SKY GO FILME PPV" are movie loops sold as
	// pay-per-view; a 24/7 category holding a live match is not.
	case liveKindLoopName(category) && !sport && !liveKindMatchName.MatchString(name):
		return liveKindDecision{liveKindLoop, "24/7-category"}
	case liveKindEventCategory.MatchString(category) || liveKindEventName.MatchString(name) ||
		(liveKindSport.MatchString(category) && liveKindMatchName.MatchString(name)):
		return liveKindDecision{liveKindEvent, "event-slot"}
	case liveKindAmbientWord.MatchString(name) || liveKindAmbientWord.MatchString(category):
		return liveKindDecision{liveKindAmbient, "ambient"}
	case liveKindSeason.MatchString(bare):
		return liveKindDecision{liveKindLoop, "season-in-name"}
	case liveKindOnDemand.MatchString(name) || (liveKindOnDemand.MatchString(category) && !sport):
		return liveKindDecision{liveKindLoop, "on-demand-service"}
	}
	key := liveKindChannelTitleKey(in.Name)
	_, libraryTitle := libraryTitles[key]
	libraryTitle = libraryTitle && key != ""
	freeStreaming := liveKindFreeStreaming.MatchString(name) || liveKindFreeStreaming.MatchString(category)
	switch {
	case libraryTitle && !sport && (freeStreaming || liveKindShowsCategory.MatchString(category)):
		return liveKindDecision{liveKindLoop, "library-title-in-shows-category"}
	case liveKindLoopName(category):
		return liveKindDecision{liveKindLoop, "24/7-category"}
	case in.GuideKey != "":
		return liveKindDecision{liveKindLinear, "guide-id"}
	}
	return liveKindDecision{liveKindUnknown, "no-evidence"}
}

// liveKindLoopCategory is a category name that can hold a library replayed as
// channels. Only such a category passes its loops on to undecided members; a
// country category with many 24/7 loops ("MA| MALTA VIP") still lists real
// channels whose copies publish no guide.
func liveKindLoopCategory(category string) bool {
	folded := liveKindFold(category)
	return liveKindShowsCategory.MatchString(folded) || liveKindOnDemand.MatchString(folded) ||
		liveKindFreeStreaming.MatchString(folded) || liveKindLoopName(folded)
}

// classifyLiveChannels labels every input. A shows category whose decided
// members are overwhelmingly loops labels its undecided members loops as well.
func classifyLiveChannels(inputs []liveKindInput, libraryTitles map[string]struct{}) map[string]liveKindDecision {
	varied := liveKindVariedBaseNames(inputs)
	decisions := make(map[string]liveKindDecision, len(inputs))
	type categoryKey struct {
		provider int64
		name     string
	}
	type votes struct{ loops, linear int }
	categories := make(map[categoryKey]*votes)
	for _, in := range inputs {
		decision := classifyLiveChannel(in, varied, libraryTitles)
		decisions[in.MediaID] = decision
		key := categoryKey{in.ProviderID, in.Category}
		if categories[key] == nil {
			categories[key] = &votes{}
		}
		switch decision.Kind {
		case liveKindLoop:
			categories[key].loops++
		case liveKindLinear:
			categories[key].linear++
		}
	}
	for _, in := range inputs {
		decision := decisions[in.MediaID]
		if decision.Kind != liveKindUnknown || !liveKindLoopCategory(in.Category) {
			continue
		}
		v := categories[categoryKey{in.ProviderID, in.Category}]
		if v.loops >= liveKindCategoryMinimumLoops && v.linear <= liveKindCategoryMaximumLinear &&
			float64(v.loops) >= liveKindCategoryLoopShare*float64(v.loops+v.linear) {
			decisions[in.MediaID] = liveKindDecision{liveKindLoop, "loop-category"}
		}
	}
	return decisions
}

// loadLiveKindInputs reads every current live channel with its category name
// and its published guide's programme and distinct-title counts.
func (s *Store) loadLiveKindInputs(ctx context.Context) ([]liveKindInput, error) {
	type guideStats struct {
		programmes int
		titles     []string
	}
	type guideKey struct {
		provider int64
		channel  string
	}
	guides := make(map[guideKey]*guideStats)
	rows, err := s.db.QueryContext(ctx, `
		SELECT g.provider_id, g.channel_key, g.title
		FROM epg_guide_programmes g
		JOIN epg_guide_state s ON s.provider_id=g.provider_id AND s.generation=g.generation`)
	if err != nil {
		return nil, fmt.Errorf("read guide programmes: %w", err)
	}
	for rows.Next() {
		var provider int64
		var channel, title string
		if err := rows.Scan(&provider, &channel, &title); err != nil {
			_ = rows.Close()
			return nil, err
		}
		title = strings.ToLower(strings.TrimSpace(title))
		if title == "" || guidePlaceholderTitle.MatchString(title) {
			continue
		}
		key := guideKey{provider, channel}
		stats := guides[key]
		if stats == nil {
			stats = &guideStats{}
			guides[key] = stats
		}
		stats.programmes++
		if len(stats.titles) < liveKindVariedTitles && !slices.Contains(stats.titles, title) {
			stats.titles = append(stats.titles, title)
		}
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	rows, err = s.db.QueryContext(ctx, `
		SELECT m.id, m.remote_id, m.provider_id, m.name, COALESCE(c.name, ''), m.epg_channel_id,
			COALESCE(c.group_id, ''), COALESCE(c.sort_order, 0), m.logo_url, m.channel_number,
			m.has_catchup, CASE WHEN m.locked=1 OR c.locked=1 THEN 1 ELSE 0 END, COALESCE(sc.status, 'unknown'),
			CASE WHEN m.hidden=1 OR c.hidden=1 OR (m.category_remote_id<>'' AND c.id IS NULL) THEN 1 ELSE 0 END, COALESCE(p.last_sync_at,0),
			sc.video_width, sc.video_height, sc.video_observed_at, COALESCE(sc.video_source, '')
		FROM media m
		JOIN providers p ON p.id=m.provider_id AND m.generation=p.generation
		LEFT JOIN categories c ON c.provider_id=m.provider_id AND c.type='LIVE'
			AND c.remote_id=m.category_remote_id AND c.generation=p.generation
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		WHERE m.type='LIVE'
		ORDER BY m.id`)
	if err != nil {
		return nil, fmt.Errorf("read live channels: %w", err)
	}
	defer rows.Close()
	var inputs []liveKindInput
	now := time.Now()
	for rows.Next() {
		var in liveKindInput
		var epgChannelID string
		var channelNumber sql.NullInt64
		var hasCatchup, locked, hidden int64
		var width, height, observed sql.NullInt64
		var source string
		if err := rows.Scan(&in.MediaID, &in.RemoteID, &in.ProviderID, &in.Name, &in.Category, &epgChannelID,
			&in.CategoryGroup, &in.CategorySort, &in.LogoURL, &channelNumber, &hasCatchup, &locked, &in.Health, &hidden, &in.CatalogSync, &width, &height, &observed, &source); err != nil {
			return nil, err
		}
		if video := storedVideoMetadata(width, height, observed, source, sql.NullString{}, sql.NullString{}, sql.NullInt64{}, now); video != nil {
			in.VideoWidth, in.VideoHeight = video.Width, video.Height
		}
		in.ChannelNumber = int(channelNumber.Int64)
		in.HasCatchup, in.Locked, in.Hidden = hasCatchup != 0, locked != 0, hidden != 0
		in.GuideKey = providerGuideKey(Media{Name: in.Name, EPGChannelID: epgChannelID})
		if stats := guides[guideKey{in.ProviderID, in.GuideKey}]; in.GuideKey != "" && stats != nil {
			in.Programmes, in.Titles = stats.programmes, len(stats.titles)
		}
		inputs = append(inputs, in)
	}
	return inputs, rows.Err()
}

// liveKindLibraryTitles returns the library titles that some live channel is
// named after. Only that small intersection is kept.
func (s *Store) liveKindLibraryTitles(ctx context.Context, inputs []liveKindInput) (map[string]struct{}, error) {
	wanted := make(map[string]struct{}, len(inputs))
	for _, in := range inputs {
		if key := liveKindChannelTitleKey(in.Name); key != "" {
			wanted[key] = struct{}{}
		}
	}
	found := make(map[string]struct{})
	if len(wanted) == 0 {
		return found, nil
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT m.name FROM media m
		JOIN providers p ON p.id=m.provider_id AND m.generation=p.generation
		WHERE m.type IN ('MOVIE', 'SERIES')`)
	if err != nil {
		return nil, fmt.Errorf("read library titles: %w", err)
	}
	defer rows.Close()
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return nil, err
		}
		if key := liveKindLibraryTitleKey(name); key != "" {
			if _, match := wanted[key]; match {
				found[key] = struct{}{}
			}
		}
	}
	return found, rows.Err()
}

// liveKindCatalogVersion names the published catalog generations, so library
// titles are read once per publish rather than again after each guide import.
func (s *Store) liveKindCatalogVersion(ctx context.Context) (string, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id, generation FROM providers ORDER BY id`)
	if err != nil {
		return "", err
	}
	defer rows.Close()
	var parts []string
	for rows.Next() {
		var id, generation int64
		if err := rows.Scan(&id, &generation); err != nil {
			return "", err
		}
		parts = append(parts, strconv.FormatInt(id, 10)+":"+strconv.FormatInt(generation, 10))
	}
	return strings.Join(parts, ","), rows.Err()
}

type liveKindWriteCounts struct {
	changed, removed int
}

// writeLiveKinds stores decisions that differ from the stored ones and removes
// rows for channels that left the catalog. Unchanged rows are not rewritten.
func (s *Store) writeLiveKinds(ctx context.Context, decisions map[string]liveKindDecision, now time.Time) (liveKindWriteCounts, error) {
	stored := make(map[string]liveKindDecision, len(decisions))
	rows, err := s.db.QueryContext(ctx, `SELECT media_id, kind, reason FROM live_channel_kinds`)
	if err != nil {
		return liveKindWriteCounts{}, err
	}
	for rows.Next() {
		var id string
		var decision liveKindDecision
		if err := rows.Scan(&id, &decision.Kind, &decision.Reason); err != nil {
			_ = rows.Close()
			return liveKindWriteCounts{}, err
		}
		stored[id] = decision
	}
	if err := rows.Close(); err != nil {
		return liveKindWriteCounts{}, err
	}
	if err := rows.Err(); err != nil {
		return liveKindWriteCounts{}, err
	}
	var changed, removed []string
	for id, decision := range decisions {
		if previous, found := stored[id]; !found || previous != decision {
			changed = append(changed, id)
		}
	}
	for id := range stored {
		if _, found := decisions[id]; !found {
			removed = append(removed, id)
		}
	}
	slices.Sort(changed)
	slices.Sort(removed)
	if len(changed) == 0 && len(removed) == 0 {
		return liveKindWriteCounts{}, nil
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return liveKindWriteCounts{}, err
	}
	defer func() { _ = tx.Rollback() }()
	nowMS := now.UnixMilli()
	for start := 0; start < len(changed); start += liveKindWriteBatch {
		batch := changed[start:min(start+liveKindWriteBatch, len(changed))]
		arguments := make([]any, 0, len(batch)*4)
		for _, id := range batch {
			decision := decisions[id]
			arguments = append(arguments, id, decision.Kind, decision.Reason, nowMS)
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO live_channel_kinds(media_id, kind, reason, updated_at) VALUES `+
			strings.TrimSuffix(strings.Repeat("(?, ?, ?, ?),", len(batch)), ",")+`
			ON CONFLICT(media_id) DO UPDATE SET kind=excluded.kind, reason=excluded.reason, updated_at=excluded.updated_at`,
			arguments...); err != nil {
			return liveKindWriteCounts{}, err
		}
	}
	for start := 0; start < len(removed); start += liveKindWriteBatch {
		batch := removed[start:min(start+liveKindWriteBatch, len(removed))]
		query, arguments := snapshotMediaIDQuery(`DELETE FROM live_channel_kinds WHERE media_id IN (`, batch)
		if _, err := tx.ExecContext(ctx, query, arguments...); err != nil {
			return liveKindWriteCounts{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return liveKindWriteCounts{}, err
	}
	return liveKindWriteCounts{changed: len(changed), removed: len(removed)}, nil
}

type liveKindTitleCache struct {
	version string
	titles  map[string]struct{}
}

// RefreshLiveKinds relabels every live channel. It is idempotent and safe to
// repeat; only one refresh runs at a time per store.
func (s *Service) RefreshLiveKinds(ctx context.Context, reason string) error {
	s.liveKindMu.Lock()
	defer s.liveKindMu.Unlock()
	started := time.Now()
	inputs, err := s.store.loadLiveKindInputs(ctx)
	if err != nil {
		return err
	}
	version, err := s.store.liveKindCatalogVersion(ctx)
	if err != nil {
		return err
	}
	titles := s.liveKindTitles.titles
	if titles == nil || s.liveKindTitles.version != version {
		titles, err = s.store.liveKindLibraryTitles(ctx, inputs)
		if err != nil {
			return err
		}
		s.liveKindTitles = liveKindTitleCache{version: version, titles: titles}
	}
	decisions := classifyLiveChannels(inputs, titles)
	modelGenres, err := s.store.liveChannelModelGenres(ctx)
	if err != nil {
		return err
	}
	// The directory reads the same channels and labels; it serves from memory
	// even when storing the labels fails.
	s.publishLiveDirectory(inputs, decisions, modelGenres, reason)
	counts, err := s.store.writeLiveKinds(ctx, decisions, time.Now().UTC())
	if err != nil {
		return err
	}
	kinds := make(map[string]int, len(liveChannelKinds))
	for _, decision := range decisions {
		kinds[decision.Kind]++
	}
	summary := make([]string, 0, len(liveChannelKinds))
	for _, kind := range liveChannelKinds {
		summary = append(summary, kind+"="+strconv.Itoa(kinds[kind]))
	}
	log.Printf("event=live_kinds reason=%s channels=%d changed=%d removed=%d %s duration=%s",
		reason, len(decisions), counts.changed, counts.removed, strings.Join(summary, " "),
		time.Since(started).Round(time.Millisecond))
	return nil
}

// queueLiveKindRefresh relabels live channels in the background after the
// catalog or guide changed. A refresh that is already running is followed by
// one more, so the last change is always applied.
func (s *Service) queueLiveKindRefresh(reason string) {
	if s == nil || s.store == nil {
		return
	}
	if !s.liveKindQueued.CompareAndSwap(false, true) {
		return
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), liveKindRefreshTimeout)
		defer cancel()
		// Waiting here lets a refresh that started before this change finish;
		// this one then reads the new catalog.
		s.liveKindMu.Lock()
		s.liveKindQueued.Store(false)
		s.liveKindMu.Unlock()
		if err := s.RefreshLiveKinds(ctx, reason); err != nil {
			log.Printf("event=live_kinds reason=%s error=%q", reason, redactError(err))
		}
	}()
}
