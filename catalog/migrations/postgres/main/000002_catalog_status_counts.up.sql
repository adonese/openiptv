CREATE TABLE catalog_status_counts(
    provider_id BIGINT NOT NULL,
    dimension TEXT NOT NULL CHECK(dimension IN ('media_type', 'health')),
    value TEXT NOT NULL,
    item_count BIGINT NOT NULL CHECK(item_count >= 0),
    PRIMARY KEY(provider_id, dimension, value),
    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);

CREATE FUNCTION openiptv_refresh_catalog_status_counts(target_provider_id BIGINT DEFAULT NULL)
RETURNS VOID
LANGUAGE plpgsql
AS $function$
BEGIN
    DELETE FROM catalog_status_counts
    WHERE target_provider_id IS NULL OR provider_id=target_provider_id;

    INSERT INTO catalog_status_counts(provider_id, dimension, value, item_count)
    SELECT m.provider_id, 'media_type', m.type, COUNT(*)
    FROM media AS m
    WHERE target_provider_id IS NULL OR m.provider_id=target_provider_id
    GROUP BY m.provider_id, m.type
    UNION ALL
    SELECT m.provider_id, 'health', COALESCE(sc.status, 'unknown'), COUNT(*)
    FROM media AS m
    LEFT JOIN stream_checks AS sc ON sc.media_id=m.id
    WHERE m.stream_url<>''
      AND (target_provider_id IS NULL OR m.provider_id=target_provider_id)
    GROUP BY m.provider_id, COALESCE(sc.status, 'unknown');
END;
$function$;

CREATE FUNCTION openiptv_refresh_catalog_status_counts_after_media()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $function$
BEGIN
    PERFORM openiptv_refresh_catalog_status_counts(NULL);
    RETURN NULL;
END;
$function$;

CREATE TRIGGER catalog_status_counts_media_changed
AFTER INSERT OR UPDATE OR DELETE ON media
FOR EACH STATEMENT
EXECUTE FUNCTION openiptv_refresh_catalog_status_counts_after_media();

CREATE FUNCTION openiptv_adjust_catalog_status_count(
    target_provider_id BIGINT,
    target_dimension TEXT,
    target_value TEXT,
    delta BIGINT
)
RETURNS VOID
LANGUAGE plpgsql
AS $function$
BEGIN
    IF delta=0 THEN
        RETURN;
    END IF;

    IF delta>0 THEN
        INSERT INTO catalog_status_counts(provider_id, dimension, value, item_count)
        VALUES(target_provider_id, target_dimension, target_value, delta)
        ON CONFLICT(provider_id, dimension, value) DO UPDATE SET
            item_count=catalog_status_counts.item_count+EXCLUDED.item_count;
    ELSE
        UPDATE catalog_status_counts
        SET item_count=item_count+delta
        WHERE provider_id=target_provider_id
          AND dimension=target_dimension
          AND value=target_value;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'catalog status count is missing for provider %, dimension %, value %',
                target_provider_id, target_dimension, target_value;
        END IF;
        DELETE FROM catalog_status_counts
        WHERE provider_id=target_provider_id
          AND dimension=target_dimension
          AND value=target_value
          AND item_count=0;
    END IF;
END;
$function$;

CREATE FUNCTION openiptv_adjust_media_health_count(
    target_media_id TEXT,
    old_status TEXT,
    new_status TEXT
)
RETURNS VOID
LANGUAGE plpgsql
AS $function$
DECLARE
    target_provider_id BIGINT;
BEGIN
    IF old_status IS NOT DISTINCT FROM new_status THEN
        RETURN;
    END IF;
    SELECT provider_id
    INTO target_provider_id
    FROM media
    WHERE id=target_media_id AND stream_url<>'';
    IF NOT FOUND THEN
        RETURN;
    END IF;
    PERFORM openiptv_adjust_catalog_status_count(target_provider_id, 'health', old_status, -1);
    PERFORM openiptv_adjust_catalog_status_count(target_provider_id, 'health', new_status, 1);
END;
$function$;

CREATE FUNCTION openiptv_adjust_catalog_status_counts_after_stream_check()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $function$
BEGIN
    IF TG_OP='INSERT' THEN
        PERFORM openiptv_adjust_media_health_count(NEW.media_id, 'unknown', NEW.status);
        RETURN NEW;
    ELSIF TG_OP='DELETE' THEN
        PERFORM openiptv_adjust_media_health_count(OLD.media_id, OLD.status, 'unknown');
        RETURN OLD;
    ELSIF OLD.media_id=NEW.media_id THEN
        PERFORM openiptv_adjust_media_health_count(NEW.media_id, OLD.status, NEW.status);
    ELSE
        PERFORM openiptv_adjust_media_health_count(OLD.media_id, OLD.status, 'unknown');
        PERFORM openiptv_adjust_media_health_count(NEW.media_id, 'unknown', NEW.status);
    END IF;
    RETURN NEW;
END;
$function$;

CREATE TRIGGER catalog_status_counts_stream_check_changed
AFTER INSERT OR UPDATE OR DELETE ON stream_checks
FOR EACH ROW
EXECUTE FUNCTION openiptv_adjust_catalog_status_counts_after_stream_check();

SELECT openiptv_refresh_catalog_status_counts(NULL);
