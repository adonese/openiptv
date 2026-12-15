CREATE TABLE tmdb_imdb_mappings(
    media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'SERIES')),
    tmdb_id TEXT NOT NULL CHECK(tmdb_id ~ '^[1-9][0-9]{0,9}$'),
    imdb_id TEXT NOT NULL CHECK(imdb_id ~ '^tt[0-9]{7,12}$'),
    resolved_at BIGINT NOT NULL,
    PRIMARY KEY(media_type, tmdb_id)
);

CREATE INDEX tmdb_imdb_mappings_imdb
    ON tmdb_imdb_mappings(imdb_id, media_type);
