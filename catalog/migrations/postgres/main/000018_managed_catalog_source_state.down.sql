DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM managed_catalog_source_state) THEN
        RAISE EXCEPTION 'refusing to drop non-empty managed catalog source state';
    END IF;
END $$;
DROP TABLE IF EXISTS managed_catalog_source_state;
