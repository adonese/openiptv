-- Changes outside publication that can affect a copy's resolved genre.
-- The transaction stamp lets a reader acknowledge exactly the version it saw.
CREATE TABLE media_genre_pending(kind TEXT NOT NULL, item_id TEXT NOT NULL, stamp TEXT NOT NULL,
    PRIMARY KEY(kind,item_id));
CREATE TABLE media_genre_checkpoint(provider_id BIGINT PRIMARY KEY, generation BIGINT NOT NULL);

CREATE FUNCTION openiptv_queue_genre_media() RETURNS TRIGGER LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF TG_OP='DELETE' OR (TG_OP='UPDATE' AND OLD.media_id<>NEW.media_id) THEN
        INSERT INTO media_genre_pending VALUES('media',OLD.media_id, pg_current_xact_id()::text)
        ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
    END IF;
    IF TG_OP<>'DELETE' THEN
        INSERT INTO media_genre_pending VALUES('media',NEW.media_id, pg_current_xact_id()::text)
        ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER genre_offering_add_remove AFTER INSERT OR DELETE ON catalog_offerings
FOR EACH ROW EXECUTE FUNCTION openiptv_queue_genre_media();
CREATE TRIGGER genre_offering_remap AFTER UPDATE OF media_id,work_id ON catalog_offerings
FOR EACH ROW WHEN ((OLD.media_id,OLD.work_id) IS DISTINCT FROM (NEW.media_id,NEW.work_id))
EXECUTE FUNCTION openiptv_queue_genre_media();

CREATE TRIGGER genre_details_add_remove AFTER INSERT OR DELETE ON vod_detail_cache
FOR EACH ROW EXECUTE FUNCTION openiptv_queue_genre_media();
CREATE TRIGGER genre_details_change AFTER UPDATE OF media_id,source_hash,details_hash ON vod_detail_cache
FOR EACH ROW WHEN ((OLD.media_id,OLD.source_hash,OLD.details_hash) IS DISTINCT FROM (NEW.media_id,NEW.source_hash,NEW.details_hash))
EXECUTE FUNCTION openiptv_queue_genre_media();

CREATE FUNCTION openiptv_queue_genre_fact() RETURNS TRIGGER LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF TG_OP<>'INSERT' AND OLD.source IN ('tmdb','ai') AND OLD.field IN ('genres','language','country')
       AND (TG_OP='DELETE' OR (OLD.work_id,OLD.field,OLD.source) IS DISTINCT FROM (NEW.work_id,NEW.field,NEW.source)) THEN
        INSERT INTO media_genre_pending VALUES('work',OLD.work_id,pg_current_xact_id()::text)
        ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
    END IF;
    IF TG_OP<>'DELETE' AND NEW.source IN ('tmdb','ai') AND NEW.field IN ('genres','language','country') THEN
        INSERT INTO media_genre_pending VALUES('work',NEW.work_id,pg_current_xact_id()::text)
        ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER genre_fact_change AFTER INSERT OR UPDATE OR DELETE ON metadata_facts
FOR EACH ROW EXECUTE FUNCTION openiptv_queue_genre_fact();
