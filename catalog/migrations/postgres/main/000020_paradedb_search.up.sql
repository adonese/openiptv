DO $$ BEGIN
    IF current_setting('server_version_num')::integer < 180000 THEN
        RAISE EXCEPTION 'catalog search requires PostgreSQL 18 or newer';
    END IF;
END $$;

-- Install the pg_search package and preload it on the server before deploying.
CREATE EXTENSION IF NOT EXISTS pg_search CASCADE;

-- pg_search interns alias type modifiers on first use. Register them during
-- migration so the first search can run in our read-only snapshot transaction.
DO $$ BEGIN
    PERFORM ''::pdb.alias('title_words'), ''::pdb.alias('title_parts');
END $$;

CREATE FUNCTION openiptv_search_compact(value TEXT)
RETURNS TEXT LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT regexp_replace(casefold(normalize(coalesce(value, ''), NFKC)), '[^[:alnum:]]+', '', 'g')
$$;

ALTER TABLE media
    ADD COLUMN search_title_compact TEXT GENERATED ALWAYS AS (
        openiptv_search_compact(name)
    ) STORED,
    ADD COLUMN search_title_core TEXT GENERATED ALWAYS AS (
        openiptv_search_compact(openiptv_core_search_title(openiptv_normalize_title(name), ''))
    ) STORED,
    ADD COLUMN search_document TEXT GENERATED ALWAYS AS (
        normalize(replace(name, '&', ' and ') || ' ' || genre || ' ' || plot || ' ' ||
        cast_names || ' ' || director || ' ' || release_date || ' ' ||
        coalesce(year::text, '') || ' ' || coalesce(channel_number::text, '') || ' ' ||
        CASE type
            WHEN 'LIVE' THEN 'live tv television channel channels chan ch'
            WHEN 'MOVIE' THEN 'movie movies film films vod'
            WHEN 'SERIES' THEN 'series show shows tv television episode episodes'
            ELSE ''
        END || ' ' ||
        CASE WHEN name ~* '\m(4k|4 k|uhd)\M' THEN '4k 4 k four k uhd ' ELSE '' END ||
        CASE WHEN name ~* '\m(fhd|full hd|1080p?)\M' THEN 'fhd full hd 1080 1080p ' ELSE '' END, NFKC)
    ) STORED;

-- ICU provides Unicode word boundaries; folding also matches Amélie with
-- amelie. Compact title fields cover punctuation/spacing differences and
-- provider decorations. N-grams support partial compact titles.
CREATE INDEX media_paradedb_search ON media USING paradedb (
    id,
    (name::pdb.literal),
    (name::pdb.icu('alias=title_words', 'ascii_folding=true')),
    (search_document::pdb.icu('ascii_folding=true')),
    (search_title_compact::pdb.literal_normalized('ascii_folding=true')),
    (search_title_core::pdb.literal_normalized('ascii_folding=true')),
    (search_title_compact::pdb.ngram(3, 3, 'alias=title_parts', 'ascii_folding=true')),
    provider_id, generation, (type::pdb.literal),
    (category_remote_id::pdb.literal), locked, channel_number, year, rating, added_at
) WITH (key_field='id');
