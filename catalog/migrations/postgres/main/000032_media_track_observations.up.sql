-- Audio and subtitle track lists that a playback client read from a copy's
-- container headers: language tag and default/forced flags only. NULL is an
-- unknown list and '[]' a list measured to hold no tracks. Both lists share
-- tracks_observed_at and, like the video columns, expire after 30 days.
ALTER TABLE stream_checks
    ADD COLUMN audio_tracks_json TEXT
        CHECK(audio_tracks_json IS NULL OR (length(audio_tracks_json)<=8192
            AND jsonb_typeof(audio_tracks_json::jsonb)='array')),
    ADD COLUMN subtitle_tracks_json TEXT
        CHECK(subtitle_tracks_json IS NULL OR (length(subtitle_tracks_json)<=8192
            AND jsonb_typeof(subtitle_tracks_json::jsonb)='array')),
    ADD COLUMN tracks_observed_at BIGINT;
