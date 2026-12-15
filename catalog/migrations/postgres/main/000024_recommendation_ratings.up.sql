-- Extend the immutable event envelope; existing event and feedback rows remain intact.
ALTER TABLE interaction_events DROP CONSTRAINT interaction_events_event_type_check;
ALTER TABLE interaction_events ADD CONSTRAINT interaction_events_event_type_check CHECK(event_type IN (
        'recommendation_exposure', 'details_open', 'search_selection', 'playback_start',
        'qualified_play', 'progress', 'completion', 'playback_failure', 'favorite',
        'more_like_this', 'not_interested', 'undo_feedback',
        'remove_continue_watching', 'already_watched',
        'loved_it', 'liked_it', 'not_my_thing', 'clear_rating'
));

CREATE TABLE recommendation_ratings(
    profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    subject_type TEXT NOT NULL CHECK(subject_type IN ('WORK', 'MEDIA', 'OFFER')),
    subject_id TEXT NOT NULL CHECK(length(subject_id) BETWEEN 1 AND 256),
    rating TEXT NOT NULL CHECK(rating IN ('loved_it', 'liked_it', 'not_my_thing', 'clear_rating')),
    canonical_work_id TEXT NOT NULL DEFAULT '',
    offer_id TEXT NOT NULL DEFAULT '',
    media_id TEXT NOT NULL DEFAULT '',
    event_at BIGINT NOT NULL,
    source_event_id TEXT NOT NULL,
    updated_at BIGINT NOT NULL,
    PRIMARY KEY(profile_id, subject_type, subject_id),
    FOREIGN KEY(profile_id, source_event_id) REFERENCES interaction_events(profile_id, event_id)
);
CREATE INDEX recommendation_ratings_profile_time
    ON recommendation_ratings(profile_id, event_at DESC, source_event_id DESC);
