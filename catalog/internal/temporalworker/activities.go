package temporalworker

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
)

type Activities struct {
	DB         *sql.DB
	HTTPClient *http.Client
	Sources    map[string]SourceConfig
	// SportsGuideSources are public schedules of major sports channels.
	SportsGuideSources  map[string]SportsGuideSourceConfig
	Now                 func() time.Time
	channelMu           sync.Mutex
	channelGeneration   string
	broadcasterChannels map[string]liveChannel
}

type categoryGroup struct {
	ID        string
	Name      string
	SortOrder int
}

var liveCategoryGroups = []struct {
	categoryGroup
	Keywords []string
}{
	{categoryGroup{"sports", "Sports", 10}, []string{"sport", "sports", "football", "soccer", "bein", "dazn", "espn", "racing"}},
	{categoryGroup{"news", "News", 20}, []string{"news", "weather", "business", "finance"}},
	{categoryGroup{"entertainment", "Entertainment", 30}, []string{"entertainment", "general", "comedy", "drama", "reality", "variety"}},
	{categoryGroup{"movies-series", "Movies & Series", 40}, []string{"movie", "cinema", "film", "series"}},
	{categoryGroup{"kids-family", "Kids & Family", 50}, []string{"kids", "children", "child", "family", "cartoon", "animation"}},
	{categoryGroup{"documentary", "Documentary", 60}, []string{"documentary", "documentaries", "science", "history", "nature"}},
	{categoryGroup{"music", "Music", 70}, []string{"music", "radio", "mtv"}},
	{categoryGroup{"lifestyle", "Lifestyle", 80}, []string{"lifestyle", "food", "cooking", "travel", "fashion", "home", "shopping"}},
	{categoryGroup{"religion", "Religion", 90}, []string{"religion", "religious", "islam", "quran", "christian", "church"}},
	{categoryGroup{"international", "International", 100}, []string{"international", "world", "regional"}},
}

func GroupForCategory(name string) (string, string, int) {
	normalized := normalizedWords(name)
	for _, group := range liveCategoryGroups {
		for _, keyword := range group.Keywords {
			if containsWord(normalized, keyword) {
				return group.ID, group.Name, group.SortOrder
			}
		}
	}
	return "other", "Other", 999
}

func (a *Activities) GroupLiveCategories(ctx context.Context, input CategoryGroupingInput) error {
	if a == nil || a.DB == nil {
		return errors.New("category grouping database is unavailable")
	}
	providerID := input.ProviderID
	if providerID == 0 {
		providerID = 1
	}
	tx, err := a.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var generation int64
	if err := tx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=$1`, providerID).Scan(&generation); err != nil {
		return fmt.Errorf("read active catalog generation: %w", err)
	}
	rows, err := tx.QueryContext(ctx, `
		SELECT remote_id, name
		FROM categories
		WHERE provider_id=$1 AND type='LIVE' AND generation=$2
	`, providerID, generation)
	if err != nil {
		return err
	}
	type assignment struct {
		remoteID string
		categoryGroup
	}
	assignments := make([]assignment, 0)
	for rows.Next() {
		var remoteID, name string
		if err := rows.Scan(&remoteID, &name); err != nil {
			_ = rows.Close()
			return err
		}
		id, groupName, order := GroupForCategory(name)
		assignments = append(assignments, assignment{remoteID, categoryGroup{id, groupName, order}})
	}
	if err := rows.Close(); err != nil {
		return err
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for _, item := range assignments {
		if _, err := tx.ExecContext(ctx, `
			UPDATE categories
			SET group_id=$1, group_name=$2, group_sort_order=$3
			WHERE provider_id=$4 AND type='LIVE' AND remote_id=$5 AND generation=$6
		`, item.ID, item.Name, item.SortOrder, providerID, item.remoteID, generation); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func (a *Activities) SyncFootballFixtures(ctx context.Context, input FootballFixturesInput) error {
	if a == nil || a.DB == nil || a.HTTPClient == nil {
		return errors.New("football fixture activity dependencies are unavailable")
	}
	sourceName := strings.ToLower(strings.TrimSpace(input.Source))
	source, found := a.Sources[sourceName]
	if !found {
		return fmt.Errorf("football fixture source %q is not configured", sourceName)
	}
	now := time.Now().UTC()
	if a.Now != nil {
		now = a.Now().UTC()
	}
	fixtures, err := fetchFootballFixturesAt(ctx, a.HTTPClient, source, now)
	if err != nil {
		return err
	}
	return a.replaceFootballFixtures(ctx, source, fixtures, now)
}

func (a *Activities) replaceFootballFixtures(
	ctx context.Context,
	source SourceConfig,
	fixtures []ParsedFixture,
	observedAt time.Time,
) error {
	if len(fixtures) == 0 {
		return errors.New("fixture source returned no parseable football matches")
	}
	if len(fixtures) > 5000 {
		return errors.New("fixture source exceeded the 5000 match safety limit")
	}
	channel, err := a.fixtureChannel(ctx, source.ChannelName)
	if err != nil {
		return err
	}
	tx, err := a.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, `DELETE FROM football_fixtures WHERE source=$1`, source.Name); err != nil {
		return err
	}
	for _, fixture := range fixtures {
		var statusObservedAt *int64
		if fixture.Status == "" {
			fixture.Status = "UNKNOWN"
		}
		if fixture.Status != "UNKNOWN" {
			observed := observedAt.UnixMilli()
			statusObservedAt = &observed
		}
		id := footballFixtureID(source.Name, fixture.SourceEventID)
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO football_fixtures(
				id, source, source_event_id, league, kickoff_at, home_team, away_team,
				broadcaster, channel_id, channel_remote_id, source_url, observed_at,
                status, home_score, away_score, match_clock, status_observed_at
			) VALUES($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17)
		`, id, source.Name, fixture.SourceEventID, fixture.League, fixture.KickoffAt.UnixMilli(),
			fixture.HomeTeam, fixture.AwayTeam, fixture.Broadcaster, channel.ID, channel.RemoteID,
			fixture.SourceURL, observedAt.UnixMilli(), fixture.Status, fixture.HomeScore, fixture.AwayScore,
			fixture.MatchClock, statusObservedAt); err != nil {
			return err
		}
	}
	return tx.Commit()
}

type liveChannel struct {
	ID       string
	RemoteID string
	Name     string
}

// Fixture refreshes can run concurrently. Read the generation vector and the
// channels from one snapshot so a publish cannot label new channels with an old key.
func (a *Activities) fixtureChannel(ctx context.Context, broadcaster string) (liveChannel, error) {
	a.channelMu.Lock()
	defer a.channelMu.Unlock()
	tx, err := a.DB.BeginTx(ctx, &sql.TxOptions{ReadOnly: true, Isolation: sql.LevelRepeatableRead})
	if err != nil {
		return liveChannel{}, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, "SELECT id, generation FROM providers ORDER BY id")
	if err != nil {
		return liveChannel{}, err
	}
	var key strings.Builder
	for rows.Next() {
		var id, generation int64
		if err := rows.Scan(&id, &generation); err != nil {
			rows.Close()
			return liveChannel{}, err
		}
		fmt.Fprintf(&key, "%d:%d/", id, generation)
	}
	if err := rows.Close(); err != nil {
		return liveChannel{}, err
	}
	if err := rows.Err(); err != nil {
		return liveChannel{}, err
	}
	generation := key.String()
	if a.channelGeneration == generation {
		if match, ok := a.broadcasterChannels[broadcaster]; ok {
			return match, nil
		}
	}
	channels, err := liveChannels(ctx, tx)
	if err != nil {
		return liveChannel{}, err
	}
	matches := make(map[string]liveChannel)
	resolve := func(name string) {
		if _, ok := matches[name]; !ok {
			id, remoteID := matchBroadcasterChannel(name, channels)
			matches[name] = liveChannel{ID: id, RemoteID: remoteID}
		}
	}
	resolve(broadcaster)
	for _, source := range a.Sources {
		resolve(source.ChannelName)
	}
	if err := tx.Commit(); err != nil {
		return liveChannel{}, err
	}
	a.channelGeneration, a.broadcasterChannels = generation, matches
	return matches[broadcaster], nil
}

func liveChannels(ctx context.Context, db *sql.Tx) ([]liveChannel, error) {
	rows, err := db.QueryContext(ctx, `
		SELECT m.id, m.remote_id, m.name
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		WHERE m.type='LIVE' AND m.generation=p.generation
		ORDER BY m.channel_number NULLS LAST, lower(m.name), m.id
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	channels := make([]liveChannel, 0)
	for rows.Next() {
		var item liveChannel
		if err := rows.Scan(&item.ID, &item.RemoteID, &item.Name); err != nil {
			return nil, err
		}
		channels = append(channels, item)
	}
	return channels, rows.Err()
}

func matchBroadcasterChannel(broadcaster string, channels []liveChannel) (string, string) {
	wanted := normalizedWords(broadcaster)
	if wanted == "" {
		return "", ""
	}
	type candidate struct {
		channel liveChannel
		extra   int
	}
	matches := make([]candidate, 0)
	for _, channel := range channels {
		name := normalizedWords(channel.Name)
		if containsPhrase(name, wanted) {
			matches = append(matches, candidate{channel, len(name) - len(wanted)})
		}
	}
	if len(matches) == 0 {
		return "", ""
	}
	sort.SliceStable(matches, func(i, j int) bool { return matches[i].extra < matches[j].extra })
	return matches[0].channel.ID, matches[0].channel.RemoteID
}

func footballFixtureID(source, sourceEventID string) string {
	digest := sha256.Sum256([]byte(source + "\x00" + sourceEventID))
	return "fixture_" + hex.EncodeToString(digest[:16])
}

func normalizedWords(value string) string {
	var output strings.Builder
	space := true
	for _, r := range strings.ToLower(value) {
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			output.WriteRune(r)
			space = false
		} else if !space {
			output.WriteByte(' ')
			space = true
		}
	}
	return strings.TrimSpace(output.String())
}

func containsWord(words, word string) bool {
	return containsPhrase(words, normalizedWords(word))
}

func containsPhrase(words, phrase string) bool {
	return strings.Contains(" "+words+" ", " "+phrase+" ")
}
