CREATE TABLE account_catalog_access(
    subject_id TEXT NOT NULL CHECK(length(subject_id) BETWEEN 1 AND 512),
    provider_id BIGINT NOT NULL REFERENCES providers(id) ON DELETE CASCADE,
    granted_at BIGINT NOT NULL,
    PRIMARY KEY(subject_id, provider_id)
);

-- Preserve access only for a verified completed ownership transfer. Existing
-- account profiles and incomplete checkpoints are not catalog entitlements.
INSERT INTO account_catalog_access(subject_id, provider_id, granted_at)
SELECT m.owner_subject, p.id, m.completed_at
FROM default_owner_migrations m
JOIN account_profiles a ON a.subject_id=m.owner_subject
    AND a.profile_id='default' AND a.storage_profile_id='default'
JOIN providers p ON p.id=1
WHERE m.phase='COMPLETE' AND m.completed_at IS NOT NULL
ON CONFLICT(subject_id, provider_id) DO NOTHING;
