-- Browse still uses the typed rating and provider/generation/name indexes.
DROP INDEX IF EXISTS media_search_text_trgm;
DROP INDEX IF EXISTS media_name;
ALTER TABLE media DROP COLUMN search_text;
