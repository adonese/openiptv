ALTER TABLE episodes
    ADD COLUMN technical_info_json TEXT NOT NULL DEFAULT '{}'
        CHECK(technical_info_json::jsonb IS NOT NULL AND length(technical_info_json)<=2048);

ALTER TABLE episode_cache
    ADD COLUMN source_hash TEXT NOT NULL DEFAULT '',
    ADD COLUMN technical_info_json TEXT NOT NULL DEFAULT '{}'
        CHECK(technical_info_json::jsonb IS NOT NULL AND length(technical_info_json)<=2048);

UPDATE episode_cache ec
SET source_hash=m.source_hash
FROM media m, providers p
WHERE m.id=ec.series_id
  AND p.id=m.provider_id
  AND m.type='SERIES'
  AND m.generation=p.generation;

CREATE TABLE technical_info_refresh_queue(
    media_id TEXT PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    source_hash TEXT NOT NULL CHECK(length(source_hash) BETWEEN 1 AND 128),
    due_at BIGINT NOT NULL,
    attempt_count BIGINT NOT NULL DEFAULT 0 CHECK(attempt_count>=0),
    last_attempt_at BIGINT,
    FOREIGN KEY(media_id) REFERENCES media(id) ON DELETE CASCADE,
    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);

INSERT INTO technical_info_refresh_queue(media_id, provider_id, source_hash, due_at)
SELECT m.id, m.provider_id, m.source_hash, 0
FROM media m
JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
WHERE m.type IN ('MOVIE', 'SERIES') AND m.source_hash<>'';

CREATE INDEX technical_info_refresh_queue_due
    ON technical_info_refresh_queue(due_at, media_id);
