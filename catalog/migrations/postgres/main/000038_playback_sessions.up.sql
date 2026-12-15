-- One row per playback attempt, as the player saw it: how long the viewer
-- waited from asking to play until the first picture, and how often the
-- picture stalled afterwards. Durations are milliseconds measured on the
-- device's monotonic clock from the moment playback was requested.
CREATE TABLE playback_sessions (
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    event_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    installation_id TEXT NOT NULL,
    media_id TEXT NOT NULL,
    content_type TEXT NOT NULL CHECK(content_type IN ('LIVE','MOVIE','EPISODE','UNKNOWN')),
    start_kind TEXT NOT NULL CHECK(start_kind IN ('resume','beginning','next_episode','live')),
    container TEXT NOT NULL,
    network_type TEXT NOT NULL,
    outcome TEXT NOT NULL CHECK(outcome IN ('started','abandoned','failed')),
    error_code TEXT NOT NULL,
    requested_at BIGINT NOT NULL,
    ended_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    prepare_ms BIGINT CHECK(prepare_ms >= 0),
    first_frame_ms BIGINT CHECK(first_frame_ms >= 0),
    played_ms BIGINT NOT NULL CHECK(played_ms >= 0),
    stall_count BIGINT NOT NULL CHECK(stall_count >= 0),
    stall_ms BIGINT NOT NULL CHECK(stall_ms >= 0),
    longest_stall_ms BIGINT NOT NULL CHECK(longest_stall_ms >= 0),
    seek_wait_count BIGINT NOT NULL CHECK(seek_wait_count >= 0),
    seek_wait_ms BIGINT NOT NULL CHECK(seek_wait_ms >= 0),
    app_version TEXT NOT NULL,
    payload_hash TEXT NOT NULL,
    PRIMARY KEY (subject_id, profile_id, event_id),
    FOREIGN KEY (subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX playback_sessions_requested ON playback_sessions(requested_at);
