-- Live channels that a client recently saw answer with the provider's off-air
-- placeholder (a redirect to a fixed static clip) instead of a live stream.
-- Learned from playback telemetry at ingest. The mark describes the provider
-- stream, not an account, so it is keyed by media ID only. Only the media ID
-- and times are stored, never playback URLs. Readers expose a mark only while
-- off_air_at is recent; a later successful live read removes it.
CREATE TABLE live_off_air(
    media_id TEXT PRIMARY KEY CHECK(length(media_id) BETWEEN 1 AND 512),
    off_air_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
);
