-- Genres of every movie and series row (media_genres.go), resolved per
-- canonical work: TMDB first, then the provider's own genre text, then a
-- language model's inference. media_genre_state holds one row per movie or
-- series with the provider inputs its genres were resolved from, so a refresh
-- after each publish rewrites only rows whose inputs changed. genres is the
-- comma-joined ids, most relevant first, '' when unknown. copy_rank orders the
-- copies of one work, best first, so browsing by genre lists each work once.
CREATE TABLE media_genre_state(
    media_id TEXT PRIMARY KEY CHECK(length(media_id) BETWEEN 1 AND 512),
    work_key TEXT NOT NULL CHECK(length(work_key) BETWEEN 1 AND 512),
    copy_rank INTEGER NOT NULL CHECK(copy_rank >= 1),
    name TEXT NOT NULL,
    genre TEXT NOT NULL,
    category_remote_id TEXT NOT NULL,
    locked BIGINT NOT NULL,
    details_hash TEXT NOT NULL,
    genres TEXT NOT NULL CHECK(length(genres) <= 128),
    resolved_at BIGINT NOT NULL
);

CREATE INDEX media_genre_state_work ON media_genre_state(work_key);

-- One row per genre of a movie or series, for filtering and counting.
CREATE TABLE media_genres(
    media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
    genre TEXT NOT NULL CHECK(genre IN (
        'action', 'adventure', 'animation', 'anime', 'comedy', 'crime', 'documentary', 'drama',
        'family', 'fantasy', 'history', 'horror', 'kids', 'music', 'mystery', 'reality', 'romance',
        'science_fiction', 'sport', 'talk', 'thriller', 'war', 'western'
    )),
    rank INTEGER NOT NULL CHECK(rank BETWEEN 1 AND 3),
    work_key TEXT NOT NULL CHECK(length(work_key) BETWEEN 1 AND 512),
    copy_rank INTEGER NOT NULL CHECK(copy_rank >= 1),
    PRIMARY KEY(media_id, genre)
);

CREATE INDEX media_genres_browse ON media_genres(genre, copy_rank, media_id);
CREATE INDEX media_genres_work ON media_genres(work_key, genre, copy_rank);

-- The live directory genre a language model gave a channel whose name and
-- category matched no genre rule, keyed by the normalized channel name
-- (liveDirectoryKey). An empty genre records that the model was unsure.
CREATE TABLE live_channel_genres(
    channel_key TEXT PRIMARY KEY CHECK(length(channel_key) BETWEEN 1 AND 512),
    genre TEXT NOT NULL CHECK(genre IN (
        '', 'sports', 'news', 'entertainment', 'movies', 'kids', 'documentary', 'music',
        'lifestyle', 'religion', 'loops', 'radio'
    )),
    source_version TEXT NOT NULL CHECK(length(source_version) BETWEEN 1 AND 128),
    updated_at BIGINT NOT NULL
);
