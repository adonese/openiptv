CREATE TABLE account_sync_events(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
    mutation_kind TEXT NOT NULL CHECK(mutation_kind IN (
        'progress', 'favorite', 'subtitle_preference', 'recommendation_event'
    )),
    payload_hash TEXT NOT NULL CHECK(length(payload_hash) = 64),
    status TEXT NOT NULL CHECK(status IN ('PENDING', 'ACCEPTED')),
    state_applied BIGINT NOT NULL DEFAULT 0 CHECK(state_applied IN (0, 1)),
    received_at BIGINT NOT NULL,
    accepted_at BIGINT,
    PRIMARY KEY(subject_id, profile_id, event_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);

CREATE INDEX account_sync_events_status_received
    ON account_sync_events(status, received_at, subject_id, profile_id, event_id);
