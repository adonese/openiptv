DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM football_fixtures LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to drop non-empty football fixtures table';
    END IF;
END $$;

DROP TABLE football_fixtures;
DROP INDEX categories_provider_type_group_order;
ALTER TABLE categories DROP COLUMN group_sort_order;
ALTER TABLE categories DROP COLUMN group_name;
ALTER TABLE categories DROP COLUMN group_id;
