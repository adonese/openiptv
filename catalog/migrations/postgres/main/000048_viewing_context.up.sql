CREATE TABLE viewing_context_preferences (
    profile_id TEXT PRIMARY KEY,
    enabled INTEGER NOT NULL CHECK (enabled IN (0,1)),
    generation BIGINT NOT NULL CHECK (generation >= 1),
    quota_hour BIGINT NOT NULL DEFAULT 0,
    quota_count INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE viewing_context_events (
    profile_id TEXT NOT NULL,
    event_id TEXT NOT NULL,
    catalog_namespace TEXT NOT NULL,
    catalog_profile_id TEXT NOT NULL,
    event_type TEXT NOT NULL,
    client_family TEXT NOT NULL DEFAULT 'tizen',
    schema_version INTEGER NOT NULL DEFAULT 1,
    journey_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    installation_id TEXT NOT NULL,
    event_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    payload_hash TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (profile_id,event_id)
);
CREATE INDEX viewing_context_expiry ON viewing_context_events(expires_at,profile_id,event_id);
CREATE INDEX viewing_context_journey ON viewing_context_events(profile_id,catalog_namespace,installation_id,journey_id,event_at);
CREATE INDEX viewing_context_attempt ON viewing_context_events(profile_id,catalog_namespace,installation_id,session_id);
