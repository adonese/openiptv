CREATE TABLE account_profiles(
    subject_id TEXT NOT NULL CHECK(length(subject_id) BETWEEN 1 AND 512),
    profile_id TEXT NOT NULL CHECK(length(profile_id) BETWEEN 1 AND 64),
    storage_profile_id TEXT NOT NULL UNIQUE,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    PRIMARY KEY(subject_id, profile_id),
    FOREIGN KEY(storage_profile_id) REFERENCES profiles(id) ON DELETE RESTRICT
);

CREATE TABLE account_playback_progress(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    media_id TEXT NOT NULL,
    media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'EPISODE', 'SERIES')),
    parent_series_id TEXT NOT NULL DEFAULT '',
    position_ms BIGINT NOT NULL DEFAULT 0 CHECK(position_ms >= 0),
    duration_ms BIGINT NOT NULL DEFAULT 0 CHECK(duration_ms >= 0),
    completed BIGINT NOT NULL DEFAULT 0 CHECK(completed IN (0, 1)),
    removed BIGINT NOT NULL DEFAULT 0 CHECK(removed IN (0, 1)),
    played_at BIGINT NOT NULL,
    event_id TEXT NOT NULL,
    updated_at BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1 CHECK(revision > 0),
    PRIMARY KEY(subject_id, profile_id, media_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);

CREATE TABLE account_playback_events(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    event_id TEXT NOT NULL,
    media_id TEXT NOT NULL,
    operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'REMOVE')),
    position_ms BIGINT NOT NULL DEFAULT 0 CHECK(position_ms >= 0),
    duration_ms BIGINT NOT NULL DEFAULT 0 CHECK(duration_ms >= 0),
    completed BIGINT NOT NULL DEFAULT 0 CHECK(completed IN (0, 1)),
    played_at BIGINT NOT NULL,
    client_played_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    PRIMARY KEY(subject_id, profile_id, event_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);

CREATE INDEX account_playback_progress_feed
    ON account_playback_progress(
        subject_id, profile_id, removed, media_type, completed,
        played_at DESC, event_id DESC
    );
CREATE INDEX account_playback_progress_series_feed
    ON account_playback_progress(
        subject_id, profile_id, parent_series_id, played_at DESC, event_id DESC
    );
CREATE INDEX account_playback_events_retention
    ON account_playback_events(subject_id, profile_id, received_at, event_id);

CREATE TABLE default_owner_migrations(
    migration_id TEXT PRIMARY KEY CHECK(length(migration_id) BETWEEN 1 AND 128),
    owner_subject TEXT NOT NULL CHECK(length(owner_subject) BETWEEN 1 AND 512),
    phase TEXT NOT NULL CHECK(phase IN (
        'BACKED_UP', 'PROFILE_CLAIMED', 'PROGRESS_COPIED', 'EVENTS_COPIED',
        'COMPLETE', 'ROLLED_BACK'
    )),
    source_progress_count BIGINT NOT NULL DEFAULT 0 CHECK(source_progress_count >= 0),
    source_event_count BIGINT NOT NULL DEFAULT 0 CHECK(source_event_count >= 0),
    source_digest TEXT NOT NULL CHECK(length(source_digest) IN (0, 64)),
    started_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    completed_at BIGINT,
    rolled_back_at BIGINT
);

CREATE TABLE default_owner_progress_backup(
    migration_id TEXT NOT NULL,
    media_id TEXT NOT NULL,
    media_type TEXT NOT NULL,
    parent_series_id TEXT NOT NULL,
    position_ms BIGINT NOT NULL,
    duration_ms BIGINT NOT NULL,
    completed BIGINT NOT NULL,
    removed BIGINT NOT NULL,
    played_at BIGINT NOT NULL,
    event_id TEXT NOT NULL,
    updated_at BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    PRIMARY KEY(migration_id, media_id),
    FOREIGN KEY(migration_id) REFERENCES default_owner_migrations(migration_id) ON DELETE CASCADE
);

CREATE TABLE default_owner_event_backup(
    migration_id TEXT NOT NULL,
    event_id TEXT NOT NULL,
    media_id TEXT NOT NULL,
    operation TEXT NOT NULL,
    position_ms BIGINT NOT NULL,
    duration_ms BIGINT NOT NULL,
    completed BIGINT NOT NULL,
    played_at BIGINT NOT NULL,
    client_played_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    PRIMARY KEY(migration_id, event_id),
    FOREIGN KEY(migration_id) REFERENCES default_owner_migrations(migration_id) ON DELETE CASCADE
);
