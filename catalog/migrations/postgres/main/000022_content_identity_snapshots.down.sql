CREATE TABLE content_identity_down_guard(n BIGINT CHECK(n=0));
INSERT INTO content_identity_down_guard(n) SELECT COUNT(*) FROM content_progress_work_states;
DROP TABLE content_identity_down_guard;
DROP TABLE IF EXISTS staged_content_identities;
DROP TABLE IF EXISTS content_progress_work_states;
DROP TABLE IF EXISTS content_progress_origins;
DROP TABLE IF EXISTS content_identity_snapshots;
DROP TABLE IF EXISTS content_identity_epoch;
