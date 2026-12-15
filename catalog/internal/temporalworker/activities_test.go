package temporalworker

import (
	"context"
	"database/sql"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	_ "modernc.org/sqlite"
)

func TestGroupForCategoryIsDeterministic(t *testing.T) {
	tests := []struct {
		name      string
		groupID   string
		groupName string
		order     int
	}{
		{"UK | Premier League Football", "sports", "Sports", 10},
		{"Arabic News", "news", "News", 20},
		{"Children & Cartoons", "kids-family", "Kids & Family", 50},
		{"Unclassified Albania", "other", "Other", 999},
	}
	for _, test := range tests {
		id, name, order := GroupForCategory(test.name)
		if id != test.groupID || name != test.groupName || order != test.order {
			t.Errorf("GroupForCategory(%q) = %q/%q/%d", test.name, id, name, order)
		}
	}
}

func TestGroupLiveCategoriesOnlyUpdatesActiveLiveGeneration(t *testing.T) {
	db := workerTestDB(t)
	defer db.Close()
	_, err := db.Exec(`
		INSERT INTO providers(id, generation) VALUES(1, 2);
		INSERT INTO categories(provider_id, remote_id, type, name, generation)
		VALUES
			(1, 'sports', 'LIVE', 'UK Sports', 2),
			(1, 'news-old', 'LIVE', 'News', 1),
			(1, 'movies', 'MOVIE', 'Sports Movies', 2);
	`)
	if err != nil {
		t.Fatal(err)
	}
	activities := &Activities{DB: db}
	if err := activities.GroupLiveCategories(context.Background(), CategoryGroupingInput{ProviderID: 1}); err != nil {
		t.Fatal(err)
	}
	var groupID string
	var order sql.NullInt64
	if err := db.QueryRow(`SELECT group_id, group_sort_order FROM categories WHERE remote_id='sports'`).Scan(&groupID, &order); err != nil {
		t.Fatal(err)
	}
	if groupID != "sports" || !order.Valid || order.Int64 != 10 {
		t.Fatalf("active group = %q/%v", groupID, order)
	}
	for _, remoteID := range []string{"news-old", "movies"} {
		if err := db.QueryRow(`SELECT group_id FROM categories WHERE remote_id=?`, remoteID).Scan(&groupID); err != nil {
			t.Fatal(err)
		}
		if groupID != "" {
			t.Fatalf("inactive/non-live %s was grouped as %q", remoteID, groupID)
		}
	}
}

func TestSyncFootballFixturesParsesPersistsAndMatchesChannel(t *testing.T) {
	kickoff := time.Date(2026, 8, 24, 18, 0, 0, 0, time.UTC)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprintf(w, `<script type="application/ld+json">{
			"@type":"SportsEvent","@id":"match-7","name":"Arsenal vs Chelsea",
			"startDate":%q,"superEvent":{"name":"Premier League"}
		}</script>`, kickoff.Format(time.RFC3339))
	}))
	defer server.Close()
	db := workerTestDB(t)
	defer db.Close()
	_, err := db.Exec(`
		INSERT INTO providers(id, generation) VALUES(1, 4);
		INSERT INTO media(id, provider_id, remote_id, type, name, generation, channel_number)
		VALUES('1:live:bbc', 1, 'bbc', 'LIVE', 'UK: BBC One HD', 4, 1);
	`)
	if err != nil {
		t.Fatal(err)
	}
	source := SourceConfig{Name: "bbc", Broadcaster: "BBC Football", ChannelName: "BBC One", URL: server.URL}
	activities := &Activities{
		DB: db, HTTPClient: server.Client(), Sources: map[string]SourceConfig{"bbc": source},
		Now: func() time.Time { return kickoff.Add(-time.Hour) },
	}
	if err := activities.SyncFootballFixtures(context.Background(), FootballFixturesInput{Source: "bbc"}); err != nil {
		t.Fatal(err)
	}
	var league, home, away, channelID, remoteID string
	if err := db.QueryRow(`
		SELECT league, home_team, away_team, channel_id, channel_remote_id
		FROM football_fixtures
	`).Scan(&league, &home, &away, &channelID, &remoteID); err != nil {
		t.Fatal(err)
	}
	if league != "Premier League" || home != "Arsenal" || away != "Chelsea" ||
		channelID != "1:live:bbc" || remoteID != "bbc" {
		t.Fatalf("stored fixture = %q/%q/%q channel=%q/%q", league, home, away, channelID, remoteID)
	}
}

func workerTestDB(t *testing.T) *sql.DB {
	t.Helper()
	db, err := sql.Open("sqlite", "file:"+t.Name()+"?mode=memory&cache=shared")
	if err != nil {
		t.Fatal(err)
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`
		CREATE TABLE providers(id INTEGER PRIMARY KEY, generation INTEGER NOT NULL);
		CREATE TABLE categories(
			provider_id INTEGER NOT NULL, remote_id TEXT NOT NULL, type TEXT NOT NULL,
			name TEXT NOT NULL, generation INTEGER NOT NULL, group_id TEXT NOT NULL DEFAULT '',
			group_name TEXT NOT NULL DEFAULT '', group_sort_order INTEGER
		);
		CREATE TABLE media(
			id TEXT PRIMARY KEY, provider_id INTEGER NOT NULL, remote_id TEXT NOT NULL,
			type TEXT NOT NULL, name TEXT NOT NULL, generation INTEGER NOT NULL,
			channel_number INTEGER
		);
		CREATE TABLE football_fixtures(
			id TEXT PRIMARY KEY, source TEXT NOT NULL, source_event_id TEXT NOT NULL,
			league TEXT NOT NULL, kickoff_at INTEGER NOT NULL, home_team TEXT NOT NULL,
			away_team TEXT NOT NULL, broadcaster TEXT NOT NULL, channel_id TEXT NOT NULL,
			channel_remote_id TEXT NOT NULL, source_url TEXT NOT NULL, observed_at INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'UNKNOWN', home_score INTEGER, away_score INTEGER,
            match_clock TEXT NOT NULL DEFAULT '', status_observed_at INTEGER,
			UNIQUE(source, source_event_id)
		);
	`)
	if err != nil {
		db.Close()
		t.Fatal(err)
	}
	return db
}

func TestFixtureChannelsUseOneCatalogSnapshot(t *testing.T) {
	db := workerTestDB(t)
	defer db.Close()
	if _, err := db.Exec(`INSERT INTO providers(id,generation) VALUES(1,1);
		INSERT INTO media(id,provider_id,remote_id,type,name,generation)
		VALUES('one',1,'r1','LIVE','BBC One',1),('two',1,'r2','LIVE','BBC Two',1),
			('three',1,'r3','LIVE','BBC Two',2)`); err != nil {
		t.Fatal(err)
	}
	a := &Activities{DB: db, Sources: map[string]SourceConfig{"bbc2": {ChannelName: "BBC Two"}}}
	match := func(name, want string) {
		t.Helper()
		got, err := a.fixtureChannel(t.Context(), name)
		if err != nil || got.ID != want {
			t.Fatalf("channel %q = %q, %v; want %q", name, got.ID, err, want)
		}
	}
	match("BBC One", "one")
	// The second broadcaster was resolved in the first read. Removing its old
	// row simulates staging before the generation pointer advances.
	if _, err := db.Exec("DELETE FROM media WHERE id='two'"); err != nil {
		t.Fatal(err)
	}
	match("BBC Two", "two")
	if _, err := db.Exec("UPDATE providers SET generation=2"); err != nil {
		t.Fatal(err)
	}
	match("BBC Two", "three")
}
