CREATE TABLE account_hidden_channels(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    hidden BIGINT NOT NULL CHECK(hidden IN (0, 1)),
    changed_at BIGINT NOT NULL,
    event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
    updated_at BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1 CHECK(revision > 0),
    PRIMARY KEY(subject_id, profile_id, media_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);

CREATE TABLE account_hidden_channel_events(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'REMOVE')),
    changed_at BIGINT NOT NULL,
    client_changed_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    PRIMARY KEY(subject_id, profile_id, event_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);

CREATE INDEX account_hidden_channels_list
    ON account_hidden_channels(
        subject_id, profile_id, changed_at DESC, event_id DESC, media_id
    );
CREATE INDEX account_hidden_channel_events_received
    ON account_hidden_channel_events(
        subject_id, profile_id, received_at, event_id
    );

ALTER TABLE account_sync_events
    DROP CONSTRAINT account_sync_events_mutation_kind_check;
ALTER TABLE account_sync_events
    ADD CONSTRAINT account_sync_events_mutation_kind_check
    CHECK(mutation_kind IN (
        'progress', 'favorite', 'subtitle_preference', 'hidden_channel',
        'recommendation_event'
    ));
