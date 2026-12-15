package main

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"maps"
	"net/http"
	"regexp"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"
)

// Sports events are the live broadcasts on sports channels from now through
// the next day and a half, with the channels that carry each one. Three
// sources feed them: the broadcasters' own schedules (sports guide rows marked
// live), the provider guide's programmes titled "Live …" on sports channels,
// and football fixtures already linked to channels. A broadcast matching a
// fixture joins it, so a match is one event with every channel that shows it.
const (
	sportsEventsDefaultPast   = 3 * time.Hour
	sportsEventsDefaultFuture = 36 * time.Hour
	sportsEventsMaximumWindow = 7 * 24 * time.Hour
	sportsEventsMaximumItems  = 80
	sportsEventChannels       = 8
	sportsEventMajor          = 80
	// A broadcast known only from the provider guide must be a known competition.
	sportsEventGuideMinimum = 50
	sportsEventsCacheTTL    = 30 * time.Second
	sportsListTimeout       = 8 * time.Second
	// A fixture's broadcast starts before kickoff (studio build-up) and
	// rarely after it.
	sportsEventKickoffBefore = 75 * time.Minute
	sportsEventKickoffAfter  = 20 * time.Minute
	// Without a reported state, a match is live for this long after kickoff.
	sportsEventMatchLength = 2*time.Hour + 15*time.Minute
	fixtureChannelSports   = "SPORTS_GUIDE"
	fixtureChannelEvent    = "EVENT"
)

type SportsEvent struct {
	ID          string                   `json:"id"`
	Title       string                   `json:"title"`
	Subtitle    string                   `json:"subtitle,omitempty"`
	Competition string                   `json:"competition,omitempty"`
	Sport       string                   `json:"sport"`
	StartAt     time.Time                `json:"start_at"`
	EndAt       time.Time                `json:"end_at"`
	Status      string                   `json:"status"`
	Importance  int                      `json:"importance"`
	Major       bool                     `json:"major"`
	FixtureID   string                   `json:"fixture_id,omitempty"`
	HomeTeam    string                   `json:"home_team,omitempty"`
	AwayTeam    string                   `json:"away_team,omitempty"`
	HomeScore   *int                     `json:"home_score,omitempty"`
	AwayScore   *int                     `json:"away_score,omitempty"`
	MatchClock  string                   `json:"match_clock,omitempty"`
	Channels    []FootballFixtureChannel `json:"channels"`
}

type SportsEventsResponse struct {
	Items       []SportsEvent `json:"items"`
	GeneratedAt time.Time     `json:"generated_at"`
}

const (
	sportsEventLive     = "LIVE"
	sportsEventUpcoming = "UPCOMING"
)

// sportsBroadcast is one live programme on one or more channels.
type sportsBroadcast struct {
	requiresFixture bool // the publisher lists the match but does not distinguish live games from repeats
	title           string
	detail          string
	competition     string
	text            string // title and description, for fixture matching
	startAt         time.Time
	endAt           time.Time
	channels        []guideLiveChannel
	source          string
}

// sportsEventDraft accumulates one event before its channels are ranked.
type sportsEventDraft struct {
	event    SportsEvent
	fixture  *FootballFixture
	channels []guideLiveChannel
	sources  map[string]string // channel id → match source
	explicit []FootballFixtureChannel
	// A broadcaster's own schedule listed it, rather than only the provider guide.
	broadcasterListed bool
	key               string
}

// addFixtureChannels lists a fixture's configured links first; links the
// provider guide inferred compete with broadcast channels for the list.
func (draft *sportsEventDraft) addFixtureChannels(fixture *FootballFixture) {
	for _, channel := range fixture.Channels {
		if channel.MatchSource == fixtureChannelExplicit {
			draft.explicit = append(draft.explicit, channel)
			continue
		}
		if _, seen := draft.sources[channel.ChannelID]; seen {
			continue
		}
		draft.sources[channel.ChannelID] = channel.MatchSource
		draft.channels = append(draft.channels, guideLiveChannel{
			fixtureLiveChannel: fixtureLiveChannel{
				ID: channel.ChannelID, RemoteID: channel.ChannelRemoteID, Name: channel.Name, LogoURL: channel.LogoURL,
			},
			GroupSort: 999, CategorySort: 999999,
		})
	}
}

// sameFixtureSide reports whether two fixtures at one kickoff share a team.
func sameFixtureSide(left, right FootballFixture) bool {
	sides := func(team string) []string {
		var tokens []string
		for _, token := range normalizedFixtureTokens(team) {
			if len(token) >= 4 {
				tokens = append(tokens, token)
			}
		}
		return tokens
	}
	for _, pair := range [][2]string{{left.HomeTeam, right.HomeTeam}, {left.AwayTeam, right.AwayTeam}} {
		leftTokens, rightTokens := sides(pair[0]), sides(pair[1])
		if len(leftTokens) == 0 || len(rightTokens) == 0 {
			continue
		}
		if fixtureSideMatches(leftTokens, fixtureTeamForms(pair[1])) && fixtureSideMatches(rightTokens, fixtureTeamForms(pair[0])) {
			return true
		}
	}
	return false
}

// similarBroadcastDraft finds an event the broadcast already describes under
// another title: "Tennis: ATP Paris Masters 2026" and "2026 Rolex Paris
// Masters Tennis" at about the same time. One-word titles ("NBA") never
// merge this way; their descriptions tell games apart.
func similarBroadcastDraft(drafts map[string]*sportsEventDraft, order []string, broadcast sportsBroadcast) *sportsEventDraft {
	words := normalizedFootballWords(broadcast.title)
	if len(words) < 2 {
		return nil
	}
	for _, id := range order {
		draft := drafts[id]
		if draft.fixture != nil || draft.key == "" {
			continue
		}
		gap := draft.event.StartAt.Sub(broadcast.startAt)
		if gap < -30*time.Minute || gap > 30*time.Minute {
			continue
		}
		other := normalizedFootballWords(draft.event.Title)
		if len(other) >= 2 && wordSimilarity(words, other) >= 0.5 {
			return draft
		}
	}
	return nil
}

func wordSimilarity(left, right []string) float64 {
	leftSet, rightSet := make(map[string]struct{}), make(map[string]struct{})
	for _, word := range left {
		leftSet[word] = struct{}{}
	}
	for _, word := range right {
		rightSet[word] = struct{}{}
	}
	shared := 0
	for word := range leftSet {
		if _, found := rightSet[word]; found {
			shared++
		}
	}
	return float64(shared) / float64(len(leftSet)+len(rightSet)-shared)
}

type sportsEventWindow struct{ from, to time.Time }

type sportsEventsCache struct {
	calls   inflightGroup[sportsEventWindow, []SportsEvent]
	mu      sync.Mutex
	key     sportsEventWindow
	builtAt time.Time
	items   []SportsEvent
}

// liveTitle reads provider guide titles that announce a live broadcast:
// "Live EFL", "LIVE: NBA", "Live - Sao Paulo GP".
var liveTitle = regexp.MustCompile(`^(?:Live|LIVE)(?:\s*[:\-–|]\s*|\s+)(.+)$`)

func (s *Service) sportsEvents(w http.ResponseWriter, r *http.Request) {
	now := time.Now().UTC().Truncate(time.Second)
	from, err := optionalTimeQuery(r, "from", now.Add(-sportsEventsDefaultPast))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	to, err := optionalTimeQuery(r, "to", now.Add(sportsEventsDefaultFuture))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	if !to.After(from) {
		writeErrorMessage(w, http.StatusBadRequest, "to must be after from")
		return
	}
	if to.Sub(from) > sportsEventsMaximumWindow {
		writeErrorMessage(w, http.StatusBadRequest, "sports event window cannot exceed 7 days")
		return
	}
	defaultWindow := r.URL.Query().Get("from") == "" && r.URL.Query().Get("to") == ""
	ctx, cancel := context.WithTimeout(r.Context(), sportsListTimeout)
	defer cancel()
	items, err := s.cachedSportsEvents(ctx, from, to, now, defaultWindow)
	if err != nil {
		writeSportsListError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, SportsEventsResponse{Items: items, GeneratedAt: now})
}

func writeSportsListError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, context.Canceled):
		return
	case errors.Is(err, context.DeadlineExceeded):
		writeErrorMessage(w, http.StatusGatewayTimeout, "sports schedule request timed out")
	case errors.Is(err, errInflightCapacity), errors.Is(err, errInflightClosed):
		writeErrorMessage(w, http.StatusServiceUnavailable, "sports schedule is busy")
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}

func (cache *sportsEventsCache) get(key sportsEventWindow, now time.Time) ([]SportsEvent, bool) {
	cache.mu.Lock()
	defer cache.mu.Unlock()
	return cache.items, cache.key == key && !cache.builtAt.IsZero() && now.Sub(cache.builtAt) < sportsEventsCacheTTL
}

func (s *Service) cachedSportsEvents(ctx context.Context, from, to, now time.Time, defaultWindow bool) ([]SportsEvent, error) {
	// The implicit rolling window is shared for 30s. Explicit bounds keep
	// their exact instants, including sub-minute differences.
	key := sportsEventWindow{from, to}
	if defaultWindow {
		key = sportsEventWindow{}
	}
	cache := &s.sportsEventsCache
	if items, ok := cache.get(key, now); ok {
		return items, nil
	}
	return cache.calls.Do(ctx, key, sportsListTimeout, func(ctx context.Context) ([]SportsEvent, error) {
		if items, ok := cache.get(key, now); ok {
			return items, nil
		}
		items, err := s.buildSportsEvents(ctx, from, to, now)
		if err == nil {
			err = ctx.Err()
		}
		if err != nil {
			return nil, err
		}
		cache.mu.Lock()
		cache.key, cache.builtAt, cache.items = key, now, items
		cache.mu.Unlock()
		return items, nil
	})
}

func (s *Service) buildSportsEvents(ctx context.Context, from, to, now time.Time) ([]SportsEvent, error) {
	broadcasts := s.listedSportsBroadcasts(ctx, from, to, now)
	guideBroadcasts, err := s.providerGuideLiveBroadcasts(ctx, from, to, now)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return nil, err
		}
		log.Printf("sports events: provider guide broadcasts unavailable: %v", redactError(err))
	}
	broadcasts = append(broadcasts, guideBroadcasts...)

	// A match that kicked off up to a match length before the window can still be on.
	fixtures, err := s.store.ListFootballFixtures(ctx, from.Add(-sportsEventMatchLength), to.Add(sportsEventKickoffBefore), maximumFootballFixtures)
	if err != nil {
		return nil, err
	}
	if err := s.attachFixtureGuideChannels(ctx, fixtures, now); err != nil {
		log.Printf("sports events: fixture channels unavailable: %v", redactError(err))
	}
	quality, err := s.store.sportsChannelQuality(ctx, fixtures, broadcasts, now)
	if err != nil {
		log.Printf("sports events: channel measurements unavailable: %v", redactError(err))
	}
	return assembleSportsEvents(fixtures, broadcasts, s.fixtureChannelAffinity(ctx, now), quality, from, to, now), nil
}

func (s *Service) listedSportsBroadcasts(ctx context.Context, from, to, now time.Time) []sportsBroadcast {
	broadcasts := s.sportsGuide(ctx, now).liveBroadcasts(from, to, now)
	if directory := s.liveDirectory.Load(); directory != nil {
		for _, slot := range directory.scheduledSlots {
			if slot.endAt.After(now) && slot.endAt.After(from) && slot.startAt.Before(to) {
				broadcasts = append(broadcasts, slot)
			}
		}
	}
	return broadcasts
}

func (draft *sportsEventDraft) addBroadcast(broadcast sportsBroadcast) {
	for _, channel := range broadcast.channels {
		if old, seen := draft.sources[channel.ID]; !seen {
			draft.channels = append(draft.channels, channel)
			draft.sources[channel.ID] = broadcast.source
		} else if old == fixtureChannelGuide {
			draft.sources[channel.ID] = broadcast.source
		}
	}
}

// Fixture clients also need the broadcaster's own listings, even during an
// XMLTV outage and beyond the event page's 80-item limit.
func (s *Service) attachListedBroadcasts(ctx context.Context, fixtures []FootballFixture, now time.Time) {
	if len(fixtures) == 0 {
		return
	}
	from, to := fixtures[0].KickoffAt.Add(-sportsEventKickoffBefore), fixtures[len(fixtures)-1].KickoffAt.Add(sportsEventKickoffAfter+time.Second)
	broadcasts := s.listedSportsBroadcasts(ctx, from, to, now)
	if len(broadcasts) == 0 {
		return
	}
	teams := make([]fixtureTeams, len(fixtures))
	for i, fixture := range fixtures {
		teams[i] = fixtureTeams{fixtureTeamForms(fixture.HomeTeam), fixtureTeamForms(fixture.AwayTeam)}
	}
	drafts := map[int]*sportsEventDraft{}
	for _, broadcast := range broadcasts {
		i := fixtureForBroadcast(broadcast, fixtures, teams)
		if i < 0 {
			continue
		}
		if drafts[i] == nil {
			drafts[i] = &sportsEventDraft{sources: make(map[string]string)}
			drafts[i].addFixtureChannels(&fixtures[i])
		}
		drafts[i].addBroadcast(broadcast)
	}
	if len(drafts) == 0 {
		return
	}
	quality, err := s.store.sportsChannelQuality(ctx, fixtures, broadcasts, now)
	if err != nil {
		log.Printf("fixture channel measurements unavailable: %v", redactError(err))
	}
	affinity := s.fixtureChannelAffinity(ctx, now)
	for index, draft := range drafts {
		f := &fixtures[index]
		f.Channels = draft.rankedChannels(affinity, quality, maximumFixtureChannels)
		f.ChannelID, f.ChannelRemoteID = "", ""
		if len(f.Channels) > 0 {
			f.ChannelID, f.ChannelRemoteID = f.Channels[0].ChannelID, f.Channels[0].ChannelRemoteID
		}
	}
}

// liveBroadcasts returns the snapshot's live programmes that have channels.
func (snapshot *sportsGuideSnapshot) liveBroadcasts(from, to, now time.Time) []sportsBroadcast {
	if snapshot == nil {
		return nil
	}
	refs := make([]sportsGuideChannelRef, 0, len(snapshot.programmes))
	for ref := range snapshot.programmes {
		refs = append(refs, ref)
	}
	sort.Slice(refs, func(i, j int) bool {
		if refs[i].Source != refs[j].Source {
			return refs[i].Source < refs[j].Source
		}
		return refs[i].ChannelName < refs[j].ChannelName
	})
	var out []sportsBroadcast
	for _, ref := range refs {
		if ref.Fallback {
			continue
		}
		linked := snapshot.channels[ref]
		if len(linked) == 0 {
			continue
		}
		channels := make([]guideLiveChannel, 0, len(linked))
		for _, channel := range linked {
			channels = append(channels, channel.guideLiveChannel)
		}
		for _, programme := range snapshot.programmes[ref] {
			fixtureOnly := !programme.Live && strings.HasPrefix(ref.Source, "movistar-") && programme.Competition == "LALIGA EA SPORTS"
			if (!programme.Live && !fixtureOnly) || !programme.EndAt.After(now) || !programme.EndAt.After(from) || !programme.StartAt.Before(to) {
				continue
			}
			title, detail := sportsGuideTitle(programme.Title)
			out = append(out, sportsBroadcast{
				title: title, detail: detail, competition: sportsGuideCompetition(programme.Competition, detail),
				text: programme.Title, startAt: programme.StartAt, endAt: programme.EndAt,
				channels: channels, source: fixtureChannelSports, requiresFixture: fixtureOnly,
			})
		}
	}
	return out
}

// sportsGuideCompetition drops beIN's generic categories.
func sportsGuideCompetition(category, detail string) string {
	switch strings.ToLower(strings.TrimSpace(category)) {
	case "", "sports general", "entertainment", "news", "sports news":
		return strings.TrimSpace(seasonSuffix.ReplaceAllString(detail, ""))
	}
	return strings.TrimSpace(category)
}

var seasonSuffix = regexp.MustCompile(`\s*\b(?:\d{4}/\d{2,4}|\d{4}-\d{2,4})\s*$`)

// guideLiveProgramme is a provider guide programme announced as live.
type guideLiveProgramme struct {
	ChannelKey  string
	StartAt     time.Time
	EndAt       time.Time
	Title       string
	Description string
}

// GuideLiveProgrammes reads provider guide programmes titled as live
// broadcasts in a window.
func (s *Store) GuideLiveProgrammes(ctx context.Context, providerID, generation int64, from, to time.Time) ([]guideLiveProgramme, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT channel_key, start_at, end_at, title, description FROM epg_guide_programmes
		WHERE provider_id=? AND generation=? AND end_at>? AND start_at<?
			AND (title LIKE 'Live %' OR title LIKE 'LIVE %' OR title LIKE 'Live:%' OR title LIKE 'LIVE:%'
				OR title LIKE 'Live-%' OR title LIKE 'LIVE-%')
		ORDER BY start_at, channel_key
		LIMIT 20000`,
		providerID, generation, from.UnixMilli(), to.UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []guideLiveProgramme
	for rows.Next() {
		var programme guideLiveProgramme
		var startAt, endAt int64
		if err := rows.Scan(&programme.ChannelKey, &startAt, &endAt, &programme.Title, &programme.Description); err != nil {
			return nil, err
		}
		programme.StartAt, programme.EndAt = time.UnixMilli(startAt).UTC(), time.UnixMilli(endAt).UTC()
		out = append(out, programme)
	}
	return out, rows.Err()
}

// sportsGuideKeyChannels returns the visible live channels in sports
// categories for guide channel keys.
func (s *Store) sportsGuideKeyChannels(ctx context.Context, keys []string) (map[string][]guideLiveChannel, error) {
	out := make(map[string][]guideLiveChannel)
	for start := 0; start < len(keys); start += 500 {
		batch := keys[start:min(start+500, len(keys))]
		args := []any{defaultProviderID}
		for _, key := range batch {
			args = append(args, key)
		}
		rows, err := s.db.QueryContext(ctx, `
			SELECT m.id, m.remote_id, m.name, m.logo_url, m.epg_channel_id, m.channel_number,
				COALESCE(c.group_sort_order, 999), COALESCE(c.sort_order, 999999)
			FROM media m
			JOIN providers p ON p.id=m.provider_id
			JOIN categories c
				ON c.provider_id=m.provider_id AND c.generation=p.generation
				AND c.type=m.type AND c.remote_id=m.category_remote_id
			WHERE m.provider_id=? AND m.type='LIVE' AND m.generation=p.generation
				AND m.hidden=0 AND m.locked=0 AND c.hidden=0 AND c.locked=0 AND c.group_id='sports'
				AND m.epg_channel_id IN (?`+strings.Repeat(",?", len(batch)-1)+`)`, args...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var channel guideLiveChannel
			if err := rows.Scan(&channel.ID, &channel.RemoteID, &channel.Name, &channel.LogoURL, &channel.GuideKey,
				&channel.ChannelNumber, &channel.GroupSort, &channel.CategorySort); err != nil {
				rows.Close()
				return nil, err
			}
			out[channel.GuideKey] = append(out[channel.GuideKey], channel)
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	return out, nil
}

// providerGuideLiveBroadcasts groups the provider guide's live programmes on
// sports channels by channel key.
func (s *Service) providerGuideLiveBroadcasts(ctx context.Context, from, to, now time.Time) ([]sportsBroadcast, error) {
	guide := s.publishedGuide(ctx)
	if guide == nil {
		return nil, nil
	}
	programmes, err := s.store.GuideLiveProgrammes(ctx, defaultProviderID, guide.Generation, maxTime(from, now), to)
	if err != nil {
		return nil, err
	}
	keySet := make(map[string]struct{})
	for _, programme := range programmes {
		keySet[programme.ChannelKey] = struct{}{}
	}
	keys := make([]string, 0, len(keySet))
	for key := range keySet {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	channels, err := s.store.sportsGuideKeyChannels(ctx, keys)
	if err != nil {
		return nil, err
	}
	sports := s.sportsGuide(ctx, now)
	out := make([]sportsBroadcast, 0, len(programmes))
	for _, programme := range programmes {
		var carried []guideLiveChannel
		for _, channel := range channels[programme.ChannelKey] {
			// A channel following an authoritative broadcaster sports schedule reports that one.
			if sports != nil {
				if ref, linked := sports.byMedia[channel.ID]; linked && !ref.Fallback {
					continue
				}
			}
			carried = append(carried, channel)
		}
		match := liveTitle.FindStringSubmatch(programme.Title)
		if len(carried) == 0 || match == nil {
			continue
		}
		title := strings.TrimSpace(match[1])
		out = append(out, sportsBroadcast{
			title: title, detail: firstSentence(programme.Description), text: programme.Title + " " + programme.Description,
			startAt: programme.StartAt, endAt: programme.EndAt, channels: carried, source: fixtureChannelGuide,
		})
	}
	return out, nil
}

func maxTime(left, right time.Time) time.Time {
	if left.After(right) {
		return left
	}
	return right
}

func firstSentence(text string) string {
	text = strings.TrimSpace(strings.ReplaceAll(strings.ReplaceAll(text, "\r", " "), "\n", " "))
	if index := strings.Index(text, ". "); index > 0 {
		text = text[:index+1]
	}
	if len(text) > 160 {
		text = strings.TrimSpace(truncateBytes(text, 157)) + "…"
	}
	return text
}

func truncateBytes(value string, limit int) string {
	if len(value) <= limit {
		return value
	}
	cut := limit
	for cut > 0 && value[cut]&0xC0 == 0x80 {
		cut--
	}
	return value[:cut]
}

type fixtureTeams struct{ home, away [][]string }

func (teams fixtureTeams) namedIn(words []string) bool {
	return proseNamesTeam(words, teams.home) && proseNamesTeam(words, teams.away)
}

// fixtureForBroadcast returns the fixture a broadcast shows: its kickoff falls
// inside the broadcast's opening and its text names both teams.
func fixtureForBroadcast(broadcast sportsBroadcast, fixtures []FootballFixture, teams []fixtureTeams) int {
	sides := parseFixtureTitle(broadcast.title)
	words := proseFootballWords(broadcast.text)
	for index, fixture := range fixtures {
		if fixture.KickoffAt.Before(broadcast.startAt.Add(-sportsEventKickoffAfter)) ||
			fixture.KickoffAt.After(broadcast.startAt.Add(sportsEventKickoffBefore)) ||
			!fixture.KickoffAt.Before(broadcast.endAt) {
			continue
		}
		pair := teams[index]
		if broadcast.source == fixtureChannelEvent {
			if broadcast.competition == "Premier League" && fixture.League != "England - Premier League" && fixture.League != "Premier League" {
				continue
			}
			if fixture.KickoffAt.Equal(broadcast.startAt) && sides.matches(pair.home, pair.away) {
				return index
			}
			continue
		}
		if sides.matches(pair.home, pair.away) || pair.namedIn(words) {
			return index
		}
	}
	return -1
}

// proseFootballWords normalizes prose like a title side: aliases applied and
// "Man City" read as "manchester city".
func proseFootballWords(text string) []string {
	words := normalizedFootballWords(text)
	out := make([]string, 0, len(words))
	for index, word := range words {
		if alias := normalizedFootballAliases[word]; alias != "" {
			word = alias
		}
		if word == "man" && index+1 < len(words) {
			switch words[index+1] {
			case "city", "united", "utd":
				word = "manchester"
			}
		}
		out = append(out, word)
	}
	return out
}

// proseNamesTeam finds one team in prose: one of its names in full, or its
// single identifying word ("Leeds" for Leeds United) when the next word is not
// another club's qualifier ("Manchester United" never names Manchester City).
func proseNamesTeam(words []string, forms [][]string) bool {
	for _, form := range forms {
		if containsTokenRun(words, form) {
			return true
		}
		var core []string
		qualifiers := make(map[string]struct{})
		for _, token := range form {
			if _, qualifier := footballQualifierWords[token]; qualifier {
				qualifiers[token] = struct{}{}
			} else {
				core = append(core, token)
			}
		}
		if len(core) != 1 || len(core[0]) < 4 {
			continue
		}
		for index, word := range words {
			if !fixtureTokensMatch(core[0], word) {
				continue
			}
			if index+1 < len(words) {
				next := words[index+1]
				if _, qualifier := footballQualifierWords[next]; qualifier {
					if _, own := qualifiers[next]; !own {
						continue
					}
				}
			}
			return true
		}
	}
	return false
}

func containsTokenRun(words, run []string) bool {
	if len(run) == 0 || len(run) > len(words) {
		return false
	}
	for start := 0; start+len(run) <= len(words); start++ {
		matched := true
		for offset, token := range run {
			if words[start+offset] != token {
				matched = false
				break
			}
		}
		if matched {
			return true
		}
	}
	return false
}

func assembleSportsEvents(fixtures []FootballFixture, broadcasts []sportsBroadcast, affinity map[string]int, quality map[string]int, from, to, now time.Time) []SportsEvent {
	drafts := make(map[string]*sportsEventDraft)
	order := make([]string, 0)
	draftFor := func(id string, create func() *sportsEventDraft) *sportsEventDraft {
		if draft, found := drafts[id]; found {
			return draft
		}
		draft := create()
		drafts[id] = draft
		order = append(order, id)
		return draft
	}
	fixtureDraftByID := make(map[string]*sportsEventDraft)
	fixtureDraft := func(index int) *sportsEventDraft {
		fixture := &fixtures[index]
		if draft, found := fixtureDraftByID[fixture.ID]; found {
			return draft
		}
		// Two fixture sources may name one match differently ("RCD Espanyol de
		// Barcelona v RC Deportivo", "Espanyol v Deportivo de A Coruña"). A team
		// plays once at a kickoff, so one matching side identifies the match.
		for _, id := range order {
			other := drafts[id].fixture
			if other != nil && other.KickoffAt.Equal(fixture.KickoffAt) && sameFixtureSide(*other, *fixture) {
				fixtureDraftByID[fixture.ID] = drafts[id]
				drafts[id].addFixtureChannels(fixture)
				return drafts[id]
			}
		}
		draft := draftFor("fixture:"+fixture.ID, func() *sportsEventDraft {
			draft := &sportsEventDraft{fixture: fixture, sources: make(map[string]string)}
			draft.event = SportsEvent{
				ID: "sev_" + stringHash("fixture:" + fixture.ID)[:24], Title: fixture.HomeTeam + " v " + fixture.AwayTeam,
				Competition: fixture.League, Sport: "football", StartAt: fixture.KickoffAt,
				EndAt: fixture.KickoffAt.Add(sportsEventMatchLength), FixtureID: fixture.ID,
				HomeTeam: fixture.HomeTeam, AwayTeam: fixture.AwayTeam, HomeScore: fixture.HomeScore,
				AwayScore: fixture.AwayScore, MatchClock: fixture.MatchClock,
			}
			draft.addFixtureChannels(fixture)
			return draft
		})
		fixtureDraftByID[fixture.ID] = draft
		return draft
	}
	for index := range fixtures {
		if len(fixtures[index].Channels) > 0 {
			fixtureDraft(index)
		}
	}
	teams := make([]fixtureTeams, len(fixtures))
	for i, fixture := range fixtures {
		teams[i] = fixtureTeams{fixtureTeamForms(fixture.HomeTeam), fixtureTeamForms(fixture.AwayTeam)}
	}
	for _, broadcast := range broadcasts {
		var draft *sportsEventDraft
		if index := fixtureForBroadcast(broadcast, fixtures, teams); index >= 0 {
			draft = fixtureDraft(index)
		} else if broadcast.requiresFixture {
			continue
		} else {
			// A generic title ("Live NBA") names a different game on each channel; its
			// description tells them apart.
			id := "broadcast:" + strings.Join(normalizedFootballWords(broadcast.title), " ") + "|" +
				strings.Join(normalizedFootballWords(broadcast.detail), " ") + "@" +
				broadcast.startAt.Truncate(30*time.Minute).Format(time.RFC3339)
			if similar := similarBroadcastDraft(drafts, order, broadcast); similar != nil {
				id = similar.key
			}
			draft = draftFor(id, func() *sportsEventDraft {
				return &sportsEventDraft{key: id, sources: make(map[string]string), event: SportsEvent{
					ID: "sev_" + stringHash(id)[:24], Title: broadcast.title, Subtitle: broadcast.detail,
					Competition: broadcast.competition, StartAt: broadcast.startAt, EndAt: broadcast.endAt,
				}}
			})
			if broadcast.startAt.Before(draft.event.StartAt) {
				draft.event.StartAt = broadcast.startAt
			}
			if broadcast.endAt.After(draft.event.EndAt) {
				draft.event.EndAt = broadcast.endAt
			}
			if draft.event.Competition == "" {
				draft.event.Competition = broadcast.competition
			}
		}
		if broadcast.source == fixtureChannelSports {
			draft.broadcasterListed = true
		}
		if draft.fixture != nil && broadcast.endAt.After(draft.event.EndAt) {
			draft.event.EndAt = broadcast.endAt
		}
		draft.addBroadcast(broadcast)
	}
	events := make([]SportsEvent, 0, len(order))
	for _, id := range order {
		draft := drafts[id]
		event := draft.event
		event.Status = sportsEventStatus(event, draft.fixture, now)
		if event.Status == "" || !event.EndAt.After(from) || !event.StartAt.Before(to) {
			continue
		}
		event.Channels = sportsEventChannelList(draft, affinity, quality)
		if len(event.Channels) == 0 {
			continue
		}
		if event.Sport == "" {
			event.Sport = sportsEventSport(event.Title + " " + event.Competition + " " + event.Subtitle)
		}
		event.Importance = sportsEventImportance(event)
		event.Major = event.Importance >= sportsEventMajor
		if draft.fixture == nil && !draft.broadcasterListed &&
			(event.Sport == "football" || event.Importance < sportsEventGuideMinimum) {
			// The provider guide alone: a football broadcast that names no fixture is a
			// generic or foreign-language copy of a listed match ("Premier League Soccer",
			// "LaLiga"), and anything outside a known competition is studio or shopping
			// television that calls itself live.
			continue
		}
		events = append(events, event)
	}
	sort.SliceStable(events, func(i, j int) bool {
		left, right := events[i], events[j]
		if (left.Status == sportsEventLive) != (right.Status == sportsEventLive) {
			return left.Status == sportsEventLive
		}
		if left.Status == sportsEventLive && left.Importance != right.Importance {
			return left.Importance > right.Importance
		}
		if !left.StartAt.Equal(right.StartAt) {
			return left.StartAt.Before(right.StartAt)
		}
		if left.Importance != right.Importance {
			return left.Importance > right.Importance
		}
		return left.ID < right.ID
	})
	if len(events) > sportsEventsMaximumItems {
		events = events[:sportsEventsMaximumItems]
	}
	return events
}

// sportsEventStatus is LIVE or UPCOMING, or empty once the event is over.
func sportsEventStatus(event SportsEvent, fixture *FootballFixture, now time.Time) string {
	if fixture != nil {
		switch fixture.Status {
		case "FINISHED", "POSTPONED", "CANCELLED", "ABANDONED":
			return ""
		case "LIVE", "HALF_TIME", "EXTRA_TIME", "PENALTIES", "SUSPENDED":
			return sportsEventLive
		}
	}
	switch {
	case now.Before(event.StartAt):
		return sportsEventUpcoming
	case now.Before(event.EndAt):
		return sportsEventLive
	}
	return ""
}

// Unknown copies remain eligible. Only fresh high-resolution measurements
// earn a boost, and a recent failed/off-air observation expires automatically.
func (s *Store) sportsChannelQuality(ctx context.Context, fixtures []FootballFixture, broadcasts []sportsBroadcast, now time.Time) (map[string]int, error) {
	ids := make(map[string]struct{})
	for _, f := range fixtures {
		for _, channel := range f.Channels {
			ids[channel.ChannelID] = struct{}{}
		}
	}
	for _, b := range broadcasts {
		for _, channel := range b.channels {
			ids[channel.ID] = struct{}{}
		}
	}
	result := make(map[string]int)
	for batch := range slices.Chunk(slices.Sorted(maps.Keys(ids)), 500) {
		query, args := snapshotMediaIDQuery(`SELECT m.id, sc.status, sc.checked_at, sc.video_width, sc.video_height,
			sc.video_observed_at, COALESCE(sc.video_source,''), lo.off_air_at
			FROM media m LEFT JOIN stream_checks sc ON m.id=sc.media_id
			LEFT JOIN live_off_air lo ON m.id=lo.media_id WHERE m.id IN (`, batch)
		rows, err := s.db.QueryContext(ctx, query, args...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var id, source string
			var status sql.NullString
			var checked, width, height, observed, off sql.NullInt64
			if err := rows.Scan(&id, &status, &checked, &width, &height, &observed, &source, &off); err != nil {
				rows.Close()
				return nil, err
			}
			if freshLiveOffAir(off, now) != nil || (status.String == "error" && checked.Valid && time.UnixMilli(checked.Int64).After(now.Add(-liveOffAirFreshness))) {
				result[id] = -1
				continue
			}
			if v := storedVideoMetadata(width, height, observed, source, sql.NullString{}, sql.NullString{}, sql.NullInt64{}, now); v != nil {
				switch liveMeasuredPicture(v.Width, v.Height) {
				case "8K":
					result[id] = 3
				case "4K":
					result[id] = 2
				case "Full HD":
					result[id] = 1
				}
			}
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
		if err := rows.Err(); err != nil {
			return nil, err
		}
	}
	return result, nil
}

// sportsEventChannelList ranks an event's channels: the best offer of each
// channel, the viewers' usual categories first.
func sportsEventChannelList(draft *sportsEventDraft, affinity, quality map[string]int) []FootballFixtureChannel {
	return draft.rankedChannels(affinity, quality, sportsEventChannels)
}

func (draft *sportsEventDraft) rankedChannels(affinity, quality map[string]int, limit int) []FootballFixtureChannel {
	out := make([]FootballFixtureChannel, 0, limit)
	seen := make(map[string]struct{})
	for _, channel := range draft.explicit {
		if _, duplicate := seen[channel.ChannelID]; duplicate || quality[channel.ChannelID] < 0 || len(out) == limit {
			continue
		}
		seen[channel.ChannelID] = struct{}{}
		out = append(out, channel)
	}
	byBase := make(map[string]fixtureChannelOffer)
	for _, channel := range draft.channels {
		if _, duplicate := seen[channel.ID]; duplicate || quality[channel.ID] < 0 {
			continue
		}
		offer := newFixtureChannelOffer(channel, affinity)
		base := offer.base
		// EN, ENG and ENGLISH are alternate labels for the same feed.
		if draft.sources[channel.ID] == fixtureChannelSports {
			base = sportsChannelKey(channel.Name)
		}
		if base == "" {
			base = "id:" + channel.ID
		}
		if current, found := byBase[base]; !found || quality[offer.ID] > quality[current.ID] || quality[offer.ID] == quality[current.ID] && betterFixtureOffer(offer, current) {
			byBase[base] = offer
		}
	}
	best := make([]fixtureChannelOffer, 0, len(byBase))
	for _, offer := range byBase {
		best = append(best, offer)
	}
	priority := func(id string) int {
		switch draft.sources[id] {
		case fixtureChannelSports:
			return 0
		case fixtureChannelEvent:
			return 1
		}
		return 2
	}
	sort.Slice(best, func(i, j int) bool {
		left, right := best[i], best[j]
		if priority(left.ID) != priority(right.ID) {
			return priority(left.ID) < priority(right.ID)
		}
		if quality[left.ID] != quality[right.ID] {
			return quality[left.ID] > quality[right.ID]
		}
		if left.affinity != right.affinity {
			return left.affinity > right.affinity
		}
		if left.rank != right.rank {
			return left.rank < right.rank
		}
		return lessCatalogOrder(left.guideLiveChannel, right.guideLiveChannel)
	})
	for _, offer := range best {
		if len(out) == limit {
			break
		}
		out = append(out, FootballFixtureChannel{
			ChannelID: offer.ID, ChannelRemoteID: offer.RemoteID, Name: offer.Name, LogoURL: offer.LogoURL,
			MatchSource: draft.sources[offer.ID],
		})
	}
	return out
}

type sportsRule struct {
	match   []string // any of these lowercase phrases
	require []string // and, when set, any of these
	exclude []string
	value   int
	sport   string
}

// Competitions in the order they are checked; the first match wins. The
// values rank what most viewers would interrupt their evening for.
var sportsCompetitionRules = []sportsRule{
	{match: []string{"club world cup"}, value: 95, sport: "football"},
	{match: []string{"world cup qualif", "wc qualif"}, exclude: []string{"fip", "padel", "rugby", "cricket"}, value: 80, sport: "football"},
	{match: []string{"women's world cup", "women world cup"}, exclude: []string{"u-17", "u-20", "u17", "u20", "youth"}, value: 75, sport: "football"},
	{match: []string{"world cup"}, exclude: []string{"fip", "padel", "youth", "u17", "u20", "u-17", "u-19", "u-20", "u-21", "under 17", "under 20", "women", "rugby", "cricket", "ski", "darts", "futsal", "beach"}, value: 100, sport: "football"},
	{match: []string{"afc champions league"}, value: 80, sport: "football"},
	{match: []string{"caf champions league"}, value: 70, sport: "football"},
	{match: []string{"champions league", "ucl"}, exclude: []string{"women", "youth", "uefa youth"}, value: 100, sport: "football"},
	{match: []string{"europa league"}, value: 80, sport: "football"},
	{match: []string{"conference league"}, value: 65, sport: "football"},
	{match: []string{"english premier league", "epl", "sky sports premier league"}, value: 95, sport: "football"},
	{match: []string{"premier league"}, exclude: []string{"egyptian", "egypt", "russian", "scottish", "ukrainian", "kuwait", "kuwaiti", "bahrain", "bahraini", "qatar", "qatari", "lebanese", "jordanian", "iraqi", "syrian", "premier league 2", "women", "darts", "pdc", "hong kong", "maltese", "welsh", "irish"}, value: 95, sport: "football"},
	{match: []string{"saudi pro league", "roshn", "spl"}, value: 80, sport: "football"},
	{match: []string{"laliga hypermotion", "la liga 2", "segunda"}, value: 50, sport: "football"},
	{match: []string{"laliga", "la liga", "spanish league"}, value: 90, sport: "football"},
	{match: []string{"serie a"}, exclude: []string{"brazil", "brazilian", "brasileiro", "brasileirao", "women"}, value: 85, sport: "football"},
	{match: []string{"2 bundesliga", "2. bundesliga"}, value: 50, sport: "football"},
	{match: []string{"bundesliga", "b'liga"}, exclude: []string{"austria", "women", "frauen"}, value: 85, sport: "football"},
	{match: []string{"ligue 1"}, value: 80, sport: "football"},
	{match: []string{"copa del rey", "fa cup", "carabao", "efl cup", "coppa italia", "dfb pokal", "super cup", "supercopa", "supercoppa", "community shield"}, value: 75, sport: "football"},
	{match: []string{"euro 20", "euros", "copa america", "nations league", "africa cup", "afcon", "asian cup", "gulf cup", "arab cup"}, value: 85, sport: "football"},
	{match: []string{"efl", "championship", "sky bet"}, exclude: []string{"golf", "darts", "snooker", "rugby", "world"}, value: 60, sport: "football"},
	{match: []string{"spfl", "scottish prem"}, value: 55, sport: "football"},
	{match: []string{"eredivisie", "primeira liga", "liga portugal", "super lig", "süper lig", "egyptian", "mls", "liga mx"}, value: 55, sport: "football"},
	{match: []string{"motogp", "moto gp"}, value: 65, sport: "motorsport"},
	{match: []string{"practice", "training", "freies training", "fp1", "fp2", "fp3"}, exclude: []string{"football", "soccer"}, value: 60, sport: "motorsport"},
	{match: []string{"qualifying", "qualifikation", "sprint"}, exclude: []string{"football", "uefa", "fifa", "cup", "league", "athletics"}, value: 80, sport: "motorsport"},
	{match: []string{"race", "the race", "lights out"}, require: []string{"formula 1", "f1", "grand prix", "gp"}, exclude: []string{"f2", "f3", "classic", "highlights"}, value: 90, sport: "motorsport"},
	// beIN does not name the session; a race weekend is worth a row, not a prompt.
	{match: []string{"formula 1", "formula one", "f1", "grand prix", "gp"}, exclude: []string{"f2", "f3", "classic", "academy", "show", "notebook", "highlights"}, value: 75, sport: "motorsport"},
	{match: []string{"ufc", "boxing", "fight night", "ppv"}, value: 75, sport: "combat"},
	{match: []string{"wwe", "aew"}, value: 55, sport: "combat"},
	{match: []string{"nba"}, value: 70, sport: "basketball"},
	{match: []string{"nfl", "super bowl"}, value: 70, sport: "american-football"},
	{match: []string{"euroleague", "basketball"}, value: 50, sport: "basketball"},
	{match: []string{"wimbledon", "roland garros", "french open", "us open", "australian open", "atp finals", "atp 1000", "masters 1000", "wta finals"}, value: 75, sport: "tennis"},
	{match: []string{"atp", "wta", "tennis"}, value: 55, sport: "tennis"},
	{match: []string{"ipl", "test match", "ashes", "cricket", "t20", "odi"}, value: 60, sport: "cricket"},
	{match: []string{"six nations", "rugby", "nations championship"}, value: 60, sport: "rugby"},
	{match: []string{"ryder cup", "masters tournament", "the open", "pga", "golf", "dp world"}, value: 50, sport: "golf"},
	{match: []string{"darts", "pdc"}, value: 50, sport: "darts"},
	{match: []string{"snooker"}, value: 45, sport: "snooker"},
	{match: []string{"padel", "fip", "premier padel"}, value: 40, sport: "padel"},
}

// Clubs whose matches draw viewers whatever the competition.
var sportsMarqueeClubs = []string{
	"real madrid", "barcelona", "manchester city", "man city", "manchester united", "man utd", "liverpool",
	"arsenal", "chelsea", "tottenham", "bayern", "dortmund", "paris saint germain", "psg", "juventus",
	"inter", "milan", "atletico", "al hilal", "al nassr", "al ittihad", "al ahli", "al ahly", "zamalek",
	"newcastle", "napoli",
}

// The rule vocabulary is static. Normalize its word boundaries once, just
// as we normalize each event title before looking it up.
func init() {
	prepare := func(phrases []string) {
		for i, phrase := range phrases {
			phrases[i] = " " + strings.Join(normalizedFootballWords(phrase), " ") + " "
		}
	}
	for _, rule := range sportsCompetitionRules {
		prepare(rule.match)
		prepare(rule.require)
		prepare(rule.exclude)
	}
	prepare(sportsMarqueeClubs)
}

func sportsText(event SportsEvent) string {
	return " " + strings.Join(normalizedFootballWords(event.Title+" "+event.Competition+" "+event.Subtitle), " ") + " "
}

func sportsRuleFor(text string) *sportsRule {
	for index := range sportsCompetitionRules {
		rule := &sportsCompetitionRules[index]
		if containsAnyPhrase(text, rule.match) && !containsAnyPhrase(text, rule.exclude) &&
			(len(rule.require) == 0 || containsAnyPhrase(text, rule.require)) {
			return rule
		}
	}
	return nil
}

func containsAnyPhrase(text string, phrases []string) bool {
	for _, phrase := range phrases {
		if strings.Contains(text, phrase) {
			return true
		}
	}
	return false
}

func sportsEventImportance(event SportsEvent) int {
	text := sportsText(event)
	value := 40
	if rule := sportsRuleFor(text); rule != nil {
		value = rule.value
	}
	if containsAnyPhrase(text, sportsMarqueeClubs) {
		value += 5
	}
	return min(value, 100)
}

var versusTitle = regexp.MustCompile(`(?i)\s(?:v|vs|vs\.)\s`)

// Tennis listings name players with their country: "Casper Ruud (NOR) vs …".
var playerCountry = regexp.MustCompile(`\([A-Z]{3}\)`)

func sportsEventSport(text string) string {
	normalized := " " + strings.Join(normalizedFootballWords(text), " ") + " "
	if rule := sportsRuleFor(normalized); rule != nil {
		return rule.sport
	}
	if playerCountry.MatchString(text) {
		return "tennis"
	}
	if versusTitle.MatchString(text) {
		return "football"
	}
	return "sports"
}
