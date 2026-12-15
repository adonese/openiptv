ALTER TABLE media ADD COLUMN search_text TEXT GENERATED ALWAYS AS (
    lower(name || ' ' || genre || ' ' || plot || ' ' || cast_names || ' ' || director || ' ' || release_date)
) STORED;
CREATE INDEX media_name ON media(lower(name));
DO $$ DECLARE extension_schema TEXT;
BEGIN
    SELECT n.nspname INTO extension_schema
    FROM pg_extension e JOIN pg_namespace n ON n.oid=e.extnamespace
    WHERE e.extname='pg_trgm';
    EXECUTE format('CREATE INDEX media_search_text_trgm ON media USING gin(search_text %I.gin_trgm_ops)', extension_schema);
END $$;
