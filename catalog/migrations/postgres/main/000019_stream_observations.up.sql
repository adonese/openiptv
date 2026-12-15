CREATE TABLE stream_observations (
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    event_id TEXT NOT NULL,
    observed_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    installation_id TEXT NOT NULL,
    provider_id TEXT NOT NULL,
    provider_name TEXT NOT NULL,
    upstream_origin TEXT NOT NULL,
    content_type TEXT NOT NULL,
    playback_kind TEXT NOT NULL,
    network_type TEXT NOT NULL,
    request_kind TEXT NOT NULL CHECK(request_kind IN ('manifest','media')),
    request_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    stream_key TEXT NOT NULL CHECK(length(stream_key)=64),
    outcome TEXT NOT NULL CHECK(outcome IN ('partial','completed','cancelled','error')),
    ttfb_ms BIGINT,
    bytes_read BIGINT NOT NULL CHECK(bytes_read >= 0),
    read_duration_us BIGINT NOT NULL CHECK(read_duration_us >= 0),
    payload TEXT NOT NULL,
    payload_hash TEXT NOT NULL,
    PRIMARY KEY (subject_id, profile_id, event_id),
    FOREIGN KEY (subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX stream_observations_history ON stream_observations(subject_id, profile_id, observed_at, event_id);
CREATE INDEX stream_observations_retention ON stream_observations(observed_at);
CREATE INDEX stream_observations_upstream_time ON stream_observations(upstream_origin, observed_at);
CREATE INDEX stream_observations_stream_time ON stream_observations(stream_key, observed_at);
