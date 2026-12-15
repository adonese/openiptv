CREATE TABLE account_search_history (
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    query_key TEXT NOT NULL CHECK(length(query_key) BETWEEN 1 AND 200),
    media_type TEXT NOT NULL CHECK(media_type IN ('', 'MOVIE', 'SERIES', 'LIVE')),
    query TEXT NOT NULL CHECK(length(query) BETWEEN 1 AND 200),
    searched_at BIGINT NOT NULL,
    PRIMARY KEY(subject_id, profile_id, query_key, media_type),
    FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX account_search_history_recent ON account_search_history(subject_id, profile_id, searched_at DESC);
