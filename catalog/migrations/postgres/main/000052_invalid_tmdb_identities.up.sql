-- These optional provider IDs cannot be used for enrichment. Keep the work,
-- its offers and any other identifiers available for title/year matching.
DELETE FROM content_work_external_identities
WHERE source = 'tmdb'
  AND external_id COLLATE "C" !~ '^[A-Za-z0-9][A-Za-z0-9._:~-]{0,255}$';
