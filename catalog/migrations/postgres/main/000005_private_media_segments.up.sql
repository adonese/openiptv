CREATE TABLE media_segments(
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 256),
    media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'EPISODE')),
    parent_series_id TEXT NOT NULL DEFAULT '' CHECK(length(parent_series_id) <= 256),
    series_title TEXT NOT NULL DEFAULT '' CHECK(length(series_title) <= 1024),
    imdb_id TEXT NOT NULL DEFAULT '' CHECK(length(imdb_id) <= 32),
    season_number BIGINT NOT NULL DEFAULT 0 CHECK(season_number >= 0),
    episode_number BIGINT NOT NULL DEFAULT 0 CHECK(episode_number >= 0),
    segment_type TEXT NOT NULL CHECK(segment_type IN ('INTRO', 'RECAP', 'OUTRO', 'CREDITS', 'PREVIEW', 'COMMERCIAL')),
    start_ms BIGINT NOT NULL CHECK(start_ms >= 0),
    end_ms BIGINT NOT NULL CHECK(end_ms > start_ms),
    source TEXT NOT NULL CHECK(source IN ('skipdb', 'intro_skipper')),
    source_duration_ms BIGINT NOT NULL DEFAULT 0 CHECK(source_duration_ms >= 0),
    match_kind TEXT NOT NULL DEFAULT '' CHECK(length(match_kind) <= 32),
    adjusted BIGINT NOT NULL DEFAULT 0 CHECK(adjusted IN (0, 1)),
    offset_ms BIGINT NOT NULL DEFAULT 0,
    confidence DOUBLE PRECISION CHECK(confidence IS NULL OR confidence BETWEEN 0 AND 1),
    algorithm_version TEXT NOT NULL DEFAULT '' CHECK(length(algorithm_version) <= 128),
    attribution TEXT NOT NULL DEFAULT '' CHECK(length(attribution) <= 256),
    data_license TEXT NOT NULL DEFAULT '' CHECK(length(data_license) <= 128),
    observed_at BIGINT NOT NULL,
    PRIMARY KEY(media_id, segment_type, source)
);

CREATE INDEX media_segments_media_priority
    ON media_segments(media_id, segment_type, source);
CREATE INDEX media_segments_identity
    ON media_segments(imdb_id, season_number, episode_number, segment_type, source);
