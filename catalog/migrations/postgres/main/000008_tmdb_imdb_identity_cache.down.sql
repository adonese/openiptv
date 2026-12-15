DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM tmdb_imdb_mappings LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to drop non-empty TMDb to IMDb identity cache';
    END IF;
END
$$;

DROP INDEX tmdb_imdb_mappings_imdb;
DROP TABLE tmdb_imdb_mappings;
