DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM stream_observations LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to discard stream observations';
    END IF;
END $$;
DROP TABLE stream_observations;
