ALTER TABLE episodes
    ADD COLUMN stream_source_hash TEXT NOT NULL DEFAULT ''
        CHECK(length(stream_source_hash) IN (0, 64));

ALTER TABLE technical_info_refresh_queue
    ADD COLUMN priority BIGINT NOT NULL DEFAULT 0
        CHECK(priority BETWEEN 0 AND 1000);

CREATE TABLE stream_probe_series_requests(
    series_id TEXT PRIMARY KEY,
    source_hash TEXT NOT NULL CHECK(length(source_hash) BETWEEN 1 AND 128),
    requested_at BIGINT NOT NULL,
    FOREIGN KEY(series_id) REFERENCES media(id) ON DELETE CASCADE
);

CREATE TABLE stream_probe_jobs(
    episode_id TEXT PRIMARY KEY,
    series_id TEXT NOT NULL,
    source_hash TEXT NOT NULL CHECK(length(source_hash)=64),
    state TEXT NOT NULL CHECK(state IN (
        'PENDING', 'LEASED', 'RETRY_WAIT', 'SUCCEEDED', 'FAILED'
    )),
    priority BIGINT NOT NULL DEFAULT 0 CHECK(priority BETWEEN 0 AND 1000),
    due_at BIGINT NOT NULL,
    lease_token TEXT NOT NULL DEFAULT '' CHECK(length(lease_token) <= 128),
    lease_owner TEXT NOT NULL DEFAULT '' CHECK(length(lease_owner) <= 128),
    lease_expires_at BIGINT,
    attempt_count BIGINT NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),
    last_error_code TEXT NOT NULL DEFAULT '' CHECK(length(last_error_code) <= 64),
    last_attempt_at BIGINT,
    completed_at BIGINT,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    FOREIGN KEY(episode_id) REFERENCES episodes(id) ON DELETE CASCADE,
    FOREIGN KEY(series_id) REFERENCES media(id) ON DELETE CASCADE
);

CREATE INDEX stream_probe_jobs_ready
    ON stream_probe_jobs(state, due_at, priority DESC, episode_id);
CREATE INDEX stream_probe_jobs_series
    ON stream_probe_jobs(series_id, state, episode_id);
