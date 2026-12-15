BEGIN;
CREATE TABLE account_user (
    subject text PRIMARY KEY,
    email text NULL,
    display_name text NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    last_seen_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE iptv_provider_profile (
    id uuid PRIMARY KEY,
    subject text NOT NULL REFERENCES account_user(subject) ON DELETE CASCADE,
    display_name text NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 80),
    provider_kind text NOT NULL CHECK (provider_kind IN ('xtream','m3u','stalker','jellyfin','emby','generic')),
    secret_envelope bytea NOT NULL,
    revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX iptv_provider_profile_subject_created_idx ON iptv_provider_profile(subject, created_at, id);
COMMIT;
