ALTER TABLE media ALTER COLUMN search_title_core SET EXPRESSION AS (
    openiptv_search_compact(openiptv_core_search_title(openiptv_normalize_title(name), ''))
);
DROP FUNCTION openiptv_search_display_title(TEXT);
