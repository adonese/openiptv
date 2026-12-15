-- Anime filler labels and AniSkip segments. Remote source documents are
-- cached by source and key, so every provider copy of a show shares one
-- fetch. Labels are resolved per provider episode and, like
-- episode_tmdb_links, re-checked against the provider's numbering on read.

-- Fribb anime-lists: the MyAnimeList entry that covers a TMDB show, or only
-- one TMDB season of it after an episode offset (tmdb_season NULL = all).
CREATE TABLE anime_mappings(
    mal_id BIGINT PRIMARY KEY CHECK(mal_id BETWEEN 1 AND 9999999999),
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    tmdb_season BIGINT CHECK(tmdb_season IS NULL OR tmdb_season BETWEEN 0 AND 9999),
    tmdb_episode_offset BIGINT NOT NULL DEFAULT 0 CHECK(tmdb_episode_offset BETWEEN 0 AND 100000),
    anime_type TEXT NOT NULL CHECK(length(anime_type) <= 16)
);
CREATE INDEX anime_mappings_tmdb ON anime_mappings(tmdb_id);

-- Fetch ledger and negative cache for every remote document. detail holds a
-- small JSON value: MyAnimeList titles, or AniSkip intervals.
CREATE TABLE anime_source_fetches(
    source TEXT NOT NULL CHECK(source IN ('fribb', 'animefillerlist', 'myanimelist', 'aniskip')),
    source_key TEXT NOT NULL CHECK(length(source_key) BETWEEN 1 AND 256),
    status TEXT NOT NULL CHECK(status IN ('FOUND', 'NOT_FOUND')),
    detail TEXT NOT NULL DEFAULT '' CHECK(length(detail) <= 16384),
    fetched_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL CHECK(expires_at > fetched_at),
    PRIMARY KEY(source, source_key)
);

-- AnimeFillerList's show index, used only to find a show by its title.
CREATE TABLE anime_filler_shows(
    slug TEXT PRIMARY KEY CHECK(length(slug) BETWEEN 1 AND 256),
    name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 512)
);

-- Normalized episode rows of one AnimeFillerList show (key: slug) or one
-- MyAnimeList entry (key: MAL id). MyAnimeList episodes without a filler or
-- recap flag are stored as CANON.
CREATE TABLE anime_source_episodes(
    source TEXT NOT NULL CHECK(source IN ('animefillerlist', 'myanimelist')),
    source_key TEXT NOT NULL CHECK(length(source_key) BETWEEN 1 AND 256),
    episode_number BIGINT NOT NULL CHECK(episode_number BETWEEN 1 AND 100000),
    kind TEXT NOT NULL CHECK(kind IN ('CANON', 'MIXED', 'FILLER', 'RECAP', 'ANIME_CANON')),
    aired TEXT NOT NULL DEFAULT '' CHECK(aired='' OR aired ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    PRIMARY KEY(source, source_key, episode_number)
);

-- One trustworthy label per provider episode. Episodes without one have no row.
CREATE TABLE anime_episode_labels(
    episode_id TEXT PRIMARY KEY REFERENCES episodes(id) ON DELETE CASCADE,
    series_id TEXT NOT NULL CHECK(length(series_id) BETWEEN 1 AND 512),
    season_number BIGINT NOT NULL,
    episode_number BIGINT NOT NULL,
    mal_id BIGINT NOT NULL CHECK(mal_id BETWEEN 1 AND 9999999999),
    absolute_number BIGINT NOT NULL CHECK(absolute_number BETWEEN 1 AND 100000),
    kind TEXT NOT NULL CHECK(kind IN ('CANON', 'MIXED', 'FILLER', 'RECAP', 'ANIME_CANON')),
    skippable BIGINT NOT NULL CHECK(skippable IN (0, 1)),
    sources TEXT NOT NULL CHECK(sources IN ('animefillerlist', 'myanimelist', 'animefillerlist,myanimelist')),
    algorithm_version TEXT NOT NULL CHECK(length(algorithm_version) BETWEEN 1 AND 128),
    resolved_at BIGINT NOT NULL
);
CREATE INDEX anime_episode_labels_series ON anime_episode_labels(series_id);

-- The latest resolution of each anime series, for operators: why a series
-- has labels or not.
CREATE TABLE anime_series_status(
    series_id TEXT PRIMARY KEY CHECK(length(series_id) BETWEEN 1 AND 512),
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    status TEXT NOT NULL CHECK(status IN ('LABELLED', 'NO_LINKS', 'NO_SOURCES', 'UNVALIDATED')),
    reason TEXT NOT NULL DEFAULT '' CHECK(length(reason) <= 1024),
    labelled_episodes BIGINT NOT NULL DEFAULT 0 CHECK(labelled_episodes >= 0),
    skippable_episodes BIGINT NOT NULL DEFAULT 0 CHECK(skippable_episodes >= 0),
    resolved_at BIGINT NOT NULL
);

-- AniSkip opening, ending, and recap timestamps join the existing segment
-- sources. The table is small; the constraint swap is brief.
ALTER TABLE media_segments DROP CONSTRAINT media_segments_source_check;
ALTER TABLE media_segments ADD CONSTRAINT media_segments_source_check
    CHECK(source IN ('skipdb', 'intro_skipper', 'aniskip'));
