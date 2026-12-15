DROP TRIGGER genre_fact_change ON metadata_facts;
DROP FUNCTION openiptv_queue_genre_fact();
DROP TABLE media_genre_checkpoint;
DROP TRIGGER genre_details_change ON vod_detail_cache;
DROP TRIGGER genre_details_add_remove ON vod_detail_cache;
DROP TRIGGER genre_offering_remap ON catalog_offerings;
DROP TRIGGER genre_offering_add_remove ON catalog_offerings;
DROP FUNCTION openiptv_queue_genre_media();
DROP TABLE media_genre_pending;
