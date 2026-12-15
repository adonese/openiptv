-- The scheduled stream checker dialled the provider directly from the catalog
-- host. Those dials timed out (or hit the subscription's connection limit, HTTP
-- 511), and each one was stored as a stream failure: by November 2026 almost
-- every channel was marked "error" and clients excluded them. These rows
-- describe the server's network path, not the streams. Responses with a real
-- HTTP status (for example 404) remain as recorded.
--
-- About 240k rows change. The per-row health-count trigger would rewrite the
-- same counter rows hundreds of thousands of times in one transaction, so it is
-- suspended and the counters are moved once per provider and status instead.
ALTER TABLE stream_checks DISABLE TRIGGER catalog_status_counts_stream_check_changed;

SELECT openiptv_adjust_catalog_status_count(moved.provider_id, 'health', moved.status, -moved.item_count),
       openiptv_adjust_catalog_status_count(moved.provider_id, 'health', 'unknown', moved.item_count)
FROM (
    SELECT m.provider_id, sc.status, count(*) AS item_count
    FROM stream_checks sc
    JOIN media m ON m.id = sc.media_id AND m.stream_url <> ''
    WHERE sc.status IN ('error', 'warning')
      AND (sc.http_status IS NULL OR sc.http_status = 511)
    GROUP BY m.provider_id, sc.status
) AS moved;

UPDATE stream_checks
SET status = 'unknown',
    consecutive_failures = 0
WHERE status IN ('error', 'warning')
  AND (http_status IS NULL OR http_status = 511);

ALTER TABLE stream_checks ENABLE TRIGGER catalog_status_counts_stream_check_changed;
