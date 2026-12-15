package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"log"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"

	"golang.org/x/text/unicode/norm"
)

// Football fixtures are linked to live channels through the provider's guide:
// a channel carries a match when a programme airing at kickoff is titled with
// both teams on opposite sides of a separator ("Slavia - Arsenal", "Bristol
// City x Wolverhampton (Direto)"). Measured on 2026-11-05 against the real
// guide, a match is typically listed on 2–20 channels across countries.
const (
	fixtureChannelGuide = "GUIDE"
	// The programme must be on air shortly after kickoff and continue well
	// into the match; a short pre-match show does not count.
	fixtureGuideStartSlack  = 20 * time.Minute
	fixtureGuideMinimumRun  = 45 * time.Minute
	fixtureGuideMaximumSpan = 5 * time.Hour
	maximumFixtureChannels  = 12
)

// fixtureSideBoundary ends a team name inside one side of a title.
var fixtureSideBoundary = regexp.MustCompile(`[:|()\[\]{}/•·,;!?"«»]|\s(?:-|–|—|v|vs|vs\.|v\.|x)\s`)

// Words that qualify a club name without identifying it. Two clubs that share
// a city differ in exactly these (Manchester City/United, Bristol City/Rovers).
var footballQualifierWords = map[string]struct{}{
	"city": {}, "united": {}, "town": {}, "county": {}, "rovers": {}, "wanderers": {},
	"athletic": {}, "albion": {}, "hotspur": {}, "real": {}, "olympique": {}, "borough": {},
	"rangers": {}, "argyle": {}, "orient": {}, "wednesday": {}, "villa": {}, "palace": {},
}

// Words a broadcaster adds next to the teams.
var footballBroadcastWords = map[string]struct{}{
	"live": {}, "en": {}, "vivo": {}, "direto": {}, "directo": {}, "direct": {}, "diretta": {},
	"hd": {}, "fhd": {}, "uhd": {}, "4k": {}, "sd": {}, "ao": {}, "na": {}, "uzivo": {}, "uživo": {},
	"canli": {}, "w": {}, "fk": {}, "sk": {}, "ac": {}, "as": {}, "ssc": {}, "if": {}, "bk": {},
	"women": {}, "u21": {}, "u19": {}, "nk": {}, "hnk": {}, "rcd": {}, "ogc": {}, "losc": {},
}

// Short forms broadcasters commonly use for a whole club name.
var footballTeamShortForms = map[string][]string{
	"paris saint germain":      {"psg"},
	"manchester united":        {"man utd", "man united"},
	"manchester city":          {"man city"},
	"tottenham hotspur":        {"spurs", "tottenham"},
	"wolverhampton wanderers":  {"wolves"},
	"internazionale":           {"inter"},
	"inter milan":              {"inter"},
	"atletico madrid":          {"atletico", "atl madrid"},
	"athletic bilbao":          {"athletic", "bilbao"},
	"bayern munich":            {"bayern"},
	"borussia monchengladbach": {"gladbach", "monchengladbach"},
	"sporting cp":              {"sporting", "sporting lisbon"},
	"red bull salzburg":        {"salzburg"},
	"rb leipzig":               {"leipzig"},
}

// fixtureTeamForms returns the token sequences a title may use for a team.
func fixtureTeamForms(team string) [][]string {
	full := normalizedFixtureTokens(team)
	if len(full) == 0 {
		return nil
	}
	forms := [][]string{full}
	for _, short := range footballTeamShortForms[strings.Join(full, " ")] {
		forms = append(forms, normalizedFixtureTokens(short))
	}
	return forms
}

// Normalize each guide title once before comparing it with the fixtures at kickoff.
type fixtureTitleSide struct{ left, right []string }
type fixtureTitleSides []fixtureTitleSide

func parseFixtureTitle(title string) fixtureTitleSides {
	if compactFixtureTitle.MatchString(title) {
		title = strings.Replace(title, "-", " - ", 1)
	}
	var sides fixtureTitleSides
	for _, location := range fixtureTitleSeparator.FindAllStringIndex(title, -1) {
		left := fixtureSideTokens(title[:location[0]], true)
		right := fixtureSideTokens(title[location[1]:], false)
		if len(left) > 0 && len(right) > 0 {
			sides = append(sides, fixtureTitleSide{left, right})
		}
	}
	return sides
}

func (sides fixtureTitleSides) matches(home, away [][]string) bool {
	for _, side := range sides {
		if (fixtureSideMatches(side.left, home) && fixtureSideMatches(side.right, away)) ||
			(fixtureSideMatches(side.left, away) && fixtureSideMatches(side.right, home)) {
			return true
		}
	}
	return false
}

// fixtureSideTokens returns the words of one side nearest the separator: the
// last segment of the left side or the first segment of the right side.
func fixtureSideTokens(side string, left bool) []string {
	boundaries := fixtureSideBoundary.FindAllStringIndex(side, -1)
	if len(boundaries) > 0 {
		if left {
			side = side[boundaries[len(boundaries)-1][1]:]
		} else {
			side = side[:boundaries[0][0]]
		}
	}
	words := normalizedFootballWords(side)
	tokens := make([]string, 0, len(words))
	for index, word := range words {
		if _, ignored := ignoredFootballNameTokens[word]; ignored {
			continue
		}
		if _, broadcast := footballBroadcastWords[word]; broadcast {
			continue
		}
		if len(word) == 4 && word[0] >= '1' && word[0] <= '2' && strings.Trim(word, "0123456789") == "" {
			continue // a season or year
		}
		if alias := normalizedFootballAliases[word]; alias != "" {
			word = alias
		}
		if word == "man" && index+1 < len(words) {
			switch words[index+1] {
			case "city", "united", "utd":
				word = "manchester"
			}
		}
		tokens = append(tokens, word)
	}
	return tokens
}

// fixtureSideMatches accepts a side that contains an identifying word of
// the team ("Kairat Almaty" for Kairat, "Atletico-MG" for Atlético Mineiro,
// "Olympique Lyon" for Olympique Lyonnais). The opponent on the other side
// and the kickoff time carry the rest of the evidence. A side that adds a
// different qualifier of the same name is another club: "Manchester United"
// never stands for Manchester City.
func fixtureSideMatches(side []string, forms [][]string) bool {
	for _, form := range forms {
		matched := false
		formQualifiers := make(map[string]struct{})
		for _, token := range form {
			if _, qualifier := footballQualifierWords[token]; qualifier {
				formQualifiers[token] = struct{}{}
				continue
			}
			for _, candidate := range side {
				if fixtureTokensMatch(token, candidate) {
					matched = true
					break
				}
			}
		}
		if !matched {
			continue
		}
		conflict := false
		if len(formQualifiers) > 0 {
			for _, token := range side {
				if _, qualifier := footballQualifierWords[token]; !qualifier {
					continue
				}
				if _, shared := formQualifiers[token]; !shared {
					conflict = true
					break
				}
			}
		}
		if !conflict {
			return true
		}
	}
	return false
}

// fixtureTokensMatch compares one team word with one title word. Words of
// four or more letters also match a longer form ("lyon"/"lyonnais").
func fixtureTokensMatch(team, title string) bool {
	if len(team) < 3 || len(title) < 3 {
		return team == title && len(team) >= 2 && !isFootballNumber(team)
	}
	if team == title {
		return true
	}
	if len(team) >= 4 && len(title) >= 4 {
		return strings.HasPrefix(team, title) || strings.HasPrefix(title, team)
	}
	return false
}

func isFootballNumber(value string) bool {
	return strings.Trim(value, "0123456789") == ""
}

// guideFixtureCandidate is a fixture-shaped programme airing near a kickoff.
type guideFixtureCandidate struct {
	ChannelKey string
	StartAt    time.Time
	EndAt      time.Time
	Title      string
}

func fixtureGuideCoversKickoff(candidate guideFixtureCandidate, kickoff time.Time) bool {
	return !candidate.StartAt.After(kickoff.Add(fixtureGuideStartSlack)) &&
		!candidate.EndAt.Before(kickoff.Add(fixtureGuideMinimumRun)) &&
		candidate.EndAt.Sub(candidate.StartAt) <= fixtureGuideMaximumSpan
}

// Titles often air on several channels and several matches can kick off at
// once. Build the eligible title-to-channel list once for that kickoff.
type kickoffProgramme struct {
	sides    fixtureTitleSides
	channels []string
}

func programmesAtKickoff(kickoff time.Time, candidates []guideFixtureCandidate, parsed map[string]fixtureTitleSides) []kickoffProgramme {
	earliest := kickoff.Add(-fixtureGuideMaximumSpan)
	latest := kickoff.Add(fixtureGuideStartSlack)
	first := sort.Search(len(candidates), func(i int) bool { return !candidates[i].StartAt.Before(earliest) })
	byTitle := make(map[string]int)
	var programmes []kickoffProgramme
	for _, candidate := range candidates[first:] {
		if candidate.StartAt.After(latest) {
			break
		}
		if !fixtureGuideCoversKickoff(candidate, kickoff) {
			continue
		}
		i, found := byTitle[candidate.Title]
		if !found {
			sides, ok := parsed[candidate.Title]
			if !ok {
				sides = parseFixtureTitle(candidate.Title)
				parsed[candidate.Title] = sides
			}
			i = len(programmes)
			byTitle[candidate.Title] = i
			programmes = append(programmes, kickoffProgramme{sides: sides})
		}
		programmes[i].channels = append(programmes[i].channels, candidate.ChannelKey)
	}
	return programmes
}

func matchFixtureGuideChannels(fixture FootballFixture, programmes []kickoffProgramme) []string {
	home, away := fixtureTeamForms(fixture.HomeTeam), fixtureTeamForms(fixture.AwayTeam)
	seen := make(map[string]struct{})
	for _, programme := range programmes {
		if programme.sides.matches(home, away) {
			for _, key := range programme.channels {
				seen[key] = struct{}{}
			}
		}
	}
	var keys []string
	for key := range seen {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	return keys
}

// fixtureGuideMatchCache keeps fixture → guide channel keys for one guide
// generation, so repeated fixture reads do not rescan the guide.
type fixtureGuideMatchCache struct {
	mu         sync.Mutex
	generation int64
	entries    map[string][]string
}

func (c *fixtureGuideMatchCache) reset(generation int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.generation = generation
	c.entries = make(map[string][]string)
}

func (c *fixtureGuideMatchCache) get(generation int64, key string) ([]string, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.generation != generation || c.entries == nil {
		return nil, false
	}
	value, found := c.entries[key]
	return value, found
}

func (c *fixtureGuideMatchCache) put(generation int64, key string, value []string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if generation < c.generation {
		return // A newer guide was published while this request was matching.
	}
	if c.generation != generation || c.entries == nil {
		c.generation = generation
		c.entries = make(map[string][]string)
	}
	if len(c.entries) >= maximumFootballFixtures {
		c.entries = make(map[string][]string)
	}
	c.entries[key] = value
}

func fixtureGuideMatchKey(fixture FootballFixture) string {
	return fixture.ID + "\x00" + fixture.KickoffAt.UTC().Format(time.RFC3339Nano) + "\x00" + fixture.HomeTeam + "\x00" + fixture.AwayTeam
}

// GuideFixtureCandidates returns fixture-shaped programmes that could cover a
// kickoff in [first,last], in start order. The partial index skips other titles.
func (s *Store) GuideFixtureCandidates(ctx context.Context, providerID, generation int64, first, last time.Time) ([]guideFixtureCandidate, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT channel_key, start_at, end_at, title, description FROM epg_guide_programmes
		WHERE provider_id=? AND generation=? AND fixture_candidate
			AND start_at BETWEEN ? AND ? AND end_at >= ?
		ORDER BY start_at`,
		providerID, generation,
		first.Add(-fixtureGuideMaximumSpan).UnixMilli(), last.Add(fixtureGuideStartSlack).UnixMilli(),
		first.Add(fixtureGuideMinimumRun).UnixMilli(),
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []guideFixtureCandidate
	for rows.Next() {
		var candidate guideFixtureCandidate
		var startAt, endAt int64
		var description string
		if err := rows.Scan(&candidate.ChannelKey, &startAt, &endAt, &candidate.Title, &description); err != nil {
			return nil, err
		}
		candidate.Title = guideFixtureTitle(candidate.Title, description)
		candidate.StartAt, candidate.EndAt = time.UnixMilli(startAt).UTC(), time.UnixMilli(endAt).UTC()
		out = append(out, candidate)
	}
	return out, rows.Err()
}

type guideLiveChannel struct {
	fixtureLiveChannel
	GuideKey      string
	ChannelNumber sql.NullInt64
	GroupSort     int
	CategorySort  int
}

// guideLiveChannels returns the visible live channels for guide channel keys.
func (s *Store) guideLiveChannels(ctx context.Context, keys []string) (map[string][]guideLiveChannel, error) {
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
			LEFT JOIN categories c
				ON c.provider_id=m.provider_id AND c.generation=p.generation
				AND c.type=m.type AND c.remote_id=m.category_remote_id
			WHERE m.provider_id=? AND m.type='LIVE' AND m.generation=p.generation
				AND m.hidden=0 AND m.locked=0
				AND (m.category_remote_id='' OR (c.id IS NOT NULL AND c.hidden=0 AND c.locked=0))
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
		if err := rows.Err(); err != nil {
			return nil, err
		}
	}
	return out, nil
}

// Provider channel names carry a category prefix ("UK:", "8K:", "VIP:"),
// quality words, often as Unicode superscripts ("ᴴᴰ", "ᴿᴬᵂ", "ʰᵉᵛᶜ"), and "◉"
// on the offer that has a catch-up archive.
var (
	channelNamePrefix  = regexp.MustCompile(`^\s*([\p{L}\p{N}]{1,5})\s*:\s*`)
	channelQualityWord = map[string]struct{}{
		"hd": {}, "fhd": {}, "uhd": {}, "sd": {}, "lq": {}, "raw": {}, "hevc": {}, "h265": {}, "4k": {}, "8k": {},
		"1080p": {}, "2160p": {}, "3840p": {}, "50": {}, "60": {}, "fps": {}, "vip": {},
	}
)

const channelCatchupMarker = "◉"

// channelNameParts returns a channel's category prefix and its words without
// prefix, symbols or superscript styling.
func channelNameParts(name string) (string, []string) {
	folded := norm.NFKC.String(strings.ReplaceAll(name, "⚽", "o"))
	prefix := ""
	if match := channelNamePrefix.FindStringSubmatch(folded); match != nil {
		prefix = strings.ToUpper(match[1])
		folded = folded[len(match[0]):]
	}
	return prefix, normalizedFootballWords(folded)
}

// channelBaseName identifies one broadcaster channel across its offers:
// "UK: TNT SPORTS 1 ᴴᴰ ◉" and "VIP: TNT SPORT 1 ᴿᴬᵂ" are both "tnt sport 1".
func channelBaseName(name string) string {
	_, words := channelNameParts(name)
	base := make([]string, 0, len(words))
	for _, word := range words {
		if _, quality := channelQualityWord[word]; quality {
			continue
		}
		if word == "sports" {
			word = "sport"
		}
		base = append(base, word)
	}
	return strings.Join(base, " ")
}

// fixtureVariantRank orders the offers of one channel by how well they play
// on a TV: HD, then the heavier RAW feed, SD, low quality, HEVC, and 4K/UHD
// (often event-only) last. A category prefix such as "8K:" is not a quality.
func fixtureVariantRank(name string) int {
	_, words := channelNameParts(name)
	has := make(map[string]bool, len(words))
	for _, word := range words {
		has[word] = true
	}
	switch {
	case has["4k"] || has["uhd"] || has["2160p"] || has["3840p"] || has["8k"]:
		return 5
	case has["hevc"] || has["h265"]:
		return 4
	case has["lq"]:
		return 3
	case has["sd"] && !has["hd"] && !has["fhd"]:
		return 2
	case has["raw"] && !has["hd"] && !has["fhd"]:
		return 1
	}
	return 0
}

// fixtureChannelOffer is one candidate offer with its ranking inputs.
type fixtureChannelOffer struct {
	guideLiveChannel
	rank     int
	affinity int
	catchup  bool
	base     string
}

func newFixtureChannelOffer(channel guideLiveChannel, affinity map[string]int) fixtureChannelOffer {
	prefix, _ := channelNameParts(channel.Name)
	return fixtureChannelOffer{
		guideLiveChannel: channel, rank: fixtureVariantRank(channel.Name), affinity: affinity[prefix],
		catchup: strings.Contains(channel.Name, channelCatchupMarker), base: channelBaseName(channel.Name),
	}
}

// betterFixtureOffer orders two offers of the same channel.
func betterFixtureOffer(left, right fixtureChannelOffer) bool {
	if left.rank != right.rank {
		return left.rank < right.rank
	}
	if left.affinity != right.affinity {
		return left.affinity > right.affinity
	}
	if left.catchup != right.catchup {
		return left.catchup
	}
	return lessCatalogOrder(left.guideLiveChannel, right.guideLiveChannel)
}

func lessCatalogOrder(left, right guideLiveChannel) bool {
	if left.GroupSort != right.GroupSort {
		return left.GroupSort < right.GroupSort
	}
	if left.CategorySort != right.CategorySort {
		return left.CategorySort < right.CategorySort
	}
	if left.ChannelNumber.Valid != right.ChannelNumber.Valid {
		return left.ChannelNumber.Valid
	}
	if left.ChannelNumber.Int64 != right.ChannelNumber.Int64 {
		return left.ChannelNumber.Int64 < right.ChannelNumber.Int64
	}
	return left.ID < right.ID
}

// fixtureGuideChannelList picks the best offer of each channel carrying the
// match, merges guide ids that name the same channel, and lists channels from
// the categories this catalog's viewers watch first.
func fixtureGuideChannelList(keys []string, channels map[string][]guideLiveChannel, affinity map[string]int) []FootballFixtureChannel {
	byBase := make(map[string]fixtureChannelOffer)
	for _, key := range keys {
		for _, channel := range channels[key] {
			offer := newFixtureChannelOffer(channel, affinity)
			base := offer.base
			if base == "" {
				base = "id:" + channel.ID
			}
			if current, found := byBase[base]; !found || betterFixtureOffer(offer, current) {
				byBase[base] = offer
			}
		}
	}
	best := make([]fixtureChannelOffer, 0, len(byBase))
	for _, offer := range byBase {
		best = append(best, offer)
	}
	sort.Slice(best, func(i, j int) bool {
		left, right := best[i], best[j]
		if left.affinity != right.affinity {
			return left.affinity > right.affinity
		}
		if left.rank != right.rank {
			return left.rank < right.rank
		}
		return lessCatalogOrder(left.guideLiveChannel, right.guideLiveChannel)
	})
	out := make([]FootballFixtureChannel, 0, min(len(best), maximumFixtureChannels))
	for _, channel := range best {
		if len(out) == maximumFixtureChannels {
			break
		}
		out = append(out, FootballFixtureChannel{
			ChannelID: channel.ID, ChannelRemoteID: channel.RemoteID, Name: channel.Name,
			LogoURL: channel.LogoURL, MatchSource: fixtureChannelGuide,
		})
	}
	return out
}

// liveViewingAffinity counts recent live playback per channel-name prefix
// ("UK", "4K", "AR") from playback telemetry, so fixture channels list the
// categories this catalog's viewers actually use first.
func (s *Store) liveViewingAffinity(ctx context.Context, since time.Time) (map[string]int, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT payload FROM stream_observations
		WHERE content_type='LIVE' AND observed_at>=? AND outcome IN ('partial', 'completed', 'cancelled')
		ORDER BY observed_at DESC LIMIT 20000`, since.UnixMilli())
	if err != nil {
		return nil, err
	}
	plays := make(map[string]int)
	for rows.Next() {
		var payload string
		if err := rows.Scan(&payload); err != nil {
			rows.Close()
			return nil, err
		}
		var observation struct {
			MediaID string `json:"media_id"`
		}
		if json.Unmarshal([]byte(payload), &observation) == nil && observation.MediaID != "" {
			plays[observation.MediaID]++
		}
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	// Both lists serve the default provider of this catalog. Only its channel
	// names contribute to the shared ranking, including on admin reads.
	ids := make([]any, 0, len(plays))
	for id := range plays {
		ids = append(ids, id)
	}
	affinity := make(map[string]int)
	for start := 0; start < len(ids); start += 500 {
		batch := ids[start:min(start+500, len(ids))]
		names, err := s.db.QueryContext(ctx, `SELECT id, name FROM media
			WHERE provider_id=? AND type='LIVE' AND id IN (`+placeholders(len(batch))+`)`,
			append([]any{defaultProviderID}, batch...)...)
		if err != nil {
			return nil, err
		}
		for names.Next() {
			var id, name string
			if err := names.Scan(&id, &name); err != nil {
				names.Close()
				return nil, err
			}
			if prefix, _ := channelNameParts(name); prefix != "" {
				affinity[prefix] += plays[id]
			}
		}
		if err := names.Close(); err != nil {
			return nil, err
		}
		if err := names.Err(); err != nil {
			return nil, err
		}
	}
	return affinity, nil
}

// fixtureChannelAffinity caches liveViewingAffinity for an hour.
func (s *Service) fixtureChannelAffinity(ctx context.Context, now time.Time) map[string]int {
	s.fixtureAffinityMu.Lock()
	defer s.fixtureAffinityMu.Unlock()
	if s.fixtureAffinity != nil && now.Sub(s.fixtureAffinityAt) < time.Hour {
		return s.fixtureAffinity
	}
	affinity, err := s.store.liveViewingAffinity(ctx, now.Add(-30*24*time.Hour))
	if err != nil {
		log.Printf("fixture channel affinity unavailable: %v", redactError(err))
		return s.fixtureAffinity
	}
	s.fixtureAffinity, s.fixtureAffinityAt = affinity, now
	return affinity
}

// attachFixtureGuideChannels links each fixture without a configured channel
// to the live channels whose guide lists the match at kickoff.
func (s *Service) attachFixtureGuideChannels(ctx context.Context, fixtures []FootballFixture, now time.Time) error {
	guide := s.publishedGuide(ctx)
	if guide == nil {
		return nil
	}
	keysByFixture := make([][]string, len(fixtures))
	pending := make(map[time.Time][]int)
	for index, fixture := range fixtures {
		if len(fixture.Channels) > 0 {
			continue
		}
		if keys, found := s.fixtureGuideMatches.get(guide.Generation, fixtureGuideMatchKey(fixture)); found {
			keysByFixture[index] = keys
			continue
		}
		day := fixture.KickoffAt.UTC().Truncate(24 * time.Hour)
		pending[day] = append(pending[day], index)
	}
	// ListFootballFixtures orders rows by kickoff. Read overlapping candidate
	// windows once per day and compare each fixture only with nearby starts.
	for _, indices := range pending {
		first, last := fixtures[indices[0]].KickoffAt, fixtures[indices[len(indices)-1]].KickoffAt
		candidates, err := s.store.GuideFixtureCandidates(ctx, defaultProviderID, guide.Generation, first, last)
		if err != nil {
			return err
		}
		titles := make(map[string]fixtureTitleSides)
		var programmes []kickoffProgramme
		var kickoff time.Time
		for _, index := range indices {
			if err := ctx.Err(); err != nil {
				return err
			}
			fixture := fixtures[index]
			if !fixture.KickoffAt.Equal(kickoff) {
				kickoff = fixture.KickoffAt
				programmes = programmesAtKickoff(kickoff, candidates, titles)
			}
			keys := matchFixtureGuideChannels(fixture, programmes)
			s.fixtureGuideMatches.put(guide.Generation, fixtureGuideMatchKey(fixture), keys)
			keysByFixture[index] = keys
		}
	}
	removeConflictingGuideMatches(fixtures, keysByFixture)
	unique := make(map[string]struct{})
	for _, keys := range keysByFixture {
		for _, key := range keys {
			unique[key] = struct{}{}
		}
	}
	if len(unique) == 0 {
		return nil
	}
	keys := make([]string, 0, len(unique))
	for key := range unique {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	channels, err := s.store.guideLiveChannels(ctx, keys)
	if err != nil {
		return err
	}
	affinity := s.fixtureChannelAffinity(ctx, now)
	for index := range fixtures {
		if len(keysByFixture[index]) == 0 {
			continue
		}
		fixtures[index].Channels = fixtureGuideChannelList(keysByFixture[index], channels, affinity)
		if len(fixtures[index].Channels) > 0 {
			fixtures[index].ChannelID = fixtures[index].Channels[0].ChannelID
			fixtures[index].ChannelRemoteID = fixtures[index].Channels[0].ChannelRemoteID
		}
	}
	return nil
}

// A guide key claiming different games at the same kickoff is ambiguous.
// Filter the page without changing any cached per-fixture slices.
func removeConflictingGuideMatches(fixtures []FootballFixture, keys [][]string) {
	type listing struct {
		at  int64
		key string
	}
	count := map[listing]int{}
	for i, group := range keys {
		for _, key := range group {
			count[listing{fixtures[i].KickoffAt.Unix(), key}]++
		}
	}
	for i, group := range keys {
		if len(group) == 0 {
			continue
		}
		var kept []string
		for _, key := range group {
			if count[listing{fixtures[i].KickoffAt.Unix(), key}] == 1 {
				kept = append(kept, key)
			}
		}
		keys[i] = kept
	}
}

// warmFixtureGuideMatches links the default fixture window to channels right
// after a guide import, so the first fixtures read does not pay for matching.
func (s *Service) warmFixtureGuideMatches(ctx context.Context) {
	started := time.Now().UTC()
	fixtures, err := s.store.ListFootballFixtures(ctx, started.Add(-6*time.Hour), started.Add(14*24*time.Hour), maximumFootballFixtures)
	if err == nil {
		err = s.attachFixtureGuideChannels(ctx, fixtures, started)
	}
	if err != nil {
		if !errors.Is(err, context.Canceled) {
			log.Printf("fixture guide warm failed: %v", redactError(err))
		}
		return
	}
	linked := 0
	for _, fixture := range fixtures {
		if len(fixture.Channels) > 0 {
			linked++
		}
	}
	log.Printf("event=fixture_guide_warm fixtures=%d linked=%d duration=%s", len(fixtures), linked,
		time.Since(started).Round(time.Millisecond))
}
