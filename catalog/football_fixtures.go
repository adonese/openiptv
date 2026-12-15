package main

import (
	"context"
	"database/sql"
	"errors"
	"sort"
	"strings"
	"time"
	"unicode"

	"golang.org/x/text/unicode/norm"
)

const (
	maximumFootballFixtures        = 5000
	fixtureChannelExplicit         = "EXPLICIT"
	minimumDuplicateTeamSimilarity = 0.5
)

type fixtureLiveChannel struct {
	ID       string
	RemoteID string
	Name     string
	LogoURL  string
}

func (s *Store) ListFootballFixtures(
	ctx context.Context,
	from time.Time,
	to time.Time,
	limit int,
) ([]FootballFixture, error) {
	if !to.After(from) {
		return nil, errors.New("fixture end must be after start")
	}
	if limit <= 0 || limit > maximumFootballFixtures {
		limit = maximumFootballFixtures
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT id, source, league, kickoff_at, home_team, away_team, broadcaster,
			channel_id, channel_remote_id, source_event_id, status, home_score, away_score,
			match_clock, status_observed_at
		FROM football_fixtures
		WHERE kickoff_at>=? AND kickoff_at<?
		ORDER BY kickoff_at, CASE WHEN source='bbc' THEN 0 ELSE 1 END, id
		LIMIT ?
	`, from.UTC().UnixMilli(), to.UTC().UnixMilli(), limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := make([]FootballFixture, 0)
	for rows.Next() {
		var item FootballFixture
		var kickoffAt int64
		var observedAt sql.NullInt64
		if err := rows.Scan(
			&item.ID, &item.Source, &item.League, &kickoffAt, &item.HomeTeam, &item.AwayTeam,
			&item.Broadcaster, &item.ChannelID, &item.ChannelRemoteID,
			&item.SourceEventID, &item.Status, &item.HomeScore, &item.AwayScore,
			&item.MatchClock, &observedAt,
		); err != nil {
			return nil, err
		}
		if observedAt.Valid {
			updated := time.UnixMilli(observedAt.Int64).UTC()
			item.StatusUpdatedAt = &updated
		}
		item.KickoffAt = time.UnixMilli(kickoffAt).UTC()
		item.Channels = make([]FootballFixtureChannel, 0)
		items = append(items, item)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	needsChannelLookup := false
	for _, item := range items {
		if item.ChannelID != "" || item.ChannelRemoteID != "" {
			needsChannelLookup = true
			break
		}
	}
	if needsChannelLookup {
		channels, err := s.fixtureLiveChannels(ctx)
		if err != nil {
			return nil, err
		}
		for index := range items {
			items[index].Channels = correlateExplicitFixtureChannel(items[index], channels)
		}
	}
	merged := mergeDuplicateFootballFixtures(items)
	for index := range merged {
		// The deprecated scalar fields must never preserve a stale source link.
		// Keep them as a compatibility projection of the first eligible channel.
		merged[index].ChannelID = ""
		merged[index].ChannelRemoteID = ""
		if len(merged[index].Channels) > 0 {
			merged[index].ChannelID = merged[index].Channels[0].ChannelID
			merged[index].ChannelRemoteID = merged[index].Channels[0].ChannelRemoteID
		}
	}
	return merged, nil
}

func (s *Store) fixtureLiveChannels(ctx context.Context) ([]fixtureLiveChannel, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT m.id, m.remote_id, m.name, m.logo_url
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN categories c
			ON c.provider_id=m.provider_id AND c.generation=p.generation
			AND c.type=m.type AND c.remote_id=m.category_remote_id
		WHERE m.provider_id=? AND m.type='LIVE' AND m.generation=p.generation
			AND m.hidden=0 AND m.locked=0
			AND (
				m.category_remote_id=''
				OR (c.id IS NOT NULL AND c.hidden=0 AND c.locked=0)
			)
		ORDER BY m.channel_number NULLS LAST, lower(m.name), m.id
	`, defaultProviderID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	channels := make([]fixtureLiveChannel, 0)
	for rows.Next() {
		var channel fixtureLiveChannel
		if err := rows.Scan(
			&channel.ID, &channel.RemoteID, &channel.Name, &channel.LogoURL,
		); err != nil {
			return nil, err
		}
		channels = append(channels, channel)
	}
	return channels, rows.Err()
}

func correlateExplicitFixtureChannel(
	fixture FootballFixture,
	channels []fixtureLiveChannel,
) []FootballFixtureChannel {
	if fixture.ChannelID == "" && fixture.ChannelRemoteID == "" {
		return []FootballFixtureChannel{}
	}
	for _, channel := range channels {
		if channel.ID == fixture.ChannelID ||
			(fixture.ChannelRemoteID != "" && channel.RemoteID == fixture.ChannelRemoteID) {
			return []FootballFixtureChannel{{
				ChannelID: channel.ID, ChannelRemoteID: channel.RemoteID, Name: channel.Name,
				LogoURL: channel.LogoURL, MatchSource: fixtureChannelExplicit,
			}}
		}
	}
	return []FootballFixtureChannel{}
}

func mergeDuplicateFootballFixtures(items []FootballFixture) []FootballFixture {
	merged := make([]FootballFixture, 0, len(items))
	byKickoff := make(map[int64][]int)
	byBBCEvent := make(map[string]int)
	for _, item := range items {
		// Normalize before merging so fixtures unique to a league-owned source
		// use the same chip as BBC fixtures, including rows already in storage.
		item.League = canonicalFootballLeague(item.League)
		item.LeagueID = footballLeagueID(item.League)
		minute := item.KickoffAt.Unix() / 60
		matchedIndex := -1
		bbcEvent := item.SourceEventID != "" && (item.Source == "bbc" || strings.HasPrefix(item.Source, "bbc-"))
		if bbcEvent {
			if index, found := byBBCEvent[item.SourceEventID]; found {
				matchedIndex = index
			}
		}
		for _, candidateIndex := range byKickoff[minute] {
			if matchedIndex >= 0 {
				break
			}
			candidate := merged[candidateIndex]
			homeSimilarity := footballTeamSimilarity(candidate.HomeTeam, item.HomeTeam)
			awaySimilarity := footballTeamSimilarity(candidate.AwayTeam, item.AwayTeam)
			if homeSimilarity >= minimumDuplicateTeamSimilarity &&
				awaySimilarity >= minimumDuplicateTeamSimilarity &&
				(homeSimilarity == 1 || awaySimilarity == 1) {
				matchedIndex = candidateIndex
				break
			}
		}
		if matchedIndex < 0 {
			byKickoff[minute] = append(byKickoff[minute], len(merged))
			if bbcEvent {
				byBBCEvent[item.SourceEventID] = len(merged)
			}
			merged = append(merged, item)
			continue
		}
		if bbcEvent {
			byBBCEvent[item.SourceEventID] = matchedIndex
		}
		target := &merged[matchedIndex]
		byKickoff[minute] = append(byKickoff[minute], matchedIndex)
		if item.Source == "bbc" && target.Source != "bbc" {
			// A rescheduled live row may sort before the calendar row. Preserve
			// the same public identity regardless of source arrival/kickoff order.
			target.ID, target.Source = item.ID, item.Source
			target.LeagueID, target.League = item.LeagueID, item.League
			target.HomeTeam, target.AwayTeam = item.HomeTeam, item.AwayTeam
		}
		// A known, newer score supersedes a six-hour schedule snapshot. Unknown
		// observations cannot erase live data. Keep the existing public fixture ID.
		if item.StatusUpdatedAt != nil && item.Status != "" && item.Status != "UNKNOWN" &&
			(target.StatusUpdatedAt == nil || item.StatusUpdatedAt.After(*target.StatusUpdatedAt)) {
			target.Status, target.MatchClock = item.Status, item.MatchClock
			target.HomeScore, target.AwayScore = item.HomeScore, item.AwayScore
			target.StatusUpdatedAt = item.StatusUpdatedAt
			target.KickoffAt = item.KickoffAt
		}
		mergeFixtureChannels(target, item.Channels)
	}
	sort.SliceStable(merged, func(i, j int) bool { return merged[i].KickoffAt.Before(merged[j].KickoffAt) })
	return merged
}

func mergeFixtureChannels(target *FootballFixture, additions []FootballFixtureChannel) {
	seen := make(map[string]struct{}, len(target.Channels)+len(additions))
	for _, channel := range target.Channels {
		seen[channel.ChannelID] = struct{}{}
	}
	for _, channel := range additions {
		if _, duplicate := seen[channel.ChannelID]; duplicate {
			continue
		}
		seen[channel.ChannelID] = struct{}{}
		target.Channels = append(target.Channels, channel)
	}
	if target.ChannelID == "" && len(target.Channels) > 0 {
		target.ChannelID = target.Channels[0].ChannelID
		target.ChannelRemoteID = target.Channels[0].ChannelRemoteID
	}
}

var ignoredFootballNameTokens = map[string]struct{}{
	"afc": {}, "cd": {}, "cf": {}, "club": {}, "de": {}, "deportivo": {}, "fc": {},
	"football": {}, "futbol": {}, "r": {}, "sc": {}, "sv": {}, "ud": {}, "vfb": {},
}

var normalizedFootballAliases = map[string]string{
	"muenchen": "munich",
	"munchen":  "munich",
	"utd":      "united",
}

func normalizedFixtureTokens(value string) []string {
	raw := normalizedFootballWords(value)
	tokens := make([]string, 0, len(raw))
	for _, token := range raw {
		if _, ignored := ignoredFootballNameTokens[token]; ignored {
			continue
		}
		if len(token) == 4 && token[0] >= '0' && token[0] <= '9' {
			if _, err := time.Parse("2006", token); err == nil {
				continue
			}
		}
		if alias := normalizedFootballAliases[token]; alias != "" {
			token = alias
		}
		tokens = append(tokens, token)
	}
	return tokens
}

func normalizedFootballWords(value string) []string {
	decomposed := norm.NFD.String(strings.ToLower(value))
	var normalized strings.Builder
	space := true
	for _, character := range decomposed {
		switch {
		case unicode.Is(unicode.Mn, character):
			continue
		case unicode.IsLetter(character) || unicode.IsDigit(character):
			normalized.WriteRune(character)
			space = false
		case !space:
			normalized.WriteByte(' ')
			space = true
		}
	}
	return strings.Fields(normalized.String())
}

func footballLeagueID(league string) string {
	id := strings.Join(normalizedFootballWords(league), "-")
	if id == "" {
		return "football"
	}
	return id
}

// Explicit labels from the four league-owned sources in the Temporal config.
// Unknown competitions keep their identity; do not infer aliases from words
// such as "Bundesliga" inside another country's or a women's competition.
var footballLeagueAliases = map[string]string{
	"laliga ea sports":   "Spain - Spanish La Liga",
	"laliga hypermotion": "Spain - Spanish Segunda División",
	"bundesliga":         "Germany - German Bundesliga",
	"2. bundesliga":      "Germany - German 2. Bundesliga",
}

func canonicalFootballLeague(league string) string {
	if canonical, ok := footballLeagueAliases[strings.ToLower(strings.TrimSpace(league))]; ok {
		return canonical
	}
	return league
}

func footballTeamSimilarity(left, right string) float64 {
	leftTokens := normalizedFixtureTokens(left)
	rightTokens := normalizedFixtureTokens(right)
	if len(leftTokens) == 0 || len(rightTokens) == 0 {
		return 0
	}
	leftSet := make(map[string]struct{}, len(leftTokens))
	rightSet := make(map[string]struct{}, len(rightTokens))
	for _, token := range leftTokens {
		leftSet[token] = struct{}{}
	}
	for _, token := range rightTokens {
		rightSet[token] = struct{}{}
	}
	intersection := 0
	for token := range leftSet {
		if _, found := rightSet[token]; found {
			intersection++
		}
	}
	union := len(leftSet) + len(rightSet) - intersection
	if union == 0 {
		return 0
	}
	return float64(intersection) / float64(union)
}
