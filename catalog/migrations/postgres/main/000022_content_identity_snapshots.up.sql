CREATE TABLE content_identity_snapshots(
	media_id TEXT PRIMARY KEY,
	provider_id BIGINT NOT NULL,
	media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'SERIES', 'EPISODE')),
	parent_series_id TEXT NOT NULL DEFAULT '',
	title_key TEXT NOT NULL,
	release_year BIGINT NOT NULL DEFAULT 0,
	imdb_id TEXT NOT NULL DEFAULT '',
	tmdb_id TEXT NOT NULL DEFAULT '',
	tvdb_id TEXT NOT NULL DEFAULT '',
	season_number BIGINT NOT NULL DEFAULT -1,
	episode_number BIGINT NOT NULL DEFAULT -1
);
CREATE INDEX content_identity_title ON content_identity_snapshots(media_type, title_key);
CREATE INDEX content_identity_imdb ON content_identity_snapshots(media_type, imdb_id);
CREATE INDEX content_identity_tmdb ON content_identity_snapshots(media_type, tmdb_id);
CREATE INDEX content_identity_tvdb ON content_identity_snapshots(media_type, tvdb_id);
CREATE INDEX content_identity_parent ON content_identity_snapshots(parent_series_id, season_number, episode_number);
CREATE TABLE staged_content_identities(
	provider_id BIGINT NOT NULL,
	generation BIGINT NOT NULL,
	media_id TEXT NOT NULL,
	media_type TEXT NOT NULL,
	title_key TEXT NOT NULL,
	release_year BIGINT NOT NULL DEFAULT 0,
	imdb_id TEXT NOT NULL DEFAULT '',
	tmdb_id TEXT NOT NULL DEFAULT '',
	tvdb_id TEXT NOT NULL DEFAULT '',
	PRIMARY KEY(provider_id, generation, media_id)
);
CREATE TABLE content_progress_origins(
	subject_id TEXT NOT NULL DEFAULT '',
	profile_id TEXT NOT NULL DEFAULT '',
	account_subject_id TEXT GENERATED ALWAYS AS (NULLIF(subject_id, '')) STORED,
	event_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	provider_id BIGINT NOT NULL,
	media_type TEXT NOT NULL,
	parent_series_id TEXT NOT NULL DEFAULT '',
	title_key TEXT NOT NULL,
	release_year BIGINT NOT NULL DEFAULT 0,
	imdb_id TEXT NOT NULL DEFAULT '',
	tmdb_id TEXT NOT NULL DEFAULT '',
	tvdb_id TEXT NOT NULL DEFAULT '',
	season_number BIGINT NOT NULL DEFAULT -1,
	episode_number BIGINT NOT NULL DEFAULT -1,
	PRIMARY KEY(subject_id, profile_id, event_id),
	FOREIGN KEY(account_subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE TABLE content_identity_epoch(
	id BIGINT PRIMARY KEY CHECK(id=1),
	revision BIGINT NOT NULL DEFAULT 1,
	initialized BIGINT NOT NULL DEFAULT 0
);
INSERT INTO content_identity_epoch(id) VALUES(1);
CREATE TABLE content_progress_work_states(
	subject_id TEXT NOT NULL DEFAULT '',
	profile_id TEXT NOT NULL DEFAULT '',
	account_subject_id TEXT GENERATED ALWAYS AS (NULLIF(subject_id, '')) STORED,
	identity_key TEXT NOT NULL,
	media_id TEXT NOT NULL,
	provider_id BIGINT NOT NULL,
	media_type TEXT NOT NULL,
	parent_series_id TEXT NOT NULL DEFAULT '',
	title_key TEXT NOT NULL,
	release_year BIGINT NOT NULL DEFAULT 0,
	imdb_id TEXT NOT NULL DEFAULT '',
	tmdb_id TEXT NOT NULL DEFAULT '',
	tvdb_id TEXT NOT NULL DEFAULT '',
	season_number BIGINT NOT NULL DEFAULT -1,
	episode_number BIGINT NOT NULL DEFAULT -1,
	position_ms BIGINT NOT NULL DEFAULT 0,
	duration_ms BIGINT NOT NULL DEFAULT 0,
	completed BIGINT NOT NULL DEFAULT 0,
	removed BIGINT NOT NULL DEFAULT 0,
	played_at BIGINT NOT NULL,
	event_id TEXT NOT NULL,
	updated_at BIGINT NOT NULL,
	revision BIGINT NOT NULL DEFAULT 1,
	PRIMARY KEY(subject_id, profile_id, identity_key),
	FOREIGN KEY(account_subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX content_work_state_title ON content_progress_work_states(subject_id, profile_id, media_type, title_key);
CREATE INDEX content_work_state_imdb ON content_progress_work_states(subject_id, profile_id, media_type, imdb_id);
CREATE INDEX content_work_state_tmdb ON content_progress_work_states(subject_id, profile_id, media_type, tmdb_id);
CREATE INDEX content_work_state_tvdb ON content_progress_work_states(subject_id, profile_id, media_type, tvdb_id);
CREATE INDEX content_work_state_event ON content_progress_work_states(subject_id, profile_id, event_id);
