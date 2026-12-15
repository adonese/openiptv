-- An explicit audio choice belongs to a viewer and a movie or series. The
-- identity snapshot protects against providers recycling their numeric IDs.
CREATE TABLE account_vod_audio(
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    identity_key TEXT NOT NULL CHECK(length(identity_key) = 64),
    language TEXT NOT NULL CHECK(length(language) BETWEEN 2 AND 35),
    channels BIGINT NOT NULL CHECK(channels BETWEEN 0 AND 32),
    commentary BIGINT NOT NULL CHECK(commentary IN (0, 1)),
    description BIGINT NOT NULL CHECK(description IN (0, 1)),
    changed_at BIGINT NOT NULL,
    event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
    PRIMARY KEY(subject_id, profile_id, media_id),
    FOREIGN KEY(subject_id, profile_id)
        REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
