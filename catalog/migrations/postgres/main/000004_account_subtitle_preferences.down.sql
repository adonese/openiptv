DO $$
BEGIN
    IF EXISTS(SELECT 1 FROM account_subtitle_preferences LIMIT 1)
       OR EXISTS(SELECT 1 FROM account_subtitle_preference_events LIMIT 1) THEN
        RAISE EXCEPTION 'refusing to drop non-empty account subtitle preference tables';
    END IF;
END
$$;

DROP INDEX IF EXISTS account_subtitle_preference_events_retention;
DROP INDEX IF EXISTS account_subtitle_preferences_event;
DROP INDEX IF EXISTS account_subtitle_preferences_list;
DROP TABLE IF EXISTS account_subtitle_preference_events;
DROP TABLE IF EXISTS account_subtitle_preferences;
