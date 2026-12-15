BEGIN;

ALTER TABLE iptv_provider_profile
    DROP CONSTRAINT iptv_provider_profile_provider_kind_check;
ALTER TABLE iptv_provider_profile
    ADD CONSTRAINT iptv_provider_profile_provider_kind_check
    CHECK (provider_kind IN ('xtream','m3u','stalker','jellyfin','emby','generic','catalog_server'))
    NOT VALID;
ALTER TABLE iptv_provider_profile
    VALIDATE CONSTRAINT iptv_provider_profile_provider_kind_check;

CREATE TABLE provider_create_idempotency (
    subject text NOT NULL REFERENCES account_user(subject) ON DELETE CASCADE,
    idempotency_key text NOT NULL CHECK (
        char_length(idempotency_key) = 36
        AND idempotency_key ~ '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$'
    ),
    request_mac_version smallint NOT NULL CHECK (request_mac_version = 1),
    request_mac_key_id varchar(64) NOT NULL CHECK (
        request_mac_key_id ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'
    ),
    request_mac char(64) NOT NULL CHECK (request_mac ~ '^[0-9a-f]{64}$'),
    provider_id uuid NOT NULL,
    response_display_name text NOT NULL CHECK (char_length(response_display_name) BETWEEN 1 AND 80),
    response_provider_kind text NOT NULL,
    response_revision bigint NOT NULL CHECK (response_revision > 0),
    response_created_at timestamptz NOT NULL,
    response_updated_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (subject, idempotency_key)
);

COMMIT;
