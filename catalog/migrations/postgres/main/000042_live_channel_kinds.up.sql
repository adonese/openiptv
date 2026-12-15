-- What kind of programming each live channel carries, derived from the
-- catalog and the published guide after each publish and guide import:
-- linear (a real scheduled channel), event (a pay-per-view or match slot),
-- loop (one show, a movie marathon or a streaming library on repeat),
-- ambient, radio, adult, placeholder (divider rows), or unknown. Keyed by
-- media ID like live_off_air; reason names the rule that decided, for
-- operators. Only IDs, labels and times are stored.
CREATE TABLE live_channel_kinds(
    media_id TEXT PRIMARY KEY CHECK(length(media_id) BETWEEN 1 AND 512),
    kind TEXT NOT NULL CHECK(kind IN ('linear', 'event', 'loop', 'ambient', 'radio', 'adult', 'placeholder', 'unknown')),
    reason TEXT NOT NULL CHECK(length(reason) BETWEEN 1 AND 64),
    updated_at BIGINT NOT NULL
);
