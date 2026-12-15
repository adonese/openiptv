DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM media_segments LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to drop non-empty private media segment table';
    END IF;
END $$;

DROP TABLE media_segments;
