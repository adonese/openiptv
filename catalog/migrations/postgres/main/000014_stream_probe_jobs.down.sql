DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM stream_probe_jobs LIMIT 1) OR
       EXISTS(SELECT 1 FROM stream_probe_series_requests LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to discard stream probe queue state';
    END IF;
END
$$;

DROP INDEX IF EXISTS stream_probe_jobs_series;
DROP INDEX IF EXISTS stream_probe_jobs_ready;
DROP TABLE stream_probe_jobs;
DROP TABLE stream_probe_series_requests;
ALTER TABLE episodes DROP COLUMN stream_source_hash;
ALTER TABLE technical_info_refresh_queue DROP COLUMN priority;
