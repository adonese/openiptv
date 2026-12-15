DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM recommendation_ratings) OR EXISTS (
        SELECT 1 FROM interaction_events WHERE event_type IN ('loved_it', 'liked_it', 'not_my_thing', 'clear_rating')
    ) THEN
        RAISE EXCEPTION 'refusing to discard recommendation ratings or rating events';
    END IF;
END $$;
DROP TABLE recommendation_ratings;
ALTER TABLE interaction_events DROP CONSTRAINT interaction_events_event_type_check;
ALTER TABLE interaction_events ADD CONSTRAINT interaction_events_event_type_check CHECK(event_type IN (
        'recommendation_exposure', 'details_open', 'search_selection', 'playback_start',
        'qualified_play', 'progress', 'completion', 'playback_failure', 'favorite',
        'more_like_this', 'not_interested', 'undo_feedback',
        'remove_continue_watching', 'already_watched'
));
