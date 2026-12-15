package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/sync/errgroup"
	"golang.org/x/sync/singleflight"
)

// A match centre for one fixture: its key events, team statistics and line-ups.
// BBC Sport publishes these per match as JSON containers keyed by the same event
// identifier the fixture sync already stores, so a fixture needs no extra
// mapping. Nothing is stored: the catalog reads them when a viewer opens a
// match and keeps them briefly, so every device watching a live match shares
// one upstream read.
const (
	footballMatchContainerBase   = "https://web-cdn.api.bbci.co.uk/wc-poll-data/container/"
	footballMatchSource          = "BBC Sport"
	footballMatchRequestTimeout  = 8 * time.Second
	footballMatchMaximumBytes    = 4 << 20
	footballMatchLiveTTL         = 30 * time.Second
	footballMatchPreMatchTTL     = 5 * time.Minute
	footballMatchFinishedTTL     = 30 * time.Minute
	footballMatchStaleFor        = 2 * time.Hour
	footballMatchCacheEntries    = 256
	footballMatchMaximumPlayers  = 40
	footballMatchMaximumEvents   = 80
	footballMatchBBCEventURNBase = "urn:bbc:sportsdata:football:event:"
)

var (
	errFootballMatchUnavailable = errors.New("match details are unavailable for this fixture")
	footballMatchEventIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{4,80}$`)
	footballMatchMinutePattern  = regexp.MustCompile(`^\s*(\d{1,3})\s*'?\s*(?:\+\s*(\d{1,2}))?`)
)

type FootballMatchDetails struct {
	FixtureID  string               `json:"fixture_id"`
	Status     string               `json:"status"`
	MatchClock string               `json:"match_clock,omitempty"`
	HomeScore  *int                 `json:"home_score"`
	AwayScore  *int                 `json:"away_score"`
	HalfTime   *FootballScorePair   `json:"half_time,omitempty"`
	Home       FootballMatchTeam    `json:"home"`
	Away       FootballMatchTeam    `json:"away"`
	Events     []FootballMatchEvent `json:"events"`
	Stats      []FootballMatchStat  `json:"stats"`
	Referee    string               `json:"referee,omitempty"`
	Source     string               `json:"source"`
	UpdatedAt  time.Time            `json:"updated_at"`
}

type FootballScorePair struct {
	Home int `json:"home"`
	Away int `json:"away"`
}

type FootballMatchTeam struct {
	Name        string                `json:"name"`
	ShortName   string                `json:"short_name,omitempty"`
	Code        string                `json:"code,omitempty"`
	Formation   string                `json:"formation,omitempty"`
	Manager     string                `json:"manager,omitempty"`
	Starters    []FootballMatchPlayer `json:"starters"`
	Substitutes []FootballMatchPlayer `json:"substitutes"`
}

type FootballMatchPlayer struct {
	Name        string `json:"name"`
	ShirtNumber *int   `json:"shirt_number,omitempty"`
	Position    string `json:"position,omitempty"`
	Captain     bool   `json:"captain,omitempty"`
	Goals       int    `json:"goals,omitempty"`
	YellowCards int    `json:"yellow_cards,omitempty"`
	RedCard     bool   `json:"red_card,omitempty"`
	SubbedOff   string `json:"subbed_off,omitempty"`
	SubbedOn    string `json:"subbed_on,omitempty"`
}

// FootballMatchEvent is one moment on the match timeline. Team is "home" or
// "away": the side credited, so an own goal sits with the team it counted for.
type FootballMatchEvent struct {
	Type      string `json:"type"`
	Team      string `json:"team"`
	TimeLabel string `json:"time_label"`
	Minute    int    `json:"minute"`
	AddedTime int    `json:"added_time,omitempty"`
	Player    string `json:"player"`
	PlayerOff string `json:"player_off,omitempty"`
}

type FootballMatchStat struct {
	Key   string  `json:"key"`
	Label string  `json:"label"`
	Home  float64 `json:"home"`
	Away  float64 `json:"away"`
	// Unit is "%" for shares, "" for counts. Decimals says how many digits to show.
	Unit     string `json:"unit,omitempty"`
	Decimals int    `json:"decimals,omitempty"`
}

type footballMatchCenter struct {
	baseURL string
	client  *http.Client
	now     func() time.Time
	group   singleflight.Group
	mu      sync.Mutex
	cache   map[string]footballMatchCacheEntry
}

type footballMatchCacheEntry struct {
	details   FootballMatchDetails
	fetchedAt time.Time
}

func newFootballMatchCenter() *footballMatchCenter {
	return &footballMatchCenter{
		baseURL: footballMatchContainerBase,
		client:  &http.Client{Timeout: footballMatchRequestTimeout},
		now:     time.Now,
		cache:   make(map[string]footballMatchCacheEntry),
	}
}

func (s *Service) footballMatch(w http.ResponseWriter, r *http.Request) {
	fixtureID := strings.TrimSpace(r.PathValue("id"))
	if fixtureID == "" || len(fixtureID) > 256 {
		writeErrorMessage(w, http.StatusBadRequest, "a fixture id is required")
		return
	}
	eventID, err := s.store.FootballFixtureBBCEvent(r.Context(), fixtureID)
	if errors.Is(err, sql.ErrNoRows) {
		writeErrorMessage(w, http.StatusNotFound, "fixture not found")
		return
	}
	if errors.Is(err, errFootballMatchUnavailable) {
		writeErrorMessage(w, http.StatusNotFound, err.Error())
		return
	}
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return
		}
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	details, err := s.footballMatches.details(r.Context(), eventID)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return
		}
		log.Printf("football match %s unavailable: %v", eventID, redactError(err))
		writeErrorMessage(w, http.StatusBadGateway, "match details are temporarily unavailable")
		return
	}
	details.FixtureID = fixtureID
	writeJSON(w, http.StatusOK, details)
}

// FootballFixtureBBCEvent returns the BBC event behind a public fixture id.
// A fixture published from another source borrows the event of the BBC row the
// fixture list merges with it: same kickoff minute and matching teams.
func (s *Store) FootballFixtureBBCEvent(ctx context.Context, fixtureID string) (string, error) {
	var source, eventID, home, away string
	var kickoffAt int64
	if err := s.db.QueryRowContext(ctx, `
		SELECT source, source_event_id, kickoff_at, home_team, away_team
		FROM football_fixtures WHERE id=?
	`, fixtureID).Scan(&source, &eventID, &kickoffAt, &home, &away); err != nil {
		return "", err
	}
	if isBBCFixtureSource(source) && footballMatchEventIDPattern.MatchString(eventID) {
		return eventID, nil
	}
	minute := time.UnixMilli(kickoffAt).UTC().Truncate(time.Minute)
	rows, err := s.db.QueryContext(ctx, `
		SELECT source, source_event_id, home_team, away_team
		FROM football_fixtures
		WHERE kickoff_at>=? AND kickoff_at<? AND id<>?
		ORDER BY CASE WHEN source='bbc' THEN 0 ELSE 1 END, id
	`, minute.UnixMilli(), minute.Add(time.Minute).UnixMilli(), fixtureID)
	if err != nil {
		return "", err
	}
	defer rows.Close()
	for rows.Next() {
		var candidateSource, candidateEvent, candidateHome, candidateAway string
		if err := rows.Scan(&candidateSource, &candidateEvent, &candidateHome, &candidateAway); err != nil {
			return "", err
		}
		if !isBBCFixtureSource(candidateSource) || !footballMatchEventIDPattern.MatchString(candidateEvent) {
			continue
		}
		homeSimilarity := footballTeamSimilarity(home, candidateHome)
		awaySimilarity := footballTeamSimilarity(away, candidateAway)
		if homeSimilarity >= minimumDuplicateTeamSimilarity && awaySimilarity >= minimumDuplicateTeamSimilarity &&
			(homeSimilarity == 1 || awaySimilarity == 1) {
			return candidateEvent, nil
		}
	}
	if err := rows.Err(); err != nil {
		return "", err
	}
	return "", errFootballMatchUnavailable
}

func isBBCFixtureSource(source string) bool {
	return source == "bbc" || strings.HasPrefix(source, "bbc-")
}

// details serves a fresh cached copy, or reads the match once for every caller
// waiting on it. A failed read falls back to a recent copy rather than an error.
func (c *footballMatchCenter) details(ctx context.Context, eventID string) (FootballMatchDetails, error) {
	now := c.now()
	c.mu.Lock()
	cached, found := c.cache[eventID]
	c.mu.Unlock()
	if found && now.Sub(cached.fetchedAt) < footballMatchTTL(cached.details.Status) {
		return cached.details, nil
	}
	result := c.group.DoChan(eventID, func() (any, error) {
		// One shared read outlives a viewer who stops waiting for it.
		fetchContext, cancel := context.WithTimeout(context.WithoutCancel(ctx), footballMatchRequestTimeout+2*time.Second)
		defer cancel()
		details, err := c.fetch(fetchContext, eventID)
		if err != nil {
			return nil, err
		}
		c.store(eventID, details)
		return details, nil
	})
	select {
	case <-ctx.Done():
		return FootballMatchDetails{}, ctx.Err()
	case outcome := <-result:
		if outcome.Err != nil {
			if found && now.Sub(cached.fetchedAt) < footballMatchStaleFor {
				return cached.details, nil
			}
			return FootballMatchDetails{}, outcome.Err
		}
		return outcome.Val.(FootballMatchDetails), nil
	}
}

func footballMatchTTL(status string) time.Duration {
	switch status {
	case "SCHEDULED", "UNKNOWN", "":
		return footballMatchPreMatchTTL
	case "FINISHED", "POSTPONED", "CANCELLED", "ABANDONED":
		return footballMatchFinishedTTL
	default:
		return footballMatchLiveTTL
	}
}

func (c *footballMatchCenter) store(eventID string, details FootballMatchDetails) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.cache[eventID] = footballMatchCacheEntry{details: details, fetchedAt: c.now()}
	if len(c.cache) <= footballMatchCacheEntries {
		return
	}
	oldestID := ""
	var oldest time.Time
	for id, entry := range c.cache {
		if oldestID == "" || entry.fetchedAt.Before(oldest) {
			oldestID, oldest = id, entry.fetchedAt
		}
	}
	delete(c.cache, oldestID)
}

// fetch reads the three containers together. Each one is optional on its own
// (BBC answers 404 for statistics before kickoff and for line-ups until they
// are announced); the match is unavailable only when none can be read.
func (c *footballMatchCenter) fetch(ctx context.Context, eventID string) (FootballMatchDetails, error) {
	urn := url.QueryEscape(footballMatchBBCEventURNBase + eventID)
	paths := [3]string{
		"football-on-the-day-events?globalContainerPolling=true&matchUrn=" + urn,
		"match-stats?globalContainerPolling=true&isConstrained=true&urn=" + urn,
		"match-lineups?formationGraphicVisible=true&globalContainerPolling=true&urn=" + urn,
	}
	var payloads [3][]byte
	var failures [3]error
	group, groupContext := errgroup.WithContext(ctx)
	for index, path := range paths {
		group.Go(func() error {
			payloads[index], failures[index] = c.get(groupContext, path)
			return nil
		})
	}
	_ = group.Wait()
	if err := ctx.Err(); err != nil {
		return FootballMatchDetails{}, err
	}
	var onTheDay bbcOnTheDay
	var stats bbcMatchStats
	var lineups bbcMatchLineups
	read := 0
	for index, target := range []any{&onTheDay, &stats, &lineups} {
		if failures[index] != nil || payloads[index] == nil {
			continue
		}
		if err := json.Unmarshal(payloads[index], target); err != nil {
			failures[index] = fmt.Errorf("decode %s: %w", strings.SplitN(paths[index], "?", 2)[0], err)
			continue
		}
		read++
	}
	if read == 0 {
		for _, err := range failures {
			if err != nil {
				return FootballMatchDetails{}, err
			}
		}
		return FootballMatchDetails{}, errFootballMatchUnavailable
	}
	var event *bbcOnTheDayEvent
	for index := range onTheDay.Events {
		if onTheDay.Events[index].ID == eventID {
			event = &onTheDay.Events[index]
			break
		}
	}
	return assembleFootballMatch(event, stats, lineups, c.now().UTC()), nil
}

func (c *footballMatchCenter) get(ctx context.Context, path string) ([]byte, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, c.baseURL+path, nil)
	if err != nil {
		return nil, err
	}
	request.Header.Set("Accept", "application/json")
	request.Header.Set("User-Agent", "OpenIPTV-Catalog/1.0")
	response, err := c.client.Do(request)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusNotFound {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 32<<10))
		return nil, nil
	}
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 32<<10))
		return nil, fmt.Errorf("match container answered HTTP %d", response.StatusCode)
	}
	payload, err := io.ReadAll(io.LimitReader(response.Body, footballMatchMaximumBytes+1))
	if err != nil {
		return nil, err
	}
	if len(payload) > footballMatchMaximumBytes {
		return nil, errors.New("match container exceeded 4 MiB")
	}
	return payload, nil
}

// BBC container shapes, limited to the fields the match centre reads.

type bbcText struct {
	Value string `json:"value"`
}

type bbcTotal struct {
	Total *float64 `json:"total"`
}

type bbcOnTheDay struct {
	Events []bbcOnTheDayEvent `json:"events"`
}

type bbcOnTheDayEvent struct {
	ID          string          `json:"id"`
	Status      string          `json:"status"`
	PeriodLabel bbcText         `json:"periodLabel"`
	Home        bbcOnTheDaySide `json:"home"`
	Away        bbcOnTheDaySide `json:"away"`
}

type bbcOnTheDaySide struct {
	FullName      string            `json:"fullName"`
	ShortName     string            `json:"shortName"`
	Score         json.RawMessage   `json:"score"`
	RunningScores map[string]string `json:"runningScores"`
	Actions       []bbcPlayerAction `json:"actions"`
}

type bbcPlayerAction struct {
	PlayerName string `json:"playerName"`
	ActionType string `json:"actionType"`
	Actions    []struct {
		Type      string  `json:"type"`
		TimeLabel bbcText `json:"timeLabel"`
	} `json:"actions"`
}

type bbcMatchStats struct {
	EventStatus string           `json:"eventStatus"`
	HomeTeam    bbcMatchStatTeam `json:"homeTeam"`
	AwayTeam    bbcMatchStatTeam `json:"awayTeam"`
}

type bbcTeamName struct {
	FullName  string `json:"fullName"`
	ShortName string `json:"shortName"`
	Code      string `json:"code"`
}

type bbcMatchStatTeam struct {
	Name  bbcTeamName     `json:"name"`
	Stats json.RawMessage `json:"stats"`
}

type bbcMatchLineups struct {
	EventStatus string             `json:"eventStatus"`
	HomeTeam    *bbcLineupTeam     `json:"homeTeam"`
	AwayTeam    *bbcLineupTeam     `json:"awayTeam"`
	Officials   []bbcMatchOfficial `json:"officials"`
}

type bbcMatchOfficial struct {
	Type      string `json:"type"`
	FirstName string `json:"firstName"`
	LastName  string `json:"lastName"`
}

type bbcLineupTeam struct {
	Name      bbcTeamName `json:"name"`
	Formation bbcText     `json:"formation"`
	Manager   *struct {
		Name struct {
			Full string `json:"full"`
		} `json:"name"`
	} `json:"manager"`
	Players struct {
		Starters    []bbcLineupPlayer `json:"starters"`
		Substitutes []bbcLineupPlayer `json:"substitutes"`
	} `json:"players"`
}

type bbcLineupPlayer struct {
	DisplayName string `json:"displayName"`
	Name        struct {
		Short string `json:"short"`
	} `json:"name"`
	Position    string          `json:"position"`
	ShirtNumber json.RawMessage `json:"shirtNumber"`
	IsCaptain   bool            `json:"isCaptain"`
	Cards       []struct {
		Type      string  `json:"type"`
		TimeLabel bbcText `json:"timeLabel"`
	} `json:"cards"`
	SubstitutedOff *bbcSubstitution `json:"substitutedOff"`
	SubstitutedOn  *bbcSubstitution `json:"substitutedOn"`
}

type bbcSubstitution struct {
	PeriodID      int    `json:"periodId"`
	TimeMin       int    `json:"timeMin"`
	PlayerOnName  string `json:"playerOnName"`
	PlayerOffName string `json:"playerOffName"`
}

func assembleFootballMatch(
	event *bbcOnTheDayEvent,
	stats bbcMatchStats,
	lineups bbcMatchLineups,
	now time.Time,
) FootballMatchDetails {
	rawStatus := firstNonBlank(stats.EventStatus, lineups.EventStatus)
	period := ""
	if event != nil {
		rawStatus = firstNonBlank(event.Status, rawStatus)
		period = event.PeriodLabel.Value
	}
	status, clock := bbcMatchStatus(rawStatus, period)
	details := FootballMatchDetails{
		Status:     status,
		MatchClock: clock,
		Events:     []FootballMatchEvent{},
		Stats:      footballMatchStats(stats),
		Source:     footballMatchSource,
		UpdatedAt:  now,
	}
	details.Home = footballMatchTeam(stats.HomeTeam.Name, lineups.HomeTeam)
	details.Away = footballMatchTeam(stats.AwayTeam.Name, lineups.AwayTeam)
	if event != nil {
		details.Home.Name = firstNonBlank(details.Home.Name, event.Home.FullName)
		details.Home.ShortName = firstNonBlank(details.Home.ShortName, event.Home.ShortName)
		details.Away.Name = firstNonBlank(details.Away.Name, event.Away.FullName)
		details.Away.ShortName = firstNonBlank(details.Away.ShortName, event.Away.ShortName)
		if status != "SCHEDULED" && status != "UNKNOWN" {
			details.HomeScore = bbcScore(event.Home.Score)
			details.AwayScore = bbcScore(event.Away.Score)
			details.HalfTime = bbcHalfTime(event.Home.RunningScores, event.Away.RunningScores, status)
		}
	}
	for _, official := range lineups.Officials {
		if strings.EqualFold(strings.TrimSpace(official.Type), "Referee") {
			details.Referee = strings.TrimSpace(strings.TrimSpace(official.FirstName) + " " + strings.TrimSpace(official.LastName))
			break
		}
	}
	details.Events = footballMatchEvents(event, lineups)
	creditFootballMatchGoals(&details)
	countFootballMatchDismissals(&details)
	return details
}

// countFootballMatchDismissals keeps the red card row in step with the
// timeline: the publisher's team statistics often omit dismissals.
func countFootballMatchDismissals(details *FootballMatchDetails) {
	home, away := 0.0, 0.0
	for _, event := range details.Events {
		if event.Type != "RED_CARD" && event.Type != "SECOND_YELLOW" {
			continue
		}
		if event.Team == "home" {
			home++
		} else {
			away++
		}
	}
	for index, stat := range details.Stats {
		if stat.Key == "red_cards" {
			details.Stats[index].Home = math.Max(stat.Home, home)
			details.Stats[index].Away = math.Max(stat.Away, away)
			return
		}
	}
	if home == 0 && away == 0 || len(details.Stats) == 0 {
		return
	}
	row := FootballMatchStat{Key: "red_cards", Label: "Red cards", Home: home, Away: away}
	// Dismissals follow bookings, ahead of the fitness rows.
	position := len(details.Stats)
	for index, stat := range details.Stats {
		if stat.Key == "yellow_cards" {
			position = index + 1
			break
		}
		if stat.Key == "distance" {
			position = index
		}
	}
	details.Stats = append(details.Stats[:position], append([]FootballMatchStat{row}, details.Stats[position:]...)...)
}

// bbcMatchStatus mirrors the fixture worker's reading of BBC's state so the
// match centre and the fixture list never disagree about a match.
func bbcMatchStatus(raw, period string) (string, string) {
	period = strings.TrimSpace(period)
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "preevent":
		return "SCHEDULED", ""
	case "midevent":
		switch strings.ToUpper(period) {
		case "HT", "HALF TIME", "HALF-TIME":
			return "HALF_TIME", "HT"
		case "ET", "EXTRA TIME", "EXTRA-TIME":
			return "EXTRA_TIME", "ET"
		case "PENS", "PEN", "PENALTIES":
			return "PENALTIES", "PENS"
		}
		if footballMatchMinutePattern.MatchString(period) && len(period) <= 12 {
			return "LIVE", period
		}
		return "LIVE", ""
	case "postevent":
		return "FINISHED", "FT"
	case "postponed":
		return "POSTPONED", ""
	case "cancelled", "canceled":
		return "CANCELLED", ""
	case "suspended", "interrupted":
		return "SUSPENDED", ""
	case "abandoned":
		return "ABANDONED", ""
	default:
		return "UNKNOWN", ""
	}
}

func bbcScore(raw json.RawMessage) *int {
	var text string
	if err := json.Unmarshal(raw, &text); err != nil {
		var number float64
		if err := json.Unmarshal(raw, &number); err != nil || number != math.Trunc(number) {
			return nil
		}
		text = strconv.Itoa(int(number))
	}
	value, err := strconv.Atoi(strings.TrimSpace(text))
	if err != nil || value < 0 || value > 99 {
		return nil
	}
	return &value
}

func bbcHalfTime(home, away map[string]string, status string) *FootballScorePair {
	if status == "LIVE" {
		// BBC fills a running half-time score during the first half; it is final only after the break.
		return nil
	}
	homeScore, homeErr := strconv.Atoi(strings.TrimSpace(home["halftime"]))
	awayScore, awayErr := strconv.Atoi(strings.TrimSpace(away["halftime"]))
	if homeErr != nil || awayErr != nil || homeScore < 0 || awayScore < 0 || homeScore > 99 || awayScore > 99 {
		return nil
	}
	return &FootballScorePair{Home: homeScore, Away: awayScore}
}

func footballMatchTeam(name bbcTeamName, lineup *bbcLineupTeam) FootballMatchTeam {
	team := FootballMatchTeam{
		Name:        strings.TrimSpace(name.FullName),
		ShortName:   strings.TrimSpace(name.ShortName),
		Code:        strings.TrimSpace(name.Code),
		Starters:    []FootballMatchPlayer{},
		Substitutes: []FootballMatchPlayer{},
	}
	if lineup == nil {
		return team
	}
	team.Name = firstNonBlank(team.Name, strings.TrimSpace(lineup.Name.FullName))
	team.ShortName = firstNonBlank(team.ShortName, strings.TrimSpace(lineup.Name.ShortName))
	team.Code = firstNonBlank(team.Code, strings.TrimSpace(lineup.Name.Code))
	// "4 - 2 - 3 - 1" reads "4-2-3-1".
	team.Formation = strings.ReplaceAll(strings.Join(strings.Fields(lineup.Formation.Value), ""), "--", "-")
	if lineup.Manager != nil {
		team.Manager = strings.TrimSpace(lineup.Manager.Name.Full)
	}
	team.Starters = footballMatchPlayers(lineup.Players.Starters)
	team.Substitutes = footballMatchPlayers(lineup.Players.Substitutes)
	return team
}

func footballMatchPlayers(players []bbcLineupPlayer) []FootballMatchPlayer {
	result := make([]FootballMatchPlayer, 0, min(len(players), footballMatchMaximumPlayers))
	for _, player := range players {
		if len(result) == footballMatchMaximumPlayers {
			break
		}
		name := firstNonBlank(strings.TrimSpace(player.DisplayName), strings.TrimSpace(player.Name.Short))
		if name == "" {
			continue
		}
		item := FootballMatchPlayer{
			Name:     name,
			Position: strings.TrimSpace(player.Position),
			Captain:  player.IsCaptain,
		}
		if strings.EqualFold(item.Position, "Substitute") {
			item.Position = ""
		}
		if number := bbcScore(player.ShirtNumber); number != nil {
			item.ShirtNumber = number
		}
		for _, card := range player.Cards {
			switch footballCardType(card.Type) {
			case "YELLOW_CARD":
				item.YellowCards++
			case "SECOND_YELLOW":
				item.YellowCards++
				item.RedCard = true
			case "RED_CARD":
				item.RedCard = true
			}
		}
		if player.SubstitutedOff != nil {
			item.SubbedOff = substitutionTimeLabel(*player.SubstitutedOff)
		}
		if player.SubstitutedOn != nil {
			item.SubbedOn = substitutionTimeLabel(*player.SubstitutedOn)
		}
		result = append(result, item)
	}
	return result
}

func footballCardType(raw string) string {
	value := strings.ToLower(raw)
	switch {
	case strings.Contains(value, "yellow") && (strings.Contains(value, "two") || strings.Contains(value, "second")):
		return "SECOND_YELLOW"
	case strings.Contains(value, "red"):
		return "RED_CARD"
	case strings.Contains(value, "yellow"):
		return "YELLOW_CARD"
	default:
		return ""
	}
}

// substitutionTimeLabel writes BBC's clock as it labels goals: 47 minutes into
// the first half is "45'+2".
func substitutionTimeLabel(sub bbcSubstitution) string {
	if sub.TimeMin <= 0 {
		return ""
	}
	base := map[int]int{1: 45, 2: 90, 3: 105, 4: 120}[sub.PeriodID]
	if base > 0 && sub.TimeMin > base {
		return fmt.Sprintf("%d'+%d", base, sub.TimeMin-base)
	}
	return fmt.Sprintf("%d'", sub.TimeMin)
}

func parseFootballMinute(label string) (int, int, bool) {
	parts := footballMatchMinutePattern.FindStringSubmatch(label)
	if parts == nil {
		return 0, 0, false
	}
	minute, _ := strconv.Atoi(parts[1])
	added := 0
	if parts[2] != "" {
		added, _ = strconv.Atoi(parts[2])
	}
	return minute, added, true
}

// footballMatchEvents builds the timeline. Goals and dismissals come from the
// scores container, which carries them from kickoff; bookings and
// substitutions come from the line-ups. When the scores container is missing,
// dismissals fall back to the line-ups so a red card is never lost.
func footballMatchEvents(event *bbcOnTheDayEvent, lineups bbcMatchLineups) []FootballMatchEvent {
	events := make([]FootballMatchEvent, 0)
	add := func(kind, team, label, player, playerOff string) {
		minute, added, ok := parseFootballMinute(label)
		if !ok || strings.TrimSpace(player) == "" {
			return
		}
		events = append(events, FootballMatchEvent{
			Type: kind, Team: team, TimeLabel: strings.TrimSpace(label), Minute: minute, AddedTime: added,
			Player: strings.TrimSpace(player), PlayerOff: strings.TrimSpace(playerOff),
		})
	}
	if event != nil {
		for _, side := range []struct {
			team    string
			actions []bbcPlayerAction
		}{{"home", event.Home.Actions}, {"away", event.Away.Actions}} {
			for _, action := range side.actions {
				for _, moment := range action.Actions {
					kind := ""
					switch strings.ToLower(strings.TrimSpace(moment.Type)) {
					case "goal":
						kind = "GOAL"
					case "penalty":
						kind = "PENALTY_GOAL"
					case "own goal":
						kind = "OWN_GOAL"
					default:
						if strings.EqualFold(action.ActionType, "card") {
							kind = footballCardType(moment.Type)
						}
					}
					if kind != "" {
						add(kind, side.team, moment.TimeLabel.Value, action.PlayerName, "")
					}
				}
			}
		}
	}
	for _, side := range []struct {
		team   string
		lineup *bbcLineupTeam
	}{{"home", lineups.HomeTeam}, {"away", lineups.AwayTeam}} {
		if side.lineup == nil {
			continue
		}
		players := append(append([]bbcLineupPlayer{}, side.lineup.Players.Starters...), side.lineup.Players.Substitutes...)
		for _, player := range players {
			name := firstNonBlank(strings.TrimSpace(player.DisplayName), strings.TrimSpace(player.Name.Short))
			for _, card := range player.Cards {
				kind := footballCardType(card.Type)
				if kind == "YELLOW_CARD" || (event == nil && kind != "") {
					add(kind, side.team, card.TimeLabel.Value, name, "")
				}
			}
			if player.SubstitutedOn != nil {
				add("SUBSTITUTION", side.team, substitutionTimeLabel(*player.SubstitutedOn), name, player.SubstitutedOn.PlayerOffName)
			}
		}
	}
	sort.SliceStable(events, func(i, j int) bool {
		if events[i].Minute != events[j].Minute {
			return events[i].Minute < events[j].Minute
		}
		return events[i].AddedTime < events[j].AddedTime
	})
	if len(events) > footballMatchMaximumEvents {
		events = events[:footballMatchMaximumEvents]
	}
	return events
}

// creditFootballMatchGoals marks scorers in the line-ups. An own goal is not
// the player's goal.
func creditFootballMatchGoals(details *FootballMatchDetails) {
	for _, event := range details.Events {
		if event.Type != "GOAL" && event.Type != "PENALTY_GOAL" {
			continue
		}
		team := &details.Home
		if event.Team == "away" {
			team = &details.Away
		}
		for _, players := range []*[]FootballMatchPlayer{&team.Starters, &team.Substitutes} {
			for index := range *players {
				if (*players)[index].Name == event.Player {
					(*players)[index].Goals++
				}
			}
		}
	}
}

type footballStatDefinition struct {
	key, label, unit string
	path             []string
	decimals         int
}

// The rows a viewer compares, in broadcast order. A row appears only when the
// publisher reports it for both teams.
var footballStatDefinitions = []footballStatDefinition{
	{key: "possession", label: "Possession", unit: "%", path: []string{"possessionPercentage"}},
	{key: "expected_goals", label: "Expected goals (xG)", path: []string{"expected", "goals"}, decimals: 2},
	{key: "shots", label: "Shots", path: []string{"shotsTotal"}},
	{key: "shots_on_target", label: "Shots on target", path: []string{"shotsOnTarget"}},
	{key: "corners", label: "Corners", path: []string{"cornersWon"}},
	{key: "passes", label: "Passes", path: []string{"distribution", "totalPass"}},
	{key: "pass_accuracy", label: "Pass accuracy", unit: "%", path: []string{"distribution", "accuratePassPercentage"}},
	{key: "tackles", label: "Tackles", path: []string{"defence", "totalTackle"}},
	{key: "saves", label: "Saves", path: []string{"goalkeeper", "shotsSaved"}},
	{key: "fouls", label: "Fouls", path: []string{"foulsCommitted"}},
	{key: "offsides", label: "Offsides", path: []string{"attack", "totalOffside"}},
	{key: "yellow_cards", label: "Yellow cards", path: []string{"defence", "totalYellowCard"}},
	{key: "red_cards", label: "Red cards", path: []string{"defence", "totalRedCard"}},
	{key: "distance", label: "Distance covered (km)", path: []string{"aggregatedFitness", "distanceKilometres"}, decimals: 1},
}

func footballMatchStats(stats bbcMatchStats) []FootballMatchStat {
	home := decodeStatTree(stats.HomeTeam.Stats)
	away := decodeStatTree(stats.AwayTeam.Stats)
	result := make([]FootballMatchStat, 0, len(footballStatDefinitions))
	if home == nil || away == nil {
		return result
	}
	for _, definition := range footballStatDefinitions {
		homeValue, homeFound := statValue(home, definition.path)
		awayValue, awayFound := statValue(away, definition.path)
		// Bookings are reported only once a team has one; nobody booked is zero.
		if definition.key == "yellow_cards" || definition.key == "red_cards" {
			if !homeFound && !awayFound {
				continue
			}
			homeFound, awayFound = true, true
		}
		if !homeFound || !awayFound {
			continue
		}
		if definition.key == "red_cards" && homeValue == 0 && awayValue == 0 {
			continue
		}
		scale := math.Pow10(max(definition.decimals, 1))
		result = append(result, FootballMatchStat{
			Key: definition.key, Label: definition.label, Unit: definition.unit, Decimals: definition.decimals,
			Home: math.Round(homeValue*scale) / scale, Away: math.Round(awayValue*scale) / scale,
		})
	}
	return result
}

func decodeStatTree(raw json.RawMessage) map[string]any {
	if len(raw) == 0 {
		return nil
	}
	var tree map[string]any
	if err := json.Unmarshal(raw, &tree); err != nil || len(tree) == 0 {
		return nil
	}
	return tree
}

func statValue(tree map[string]any, path []string) (float64, bool) {
	var current any = tree
	for _, key := range path {
		object, ok := current.(map[string]any)
		if !ok {
			return 0, false
		}
		current = object[key]
	}
	object, ok := current.(map[string]any)
	if !ok {
		return 0, false
	}
	value, ok := object["total"].(float64)
	if !ok || math.IsNaN(value) || math.IsInf(value, 0) || value < 0 {
		return 0, false
	}
	return value, true
}
