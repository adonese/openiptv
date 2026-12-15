CREATE TABLE skipdb_snapshot(
    singleton BIGINT PRIMARY KEY CHECK(singleton=1),
    source_sha256 TEXT NOT NULL CHECK(length(source_sha256)=64),
    generated_at BIGINT NOT NULL,
    data_license TEXT NOT NULL CHECK(length(data_license) BETWEEN 1 AND 128),
    license_url TEXT NOT NULL CHECK(length(license_url) BETWEEN 1 AND 1024),
    note TEXT NOT NULL DEFAULT '' CHECK(length(note) <= 4096),
    declared_count BIGINT NOT NULL CHECK(declared_count > 0),
    imported_count BIGINT NOT NULL CHECK(imported_count=declared_count),
    approved_count BIGINT NOT NULL CHECK(approved_count >= 0),
    pending_count BIGINT NOT NULL CHECK(pending_count >= 0),
    imported_at BIGINT NOT NULL
);

CREATE TABLE skipdb_segments(
    source_id BIGINT PRIMARY KEY CHECK(source_id > 0),
    imdb_id TEXT NOT NULL CHECK(length(imdb_id) BETWEEN 9 AND 14),
    media_type TEXT NOT NULL CHECK(media_type IN ('movie', 'series')),
    season_number BIGINT CHECK(season_number IS NULL OR season_number >= 0),
    episode_number BIGINT CHECK(episode_number IS NULL OR episode_number >= 0),
    segment_type TEXT NOT NULL CHECK(segment_type IN ('intro', 'recap', 'outro', 'preview')),
    status TEXT NOT NULL CHECK(status IN ('approved', 'pending')),
    start_ms BIGINT NOT NULL CHECK(start_ms >= 0),
    end_ms BIGINT NOT NULL CHECK(end_ms >= start_ms),
    duration_ms BIGINT CHECK(duration_ms IS NULL OR duration_ms > 0),
    votes_up BIGINT NOT NULL CHECK(votes_up >= 0),
    votes_down BIGINT NOT NULL CHECK(votes_down >= 0),
    score BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    CHECK((season_number IS NULL AND episode_number IS NULL) OR
        (season_number IS NOT NULL AND episode_number IS NOT NULL)),
    CHECK(end_ms > start_ms OR (start_ms=0 AND end_ms=0))
);

CREATE INDEX skipdb_segments_episode_lookup
    ON skipdb_segments(imdb_id, season_number, episode_number, status, segment_type, duration_ms);
CREATE INDEX skipdb_segments_movie_lookup
    ON skipdb_segments(imdb_id, status, segment_type, duration_ms)
    WHERE media_type='movie';
