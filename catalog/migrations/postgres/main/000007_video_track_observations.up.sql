ALTER TABLE stream_checks
    ADD COLUMN video_width BIGINT CHECK(video_width BETWEEN 1 AND 16384),
    ADD COLUMN video_height BIGINT CHECK(video_height BETWEEN 1 AND 16384),
    ADD COLUMN video_observed_at BIGINT,
    ADD COLUMN video_source TEXT NOT NULL DEFAULT '';
