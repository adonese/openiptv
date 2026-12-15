-- Subtitle files translated by a language model (openiptv.subtitle-translation.v1
-- on the recommendation worker). A translation is content-addressed: its id
-- derives from the normalized source cues, the target language and the
-- translator version, so every account that asks for the same source file in
-- the same language gets the saved copy. Source text is public subtitle text;
-- no stream URL, credential or provider data is stored.
CREATE TABLE subtitle_translations(
    id TEXT PRIMARY KEY CHECK(length(id) = 32),
    source_sha256 TEXT NOT NULL CHECK(length(source_sha256) = 64),
    source_language TEXT NOT NULL CHECK(length(source_language) BETWEEN 1 AND 35),
    target_language TEXT NOT NULL CHECK(length(target_language) BETWEEN 1 AND 35),
    translator TEXT NOT NULL CHECK(length(translator) BETWEEN 1 AND 256),
    status TEXT NOT NULL CHECK(status IN ('running', 'complete', 'failed')),
    cue_count INTEGER NOT NULL CHECK(cue_count >= 1),
    total_batches INTEGER NOT NULL CHECK(total_batches >= 1),
    -- The translated SubRip file, present once complete.
    content TEXT CHECK(content IS NULL OR length(content) <= 4000000),
    error TEXT NOT NULL DEFAULT '' CHECK(length(error) <= 512),
    -- Each start or restart is a new attempt with its own workflow, so a late
    -- result of an earlier attempt can never overwrite a later one.
    attempt INTEGER NOT NULL DEFAULT 1 CHECK(attempt >= 1),
    created_at BIGINT NOT NULL,
    started_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    completed_at BIGINT,
    CHECK(status <> 'complete' OR (content IS NOT NULL AND completed_at IS NOT NULL))
);

-- One row per attempt and the account that started it, for daily limits.
CREATE TABLE subtitle_translation_runs(
    translation_id TEXT NOT NULL REFERENCES subtitle_translations(id) ON DELETE CASCADE,
    attempt INTEGER NOT NULL CHECK(attempt >= 1),
    requested_by TEXT NOT NULL CHECK(length(requested_by) BETWEEN 1 AND 512),
    started_at BIGINT NOT NULL,
    PRIMARY KEY(translation_id, attempt)
);

CREATE INDEX subtitle_translation_runs_requester ON subtitle_translation_runs(requested_by, started_at);

-- The movies and episodes each translation was requested for, so a player can
-- offer the saved translation of the media it is playing.
CREATE TABLE subtitle_translation_media(
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    translation_id TEXT NOT NULL REFERENCES subtitle_translations(id) ON DELETE CASCADE,
    source_label TEXT NOT NULL DEFAULT '' CHECK(length(source_label) <= 256),
    created_at BIGINT NOT NULL,
    PRIMARY KEY(media_id, translation_id)
);

CREATE INDEX subtitle_translation_media_translation ON subtitle_translation_media(translation_id);
