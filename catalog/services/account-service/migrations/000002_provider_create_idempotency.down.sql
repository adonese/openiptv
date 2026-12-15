BEGIN;

DROP TABLE IF EXISTS provider_create_idempotency;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM iptv_provider_profile
        WHERE provider_kind = 'catalog_server'
    ) THEN
        RAISE EXCEPTION 'cannot remove catalog_server provider kind while rows still use it';
    END IF;
END
$$;

ALTER TABLE iptv_provider_profile
    DROP CONSTRAINT iptv_provider_profile_provider_kind_check;
ALTER TABLE iptv_provider_profile
    ADD CONSTRAINT iptv_provider_profile_provider_kind_check
    CHECK (provider_kind IN ('xtream','m3u','stalker','jellyfin','emby','generic'));

COMMIT;
