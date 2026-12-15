DROP INDEX media_paradedb_search;
ALTER TABLE media DROP COLUMN search_document, DROP COLUMN search_title_core, DROP COLUMN search_title_compact;
DROP FUNCTION openiptv_search_compact(TEXT);
-- pg_search is shared by other tenant schemas; do not drop the extension.
