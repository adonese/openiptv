DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM account_hidden_channels LIMIT 1)
       OR EXISTS(SELECT 1 FROM account_hidden_channel_events LIMIT 1)
       OR EXISTS(
           SELECT 1 FROM account_sync_events
           WHERE mutation_kind='hidden_channel'
           LIMIT 1
       ) THEN
        RAISE EXCEPTION 'refusing to drop non-empty account hidden channel state or sync events';
    END IF;
END
$$;

ALTER TABLE account_sync_events
    DROP CONSTRAINT account_sync_events_mutation_kind_check;
ALTER TABLE account_sync_events
    ADD CONSTRAINT account_sync_events_mutation_kind_check
    CHECK(mutation_kind IN (
        'progress', 'favorite', 'subtitle_preference', 'recommendation_event'
    ));

DROP INDEX IF EXISTS account_hidden_channel_events_received;
DROP INDEX IF EXISTS account_hidden_channels_list;
DROP TABLE IF EXISTS account_hidden_channel_events;
DROP TABLE IF EXISTS account_hidden_channels;
