package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"testing"
	"time"
)

func TestFootballLeagueAliasesAreExplicit(t *testing.T) {
	for _, tc := range []struct{ input, want string }{
		{"LALIGA EA SPORTS", "Spain - Spanish La Liga"},
		{"LALIGA HYPERMOTION", "Spain - Spanish Segunda División"},
		{"Bundesliga", "Germany - German Bundesliga"},
		{"2. Bundesliga", "Germany - German 2. Bundesliga"},
		{"  bundesliga ", "Germany - German Bundesliga"},
		{"Austria - Austrian Bundesliga", "Austria - Austrian Bundesliga"},
		{"Women's Bundesliga", "Women's Bundesliga"},
		{"Bundesliga Cup", "Bundesliga Cup"},
		{"Spain - Spanish La Liga", "Spain - Spanish La Liga"},
	} {
		if got := canonicalFootballLeague(tc.input); got != tc.want {
			t.Fatalf("%q -> %q want %q", tc.input, got, tc.want)
		}
	}
}

func TestFootballLeagueAliasesFixStoredUnmergedRowsAndFiltering(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	kickoff := time.Date(2026, 11, 8, 18, 0, 0, 0, time.UTC)
	types := []struct{ source, league, canonical string }{
		{"laliga-ea-sports", "LALIGA EA SPORTS", "Spain - Spanish La Liga"},
		{"laliga-hypermotion", "LALIGA HYPERMOTION", "Spain - Spanish Segunda División"},
		{"bundesliga", "Bundesliga", "Germany - German Bundesliga"},
		{"2-bundesliga", "2. Bundesliga", "Germany - German 2. Bundesliga"},
	}
	for i, league := range types {
		for j, source := range []string{league.source, "bbc-live"} {
			label := league.league
			if j == 1 {
				label = league.canonical
			}
			id := fmt.Sprintf("fixture-%d-%d", i, j)
			// Distinct times/teams prevent duplicate merging from hiding an alias bug.
			at := kickoff.Add(time.Duration(i*2+j) * time.Hour)
			_, err := store.db.Exec(`INSERT INTO football_fixtures(id,source,source_event_id,league,kickoff_at,home_team,away_team,broadcaster,source_url,observed_at)
				VALUES(?,?,?,?,?,?,?,'publisher','https://fixture.invalid',?)`, id, source, id, label, at.UnixMilli(), "Home"+id, "Away"+id, kickoff.UnixMilli())
			if err != nil {
				t.Fatal(err)
			}
		}
	}
	service := NewService(Config{ReadToken: "read-token"}, store)
	defer service.Close()
	for _, league := range types {
		request := httptest.NewRequest(http.MethodGet, "/v1/football/fixtures?from=2026-11-08T00:00:00Z&to=2026-11-10T00:00:00Z&league_id="+footballLeagueID(league.canonical), nil)
		request.Header.Set("Authorization", "Bearer read-token")
		response := httptest.NewRecorder()
		service.Routes().ServeHTTP(response, request)
		var body FootballFixturesResponse
		if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
			t.Fatal(err)
		}
		if response.Code != 200 || len(body.Items) != 2 {
			t.Fatalf("%s status=%d items=%+v", league.source, response.Code, body.Items)
		}
		for _, item := range body.Items {
			if item.League != league.canonical || item.LeagueID != footballLeagueID(league.canonical) {
				t.Fatalf("inconsistent chip: %+v", item)
			}
		}
		var stored string
		if err := store.db.QueryRow(`SELECT league FROM football_fixtures WHERE source=?`, league.source).Scan(&stored); err != nil || stored != league.league {
			t.Fatalf("stored label changed: %q err=%v", stored, err)
		}
	}
}

func TestFootballLeagueAliasesPreserveBBCIdentityWhenMerging(t *testing.T) {
	kickoff := time.Now().UTC()
	items := []FootballFixture{
		{ID: "league", Source: "laliga-ea-sports", League: "LALIGA EA SPORTS", HomeTeam: "Barcelona", AwayTeam: "Real Madrid", KickoffAt: kickoff},
		{ID: "bbc", Source: "bbc", League: "Spain - Spanish La Liga", HomeTeam: "Barcelona", AwayTeam: "Real Madrid", KickoffAt: kickoff},
	}
	for range 2 {
		merged := mergeDuplicateFootballFixtures(items)
		if len(merged) != 1 || merged[0].ID != "bbc" || merged[0].League != "Spain - Spanish La Liga" || merged[0].LeagueID != "spain-spanish-la-liga" {
			t.Fatalf("merged=%+v", merged)
		}
		items[0], items[1] = items[1], items[0]
	}
}

func TestCategoryAPIAddsGroupingWithoutChangingRemoteID(t *testing.T) {
	store, err := openSQLiteTestStore(
		filepath.Join(t.TempDir(), "catalog.db"),
		filepath.Join(t.TempDir(), "archive.db"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(context.Background(), Config{
		ProviderName: "test", UpstreamBaseURL: "http://example.invalid", UserAgent: "test",
	})
	if err != nil {
		t.Fatal(err)
	}
	_, err = store.ReplaceCatalog(context.Background(), provider, 1,
		[]Category{{RemoteID: "sports-uk", Name: "UK| Sports", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(context.Background(), liveMedia("bbc", "BBC One", "sports-uk"))
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`
		UPDATE categories SET group_id='sports', group_name='Sports', group_sort_order=10
		WHERE remote_id='sports-uk'
	`); err != nil {
		t.Fatal(err)
	}
	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	request := httptest.NewRequest(http.MethodGet, "/v1/categories?type=LIVE", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	var body ListResponse[Category]
	if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if len(body.Items) != 1 || body.Items[0].RemoteID != "sports-uk" ||
		body.Items[0].Name != "UK| Sports" || body.Items[0].Prefix != "UK" ||
		body.Items[0].Description != "Sports" ||
		body.Items[0].GroupID != "sports" || body.Items[0].GroupName != "Sports" ||
		body.Items[0].GroupSortOrder == nil || *body.Items[0].GroupSortOrder != 10 {
		t.Fatalf("category response = %#v", body.Items)
	}
}

func TestFootballFixturesAPIContractAndWindow(t *testing.T) {
	store, err := openSQLiteTestStore(
		filepath.Join(t.TempDir(), "catalog.db"),
		filepath.Join(t.TempDir(), "archive.db"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	kickoff := time.Date(2026, 8, 24, 18, 30, 0, 0, time.UTC)
	_, err = store.db.Exec(`
		INSERT INTO football_fixtures(
			id, source, source_event_id, league, kickoff_at, home_team, away_team,
			broadcaster, channel_id, channel_remote_id, source_url, observed_at
		) VALUES(?, 'bbc', 'event-1', 'Premier League', ?, 'Arsenal', 'Chelsea',
			'BBC One', '1:live:bbc', 'bbc', 'https://example.invalid', ?)
	`, "fixture_1", kickoff.UnixMilli(), kickoff.Add(-time.Hour).UnixMilli())
	if err != nil {
		t.Fatal(err)
	}
	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	request := httptest.NewRequest(http.MethodGet,
		"/v1/football/fixtures?from=2026-08-24T00:00:00Z&to=2026-08-25T00:00:00Z", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	var body FootballFixturesResponse
	if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if len(body.Items) != 1 || body.Items[0].ID != "fixture_1" ||
		body.Items[0].League != "Premier League" || body.Items[0].Broadcaster != "BBC One" ||
		body.Items[0].ChannelID != "" || body.Items[0].ChannelRemoteID != "" ||
		len(body.Items[0].Channels) != 0 || !body.Items[0].KickoffAt.Equal(kickoff) ||
		body.GeneratedAt.IsZero() {
		t.Fatalf("response = %#v", body)
	}
}

func TestFootballFixturesAPIReturnsAllFixturesAndSupportsChannelSearchFallback(t *testing.T) {
	store, err := openSQLiteTestStore(
		filepath.Join(t.TempDir(), "catalog.db"),
		filepath.Join(t.TempDir(), "archive.db"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(t.Context(), Config{
		ProviderName: "test", UpstreamBaseURL: "http://example.invalid", UserAgent: "test",
	})
	if err != nil {
		t.Fatal(err)
	}
	_, err = store.ReplaceCatalog(t.Context(), provider, 1,
		[]Category{{RemoteID: "events", Name: "World Events", Type: ContentLive}},
		func(writer *CatalogTx) error {
			for index, media := range []Media{
				liveMedia("event-main", "World Event 1", "events"),
				liveMedia("event-backup", "Arabic Event 2", "events"),
				liveMedia("search-result", "World | Tottenham v Liverpool", "events"),
				liveMedia("generic-sports", "Sports Network 1", "events"),
			} {
				channelNumber := index + 1
				media.ChannelNumber = &channelNumber
				media.LogoURL = "https://images.example/" + media.RemoteID + ".png"
				if err := writer.UpsertMedia(t.Context(), media); err != nil {
					return err
				}
			}
			return nil
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	kickoff := time.Date(2026, 8, 29, 15, 0, 0, 0, time.UTC)
	for _, fixture := range []struct {
		id, source, sourceEventID, league, home, away, channelID, channelRemoteID string
		kickoff                                                                   time.Time
	}{
		{"fixture_bbc", "bbc", "bbc-1", "England - Premier League", "Arsenal", "Chelsea", "1:live:event-main", "event-main", kickoff},
		// The source-owned spelling differs, but this is the same event and must not render twice.
		{"fixture_league", "league", "league-1", "Premier League", "Arsenal FC", "Chelsea FC", "1:live:event-backup", "event-backup", kickoff},
		{"fixture_unlinked", "bbc", "bbc-2", "England - Premier League", "Tottenham", "Liverpool", "", "", kickoff.Add(3 * time.Hour)},
		{"fixture_other", "bbc", "bbc-3", "Italy - Serie A", "Milan", "Roma", "", "", kickoff.Add(4 * time.Hour)},
	} {
		if _, err := store.db.Exec(`
			INSERT INTO football_fixtures(
				id, source, source_event_id, league, kickoff_at, home_team, away_team,
				broadcaster, channel_id, channel_remote_id, source_url, observed_at
			) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'https://example.invalid', ?)
		`, fixture.id, fixture.source, fixture.sourceEventID, fixture.league, fixture.kickoff.UnixMilli(),
			fixture.home, fixture.away, fixture.source, fixture.channelID, fixture.channelRemoteID,
			kickoff.Add(-time.Hour).UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}

	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	request := httptest.NewRequest(http.MethodGet,
		"/v1/football/fixtures?from=2026-08-29T00:00:00Z&to=2026-08-30T00:00:00Z&league_id=england-premier-league", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	var body FootballFixturesResponse
	if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if len(body.Items) != 2 {
		t.Fatalf("fixtures = %#v", body.Items)
	}
	linked := body.Items[0]
	if linked.Source != "bbc" || linked.ID != "fixture_bbc" ||
		linked.LeagueID != "england-premier-league" || len(linked.Channels) != 2 ||
		linked.ChannelID == "" || linked.ChannelRemoteID == "" {
		t.Fatalf("linked fixture = %#v", linked)
	}
	for _, channel := range linked.Channels {
		if channel.MatchSource != fixtureChannelExplicit || channel.ChannelID == "" ||
			channel.ChannelRemoteID == "" || channel.Name == "Sports Network 1" {
			t.Fatalf("channel match = %#v", channel)
		}
	}
	unlinked := body.Items[1]
	if unlinked.ID != "fixture_unlinked" || unlinked.Channels == nil || len(unlinked.Channels) != 0 ||
		unlinked.ChannelID != "" {
		t.Fatalf("unlinked fixture = %#v", unlinked)
	}
	searchRequest := httptest.NewRequest(http.MethodGet,
		"/v1/media?limit=50&q="+url.QueryEscape(unlinked.HomeTeam+" vs "+unlinked.AwayTeam), nil)
	searchRequest.Header.Set("Authorization", "Bearer read-token")
	searchResponse := httptest.NewRecorder()
	handler.ServeHTTP(searchResponse, searchRequest)
	if searchResponse.Code != http.StatusOK {
		t.Fatalf("search status=%d body=%s", searchResponse.Code, searchResponse.Body.String())
	}
	var searchBody ListResponse[Media]
	if err := json.Unmarshal(searchResponse.Body.Bytes(), &searchBody); err != nil {
		t.Fatal(err)
	}
	if len(searchBody.Items) != 1 || searchBody.Items[0].RemoteID != "search-result" {
		t.Fatalf("fixture channel search = %#v", searchBody.Items)
	}
}

func TestFootballFixturesAPIRejectsInvalidOrOversizedWindows(t *testing.T) {
	store, err := openSQLiteTestStore(
		filepath.Join(t.TempDir(), "catalog.db"),
		filepath.Join(t.TempDir(), "archive.db"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	for _, target := range []string{
		"/v1/football/fixtures?from=nope",
		"/v1/football/fixtures?league_id=Premier%20League",
		"/v1/football/fixtures?from=2026-08-25T00:00:00Z&to=2026-08-24T00:00:00Z",
		"/v1/football/fixtures?from=2026-08-01T00:00:00Z&to=2026-09-02T00:00:00Z",
	} {
		request := httptest.NewRequest(http.MethodGet, target, nil)
		request.Header.Set("Authorization", "Bearer read-token")
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, request)
		if response.Code != http.StatusBadRequest {
			t.Errorf("%s status=%d body=%s", target, response.Code, response.Body.String())
		}
	}
}

func TestFixtureChannelLookupExcludesEveryUnavailableVisibilityState(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(t.Context(), Config{ProviderName: "fixture-visibility"})
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{RemoteID: "visible", Name: "Visible", Type: ContentLive},
		{RemoteID: "hidden-category", Name: "Hidden", Type: ContentLive, Hidden: true},
		{RemoteID: "locked-category", Name: "Locked", Type: ContentLive, Locked: true},
		{RemoteID: "inactive-category", Name: "Previous generation", Type: ContentLive},
	}
	_, err = store.ReplaceCatalog(t.Context(), provider, 1, categories, func(writer *CatalogTx) error {
		items := []Media{
			liveMedia("visible", "Visible channel", "visible"),
			liveMedia("uncategorized", "Uncategorized channel", ""),
			liveMedia("missing-category", "Missing category channel", "not-in-generation"),
			liveMedia("hidden-media", "Hidden media", "visible"),
			liveMedia("locked-media", "Locked media", "visible"),
			liveMedia("hidden-category", "Hidden category channel", "hidden-category"),
			liveMedia("locked-category", "Locked category channel", "locked-category"),
			liveMedia("inactive-media", "Previous generation media", "visible"),
			liveMedia("inactive-category", "Previous generation category channel", "inactive-category"),
		}
		items[3].Hidden = true
		items[4].Locked = true
		for _, item := range items {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE media SET generation=0 WHERE remote_id='inactive-media'`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE categories SET generation=0 WHERE remote_id='inactive-category'`); err != nil {
		t.Fatal(err)
	}

	channels, err := store.fixtureLiveChannels(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if len(channels) != 2 || channels[0].RemoteID != "uncategorized" || channels[1].RemoteID != "visible" {
		t.Fatalf("fixture-visible channels = %#v", channels)
	}

	kickoff := time.Date(2026, 9, 3, 12, 0, 0, 0, time.UTC)
	expectedEligible := map[string]bool{
		"visible":           true,
		"uncategorized":     true,
		"missing-category":  false,
		"hidden-media":      false,
		"locked-media":      false,
		"hidden-category":   false,
		"locked-category":   false,
		"inactive-media":    false,
		"inactive-category": false,
	}
	fixtureIndex := 0
	for remoteID := range expectedEligible {
		fixtureIndex++
		if _, err := store.db.Exec(`
			INSERT INTO football_fixtures(
				id, source, source_event_id, league, kickoff_at, home_team, away_team,
				broadcaster, channel_id, channel_remote_id, source_url, observed_at
			) VALUES(?, 'visibility-test', ?, 'Test League', ?, ?, ?, 'Test', ?, ?, '', ?)
		`, "fixture-"+remoteID, "event-"+remoteID, kickoff.Add(time.Duration(fixtureIndex)*time.Minute).UnixMilli(),
			"Home "+remoteID, "Away "+remoteID,
			stableMediaID(defaultProviderID, ContentLive, remoteID), remoteID, kickoff.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	fixtures, err := store.ListFootballFixtures(
		t.Context(), kickoff, kickoff.Add(time.Hour), maximumFootballFixtures,
	)
	if err != nil {
		t.Fatal(err)
	}
	if len(fixtures) != len(expectedEligible) {
		t.Fatalf("fixtures = %#v", fixtures)
	}
	for _, fixture := range fixtures {
		remoteID := fixture.ID[len("fixture-"):]
		eligible, ok := expectedEligible[remoteID]
		if !ok {
			t.Fatalf("unexpected fixture = %#v", fixture)
		}
		if eligible {
			if len(fixture.Channels) != 1 || fixture.ChannelID != fixture.Channels[0].ChannelID ||
				fixture.ChannelRemoteID != fixture.Channels[0].ChannelRemoteID {
				t.Fatalf("eligible fixture = %#v", fixture)
			}
			continue
		}
		if len(fixture.Channels) != 0 || fixture.ChannelID != "" || fixture.ChannelRemoteID != "" {
			t.Fatalf("ineligible fixture leaked a legacy channel link = %#v", fixture)
		}
	}
}
