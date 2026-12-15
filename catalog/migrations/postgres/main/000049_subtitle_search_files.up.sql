-- OpenSubtitles files the catalog downloaded for viewers
-- (GET /v1/me/subtitle-files/{file_id}), normalized to UTF-8 SubRip. A saved
-- file is served again to any account without another OpenSubtitles download.
-- requested_by is the account whose download fetched it; fetched_at counts
-- toward that account's subtitle_search.daily_limit.
CREATE TABLE subtitle_search_files(
    file_id BIGINT PRIMARY KEY CHECK(file_id > 0),
    language TEXT NOT NULL CHECK(length(language) BETWEEN 1 AND 35),
    file_name TEXT NOT NULL CHECK(length(file_name) <= 255),
    content TEXT NOT NULL CHECK(length(content) BETWEEN 1 AND 2097152),
    byte_count BIGINT NOT NULL CHECK(byte_count BETWEEN 1 AND 2097152),
    requested_by TEXT NOT NULL CHECK(length(requested_by) BETWEEN 1 AND 512),
    fetched_at BIGINT NOT NULL
);

CREATE INDEX subtitle_search_files_requester ON subtitle_search_files(requested_by, fetched_at);

-- Downloads OpenSubtitles charged that gave no file (unreadable, too large,
-- or the fetch failed). They count toward the requester's daily limit, and
-- the file is not downloaded again before retry_at.
CREATE TABLE subtitle_search_file_failures(
    file_id BIGINT PRIMARY KEY CHECK(file_id > 0),
    reason TEXT NOT NULL CHECK(reason IN ('unreadable', 'too_large', 'fetch')),
    requested_by TEXT NOT NULL CHECK(length(requested_by) BETWEEN 1 AND 512),
    failed_at BIGINT NOT NULL,
    retry_at BIGINT NOT NULL
);

CREATE INDEX subtitle_search_file_failures_requester ON subtitle_search_file_failures(requested_by, failed_at);
