CREATE TABLE profile_offer_health(
    profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    offer_id TEXT NOT NULL,
    last_success_at BIGINT,
    last_failure_at BIGINT,
    consecutive_failures INTEGER NOT NULL CHECK(consecutive_failures >= 0),
    updated_at BIGINT NOT NULL,
    PRIMARY KEY(profile_id, offer_id)
);
CREATE INDEX interaction_events_profile_offer_health
    ON interaction_events(profile_id, offer_id, event_at, event_id)
    WHERE event_type IN ('qualified_play', 'completion', 'playback_failure');

-- Reconstruct personal health from durable accepted effects. Global offering
-- health may contain other viewers' failures and must not seed a new account.
INSERT INTO profile_offer_health(
    profile_id, offer_id, last_success_at, last_failure_at, consecutive_failures, updated_at
)
WITH applied AS (
    SELECT e.profile_id, e.offer_id, e.event_id, e.event_type, e.event_at
    FROM interaction_events e
    JOIN interaction_effects f ON f.profile_id=e.profile_id AND f.event_id=e.event_id
    WHERE f.health_status='APPLIED' AND e.offer_id<>''
        AND e.event_type IN ('qualified_play', 'completion', 'playback_failure')
), success_times AS (
    SELECT profile_id, offer_id, MAX(event_at) AS event_at
    FROM applied WHERE event_type IN ('qualified_play', 'completion')
    GROUP BY profile_id, offer_id
), successes AS (
    SELECT e.profile_id, e.offer_id, s.event_at, MAX(e.event_id) AS event_id
    FROM applied e JOIN success_times s
        ON s.profile_id=e.profile_id AND s.offer_id=e.offer_id AND s.event_at=e.event_at
    WHERE e.event_type IN ('qualified_play', 'completion')
    GROUP BY e.profile_id, e.offer_id, s.event_at
)
SELECT e.profile_id, e.offer_id, MAX(s.event_at),
    MAX(CASE WHEN e.event_type='playback_failure' THEN e.event_at END),
    SUM(CASE WHEN e.event_type='playback_failure' AND
        (s.event_at IS NULL OR e.event_at>s.event_at OR
            (e.event_at=s.event_at AND e.event_id>s.event_id)) THEN 1 ELSE 0 END),
    MAX(e.event_at)
FROM applied e LEFT JOIN successes s ON s.profile_id=e.profile_id AND s.offer_id=e.offer_id
GROUP BY e.profile_id, e.offer_id;
