DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM metadata_facts WHERE field='popularity'
        UNION ALL
        SELECT 1 FROM metadata_overrides WHERE field='popularity'
        UNION ALL
        SELECT 1 FROM recommendation_snapshot_items
        WHERE rank > 29 OR media_type<>'' OR genres_json<>'[]'
            OR original_language<>'' OR origin_country<>'' OR rating<>0
            OR popularity<>0 OR added_at IS NOT NULL OR attributions_json<>'[]'
    ) THEN
        RAISE EXCEPTION 'refusing to discard recommendation discovery or pagination data';
    END IF;
END
$$;

ALTER TABLE recommendation_snapshot_items
    DROP COLUMN attributions_json,
    DROP COLUMN added_at,
    DROP COLUMN popularity,
    DROP COLUMN rating,
    DROP COLUMN origin_country,
    DROP COLUMN original_language,
    DROP COLUMN genres_json,
    DROP COLUMN media_type;
ALTER TABLE recommendation_snapshot_items
    DROP CONSTRAINT recommendation_snapshot_items_rank_check;
ALTER TABLE recommendation_snapshot_items
    ADD CONSTRAINT recommendation_snapshot_items_rank_check CHECK(rank BETWEEN 0 AND 29);

ALTER TABLE metadata_overrides
    DROP CONSTRAINT metadata_overrides_field_check;
ALTER TABLE metadata_overrides
    ADD CONSTRAINT metadata_overrides_field_check CHECK(field IN (
        'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
        'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
        'rating', 'backdrop_url'
    ));

ALTER TABLE metadata_facts
    DROP CONSTRAINT metadata_facts_field_check;
ALTER TABLE metadata_facts
    ADD CONSTRAINT metadata_facts_field_check CHECK(field IN (
        'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
        'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
        'rating', 'backdrop_url'
    ));
