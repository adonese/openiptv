SET ROLE iptv_web_migrator;

CREATE TABLE IF NOT EXISTS web_sessions (
    id text PRIMARY KEY,
    envelope bytea NOT NULL,
    expires_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS web_sessions_expiry_idx ON web_sessions (expires_at);

REVOKE ALL ON TABLE web_sessions FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO iptv_web;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE web_sessions TO iptv_web;

RESET ROLE;
