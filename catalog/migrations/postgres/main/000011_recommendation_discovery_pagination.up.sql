ALTER TABLE metadata_facts
    DROP CONSTRAINT metadata_facts_field_check;
ALTER TABLE metadata_facts
    ADD CONSTRAINT metadata_facts_field_check CHECK(field IN (
        'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
        'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
        'rating', 'popularity', 'backdrop_url'
    ));

ALTER TABLE metadata_overrides
    DROP CONSTRAINT metadata_overrides_field_check;
ALTER TABLE metadata_overrides
    ADD CONSTRAINT metadata_overrides_field_check CHECK(field IN (
        'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
        'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
        'rating', 'popularity', 'backdrop_url'
    ));

ALTER TABLE recommendation_snapshot_items
    DROP CONSTRAINT recommendation_snapshot_items_rank_check;
ALTER TABLE recommendation_snapshot_items
    ADD CONSTRAINT recommendation_snapshot_items_rank_check CHECK(rank BETWEEN 0 AND 99);
ALTER TABLE recommendation_snapshot_items
    ADD COLUMN media_type TEXT NOT NULL DEFAULT ''
        CHECK(media_type IN ('', 'MOVIE', 'SERIES')),
    ADD COLUMN genres_json TEXT NOT NULL DEFAULT '[]'
        CHECK(jsonb_typeof(genres_json::jsonb)='array'),
    ADD COLUMN original_language TEXT NOT NULL DEFAULT ''
        CHECK(length(original_language) <= 64),
    ADD COLUMN origin_country TEXT NOT NULL DEFAULT ''
        CHECK(length(origin_country) <= 128),
    ADD COLUMN rating DOUBLE PRECISION NOT NULL DEFAULT 0
        CHECK(rating BETWEEN 0 AND 10),
    ADD COLUMN popularity DOUBLE PRECISION NOT NULL DEFAULT 0
        CHECK(popularity BETWEEN 0 AND 1),
    ADD COLUMN added_at BIGINT,
    ADD COLUMN attributions_json TEXT NOT NULL DEFAULT '[]'
        CHECK(jsonb_typeof(attributions_json::jsonb)='array');
