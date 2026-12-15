DROP TRIGGER IF EXISTS catalog_status_counts_stream_check_changed ON stream_checks;
DROP TRIGGER IF EXISTS catalog_status_counts_media_changed ON media;
DROP FUNCTION IF EXISTS openiptv_adjust_catalog_status_counts_after_stream_check();
DROP FUNCTION IF EXISTS openiptv_adjust_media_health_count(TEXT, TEXT, TEXT);
DROP FUNCTION IF EXISTS openiptv_adjust_catalog_status_count(BIGINT, TEXT, TEXT, BIGINT);
DROP FUNCTION IF EXISTS openiptv_refresh_catalog_status_counts_after_media();
DROP FUNCTION IF EXISTS openiptv_refresh_catalog_status_counts(BIGINT);
DROP TABLE IF EXISTS catalog_status_counts;
