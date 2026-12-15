DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM episode_tmdb_links LIMIT 1)
        OR EXISTS(SELECT 1 FROM tmdb_tv_seasons LIMIT 1)
        OR EXISTS(SELECT 1 FROM tmdb_tv_series LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to discard cached TMDB episode metadata';
    END IF;
END
$$;

DROP TABLE episode_metadata_backfill;
DROP INDEX episode_tmdb_links_tmdb;
DROP INDEX episode_tmdb_links_series_season;
DROP TABLE episode_tmdb_links;
DROP TABLE tmdb_tv_episodes;
DROP TABLE tmdb_tv_seasons;
DROP TABLE tmdb_tv_series;
