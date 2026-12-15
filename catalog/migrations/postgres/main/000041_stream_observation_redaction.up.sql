-- No rewrite of the observation table: the service backfills in small batches.
CREATE TABLE stream_observation_redaction (
    id BIGINT PRIMARY KEY CHECK(id=1),
    subject_id TEXT NOT NULL DEFAULT '',
    profile_id TEXT NOT NULL DEFAULT '',
    event_id TEXT NOT NULL DEFAULT '',
    complete BIGINT NOT NULL DEFAULT 0 CHECK(complete IN (0,1))
);
INSERT INTO stream_observation_redaction(id) VALUES(1);
