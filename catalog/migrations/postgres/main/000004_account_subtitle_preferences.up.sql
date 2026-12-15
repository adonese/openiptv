CREATE TABLE account_subtitle_preferences(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    selection_kind TEXT NOT NULL CHECK(selection_kind IN ('OFF', 'EMBEDDED', 'OPEN_SUBTITLES')),
    selector_json TEXT NOT NULL CHECK(length(selector_json) BETWEEN 2 AND 2048),
    delay_ms BIGINT NOT NULL DEFAULT 0 CHECK(delay_ms BETWEEN -600000 AND 600000),
    removed BIGINT NOT NULL DEFAULT 0 CHECK(removed IN (0, 1)),
    changed_at BIGINT NOT NULL,
    event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
    updated_at BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1 CHECK(revision > 0),
    PRIMARY KEY(subject_id, profile_id, media_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);

CREATE TABLE account_subtitle_preference_events(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'REMOVE')),
    selection_kind TEXT NOT NULL CHECK(selection_kind IN ('OFF', 'EMBEDDED', 'OPEN_SUBTITLES')),
    selector_json TEXT NOT NULL CHECK(length(selector_json) BETWEEN 2 AND 2048),
    delay_ms BIGINT NOT NULL DEFAULT 0 CHECK(delay_ms BETWEEN -600000 AND 600000),
    changed_at BIGINT NOT NULL,
    client_changed_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    PRIMARY KEY(subject_id, profile_id, event_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);

CREATE INDEX account_subtitle_preferences_list
    ON account_subtitle_preferences(
        subject_id, profile_id, changed_at DESC, event_id DESC, media_id
    );
CREATE INDEX account_subtitle_preferences_event
    ON account_subtitle_preferences(subject_id, profile_id, event_id);
CREATE INDEX account_subtitle_preference_events_retention
    ON account_subtitle_preference_events(
        subject_id, profile_id, received_at, event_id
    );
