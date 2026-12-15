-- Everything here is derived from remote sources and is rebuilt on demand.
DELETE FROM media_segments WHERE source='aniskip';
ALTER TABLE media_segments DROP CONSTRAINT media_segments_source_check;
ALTER TABLE media_segments ADD CONSTRAINT media_segments_source_check
    CHECK(source IN ('skipdb', 'intro_skipper'));
DROP TABLE anime_series_status;
DROP INDEX anime_episode_labels_series;
DROP TABLE anime_episode_labels;
DROP TABLE anime_source_episodes;
DROP TABLE anime_filler_shows;
DROP TABLE anime_source_fetches;
DROP INDEX anime_mappings_tmdb;
DROP TABLE anime_mappings;
