DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM episodes WHERE technical_info_json<>'{}') OR
       EXISTS(SELECT 1 FROM episode_cache WHERE technical_info_json<>'{}') THEN
        RAISE EXCEPTION 'refusing to discard cached episode technical information';
    END IF;
END
$$;

DROP INDEX IF EXISTS technical_info_refresh_queue_due;
DROP TABLE IF EXISTS technical_info_refresh_queue;
ALTER TABLE episode_cache DROP COLUMN technical_info_json;
ALTER TABLE episode_cache DROP COLUMN source_hash;
ALTER TABLE episodes DROP COLUMN technical_info_json;
