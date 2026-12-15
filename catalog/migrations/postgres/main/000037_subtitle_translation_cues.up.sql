-- Lines of built-in (embedded) subtitle tracks translated while a viewer
-- watches. A player reads each line from the stream shortly before it is
-- shown and asks for its translation (POST /v1/me/subtitle-translations/cues);
-- every translated line is kept here so a replay, a seek back or another
-- device gets it at once. track_key names the embedded track within the media
-- copy, as the player identifies it.
CREATE TABLE subtitle_translation_cues(
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    track_key TEXT NOT NULL CHECK(length(track_key) BETWEEN 1 AND 200),
    target_language TEXT NOT NULL CHECK(length(target_language) BETWEEN 1 AND 35),
    translator TEXT NOT NULL CHECK(length(translator) BETWEEN 1 AND 256),
    start_ms BIGINT NOT NULL CHECK(start_ms >= 0),
    end_ms BIGINT NOT NULL CHECK(end_ms >= start_ms),
    source_sha256 TEXT NOT NULL CHECK(length(source_sha256) = 64),
    source_language TEXT NOT NULL CHECK(length(source_language) BETWEEN 1 AND 35),
    source_text TEXT NOT NULL CHECK(length(source_text) BETWEEN 1 AND 1000),
    text TEXT NOT NULL CHECK(length(text) BETWEEN 1 AND 9000),
    requested_by TEXT NOT NULL CHECK(length(requested_by) BETWEEN 1 AND 512),
    created_at BIGINT NOT NULL,
    PRIMARY KEY(media_id, track_key, target_language, translator, start_ms, end_ms, source_sha256)
);

CREATE INDEX subtitle_translation_cues_requester ON subtitle_translation_cues(requested_by, created_at);

-- The OpenSubtitles file a saved file translation was made from, per title, so
-- a player can match it to the file it would otherwise offer. 0 is unknown.
ALTER TABLE subtitle_translation_media ADD COLUMN source_file_id BIGINT NOT NULL DEFAULT 0;
