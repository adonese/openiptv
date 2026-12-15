-- The content identity epoch at which each account's shared progress was last
-- reconciled. After a restart, progress reads reuse it instead of reconciling
-- every playback row again while the epoch is unchanged. Any epoch advance
-- makes a mark stale, so stale rows are harmless.
CREATE TABLE progress_reconcile_marks(
    scope_key TEXT PRIMARY KEY CHECK(length(scope_key) BETWEEN 1 AND 128),
    revision BIGINT NOT NULL CHECK(revision >= 1),
    reconciled_at BIGINT NOT NULL
);
