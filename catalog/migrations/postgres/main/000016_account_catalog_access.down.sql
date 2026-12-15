DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM account_catalog_access) THEN
        RAISE EXCEPTION 'refusing to drop non-empty account catalog entitlements';
    END IF;
END $$;
DROP TABLE IF EXISTS account_catalog_access;
