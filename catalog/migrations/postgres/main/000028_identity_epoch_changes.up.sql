-- The work keys (title key and external IDs) whose exact-work cohort an
-- identity epoch advance changed. Two works can only share progress when they
-- share one of these keys, so a shared-progress reconcile whose epoch range is
-- fully logged here re-checks only the progress that shares a logged key. A
-- revision without rows (catalog publishes, migrations) requires a full
-- reconcile. Rows are pruned after a few days; a pruned range is unlogged.
CREATE TABLE content_identity_epoch_changes(
    revision BIGINT NOT NULL CHECK(revision >= 1),
    media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'SERIES')),
    title_key TEXT NOT NULL,
    imdb_id TEXT NOT NULL,
    tmdb_id TEXT NOT NULL,
    tvdb_id TEXT NOT NULL,
    created_at BIGINT NOT NULL
);
CREATE INDEX content_identity_epoch_changes_revision ON content_identity_epoch_changes(revision);
CREATE INDEX content_identity_epoch_changes_created_at ON content_identity_epoch_changes(created_at);
