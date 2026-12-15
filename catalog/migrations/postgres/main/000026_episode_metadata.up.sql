-- Display-only TMDB episode metadata. Provider rows in episodes are never
-- modified: TMDB responses are cached by TMDB coordinates and language, and a
-- separate link table records how one provider episode was matched.

-- One TMDB series summary (season list) used only for absolute and
-- year-numbered season matching. NOT_FOUND rows are a short negative cache.
CREATE TABLE tmdb_tv_series(
    tmdb_id BIGINT PRIMARY KEY CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    status TEXT NOT NULL CHECK(status IN ('FOUND', 'NOT_FOUND')),
    seasons_json TEXT NOT NULL DEFAULT '[]'
        CHECK(jsonb_typeof(seasons_json::jsonb)='array' AND length(seasons_json) <= 65536),
    source_version TEXT NOT NULL CHECK(length(source_version) BETWEEN 1 AND 128),
    fetched_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL CHECK(expires_at > fetched_at)
);

-- Fetch ledger and negative cache for /tv/{id}/season/{n} in one language.
-- Every provider offer of the same TMDB show shares these rows.
CREATE TABLE tmdb_tv_seasons(
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    season_number BIGINT NOT NULL CHECK(season_number BETWEEN 0 AND 9999),
    language TEXT NOT NULL CHECK(language ~ '^[a-z]{2}-[A-Z]{2}$'),
    status TEXT NOT NULL CHECK(status IN ('FOUND', 'NOT_FOUND')),
    episode_count BIGINT NOT NULL DEFAULT 0 CHECK(episode_count BETWEEN 0 AND 10000),
    air_date TEXT NOT NULL DEFAULT '' CHECK(air_date='' OR air_date ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    source_version TEXT NOT NULL CHECK(length(source_version) BETWEEN 1 AND 128),
    fetched_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL CHECK(expires_at > fetched_at),
    PRIMARY KEY(tmdb_id, season_number, language)
);

-- Trimmed display fields only. A season fetch replaces its episode set.
CREATE TABLE tmdb_tv_episodes(
    tmdb_id BIGINT NOT NULL,
    season_number BIGINT NOT NULL,
    language TEXT NOT NULL,
    episode_number BIGINT NOT NULL CHECK(episode_number BETWEEN 0 AND 100000),
    tmdb_episode_id BIGINT NOT NULL DEFAULT 0 CHECK(tmdb_episode_id >= 0),
    name TEXT NOT NULL DEFAULT '' CHECK(length(name) <= 512),
    overview TEXT NOT NULL DEFAULT '' CHECK(length(overview) <= 4000),
    still_path TEXT NOT NULL DEFAULT ''
        CHECK(still_path='' OR (length(still_path) <= 513 AND still_path ~ '^/[A-Za-z0-9._/-]+$')),
    air_date TEXT NOT NULL DEFAULT '' CHECK(air_date='' OR air_date ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    runtime_minutes BIGINT CHECK(runtime_minutes IS NULL OR runtime_minutes BETWEEN 1 AND 1440),
    fetched_at BIGINT NOT NULL,
    PRIMARY KEY(tmdb_id, season_number, language, episode_number),
    FOREIGN KEY(tmdb_id, season_number, language)
        REFERENCES tmdb_tv_seasons(tmdb_id, season_number, language) ON DELETE CASCADE
);

-- Provider episode -> TMDB episode. Deleting a provider episode removes its
-- link. Unmatched or vetoed episodes simply have no row. The provider season
-- and episode numbers are re-checked on read, so a renumbered provider row
-- never shows another episode's text before it is matched again.
CREATE TABLE episode_tmdb_links(
    episode_id TEXT PRIMARY KEY REFERENCES episodes(id) ON DELETE CASCADE,
    series_id TEXT NOT NULL CHECK(length(series_id) BETWEEN 1 AND 512),
    season_number BIGINT NOT NULL,
    episode_number BIGINT NOT NULL,
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    tmdb_season BIGINT NOT NULL CHECK(tmdb_season BETWEEN 0 AND 9999),
    tmdb_episode BIGINT NOT NULL CHECK(tmdb_episode BETWEEN 0 AND 100000),
    match_method TEXT NOT NULL CHECK(match_method IN ('DIRECT', 'ABSOLUTE', 'YEAR_SEASON', 'SPECIAL')),
    confidence DOUBLE PRECISION NOT NULL CHECK(confidence > 0 AND confidence <= 1),
    preferred_language TEXT NOT NULL CHECK(preferred_language ~ '^[a-z]{2}-[A-Z]{2}$'),
    episode_set_sha256 TEXT NOT NULL CHECK(length(episode_set_sha256)=64),
    algorithm_version TEXT NOT NULL CHECK(length(algorithm_version) BETWEEN 1 AND 128),
    matched_at BIGINT NOT NULL
);

CREATE INDEX episode_tmdb_links_series_season
    ON episode_tmdb_links(series_id, season_number);
CREATE INDEX episode_tmdb_links_tmdb
    ON episode_tmdb_links(tmdb_id, tmdb_season, tmdb_episode);

-- Singleton, resumable backfill cursor. The serving process advances it only
-- while running=1 and only as fast as the TMDB queue drains.
CREATE TABLE episode_metadata_backfill(
    singleton BIGINT PRIMARY KEY CHECK(singleton=1),
    running BIGINT NOT NULL DEFAULT 0 CHECK(running IN (0, 1)),
    phase TEXT NOT NULL DEFAULT 'WATCHED' CHECK(phase IN ('WATCHED', 'RECENT', 'REST', 'DONE')),
    cursor_ts BIGINT NOT NULL DEFAULT 0,
    cursor_id TEXT NOT NULL DEFAULT '' CHECK(length(cursor_id) <= 512),
    recent_since BIGINT NOT NULL DEFAULT 0,
    series_scanned BIGINT NOT NULL DEFAULT 0 CHECK(series_scanned >= 0),
    seasons_enqueued BIGINT NOT NULL DEFAULT 0 CHECK(seasons_enqueued >= 0),
    started_at BIGINT,
    completed_at BIGINT,
    updated_at BIGINT NOT NULL
);
