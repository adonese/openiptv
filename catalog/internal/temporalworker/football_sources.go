package temporalworker

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"regexp"
	"strings"
	"time"

	"golang.org/x/sync/errgroup"
)

const maximumFootballPageBytes = 8 << 20

var (
	errNoParseableFootballFixtures = errors.New("page contained no parseable fixtures")
	jsonScriptPattern              = regexp.MustCompile(`(?is)<script[^>]*(?:type=["'](?:application/ld\+json|application/json)["']|id=["']__NEXT_DATA__["'])[^>]*>(.*?)</script>`)
	versusPattern                  = regexp.MustCompile(`(?i)^\s*(.+?)\s+(?:v|vs|versus)\.?\s+(.+?)\s*$`)
)

type ParsedFixture struct {
	Status        string
	HomeScore     *int
	AwayScore     *int
	MatchClock    string
	SourceEventID string
	League        string
	KickoffAt     time.Time
	HomeTeam      string
	AwayTeam      string
	Broadcaster   string
	SourceURL     string
}

func FetchFootballFixtures(
	ctx context.Context,
	client *http.Client,
	source SourceConfig,
) ([]ParsedFixture, error) {
	return fetchFootballFixturesAt(ctx, client, source, time.Now().UTC())
}

func fetchFootballFixturesAt(
	ctx context.Context,
	client *http.Client,
	source SourceConfig,
	now time.Time,
) ([]ParsedFixture, error) {
	pageURLs := []string{source.URL}
	if source.LiveUpdates {
		// Neighboring dates cover matches crossing midnight and BBC's UK date boundary.
		baseURL := strings.TrimRight(source.URL, "/")
		start := now.UTC().Truncate(24 * time.Hour)
		pageURLs = nil
		for offset := -1; offset <= 1; offset++ {
			pageURLs = append(pageURLs, baseURL+"/"+start.AddDate(0, 0, offset).Format(time.DateOnly))
		}
	} else if source.DatePathDays > 0 {
		pageURLs = make([]string, 0, source.DatePathDays+1)
		baseURL := strings.TrimRight(source.URL, "/")
		start := now.UTC().Truncate(24 * time.Hour)
		for offset := 0; offset <= source.DatePathDays; offset++ {
			pageURLs = append(pageURLs, baseURL+"/"+start.AddDate(0, 0, offset).Format(time.DateOnly))
		}
	} else if source.MonthPathMonths > 0 {
		pageURLs = make([]string, 0, source.MonthPathMonths+1)
		baseURL := strings.TrimRight(source.URL, "/")
		utcNow := now.UTC()
		// Start on the first so adding a month on the 29th–31st cannot skip February.
		start := time.Date(utcNow.Year(), utcNow.Month(), 1, 0, 0, 0, 0, time.UTC)
		for offset := 0; offset <= source.MonthPathMonths; offset++ {
			pageURLs = append(pageURLs, baseURL+"/"+start.AddDate(0, offset, 0).Format("2006-01"))
		}
	}
	fixturesByPage := make([][]ParsedFixture, len(pageURLs))
	group, groupContext := errgroup.WithContext(ctx)
	group.SetLimit(4)
	for pageIndex, pageURL := range pageURLs {
		pageIndex := pageIndex
		pageURL := pageURL
		group.Go(func() error {
			pageSource := source
			pageSource.URL = pageURL
			fixtures, err := fetchFootballFixturePage(groupContext, client, pageSource)
			if errors.Is(err, errNoParseableFootballFixtures) && (source.DatePathDays > 0 || source.MonthPathMonths > 0 || source.LiveUpdates) {
				return nil
			}
			if err != nil {
				return err
			}
			fixturesByPage[pageIndex] = fixtures
			return nil
		})
	}
	if err := group.Wait(); err != nil {
		return nil, err
	}
	fixturesByID := make(map[string]ParsedFixture)
	for _, pageFixtures := range fixturesByPage {
		for _, fixture := range pageFixtures {
			if _, duplicate := fixturesByID[fixture.SourceEventID]; !duplicate {
				fixturesByID[fixture.SourceEventID] = fixture
			}
		}
	}
	if len(fixturesByID) == 0 {
		return nil, errNoParseableFootballFixtures
	}
	fixtures := make([]ParsedFixture, 0, len(fixturesByID))
	for _, fixture := range fixturesByID {
		fixtures = append(fixtures, fixture)
	}
	sortParsedFixtures(fixtures)
	return fixtures, nil
}

func fetchFootballFixturePage(
	ctx context.Context,
	client *http.Client,
	source SourceConfig,
) ([]ParsedFixture, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, source.URL, nil)
	if err != nil {
		return nil, err
	}
	request.Header.Set("Accept", "text/html,application/xhtml+xml,application/json")
	request.Header.Set("User-Agent", "OpenIPTV-Temporal-Worker/1.0")
	response, err := client.Do(request)
	if err != nil {
		return nil, fmt.Errorf("fetch %s football fixtures: %w", source.Name, err)
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 32<<10))
		return nil, fmt.Errorf("fetch %s football fixtures: HTTP %d", source.Name, response.StatusCode)
	}
	payload, err := io.ReadAll(io.LimitReader(response.Body, maximumFootballPageBytes+1))
	if err != nil {
		return nil, fmt.Errorf("read %s football fixtures: %w", source.Name, err)
	}
	if len(payload) > maximumFootballPageBytes {
		return nil, fmt.Errorf("%s football fixture page exceeded 8 MiB", source.Name)
	}
	fixtures, err := ParseFootballFixturePage(payload, source)
	if err != nil {
		return nil, fmt.Errorf("parse %s football fixtures: %w", source.Name, err)
	}
	return fixtures, nil
}

func ParseFootballFixturePage(payload []byte, source SourceConfig) ([]ParsedFixture, error) {
	if len(bytes.TrimSpace(payload)) == 0 {
		return nil, errors.New("empty page")
	}
	values := make([]any, 0, 4)
	trimmed := bytes.TrimSpace(payload)
	if trimmed[0] == '{' || trimmed[0] == '[' {
		var value any
		if json.Unmarshal(trimmed, &value) == nil {
			values = append(values, value)
		}
	}
	for _, match := range jsonScriptPattern.FindAllSubmatch(payload, -1) {
		var value any
		decoded := []byte(html.UnescapeString(string(match[1])))
		if json.Unmarshal(decoded, &value) == nil {
			values = append(values, value)
		}
	}
	if initial, found := assignedJSONString(payload, "window.__INITIAL_DATA__="); found {
		var value any
		if json.Unmarshal([]byte(initial), &value) == nil {
			values = append(values, value)
		}
	}
	fixturesByID := make(map[string]ParsedFixture)
	for _, value := range values {
		walkFixtureValues(value, source, fixturesByID)
	}
	if len(fixturesByID) == 0 {
		return nil, errNoParseableFootballFixtures
	}
	fixtures := make([]ParsedFixture, 0, len(fixturesByID))
	for _, fixture := range fixturesByID {
		fixtures = append(fixtures, fixture)
	}
	sortParsedFixtures(fixtures)
	return fixtures, nil
}

func assignedJSONString(payload []byte, assignment string) (string, bool) {
	index := bytes.Index(payload, []byte(assignment))
	if index < 0 {
		return "", false
	}
	decoder := json.NewDecoder(bytes.NewReader(payload[index+len(assignment):]))
	var value string
	if err := decoder.Decode(&value); err != nil {
		return "", false
	}
	return value, true
}

func walkFixtureValues(value any, source SourceConfig, fixtures map[string]ParsedFixture) {
	switch typed := value.(type) {
	case []any:
		for _, child := range typed {
			walkFixtureValues(child, source, fixtures)
		}
	case map[string]any:
		if fixture, ok := fixtureFromObject(typed, source); ok {
			fixtures[fixture.SourceEventID] = fixture
		}
		for _, child := range typed {
			walkFixtureValues(child, source, fixtures)
		}
	}
}

func fixtureFromObject(object map[string]any, source SourceConfig) (ParsedFixture, bool) {
	kickoffRaw := firstString(object, "startDateTime", "startDate", "eventDateTime", "kickoffAt", "kickoff_at")
	kickoffAt, err := parseFixtureTime(kickoffRaw)
	if err != nil {
		return ParsedFixture{}, false
	}
	home := teamName(firstValue(object, "home", "homeTeam", "home_team"))
	away := teamName(firstValue(object, "away", "awayTeam", "away_team"))
	if home == "" || away == "" {
		name := firstString(object, "name", "eventName", "eventHeading", "title")
		parts := versusPattern.FindStringSubmatch(html.UnescapeString(name))
		if len(parts) == 3 {
			home, away = strings.TrimSpace(parts[1]), strings.TrimSpace(parts[2])
		}
	}
	if home == "" || away == "" {
		return ParsedFixture{}, false
	}
	league := firstString(object, "eventGroupingLabel", "league", "competition", "competitionName", "tournamentName")
	if league == "" {
		league = nestedName(firstValue(object, "tournament", "superEvent", "competition"))
	}
	if league == "" {
		league = source.League
	}
	if league == "" {
		league = "Football"
	}
	eventID := firstString(object, "id", "@id", "urn", "eventId", "event_id")
	if eventID == "" {
		eventID = strings.Join([]string{league, kickoffAt.Format(time.RFC3339), home, away}, "|")
	}
	status, clock := footballMatchStatus(object)
	homeScore, awayScore := footballTeamScore(object["home"]), footballTeamScore(object["away"])
	// Missing/prematch scores remain null, never an invented 0–0.
	if status == "SCHEDULED" || status == "UNKNOWN" {
		homeScore, awayScore = nil, nil
	}
	return ParsedFixture{
		Status: status, HomeScore: homeScore, AwayScore: awayScore, MatchClock: clock,
		SourceEventID: strings.TrimSpace(eventID),
		League:        strings.TrimSpace(html.UnescapeString(league)),
		KickoffAt:     kickoffAt.UTC(),
		HomeTeam:      strings.TrimSpace(html.UnescapeString(home)),
		AwayTeam:      strings.TrimSpace(html.UnescapeString(away)),
		Broadcaster:   strings.TrimSpace(source.Broadcaster),
		SourceURL:     source.URL,
	}, true
}

func parseFixtureTime(raw string) (time.Time, error) {
	raw = strings.TrimSpace(raw)
	for _, layout := range []string{
		time.RFC3339Nano,
		"2006-01-02T15:04:05-0700",
		"2006-01-02T15:04:05",
		"2006-01-02 15:04:05Z07:00",
	} {
		if value, err := time.Parse(layout, raw); err == nil {
			return value, nil
		}
	}
	return time.Time{}, errors.New("invalid fixture time")
}

func firstValue(object map[string]any, keys ...string) any {
	for _, key := range keys {
		if value, found := object[key]; found {
			return value
		}
	}
	return nil
}

func firstString(object map[string]any, keys ...string) string {
	for _, key := range keys {
		if value, found := object[key]; found {
			if text, ok := value.(string); ok && strings.TrimSpace(text) != "" {
				return text
			}
		}
	}
	return ""
}

func teamName(value any) string {
	switch typed := value.(type) {
	case string:
		return typed
	case map[string]any:
		if result := firstString(typed, "fullName", "name", "displayName", "title"); result != "" {
			return result
		}
		return nestedName(typed["name"])
	default:
		return ""
	}
}

func nestedName(value any) string {
	switch typed := value.(type) {
	case string:
		return typed
	case map[string]any:
		return firstString(typed, "fullName", "name", "displayName", "title")
	default:
		return ""
	}
}

func sortParsedFixtures(items []ParsedFixture) {
	for index := 1; index < len(items); index++ {
		for cursor := index; cursor > 0; cursor-- {
			left, right := items[cursor-1], items[cursor]
			if left.KickoffAt.Before(right.KickoffAt) ||
				(left.KickoffAt.Equal(right.KickoffAt) && left.SourceEventID <= right.SourceEventID) {
				break
			}
			items[cursor-1], items[cursor] = right, left
		}
	}
}
