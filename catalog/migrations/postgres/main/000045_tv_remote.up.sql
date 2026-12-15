CREATE TABLE tv_devices (
    subject_id TEXT NOT NULL,
    installation_id TEXT NOT NULL,
    tenant_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    generation BIGINT NOT NULL DEFAULT 1,
    name TEXT NOT NULL,
    capabilities TEXT NOT NULL,
    last_seen_at BIGINT NOT NULL,
    PRIMARY KEY (subject_id, tenant_id, profile_id, installation_id)
);
CREATE INDEX tv_devices_active ON tv_devices(subject_id, tenant_id, profile_id, last_seen_at);
CREATE INDEX tv_devices_retention ON tv_devices(last_seen_at);
CREATE TABLE tv_commands (
    id TEXT PRIMARY KEY,
    subject_id TEXT NOT NULL,
    tenant_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    installation_id TEXT NOT NULL,
    generation BIGINT NOT NULL,
    request_key TEXT NOT NULL,
    payload TEXT NOT NULL,
    parent_series_id TEXT NOT NULL,
    expires_at BIGINT NOT NULL,
    acknowledged INTEGER NOT NULL DEFAULT 0,
    UNIQUE (subject_id, tenant_id, profile_id, installation_id, request_key),
    FOREIGN KEY (subject_id, tenant_id, profile_id, installation_id) REFERENCES tv_devices(subject_id, tenant_id, profile_id, installation_id) ON DELETE CASCADE
);
CREATE INDEX tv_commands_pending ON tv_commands(subject_id, tenant_id, profile_id, installation_id, generation, acknowledged, expires_at, id);
CREATE INDEX tv_commands_retention ON tv_commands(expires_at);
CREATE TABLE tv_command_limits (
    subject_id TEXT PRIMARY KEY,
    window_start BIGINT NOT NULL,
    used INTEGER NOT NULL
);
CREATE INDEX tv_command_limits_retention ON tv_command_limits(window_start);
