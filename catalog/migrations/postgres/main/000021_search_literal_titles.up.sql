-- Only remove anchored provider labels. Removing language codes anywhere in
-- a title erases legitimate short titles such as It and Us.
CREATE FUNCTION openiptv_search_display_title(raw_name TEXT)
RETURNS TEXT LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS $$
DECLARE
    value TEXT := normalize(coalesce(raw_name, ''), NFKC);
    locales TEXT := '(?:AE|AR|ARA|AU|BG|BR|CA|DE|DEU|EL|EN|ENG|ES|SPA|FA|FAS|FR|FRA|GB|GR|HE|HI|HIN|IN|IR|IS|IT|ITA|JA|JP|JPN|KO|KR|KOR|MX|NL|NLD|PL|POL|PT|POR|QC|RU|RUS|SE|TR|TUR|UK|UR|URD|US|ZH)';
    labels TEXT := '(?:' || locales || '|SUB|SUBS|SUBBED|HARDSUB|HARDSUBS|DUB|DUBBED|4K|8K|HD|FHD|UHD)';
    suffix TEXT := '(?:\s*[\[(](?:(?:18|19|20|21)[0-9]{2}|' || locales || ')[\])]\s*|\s+(?:4K|8K|UHD|FHD|HD|SD|720P|1080P?|2160P)\s*)+$';
BEGIN
    value := regexp_replace(value, '^\s*VIP\s*:\s*', '', 'i');
    value := regexp_replace(value, '^\s*' || labels || '(?:[-+ /]+' || labels || ')*(?:\s+-\s+|\s*[:|]\s*)', '');
    value := regexp_replace(value, suffix, '', 'i');
    RETURN coalesce(nullif(trim(value), ''), raw_name, '');
END $$;

ALTER TABLE media ALTER COLUMN search_title_core SET EXPRESSION AS (
    openiptv_search_compact(openiptv_search_display_title(name))
);
