DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM skipdb_segments LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to drop non-empty SkipDB snapshot';
    END IF;
END $$;

DROP TABLE skipdb_segments;
DROP TABLE skipdb_snapshot;
