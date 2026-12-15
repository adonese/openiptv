-- One contribution per canonical genre listing, in the active catalog only.
-- Both the initial backfill and subsequent catalog/genre writes use this view.
CREATE VIEW media_genre_count_inputs AS
SELECT m.id AS media_id, m.provider_id, m.generation, m.type, m.locked, mg.genre
FROM media_genres mg
JOIN media m ON m.id=mg.media_id
JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
WHERE mg.copy_rank=1;

CREATE TABLE media_genre_counts(
    provider_id BIGINT NOT NULL REFERENCES providers(id) ON DELETE CASCADE,
    generation BIGINT NOT NULL,
    type TEXT NOT NULL,
    locked BIGINT NOT NULL,
    genre TEXT NOT NULL,
    work_count BIGINT NOT NULL CHECK(work_count>=0),
    PRIMARY KEY(provider_id, generation, type, locked, genre)
);

-- Serialize count writers across connections. Readers use MVCC throughout.
CREATE TABLE media_genre_count_lock(id INTEGER PRIMARY KEY CHECK(id=1));
INSERT INTO media_genre_count_lock(id) VALUES(1);

INSERT INTO media_genre_counts(provider_id, generation, type, locked, genre, work_count)
SELECT provider_id, generation, type, locked, genre, COUNT(*)
FROM media_genre_count_inputs
GROUP BY provider_id, generation, type, locked, genre;
