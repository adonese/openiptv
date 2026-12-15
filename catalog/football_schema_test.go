package main

const categoryGroupsFootballFixturesSQLiteSchemaSQL = `
ALTER TABLE categories ADD COLUMN group_id TEXT NOT NULL DEFAULT '';
ALTER TABLE categories ADD COLUMN group_name TEXT NOT NULL DEFAULT '';
ALTER TABLE categories ADD COLUMN group_sort_order INTEGER;

CREATE INDEX categories_provider_type_group_order
    ON categories(provider_id, type, group_sort_order, group_id, sort_order);

CREATE TABLE football_fixtures(
    id TEXT PRIMARY KEY,
    source TEXT NOT NULL,
    source_event_id TEXT NOT NULL,
    league TEXT NOT NULL,
    kickoff_at INTEGER NOT NULL,
    home_team TEXT NOT NULL,
    away_team TEXT NOT NULL,
    broadcaster TEXT NOT NULL,
    channel_id TEXT NOT NULL DEFAULT '',
    channel_remote_id TEXT NOT NULL DEFAULT '',
    source_url TEXT NOT NULL DEFAULT '',
    observed_at INTEGER NOT NULL,
    UNIQUE(source, source_event_id)
);

CREATE INDEX football_fixtures_kickoff_id
    ON football_fixtures(kickoff_at, id);
CREATE INDEX football_fixtures_source_kickoff
    ON football_fixtures(source, kickoff_at);
`

const categoryGroupsFootballFixturesSQLiteDownSQL = `
DROP TABLE football_fixtures;
DROP INDEX categories_provider_type_group_order;
ALTER TABLE categories DROP COLUMN group_sort_order;
ALTER TABLE categories DROP COLUMN group_name;
ALTER TABLE categories DROP COLUMN group_id;
`
