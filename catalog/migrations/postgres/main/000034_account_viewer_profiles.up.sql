CREATE TABLE account_viewer_profiles (
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 40),
    is_kids INTEGER NOT NULL DEFAULT 0 CHECK(is_kids IN (0, 1)),
    deleted_at BIGINT,
    PRIMARY KEY(subject_id, profile_id),
    FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
