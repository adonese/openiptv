DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM account_sync_events LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to drop non-empty account sync event ledger';
    END IF;
END
$$;

DROP INDEX IF EXISTS account_sync_events_status_received;
DROP TABLE IF EXISTS account_sync_events;
