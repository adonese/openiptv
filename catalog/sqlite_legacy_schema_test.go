package main

// These legacy SQLite schemas exist only to construct historical source
// databases in migration and compatibility tests. Production schema ownership
// lives exclusively in migrations/postgres.

const statusHealthCountsSchemaSQL = `
CREATE INDEX IF NOT EXISTS media_provider_stream_status
	ON media(provider_id, id) WHERE stream_url<>'';
CREATE INDEX IF NOT EXISTS stream_checks_status_media
	ON stream_checks(status, media_id);
CREATE INDEX IF NOT EXISTS content_works_exact_identity_ordered
	ON content_works(media_type, normalized_title, identity_year, work_id)
	WHERE identity_year>0;
CREATE VIEW IF NOT EXISTS catalog_status_counts AS
SELECT m.provider_id, 'media_type' AS dimension, m.type AS value, COUNT(*) AS item_count
FROM media m
GROUP BY m.provider_id, m.type
UNION ALL
SELECT m.provider_id, 'health' AS dimension, COALESCE(sc.status, 'unknown') AS value, COUNT(*) AS item_count
FROM media m
LEFT JOIN stream_checks sc ON sc.media_id=m.id
WHERE m.stream_url<>''
GROUP BY m.provider_id, COALESCE(sc.status, 'unknown');
`

const statusHealthCountsDownSQL = `
DROP VIEW IF EXISTS catalog_status_counts;
DROP INDEX IF EXISTS content_works_exact_identity_ordered;
DROP INDEX IF EXISTS stream_checks_status_media;
DROP INDEX IF EXISTS media_provider_stream_status;
`

const schemaSQL = `
CREATE TABLE IF NOT EXISTS providers(
	id INTEGER PRIMARY KEY,
	name TEXT NOT NULL,
	type TEXT NOT NULL,
	base_url TEXT NOT NULL,
	user_agent TEXT NOT NULL DEFAULT '',
	generation INTEGER NOT NULL DEFAULT 0,
	last_sync_at INTEGER,
	last_sync_error TEXT,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS categories(
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	name TEXT NOT NULL,
	sort_order INTEGER NOT NULL DEFAULT 0,
	hidden INTEGER NOT NULL DEFAULT 0,
	locked INTEGER NOT NULL DEFAULT 0,
	generation INTEGER NOT NULL DEFAULT 0,
	updated_at INTEGER NOT NULL,
	UNIQUE(provider_id, type, remote_id),
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS media(
	id TEXT PRIMARY KEY,
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	category_remote_id TEXT NOT NULL DEFAULT '',
	name TEXT NOT NULL,
	stream_url TEXT NOT NULL DEFAULT '',
	logo_url TEXT NOT NULL DEFAULT '',
	backdrop_url TEXT NOT NULL DEFAULT '',
	plot TEXT NOT NULL DEFAULT '',
	cast_names TEXT NOT NULL DEFAULT '',
	director TEXT NOT NULL DEFAULT '',
	genre TEXT NOT NULL DEFAULT '',
	release_date TEXT NOT NULL DEFAULT '',
	year INTEGER,
	rating REAL,
	duration_ms INTEGER,
	added_at INTEGER,
	container_extension TEXT NOT NULL DEFAULT '',
	epg_channel_id TEXT NOT NULL DEFAULT '',
	channel_number INTEGER,
	has_catchup INTEGER NOT NULL DEFAULT 0,
	catchup_source TEXT NOT NULL DEFAULT '',
	catchup_days INTEGER NOT NULL DEFAULT 0,
	headers_json TEXT NOT NULL DEFAULT '{}',
	metadata_json TEXT NOT NULL DEFAULT '{}',
	hidden INTEGER NOT NULL DEFAULT 0,
	locked INTEGER NOT NULL DEFAULT 0,
	generation INTEGER NOT NULL DEFAULT 0,
	source_hash TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	last_seen_at INTEGER NOT NULL,
	search_text TEXT GENERATED ALWAYS AS (
		lower(name || ' ' || genre || ' ' || plot || ' ' || cast_names || ' ' || director || ' ' || release_date)
	) VIRTUAL,
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS stream_checks(
	media_id TEXT PRIMARY KEY,
	status TEXT NOT NULL DEFAULT 'unknown',
	http_status INTEGER,
	content_type TEXT NOT NULL DEFAULT '',
	error TEXT NOT NULL DEFAULT '',
	checked_at INTEGER,
	latency_ms INTEGER,
	consecutive_failures INTEGER NOT NULL DEFAULT 0,
	FOREIGN KEY(media_id) REFERENCES media(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS episodes(
	id TEXT PRIMARY KEY,
	provider_id INTEGER NOT NULL,
	series_id TEXT NOT NULL,
	series_remote_id TEXT NOT NULL,
	series_name TEXT NOT NULL DEFAULT '',
	series_logo_url TEXT NOT NULL DEFAULT '',
	series_backdrop_url TEXT NOT NULL DEFAULT '',
	series_genre TEXT NOT NULL DEFAULT '',
	series_category_remote_id TEXT NOT NULL DEFAULT '',
	series_locked INTEGER NOT NULL DEFAULT 0,
	season_number INTEGER NOT NULL,
	episode_number INTEGER NOT NULL,
	name TEXT NOT NULL,
	stream_url TEXT NOT NULL,
	container_extension TEXT NOT NULL DEFAULT '',
	plot TEXT NOT NULL DEFAULT '',
	image_url TEXT NOT NULL DEFAULT '',
	duration_ms INTEGER,
	rating REAL,
	headers_json TEXT NOT NULL DEFAULT '{}',
	available INTEGER NOT NULL DEFAULT 1,
	fetched_at INTEGER NOT NULL,
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS episode_cache(
	series_id TEXT PRIMARY KEY,
	fetched_at INTEGER NOT NULL,
	episode_count INTEGER NOT NULL CHECK(episode_count >= 0)
);

CREATE TABLE IF NOT EXISTS playback_progress(
	media_id TEXT PRIMARY KEY,
	media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'EPISODE', 'SERIES')),
	parent_series_id TEXT NOT NULL DEFAULT '',
	position_ms INTEGER NOT NULL DEFAULT 0 CHECK(position_ms >= 0),
	duration_ms INTEGER NOT NULL DEFAULT 0 CHECK(duration_ms >= 0),
	completed INTEGER NOT NULL DEFAULT 0,
	removed INTEGER NOT NULL DEFAULT 0,
	played_at INTEGER NOT NULL,
	event_id TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	revision INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS playback_events(
	event_id TEXT PRIMARY KEY,
	media_id TEXT NOT NULL,
	operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'REMOVE')),
	position_ms INTEGER NOT NULL DEFAULT 0 CHECK(position_ms >= 0),
	duration_ms INTEGER NOT NULL DEFAULT 0 CHECK(duration_ms >= 0),
	completed INTEGER NOT NULL DEFAULT 0,
	played_at INTEGER NOT NULL,
	client_played_at INTEGER NOT NULL,
	received_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS catalog_staging_runs(
	provider_id INTEGER NOT NULL,
	generation INTEGER NOT NULL,
	started_at INTEGER NOT NULL,
	PRIMARY KEY(provider_id, generation),
	UNIQUE(provider_id),
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS staged_categories(
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	name TEXT NOT NULL,
	sort_order INTEGER NOT NULL DEFAULT 0,
	hidden INTEGER NOT NULL DEFAULT 0,
	locked INTEGER NOT NULL DEFAULT 0,
	generation INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY(provider_id, generation, type, remote_id),
	FOREIGN KEY(provider_id, generation) REFERENCES catalog_staging_runs(provider_id, generation)
);

CREATE TABLE IF NOT EXISTS staged_media(
	id TEXT NOT NULL,
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	category_remote_id TEXT NOT NULL DEFAULT '',
	name TEXT NOT NULL,
	stream_url TEXT NOT NULL DEFAULT '',
	logo_url TEXT NOT NULL DEFAULT '',
	backdrop_url TEXT NOT NULL DEFAULT '',
	plot TEXT NOT NULL DEFAULT '',
	cast_names TEXT NOT NULL DEFAULT '',
	director TEXT NOT NULL DEFAULT '',
	genre TEXT NOT NULL DEFAULT '',
	release_date TEXT NOT NULL DEFAULT '',
	year INTEGER,
	rating REAL,
	duration_ms INTEGER,
	added_at INTEGER,
	container_extension TEXT NOT NULL DEFAULT '',
	epg_channel_id TEXT NOT NULL DEFAULT '',
	channel_number INTEGER,
	has_catchup INTEGER NOT NULL DEFAULT 0,
	catchup_source TEXT NOT NULL DEFAULT '',
	catchup_days INTEGER NOT NULL DEFAULT 0,
	headers_json TEXT NOT NULL DEFAULT '{}',
	metadata_json TEXT NOT NULL DEFAULT '{}',
	hidden INTEGER NOT NULL DEFAULT 0,
	locked INTEGER NOT NULL DEFAULT 0,
	generation INTEGER NOT NULL,
	source_hash TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	last_seen_at INTEGER NOT NULL,
	PRIMARY KEY(provider_id, generation, id),
	FOREIGN KEY(provider_id, generation) REFERENCES catalog_staging_runs(provider_id, generation)
);

CREATE TABLE IF NOT EXISTS sync_runs(
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	started_at INTEGER NOT NULL,
	finished_at INTEGER,
	status TEXT NOT NULL,
	message TEXT NOT NULL DEFAULT '',
	live_count INTEGER NOT NULL DEFAULT 0,
	movie_count INTEGER NOT NULL DEFAULT 0,
	series_count INTEGER NOT NULL DEFAULT 0,
	category_count INTEGER NOT NULL DEFAULT 0,
	archived_media_count INTEGER NOT NULL DEFAULT 0,
	archived_category_count INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS archive_media_outbox(
	delivery_key TEXT PRIMARY KEY,
	archived_at INTEGER NOT NULL,
	removed_generation INTEGER NOT NULL,
	active_generation INTEGER NOT NULL,
	id TEXT NOT NULL,
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	category_remote_id TEXT NOT NULL DEFAULT '',
	name TEXT NOT NULL,
	stream_url TEXT NOT NULL DEFAULT '',
	logo_url TEXT NOT NULL DEFAULT '',
	backdrop_url TEXT NOT NULL DEFAULT '',
	plot TEXT NOT NULL DEFAULT '',
	cast_names TEXT NOT NULL DEFAULT '',
	director TEXT NOT NULL DEFAULT '',
	genre TEXT NOT NULL DEFAULT '',
	release_date TEXT NOT NULL DEFAULT '',
	year INTEGER,
	rating REAL,
	duration_ms INTEGER,
	added_at INTEGER,
	container_extension TEXT NOT NULL DEFAULT '',
	epg_channel_id TEXT NOT NULL DEFAULT '',
	channel_number INTEGER,
	has_catchup INTEGER NOT NULL DEFAULT 0,
	catchup_source TEXT NOT NULL DEFAULT '',
	catchup_days INTEGER NOT NULL DEFAULT 0,
	headers_json TEXT NOT NULL DEFAULT '{}',
	metadata_json TEXT NOT NULL DEFAULT '{}',
	hidden INTEGER NOT NULL DEFAULT 0,
	locked INTEGER NOT NULL DEFAULT 0,
	generation INTEGER NOT NULL,
	source_hash TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	last_seen_at INTEGER NOT NULL,
	health_status TEXT NOT NULL DEFAULT 'unknown',
	health_http_status INTEGER,
	health_content_type TEXT NOT NULL DEFAULT '',
	health_error TEXT NOT NULL DEFAULT '',
	health_checked_at INTEGER,
	health_latency_ms INTEGER,
	health_consecutive_failures INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS archive_category_outbox(
	delivery_key TEXT PRIMARY KEY,
	archived_at INTEGER NOT NULL,
	removed_generation INTEGER NOT NULL,
	active_generation INTEGER NOT NULL,
	id INTEGER NOT NULL,
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	name TEXT NOT NULL,
	sort_order INTEGER NOT NULL,
	hidden INTEGER NOT NULL,
	locked INTEGER NOT NULL,
	generation INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS categories_provider_type_generation ON categories(provider_id, type, generation, sort_order);
CREATE INDEX IF NOT EXISTS media_provider_type_generation_category ON media(provider_id, type, generation, category_remote_id);
CREATE INDEX IF NOT EXISTS media_provider_generation_name ON media(provider_id, generation, name COLLATE NOCASE);
CREATE INDEX IF NOT EXISTS media_provider_generation_channel ON media(provider_id, generation, channel_number);
CREATE INDEX IF NOT EXISTS media_provider_type_generation_provider_order ON media(provider_id, type, generation, (channel_number IS NULL), channel_number, name COLLATE NOCASE, id);
CREATE INDEX IF NOT EXISTS media_provider_type_generation_name_id ON media(provider_id, type, generation, name COLLATE NOCASE, id);
CREATE INDEX IF NOT EXISTS media_provider_type_generation_added ON media(provider_id, type, generation, (added_at IS NULL), added_at DESC, name COLLATE NOCASE, id);
CREATE INDEX IF NOT EXISTS media_provider_type_generation_rating ON media(provider_id, type, generation, (rating IS NULL), rating DESC, name COLLATE NOCASE, id);
CREATE INDEX IF NOT EXISTS media_name ON media(name COLLATE NOCASE);
CREATE INDEX IF NOT EXISTS stream_checks_status_checked ON stream_checks(status, checked_at);
CREATE UNIQUE INDEX IF NOT EXISTS episodes_series_sequence_id ON episodes(series_id, season_number, episode_number, id);
CREATE INDEX IF NOT EXISTS episodes_series_available_sequence ON episodes(series_id, available, season_number, episode_number, id);
CREATE INDEX IF NOT EXISTS playback_progress_feed ON playback_progress(removed, media_type, completed, played_at DESC, event_id DESC);
CREATE INDEX IF NOT EXISTS playback_progress_series_feed ON playback_progress(parent_series_id, played_at DESC, event_id DESC);
CREATE INDEX IF NOT EXISTS playback_events_media_received ON playback_events(media_id, received_at DESC);
CREATE INDEX IF NOT EXISTS playback_events_received ON playback_events(received_at);
`

const archiveSchemaSQL = `
CREATE TABLE IF NOT EXISTS archived_media(
	archive_id INTEGER PRIMARY KEY AUTOINCREMENT,
	archived_at INTEGER NOT NULL,
	removed_generation INTEGER NOT NULL,
	active_generation INTEGER NOT NULL,
	id TEXT NOT NULL,
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	category_remote_id TEXT NOT NULL DEFAULT '',
	name TEXT NOT NULL,
	stream_url TEXT NOT NULL DEFAULT '',
	logo_url TEXT NOT NULL DEFAULT '',
	backdrop_url TEXT NOT NULL DEFAULT '',
	plot TEXT NOT NULL DEFAULT '',
	cast_names TEXT NOT NULL DEFAULT '',
	director TEXT NOT NULL DEFAULT '',
	genre TEXT NOT NULL DEFAULT '',
	release_date TEXT NOT NULL DEFAULT '',
	year INTEGER,
	rating REAL,
	duration_ms INTEGER,
	added_at INTEGER,
	container_extension TEXT NOT NULL DEFAULT '',
	epg_channel_id TEXT NOT NULL DEFAULT '',
	channel_number INTEGER,
	has_catchup INTEGER NOT NULL DEFAULT 0,
	catchup_source TEXT NOT NULL DEFAULT '',
	catchup_days INTEGER NOT NULL DEFAULT 0,
	headers_json TEXT NOT NULL DEFAULT '{}',
	metadata_json TEXT NOT NULL DEFAULT '{}',
	hidden INTEGER NOT NULL DEFAULT 0,
	locked INTEGER NOT NULL DEFAULT 0,
	generation INTEGER NOT NULL DEFAULT 0,
	source_hash TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	last_seen_at INTEGER NOT NULL,
	health_status TEXT NOT NULL DEFAULT 'unknown',
	health_http_status INTEGER,
	health_content_type TEXT NOT NULL DEFAULT '',
	health_error TEXT NOT NULL DEFAULT '',
	health_checked_at INTEGER,
	health_latency_ms INTEGER,
	health_consecutive_failures INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS archived_categories(
	archive_id INTEGER PRIMARY KEY AUTOINCREMENT,
	archived_at INTEGER NOT NULL,
	removed_generation INTEGER NOT NULL,
	active_generation INTEGER NOT NULL,
	id INTEGER NOT NULL,
	provider_id INTEGER NOT NULL,
	remote_id TEXT NOT NULL,
	type TEXT NOT NULL,
	name TEXT NOT NULL,
	sort_order INTEGER NOT NULL DEFAULT 0,
	hidden INTEGER NOT NULL DEFAULT 0,
	locked INTEGER NOT NULL DEFAULT 0,
	generation INTEGER NOT NULL DEFAULT 0,
	updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS archive_deliveries(
	delivery_key TEXT PRIMARY KEY,
	delivered_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS archived_media_id_generation ON archived_media(id, removed_generation);
CREATE INDEX IF NOT EXISTS archived_media_archived_at ON archived_media(archived_at);
CREATE INDEX IF NOT EXISTS archived_categories_remote_generation ON archived_categories(provider_id, type, remote_id, removed_generation);
`

const workflowQueueSchemaSQL = `
CREATE TABLE IF NOT EXISTS workflow_jobs(
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	job_type TEXT NOT NULL,
	source TEXT NOT NULL DEFAULT 'local',
	dedup_key TEXT NOT NULL,
	input_json TEXT NOT NULL,
	input_hash TEXT NOT NULL,
	algorithm_version TEXT NOT NULL,
	state TEXT NOT NULL CHECK(state IN ('PENDING', 'LEASED', 'RETRY_WAIT', 'SUCCEEDED', 'DEAD')),
	lease_owner TEXT NOT NULL DEFAULT '',
	lease_token TEXT NOT NULL DEFAULT '',
	lease_generation INTEGER NOT NULL DEFAULT 0 CHECK(lease_generation >= 0),
	lease_expires_at INTEGER,
	run_after INTEGER NOT NULL,
	attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),
	max_attempts INTEGER NOT NULL DEFAULT 8 CHECK(max_attempts > 0),
	last_error_category TEXT NOT NULL DEFAULT '',
	last_error TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	completed_at INTEGER,
	UNIQUE(job_type, dedup_key, input_hash, algorithm_version)
);
CREATE INDEX IF NOT EXISTS workflow_jobs_state_run_after
	ON workflow_jobs(state, run_after, id);
CREATE INDEX IF NOT EXISTS workflow_jobs_claim_ready
	ON workflow_jobs(run_after, id)
	WHERE state IN ('PENDING', 'RETRY_WAIT');
CREATE INDEX IF NOT EXISTS workflow_jobs_source_claim
	ON workflow_jobs(run_after, id, source)
	WHERE state IN ('PENDING', 'RETRY_WAIT');
`

const interactionSchemaSQL = `
CREATE TABLE IF NOT EXISTS profiles(
	id TEXT PRIMARY KEY CHECK(length(id) BETWEEN 1 AND 64),
	name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 128),
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
);
INSERT OR IGNORE INTO profiles(id, name, created_at, updated_at)
	VALUES(
		'default',
		'Default',
		CAST(unixepoch('subsec') * 1000 AS INTEGER),
		CAST(unixepoch('subsec') * 1000 AS INTEGER)
	);

CREATE TABLE IF NOT EXISTS interaction_events(
	profile_id TEXT NOT NULL CHECK(length(profile_id) BETWEEN 1 AND 64),
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	installation_id TEXT NOT NULL CHECK(length(installation_id) BETWEEN 1 AND 128),
	session_id TEXT NOT NULL CHECK(length(session_id) BETWEEN 1 AND 128),
	canonical_work_id TEXT NOT NULL DEFAULT '' CHECK(length(canonical_work_id) <= 256),
	offer_id TEXT NOT NULL DEFAULT '' CHECK(length(offer_id) <= 256),
	media_id TEXT NOT NULL DEFAULT '' CHECK(length(media_id) <= 256),
	subject_type TEXT NOT NULL DEFAULT '' CHECK(subject_type IN ('', 'WORK', 'MEDIA', 'OFFER')),
	subject_id TEXT NOT NULL DEFAULT '' CHECK(length(subject_id) <= 256),
	item_id TEXT NOT NULL DEFAULT '' CHECK(length(item_id) <= 128),
	delivery_id TEXT NOT NULL DEFAULT '' CHECK(length(delivery_id) <= 128),
	snapshot_id TEXT NOT NULL DEFAULT '' CHECK(length(snapshot_id) <= 128),
	model_version TEXT NOT NULL DEFAULT '' CHECK(length(model_version) <= 128),
	section_id TEXT NOT NULL DEFAULT '' CHECK(length(section_id) <= 128),
	row_index INTEGER CHECK(row_index BETWEEN 0 AND 1000),
	rank INTEGER CHECK(rank BETWEEN 0 AND 1000),
	event_type TEXT NOT NULL CHECK(event_type IN (
		'recommendation_exposure', 'details_open', 'playback_start', 'qualified_play',
		'progress', 'completion', 'playback_failure', 'favorite', 'more_like_this',
		'not_interested', 'undo_feedback', 'remove_continue_watching', 'already_watched',
		'loved_it', 'liked_it', 'not_my_thing', 'clear_rating'
	)),
	event_at INTEGER NOT NULL,
	client_event_at INTEGER NOT NULL,
	received_at INTEGER NOT NULL,
	payload_hash TEXT NOT NULL CHECK(
		length(payload_hash)=64 AND payload_hash NOT GLOB '*[^0-9a-f]*'
	),
	position_ms INTEGER CHECK(position_ms BETWEEN 0 AND 2592000000),
	duration_ms INTEGER CHECK(duration_ms BETWEEN 0 AND 2592000000),
	engaged_ms INTEGER CHECK(engaged_ms BETWEEN 0 AND 604800000),
	failure_category TEXT NOT NULL DEFAULT '' CHECK(length(failure_category) <= 64),
	failure_code TEXT NOT NULL DEFAULT '' CHECK(length(failure_code) <= 64),
	failure_http_status INTEGER CHECK(failure_http_status BETWEEN 100 AND 599),
	undo_event_id TEXT NOT NULL DEFAULT '' CHECK(length(undo_event_id) <= 128),
	PRIMARY KEY(profile_id, event_id),
	FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE,
	CHECK((subject_type='' AND subject_id='') OR (subject_type<>'' AND subject_id<>'')),
	CHECK(
		(event_type='recommendation_exposure' AND delivery_id<>'' AND item_id<>'') OR
		event_type<>'recommendation_exposure'
	),
	CHECK(
		(event_type='playback_failure' AND failure_category<>'' AND (media_id<>'' OR offer_id<>'')) OR
		(event_type<>'playback_failure' AND failure_category='' AND failure_code='' AND failure_http_status IS NULL)
	),
	CHECK(
		(event_type='undo_feedback' AND undo_event_id<>'') OR
		(event_type<>'undo_feedback' AND undo_event_id='')
	)
);

CREATE TABLE IF NOT EXISTS recommendation_exposures(
	profile_id TEXT NOT NULL,
	session_id TEXT NOT NULL,
	delivery_id TEXT NOT NULL,
	item_id TEXT NOT NULL,
	event_id TEXT NOT NULL,
	exposed_at INTEGER NOT NULL,
	PRIMARY KEY(profile_id, session_id, delivery_id, item_id),
	UNIQUE(profile_id, event_id),
	FOREIGN KEY(profile_id, event_id)
		REFERENCES interaction_events(profile_id, event_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS recommendation_feedback(
	profile_id TEXT NOT NULL,
	subject_type TEXT NOT NULL CHECK(subject_type IN ('WORK', 'MEDIA', 'OFFER')),
	subject_id TEXT NOT NULL CHECK(length(subject_id) BETWEEN 1 AND 256),
	feedback_type TEXT NOT NULL CHECK(feedback_type IN (
		'NOT_INTERESTED', 'MORE_LIKE_THIS', 'FAVORITE', 'ALREADY_WATCHED'
	)),
	active INTEGER NOT NULL CHECK(active IN (0, 1)),
	canonical_work_id TEXT NOT NULL DEFAULT '',
	offer_id TEXT NOT NULL DEFAULT '',
	media_id TEXT NOT NULL DEFAULT '',
	event_at INTEGER NOT NULL,
	source_event_id TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	revision INTEGER NOT NULL CHECK(revision > 0),
	PRIMARY KEY(profile_id, subject_type, subject_id, feedback_type),
	FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE,
	FOREIGN KEY(profile_id, source_event_id)
		REFERENCES interaction_events(profile_id, event_id)
);

CREATE INDEX IF NOT EXISTS interaction_events_profile_type_time
	ON interaction_events(profile_id, event_type, event_at DESC, event_id DESC);
CREATE INDEX IF NOT EXISTS interaction_events_profile_subject_time
	ON interaction_events(profile_id, subject_type, subject_id, event_at DESC, event_id DESC);
CREATE INDEX IF NOT EXISTS recommendation_feedback_profile_active
	ON recommendation_feedback(
		profile_id, active, feedback_type, subject_type, subject_id, media_id, offer_id
	);
`

const recommendationSnapshotSchemaSQL = `
CREATE TABLE IF NOT EXISTS content_works(
	work_id TEXT PRIMARY KEY CHECK(length(work_id) BETWEEN 1 AND 128),
	media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'SERIES')),
	display_title TEXT NOT NULL CHECK(length(display_title) BETWEEN 1 AND 512),
	normalized_title TEXT NOT NULL CHECK(length(normalized_title) BETWEEN 1 AND 512),
	identity_year INTEGER NOT NULL DEFAULT 0 CHECK(identity_year BETWEEN 0 AND 2200),
	runtime_ms INTEGER NOT NULL DEFAULT 0 CHECK(runtime_ms >= 0),
	language TEXT NOT NULL DEFAULT '' CHECK(length(language) <= 64),
	country TEXT NOT NULL DEFAULT '' CHECK(length(country) <= 128),
	genres_json TEXT NOT NULL DEFAULT '[]',
	tags_json TEXT NOT NULL DEFAULT '[]',
	cast_json TEXT NOT NULL DEFAULT '[]',
	directors_json TEXT NOT NULL DEFAULT '[]',
	creators_json TEXT NOT NULL DEFAULT '[]',
	franchise TEXT NOT NULL DEFAULT '' CHECK(length(franchise) <= 256),
	collection_name TEXT NOT NULL DEFAULT '' CHECK(length(collection_name) <= 256),
	rating REAL NOT NULL DEFAULT 0 CHECK(rating BETWEEN 0 AND 10),
	popularity REAL NOT NULL DEFAULT 0 CHECK(popularity BETWEEN 0 AND 1),
	added_at INTEGER,
	editorial INTEGER NOT NULL DEFAULT 0 CHECK(editorial IN (0, 1)),
	match_algorithm_version TEXT NOT NULL CHECK(length(match_algorithm_version) BETWEEN 1 AND 128),
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS content_works_exact_identity
	ON content_works(media_type, normalized_title, identity_year)
	WHERE identity_year > 0;
CREATE INDEX IF NOT EXISTS content_works_candidates
	ON content_works(popularity DESC, rating DESC, added_at DESC, work_id);

CREATE TABLE IF NOT EXISTS content_work_aliases(
	work_id TEXT NOT NULL,
	alias TEXT NOT NULL CHECK(length(alias) BETWEEN 1 AND 512),
	normalized_alias TEXT NOT NULL CHECK(length(normalized_alias) BETWEEN 1 AND 512),
	PRIMARY KEY(work_id, normalized_alias),
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS content_work_alias_lookup
	ON content_work_aliases(normalized_alias, work_id);

CREATE TABLE IF NOT EXISTS content_work_external_identities(
	work_id TEXT NOT NULL,
	source TEXT NOT NULL CHECK(length(source) BETWEEN 1 AND 64),
	external_id TEXT NOT NULL CHECK(length(external_id) BETWEEN 1 AND 256),
	PRIMARY KEY(work_id, source, external_id),
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS content_work_external_lookup
	ON content_work_external_identities(source, external_id, work_id);

CREATE TABLE IF NOT EXISTS catalog_offerings(
	offer_id TEXT PRIMARY KEY CHECK(length(offer_id) BETWEEN 1 AND 128),
	work_id TEXT NOT NULL,
	provider_id INTEGER NOT NULL,
	media_id TEXT NOT NULL,
	match_method TEXT NOT NULL CHECK(length(match_method) BETWEEN 1 AND 64),
	match_confidence REAL NOT NULL CHECK(match_confidence BETWEEN 0 AND 1),
	match_algorithm_version TEXT NOT NULL CHECK(length(match_algorithm_version) BETWEEN 1 AND 128),
	last_playback_success_at INTEGER,
	last_playback_failure_at INTEGER,
	consecutive_playback_failures INTEGER NOT NULL DEFAULT 0 CHECK(consecutive_playback_failures >= 0),
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	UNIQUE(provider_id, media_id),
	UNIQUE(media_id),
	UNIQUE(offer_id, work_id),
	UNIQUE(offer_id, work_id, media_id, provider_id),
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE RESTRICT,
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE,
	FOREIGN KEY(media_id) REFERENCES media(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS catalog_offerings_work
	ON catalog_offerings(work_id, provider_id, media_id);

CREATE TABLE IF NOT EXISTS recommendation_snapshots(
	snapshot_id TEXT PRIMARY KEY CHECK(length(snapshot_id) BETWEEN 1 AND 128),
	profile_id TEXT NOT NULL,
	status TEXT NOT NULL CHECK(status IN ('BUILDING', 'COMPLETE', 'FAILED')),
	revision INTEGER NOT NULL CHECK(revision > 0),
	model_version TEXT NOT NULL CHECK(length(model_version) BETWEEN 1 AND 128),
	build_key_hash TEXT NOT NULL CHECK(length(build_key_hash) = 64),
	generated_at INTEGER NOT NULL,
	expires_at INTEGER NOT NULL CHECK(expires_at > generated_at),
	completed_at INTEGER,
	failed_at INTEGER,
	failure_category TEXT NOT NULL DEFAULT '' CHECK(length(failure_category) <= 64),
	created_at INTEGER NOT NULL,
	UNIQUE(profile_id, snapshot_id),
	UNIQUE(profile_id, revision),
	FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS recommendation_snapshots_profile_complete
	ON recommendation_snapshots(profile_id, status, completed_at DESC, snapshot_id DESC);

CREATE TABLE IF NOT EXISTS recommendation_snapshot_rows(
	snapshot_id TEXT NOT NULL,
	row_index INTEGER NOT NULL CHECK(row_index BETWEEN 0 AND 7),
	row_id TEXT NOT NULL CHECK(length(row_id) BETWEEN 1 AND 128),
	row_kind TEXT NOT NULL CHECK(row_kind IN (
		'BECAUSE_YOU_WATCHED', 'YOUR_GENRES', 'NEW_FOR_YOU', 'HIDDEN_GEMS',
		'EXPLORE', 'DIVERSE_POPULAR'
	)),
	title TEXT NOT NULL CHECK(length(title) BETWEEN 1 AND 256),
	PRIMARY KEY(snapshot_id, row_index),
	UNIQUE(snapshot_id, row_id),
	FOREIGN KEY(snapshot_id) REFERENCES recommendation_snapshots(snapshot_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS recommendation_snapshot_items(
	snapshot_id TEXT NOT NULL,
	row_index INTEGER NOT NULL CHECK(row_index BETWEEN 0 AND 7),
	rank INTEGER NOT NULL CHECK(rank BETWEEN 0 AND 29),
	item_id TEXT NOT NULL CHECK(length(item_id) BETWEEN 1 AND 128),
	delivery_id TEXT NOT NULL CHECK(length(delivery_id) BETWEEN 1 AND 128),
	work_id TEXT NOT NULL,
	offer_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	provider_id INTEGER NOT NULL,
	score REAL NOT NULL,
	reason_code TEXT NOT NULL CHECK(reason_code IN (
		'BECAUSE_YOU_WATCHED', 'BECAUSE_GENRE', 'SHARED_CAST', 'TOP_IN_GENRE',
		'NEW_FOR_YOU', 'HIDDEN_GEM', 'EXPLORE', 'DIVERSE_POPULAR'
	)),
	reason_params_json TEXT NOT NULL DEFAULT '{}',
	allowed_actions_json TEXT NOT NULL DEFAULT '[]',
	PRIMARY KEY(snapshot_id, row_index, rank),
	UNIQUE(snapshot_id, item_id),
	UNIQUE(snapshot_id, work_id),
	FOREIGN KEY(snapshot_id, row_index)
		REFERENCES recommendation_snapshot_rows(snapshot_id, row_index) ON DELETE CASCADE,
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE RESTRICT,
	FOREIGN KEY(offer_id, work_id, media_id, provider_id)
		REFERENCES catalog_offerings(offer_id, work_id, media_id, provider_id) ON DELETE RESTRICT
);
CREATE INDEX IF NOT EXISTS recommendation_snapshot_items_serving
	ON recommendation_snapshot_items(snapshot_id, row_index, rank);

CREATE TABLE IF NOT EXISTS recommendation_active_snapshots(
	profile_id TEXT PRIMARY KEY,
	snapshot_id TEXT NOT NULL UNIQUE,
	updated_at INTEGER NOT NULL,
	FOREIGN KEY(profile_id, snapshot_id)
		REFERENCES recommendation_snapshots(profile_id, snapshot_id) ON DELETE CASCADE
);
`

// metadataPersistenceSchemaSQL is kept beside its store operations so the
// migration ledger and focused persistence tests install the exact same schema.
const metadataPersistenceSchemaSQL = `
CREATE TABLE IF NOT EXISTS metadata_facts(
	work_id TEXT NOT NULL CHECK(length(work_id) BETWEEN 1 AND 128),
	field TEXT NOT NULL CHECK(field IN (
		'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
		'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
		'rating', 'backdrop_url'
	)),
	value_json TEXT NOT NULL CHECK(json_valid(value_json)),
	value_hash TEXT NOT NULL CHECK(
		length(value_hash)=64 AND value_hash NOT GLOB '*[^0-9a-f]*'
	),
	source TEXT NOT NULL CHECK(length(source) BETWEEN 1 AND 64),
	source_record_id TEXT NOT NULL CHECK(length(source_record_id) BETWEEN 1 AND 256),
	source_version TEXT NOT NULL CHECK(length(source_version) <= 128),
	confidence REAL NOT NULL CHECK(confidence BETWEEN 0 AND 1),
	observed_at INTEGER NOT NULL,
	expires_at INTEGER CHECK(expires_at IS NULL OR expires_at > observed_at),
	attribution TEXT NOT NULL DEFAULT '' CHECK(length(attribution) <= 512),
	received_at INTEGER NOT NULL,
	PRIMARY KEY(work_id, field, source, source_record_id),
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS metadata_facts_work_resolution
	ON metadata_facts(work_id, field, confidence DESC, observed_at DESC, source, source_record_id);
CREATE INDEX IF NOT EXISTS metadata_facts_source_expiry
	ON metadata_facts(source, expires_at, work_id, field);

CREATE TABLE IF NOT EXISTS metadata_overrides(
	work_id TEXT NOT NULL CHECK(length(work_id) BETWEEN 1 AND 128),
	field TEXT NOT NULL CHECK(field IN (
		'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
		'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
		'rating', 'backdrop_url'
	)),
	value_json TEXT NOT NULL CHECK(json_valid(value_json)),
	value_hash TEXT NOT NULL CHECK(
		length(value_hash)=64 AND value_hash NOT GLOB '*[^0-9a-f]*'
	),
	updated_at INTEGER NOT NULL,
	updated_by TEXT NOT NULL CHECK(length(updated_by) BETWEEN 1 AND 128),
	revision INTEGER NOT NULL CHECK(revision > 0),
	PRIMARY KEY(work_id, field),
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS metadata_source_request_windows(
	source TEXT NOT NULL CHECK(length(source) BETWEEN 1 AND 64),
	window_kind TEXT NOT NULL CHECK(window_kind IN ('MINUTE', 'DAY')),
	window_start INTEGER NOT NULL,
	request_count INTEGER NOT NULL CHECK(request_count >= 0),
	updated_at INTEGER NOT NULL,
	PRIMARY KEY(source, window_kind, window_start)
);
CREATE INDEX IF NOT EXISTS metadata_source_request_windows_cleanup
	ON metadata_source_request_windows(window_kind, window_start, source);

CREATE TABLE IF NOT EXISTS metadata_source_stats(
	source TEXT PRIMARY KEY CHECK(length(source) BETWEEN 1 AND 64),
	requests_reserved INTEGER NOT NULL DEFAULT 0 CHECK(requests_reserved >= 0),
	requests_succeeded INTEGER NOT NULL DEFAULT 0 CHECK(requests_succeeded >= 0),
	requests_failed INTEGER NOT NULL DEFAULT 0 CHECK(requests_failed >= 0),
	budget_denials INTEGER NOT NULL DEFAULT 0 CHECK(budget_denials >= 0),
	upstream_rate_limits INTEGER NOT NULL DEFAULT 0 CHECK(upstream_rate_limits >= 0),
	last_request_at INTEGER,
	last_success_at INTEGER,
	last_failure_at INTEGER,
	last_failure_category TEXT NOT NULL DEFAULT '' CHECK(length(last_failure_category) <= 64),
	updated_at INTEGER NOT NULL
);
`

const metadataPersistenceDownSQL = `
DROP INDEX IF EXISTS metadata_source_request_windows_cleanup;
DROP TABLE IF EXISTS metadata_source_stats;
DROP TABLE IF EXISTS metadata_source_request_windows;
DROP TABLE IF EXISTS metadata_overrides;
DROP INDEX IF EXISTS metadata_facts_source_expiry;
DROP INDEX IF EXISTS metadata_facts_work_resolution;
DROP TABLE IF EXISTS metadata_facts;
`

// Materialized snapshot items are historical delivery records. They retain the
// work and offer identifiers needed for attribution, but serving reconciles
// them against the current catalog. Keeping live-catalog foreign keys here
// would prevent a catalog publication from deleting an offer that disappeared
// upstream while an older snapshot still referenced it.
const recommendationSnapshotItemsCatalogRotationUpSQL = `
DROP INDEX IF EXISTS recommendation_snapshot_items_serving;
CREATE TABLE recommendation_snapshot_items_v6(
	snapshot_id TEXT NOT NULL,
	row_index INTEGER NOT NULL CHECK(row_index BETWEEN 0 AND 7),
	rank INTEGER NOT NULL CHECK(rank BETWEEN 0 AND 29),
	item_id TEXT NOT NULL CHECK(length(item_id) BETWEEN 1 AND 128),
	delivery_id TEXT NOT NULL CHECK(length(delivery_id) BETWEEN 1 AND 128),
	work_id TEXT NOT NULL,
	offer_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	provider_id INTEGER NOT NULL,
	score REAL NOT NULL,
	reason_code TEXT NOT NULL CHECK(reason_code IN (
		'BECAUSE_YOU_WATCHED', 'BECAUSE_GENRE', 'SHARED_CAST', 'TOP_IN_GENRE',
		'NEW_FOR_YOU', 'HIDDEN_GEM', 'EXPLORE', 'DIVERSE_POPULAR'
	)),
	reason_params_json TEXT NOT NULL DEFAULT '{}',
	allowed_actions_json TEXT NOT NULL DEFAULT '[]',
	PRIMARY KEY(snapshot_id, row_index, rank),
	UNIQUE(snapshot_id, item_id),
	UNIQUE(snapshot_id, work_id),
	FOREIGN KEY(snapshot_id, row_index)
		REFERENCES recommendation_snapshot_rows(snapshot_id, row_index) ON DELETE CASCADE
);
INSERT INTO recommendation_snapshot_items_v6(
	snapshot_id, row_index, rank, item_id, delivery_id, work_id, offer_id,
	media_id, provider_id, score, reason_code, reason_params_json, allowed_actions_json
)
SELECT snapshot_id, row_index, rank, item_id, delivery_id, work_id, offer_id,
	media_id, provider_id, score, reason_code, reason_params_json, allowed_actions_json
FROM recommendation_snapshot_items;
DROP TABLE recommendation_snapshot_items;
ALTER TABLE recommendation_snapshot_items_v6 RENAME TO recommendation_snapshot_items;
CREATE INDEX recommendation_snapshot_items_serving
	ON recommendation_snapshot_items(snapshot_id, row_index, rank);
`

// The down migration is intentionally strict: it succeeds only while every
// historical item still has a matching live work and offer. If catalog rotation
// has already removed either parent, the migration transaction fails without
// changing the v6 table or its ledger entry. Older binaries remain schema-
// compatible with the v6 layout, so operational rollback does not require it.
const recommendationSnapshotItemsCatalogRotationDownSQL = `
DROP INDEX IF EXISTS recommendation_snapshot_items_serving;
CREATE TABLE recommendation_snapshot_items_v5(
	snapshot_id TEXT NOT NULL,
	row_index INTEGER NOT NULL CHECK(row_index BETWEEN 0 AND 7),
	rank INTEGER NOT NULL CHECK(rank BETWEEN 0 AND 29),
	item_id TEXT NOT NULL CHECK(length(item_id) BETWEEN 1 AND 128),
	delivery_id TEXT NOT NULL CHECK(length(delivery_id) BETWEEN 1 AND 128),
	work_id TEXT NOT NULL,
	offer_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	provider_id INTEGER NOT NULL,
	score REAL NOT NULL,
	reason_code TEXT NOT NULL CHECK(reason_code IN (
		'BECAUSE_YOU_WATCHED', 'BECAUSE_GENRE', 'SHARED_CAST', 'TOP_IN_GENRE',
		'NEW_FOR_YOU', 'HIDDEN_GEM', 'EXPLORE', 'DIVERSE_POPULAR'
	)),
	reason_params_json TEXT NOT NULL DEFAULT '{}',
	allowed_actions_json TEXT NOT NULL DEFAULT '[]',
	PRIMARY KEY(snapshot_id, row_index, rank),
	UNIQUE(snapshot_id, item_id),
	UNIQUE(snapshot_id, work_id),
	FOREIGN KEY(snapshot_id, row_index)
		REFERENCES recommendation_snapshot_rows(snapshot_id, row_index) ON DELETE CASCADE,
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE RESTRICT,
	FOREIGN KEY(offer_id, work_id, media_id, provider_id)
		REFERENCES catalog_offerings(offer_id, work_id, media_id, provider_id) ON DELETE RESTRICT
);
INSERT INTO recommendation_snapshot_items_v5(
	snapshot_id, row_index, rank, item_id, delivery_id, work_id, offer_id,
	media_id, provider_id, score, reason_code, reason_params_json, allowed_actions_json
)
SELECT snapshot_id, row_index, rank, item_id, delivery_id, work_id, offer_id,
	media_id, provider_id, score, reason_code, reason_params_json, allowed_actions_json
FROM recommendation_snapshot_items;
DROP TABLE recommendation_snapshot_items;
ALTER TABLE recommendation_snapshot_items_v5 RENAME TO recommendation_snapshot_items;
CREATE INDEX recommendation_snapshot_items_serving
	ON recommendation_snapshot_items(snapshot_id, row_index, rank);
`

const recommendationPipelineStateSchemaSQL = `
CREATE TABLE IF NOT EXISTS recommendation_catalog_index_state(
	provider_id INTEGER NOT NULL,
	media_id TEXT NOT NULL,
	state TEXT NOT NULL CHECK(state IN ('INDEXED', 'DIRTY', 'REVIEW_REQUIRED')),
	indexed_source_hash TEXT NOT NULL DEFAULT '',
	observed_source_hash TEXT NOT NULL DEFAULT '',
	indexed_identity_hash TEXT NOT NULL DEFAULT '' CHECK(length(indexed_identity_hash) IN (0, 64)),
	observed_identity_hash TEXT NOT NULL DEFAULT '' CHECK(length(observed_identity_hash) IN (0, 64)),
	indexed_input_hash TEXT NOT NULL DEFAULT '' CHECK(length(indexed_input_hash) IN (0, 64)),
	observed_input_hash TEXT NOT NULL DEFAULT '' CHECK(length(observed_input_hash) IN (0, 64)),
	index_algorithm_version TEXT NOT NULL CHECK(length(index_algorithm_version) BETWEEN 1 AND 128),
	canonical_match_algorithm_version TEXT NOT NULL CHECK(length(canonical_match_algorithm_version) BETWEEN 1 AND 128),
	work_id TEXT NOT NULL DEFAULT '' CHECK(length(work_id) <= 128),
	offer_id TEXT NOT NULL DEFAULT '' CHECK(length(offer_id) <= 128),
	indexed_generation INTEGER NOT NULL CHECK(indexed_generation > 0),
	review_reason TEXT NOT NULL DEFAULT '' CHECK(length(review_reason) <= 64),
	indexed_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY(provider_id, media_id),
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE,
	FOREIGN KEY(media_id) REFERENCES media(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS recommendation_catalog_index_review
	ON recommendation_catalog_index_state(state, updated_at, provider_id, media_id)
	WHERE state='REVIEW_REQUIRED';
CREATE INDEX IF NOT EXISTS recommendation_catalog_index_pending
	ON recommendation_catalog_index_state(provider_id, media_id)
	WHERE state='DIRTY';

CREATE TRIGGER IF NOT EXISTS recommendation_media_insert_dirty
AFTER INSERT ON media
WHEN NEW.type IN ('MOVIE', 'SERIES')
BEGIN
	INSERT INTO recommendation_catalog_index_state(
		provider_id, media_id, state, observed_source_hash,
		index_algorithm_version, canonical_match_algorithm_version,
		indexed_generation, indexed_at, updated_at
	) VALUES(
		NEW.provider_id, NEW.id, 'DIRTY', NEW.source_hash,
		'recommendation-index-v1', 'canonical-match-v1', NEW.generation,
		CAST(unixepoch('subsec') * 1000 AS INTEGER),
		CAST(unixepoch('subsec') * 1000 AS INTEGER)
	)
	ON CONFLICT(provider_id, media_id) DO UPDATE SET
		state='DIRTY', observed_source_hash=excluded.observed_source_hash,
		indexed_generation=excluded.indexed_generation, updated_at=excluded.updated_at;
END;

CREATE TRIGGER IF NOT EXISTS recommendation_media_identity_or_features_dirty
AFTER UPDATE OF
	type, name, year, duration_ms, genre, cast_names, director, rating, added_at,
	metadata_json, source_hash
ON media
WHEN NEW.type IN ('MOVIE', 'SERIES') AND (
	OLD.type IS NOT NEW.type
	OR OLD.name IS NOT NEW.name
	OR OLD.year IS NOT NEW.year
	OR OLD.duration_ms IS NOT NEW.duration_ms
	OR OLD.genre IS NOT NEW.genre
	OR OLD.cast_names IS NOT NEW.cast_names
	OR OLD.director IS NOT NEW.director
	OR OLD.rating IS NOT NEW.rating
	OR OLD.added_at IS NOT NEW.added_at
	OR OLD.metadata_json IS NOT NEW.metadata_json
	OR OLD.source_hash IS NOT NEW.source_hash
)
BEGIN
	INSERT INTO recommendation_catalog_index_state(
		provider_id, media_id, state, observed_source_hash,
		index_algorithm_version, canonical_match_algorithm_version,
		indexed_generation, indexed_at, updated_at
	) VALUES(
		NEW.provider_id, NEW.id, 'DIRTY', NEW.source_hash,
		'recommendation-index-v1', 'canonical-match-v1', NEW.generation,
		CAST(unixepoch('subsec') * 1000 AS INTEGER),
		CAST(unixepoch('subsec') * 1000 AS INTEGER)
	)
	ON CONFLICT(provider_id, media_id) DO UPDATE SET
		state='DIRTY', observed_source_hash=excluded.observed_source_hash,
		indexed_generation=excluded.indexed_generation, updated_at=excluded.updated_at;
END;

CREATE TRIGGER IF NOT EXISTS recommendation_media_no_longer_indexable
AFTER UPDATE OF type ON media
WHEN NEW.type NOT IN ('MOVIE', 'SERIES')
BEGIN
	DELETE FROM recommendation_catalog_index_state
	WHERE provider_id=NEW.provider_id AND media_id=NEW.id;
END;

INSERT INTO recommendation_catalog_index_state(
	provider_id, media_id, state, indexed_source_hash, observed_source_hash,
	index_algorithm_version, canonical_match_algorithm_version,
	work_id, offer_id, indexed_generation, review_reason, indexed_at, updated_at
)
SELECT m.provider_id, m.id,
	CASE WHEN co.offer_id IS NULL THEN 'DIRTY' ELSE 'REVIEW_REQUIRED' END,
	CASE WHEN co.offer_id IS NULL THEN '' ELSE m.source_hash END,
	m.source_hash, 'recommendation-index-v1', 'canonical-match-v1',
	COALESCE(co.work_id, ''), COALESCE(co.offer_id, ''), m.generation,
	CASE WHEN co.offer_id IS NULL THEN '' ELSE 'BASELINE_IDENTITY_UNVERIFIED' END,
	CAST(unixepoch('subsec') * 1000 AS INTEGER),
	CAST(unixepoch('subsec') * 1000 AS INTEGER)
FROM media m
LEFT JOIN catalog_offerings co
	ON co.provider_id=m.provider_id AND co.media_id=m.id
WHERE m.type IN ('MOVIE', 'SERIES')
ON CONFLICT(provider_id, media_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS recommendation_pipeline_generations(
	provider_id INTEGER NOT NULL,
	generation INTEGER NOT NULL CHECK(generation > 0),
	index_algorithm_version TEXT NOT NULL CHECK(length(index_algorithm_version) BETWEEN 1 AND 128),
	status TEXT NOT NULL CHECK(status IN ('PENDING', 'INDEXING', 'COMPLETE', 'DEAD', 'SUPERSEDED')),
	after_media_id TEXT NOT NULL DEFAULT '' CHECK(length(after_media_id) <= 256),
	index_pass INTEGER NOT NULL DEFAULT 1 CHECK(index_pass > 0),
	current_job_id INTEGER,
	completion_job_id INTEGER,
	observed_at INTEGER NOT NULL,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	completed_at INTEGER,
	PRIMARY KEY(provider_id, generation, index_algorithm_version),
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE,
	FOREIGN KEY(current_job_id) REFERENCES workflow_jobs(id) ON DELETE SET NULL,
	FOREIGN KEY(completion_job_id) REFERENCES workflow_jobs(id) ON DELETE SET NULL
);
CREATE INDEX IF NOT EXISTS recommendation_pipeline_generations_current
	ON recommendation_pipeline_generations(provider_id, index_algorithm_version, generation DESC);

CREATE TRIGGER IF NOT EXISTS recommendation_pipeline_generations_retention
AFTER INSERT ON recommendation_pipeline_generations
BEGIN
	DELETE FROM recommendation_pipeline_generations
	WHERE provider_id=NEW.provider_id
		AND index_algorithm_version=NEW.index_algorithm_version
		AND status IN ('COMPLETE', 'SUPERSEDED')
		AND generation < NEW.generation-8;
END;

CREATE TABLE IF NOT EXISTS recommendation_profile_pipeline_state(
	profile_id TEXT PRIMARY KEY,
	dirty_revision INTEGER NOT NULL DEFAULT 0 CHECK(dirty_revision >= 0),
	dirty_at INTEGER NOT NULL DEFAULT 0 CHECK(dirty_at >= 0),
	requested_state_hash TEXT NOT NULL DEFAULT '' CHECK(length(requested_state_hash) IN (0, 64)),
	requested_dirty_revision INTEGER NOT NULL DEFAULT 0 CHECK(requested_dirty_revision >= 0),
	requested_refresh_epoch INTEGER NOT NULL DEFAULT 0 CHECK(requested_refresh_epoch >= 0),
	current_build_job_id INTEGER,
	published_dirty_revision INTEGER NOT NULL DEFAULT 0 CHECK(published_dirty_revision >= 0),
	published_refresh_epoch INTEGER NOT NULL DEFAULT 0 CHECK(published_refresh_epoch >= 0),
	published_snapshot_id TEXT NOT NULL DEFAULT '' CHECK(length(published_snapshot_id) <= 128),
	updated_at INTEGER NOT NULL,
	FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE,
	FOREIGN KEY(current_build_job_id) REFERENCES workflow_jobs(id) ON DELETE SET NULL
);

CREATE TABLE IF NOT EXISTS recommendation_profile_dirty_events(
	profile_id TEXT NOT NULL,
	idempotency_key TEXT NOT NULL CHECK(length(idempotency_key) BETWEEN 1 AND 256),
	changed_at INTEGER NOT NULL,
	PRIMARY KEY(profile_id, idempotency_key),
	FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE
);
INSERT OR IGNORE INTO recommendation_profile_pipeline_state(profile_id, updated_at)
	SELECT id, CAST(unixepoch('subsec') * 1000 AS INTEGER)
	FROM profiles;

CREATE INDEX IF NOT EXISTS media_recommendation_pipeline_keyset
	ON media(provider_id, generation, id)
	WHERE type IN ('MOVIE', 'SERIES');

DROP INDEX IF EXISTS content_works_candidates;
CREATE INDEX IF NOT EXISTS content_works_recommendation_candidates
	ON content_works(popularity DESC, rating DESC, added_at DESC, work_id ASC);

CREATE INDEX IF NOT EXISTS interaction_events_profile_behavior_time
	ON interaction_events(profile_id, event_at DESC, event_id DESC);
`

const recommendationPipelineStateDownSQL = `
DROP INDEX IF EXISTS interaction_events_profile_behavior_time;
DROP INDEX IF EXISTS content_works_recommendation_candidates;
CREATE INDEX IF NOT EXISTS content_works_candidates
	ON content_works(popularity DESC, rating DESC, added_at DESC, work_id);
DROP INDEX IF EXISTS media_recommendation_pipeline_keyset;
DROP TABLE IF EXISTS recommendation_profile_dirty_events;
DROP TABLE IF EXISTS recommendation_profile_pipeline_state;
DROP TRIGGER IF EXISTS recommendation_pipeline_generations_retention;
DROP INDEX IF EXISTS recommendation_pipeline_generations_current;
DROP TABLE IF EXISTS recommendation_pipeline_generations;
DROP TRIGGER IF EXISTS recommendation_media_no_longer_indexable;
DROP TRIGGER IF EXISTS recommendation_media_identity_or_features_dirty;
DROP TRIGGER IF EXISTS recommendation_media_insert_dirty;
DROP INDEX IF EXISTS recommendation_catalog_index_pending;
DROP INDEX IF EXISTS recommendation_catalog_index_review;
DROP TABLE IF EXISTS recommendation_catalog_index_state;
`

// interactionEffectsSchemaSQL is migration v8. Rebuilding the interaction
// table is necessary because SQLite cannot extend its event_type CHECK in
// place. The child tables are rebuilt in the same transaction so no history is
// dropped and their foreign keys follow the replacement table safely.
const interactionEffectsSchemaSQL = `
DROP INDEX IF EXISTS interaction_events_profile_behavior_time;
DROP INDEX IF EXISTS interaction_events_profile_subject_time;
DROP INDEX IF EXISTS interaction_events_profile_type_time;

CREATE TABLE interaction_events_v8(
	profile_id TEXT NOT NULL CHECK(length(profile_id) BETWEEN 1 AND 64),
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	installation_id TEXT NOT NULL CHECK(length(installation_id) BETWEEN 1 AND 128),
	session_id TEXT NOT NULL CHECK(length(session_id) BETWEEN 1 AND 128),
	canonical_work_id TEXT NOT NULL DEFAULT '' CHECK(length(canonical_work_id) <= 256),
	offer_id TEXT NOT NULL DEFAULT '' CHECK(length(offer_id) <= 256),
	media_id TEXT NOT NULL DEFAULT '' CHECK(length(media_id) <= 256),
	subject_type TEXT NOT NULL DEFAULT '' CHECK(subject_type IN ('', 'WORK', 'MEDIA', 'OFFER')),
	subject_id TEXT NOT NULL DEFAULT '' CHECK(length(subject_id) <= 256),
	item_id TEXT NOT NULL DEFAULT '' CHECK(length(item_id) <= 128),
	delivery_id TEXT NOT NULL DEFAULT '' CHECK(length(delivery_id) <= 128),
	snapshot_id TEXT NOT NULL DEFAULT '' CHECK(length(snapshot_id) <= 128),
	model_version TEXT NOT NULL DEFAULT '' CHECK(length(model_version) <= 128),
	section_id TEXT NOT NULL DEFAULT '' CHECK(length(section_id) <= 128),
	row_index INTEGER CHECK(row_index BETWEEN 0 AND 1000),
	rank INTEGER CHECK(rank BETWEEN 0 AND 1000),
	event_type TEXT NOT NULL CHECK(event_type IN (
		'recommendation_exposure', 'details_open', 'search_selection', 'playback_start',
		'qualified_play', 'progress', 'completion', 'playback_failure', 'favorite',
		'more_like_this', 'not_interested', 'undo_feedback',
		'remove_continue_watching', 'already_watched',
		'loved_it', 'liked_it', 'not_my_thing', 'clear_rating'
	)),
	event_at INTEGER NOT NULL,
	client_event_at INTEGER NOT NULL,
	received_at INTEGER NOT NULL,
	payload_hash TEXT NOT NULL CHECK(
		length(payload_hash)=64 AND payload_hash NOT GLOB '*[^0-9a-f]*'
	),
	position_ms INTEGER CHECK(position_ms BETWEEN 0 AND 2592000000),
	duration_ms INTEGER CHECK(duration_ms BETWEEN 0 AND 2592000000),
	engaged_ms INTEGER CHECK(engaged_ms BETWEEN 0 AND 604800000),
	failure_category TEXT NOT NULL DEFAULT '' CHECK(length(failure_category) <= 64),
	failure_code TEXT NOT NULL DEFAULT '' CHECK(length(failure_code) <= 64),
	failure_http_status INTEGER CHECK(failure_http_status BETWEEN 100 AND 599),
	undo_event_id TEXT NOT NULL DEFAULT '' CHECK(length(undo_event_id) <= 128),
	PRIMARY KEY(profile_id, event_id),
	FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE,
	CHECK((subject_type='' AND subject_id='') OR (subject_type<>'' AND subject_id<>'')),
	CHECK(
		(event_type='recommendation_exposure' AND delivery_id<>'' AND item_id<>'') OR
		event_type<>'recommendation_exposure'
	),
	CHECK(
		(event_type='playback_failure' AND failure_category<>'' AND (media_id<>'' OR offer_id<>'')) OR
		(event_type<>'playback_failure' AND failure_category='' AND failure_code='' AND failure_http_status IS NULL)
	),
	CHECK(
		(event_type='undo_feedback' AND undo_event_id<>'') OR
		(event_type<>'undo_feedback' AND undo_event_id='')
	)
);
INSERT INTO interaction_events_v8 SELECT * FROM interaction_events;

CREATE TABLE recommendation_exposures_v8(
	profile_id TEXT NOT NULL,
	session_id TEXT NOT NULL,
	delivery_id TEXT NOT NULL,
	item_id TEXT NOT NULL,
	event_id TEXT NOT NULL,
	exposed_at INTEGER NOT NULL,
	PRIMARY KEY(profile_id, session_id, delivery_id, item_id),
	UNIQUE(profile_id, event_id),
	FOREIGN KEY(profile_id, event_id)
		REFERENCES interaction_events_v8(profile_id, event_id) ON DELETE CASCADE
);
INSERT INTO recommendation_exposures_v8 SELECT * FROM recommendation_exposures;

CREATE TABLE recommendation_feedback_v8(
	profile_id TEXT NOT NULL,
	subject_type TEXT NOT NULL CHECK(subject_type IN ('WORK', 'MEDIA', 'OFFER')),
	subject_id TEXT NOT NULL CHECK(length(subject_id) BETWEEN 1 AND 256),
	feedback_type TEXT NOT NULL CHECK(feedback_type IN (
		'NOT_INTERESTED', 'MORE_LIKE_THIS', 'FAVORITE', 'ALREADY_WATCHED'
	)),
	active INTEGER NOT NULL CHECK(active IN (0, 1)),
	canonical_work_id TEXT NOT NULL DEFAULT '',
	offer_id TEXT NOT NULL DEFAULT '',
	media_id TEXT NOT NULL DEFAULT '',
	event_at INTEGER NOT NULL,
	source_event_id TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	revision INTEGER NOT NULL CHECK(revision > 0),
	PRIMARY KEY(profile_id, subject_type, subject_id, feedback_type),
	FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE,
	FOREIGN KEY(profile_id, source_event_id)
		REFERENCES interaction_events_v8(profile_id, event_id)
);
INSERT INTO recommendation_feedback_v8 SELECT * FROM recommendation_feedback;

DROP TABLE recommendation_feedback;
DROP TABLE recommendation_exposures;
DROP TABLE interaction_events;
ALTER TABLE interaction_events_v8 RENAME TO interaction_events;
ALTER TABLE recommendation_exposures_v8 RENAME TO recommendation_exposures;
ALTER TABLE recommendation_feedback_v8 RENAME TO recommendation_feedback;

CREATE INDEX interaction_events_profile_type_time
	ON interaction_events(profile_id, event_type, event_at DESC, event_id DESC);
CREATE INDEX interaction_events_profile_subject_time
	ON interaction_events(profile_id, subject_type, subject_id, event_at DESC, event_id DESC);
CREATE INDEX recommendation_feedback_profile_active
	ON recommendation_feedback(
		profile_id, active, feedback_type, subject_type, subject_id, media_id, offer_id
	);
CREATE INDEX interaction_events_profile_behavior_time
	ON interaction_events(profile_id, event_at DESC, event_id DESC);

CREATE TABLE interaction_effects(
	profile_id TEXT NOT NULL CHECK(length(profile_id) BETWEEN 1 AND 64),
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	taste_changed INTEGER NOT NULL CHECK(taste_changed IN (0, 1)),
	health_status TEXT NOT NULL DEFAULT '' CHECK(health_status IN ('', 'NONE', 'APPLIED', 'INVALID_OFFER')),
	health_changed INTEGER NOT NULL DEFAULT 0 CHECK(health_changed IN (0, 1)),
	dirty_applied_at INTEGER,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY(profile_id, event_id),
	FOREIGN KEY(profile_id, event_id)
		REFERENCES interaction_events(profile_id, event_id) ON DELETE CASCADE,
	CHECK(health_changed=0 OR health_status='APPLIED')
);
CREATE INDEX interaction_effects_unapplied
	ON interaction_effects(created_at, profile_id, event_id)
	WHERE health_status='' OR dirty_applied_at IS NULL;

-- This captures pre-v8 health exactly once. New interaction outcomes are then
-- folded over the immutable baseline in (event_at,event_id) order.
CREATE TABLE interaction_offer_health_baselines(
	offer_id TEXT PRIMARY KEY CHECK(length(offer_id) BETWEEN 1 AND 128),
	last_success_at INTEGER,
	last_failure_at INTEGER,
	consecutive_failures INTEGER NOT NULL CHECK(consecutive_failures >= 0),
	captured_at INTEGER NOT NULL
);
`

// Search-selection support is intentionally retained on code rollback: an
// older binary can still read those rows, while destructively deleting them to
// restore the former CHECK would lose accepted user history.
const interactionEffectsDownSQL = `
CREATE TEMP TABLE interaction_effects_rollback_guard(
	effect_count INTEGER NOT NULL CHECK(effect_count=0)
);
INSERT INTO interaction_effects_rollback_guard(effect_count)
	SELECT COUNT(*) FROM interaction_effects;
DROP TABLE IF EXISTS interaction_offer_health_baselines;
DROP INDEX IF EXISTS interaction_effects_unapplied;
DROP TABLE IF EXISTS interaction_effects;
DROP TABLE interaction_effects_rollback_guard;
`

const vodDetailCacheSchemaSQL = `
CREATE TABLE IF NOT EXISTS vod_detail_cache(
	media_id TEXT PRIMARY KEY,
	provider_id INTEGER NOT NULL,
	source_hash TEXT NOT NULL CHECK(length(source_hash)>0 AND length(source_hash)<=128),
	source_action TEXT NOT NULL CHECK(source_action='get_vod_info'),
	details_json TEXT NOT NULL CHECK(json_valid(details_json) AND length(details_json)<=65536),
	details_hash TEXT NOT NULL CHECK(
		length(details_hash)=64 AND details_hash NOT GLOB '*[^0-9a-f]*'
	),
	fetched_at INTEGER NOT NULL,
	expires_at INTEGER NOT NULL CHECK(expires_at>fetched_at),
	stale_until INTEGER NOT NULL CHECK(stale_until>=expires_at),
	FOREIGN KEY(media_id) REFERENCES media(id) ON DELETE CASCADE,
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS vod_detail_cache_stale_until
	ON vod_detail_cache(stale_until, media_id);
`

const vodDetailCacheDownSQL = `
DROP INDEX IF EXISTS vod_detail_cache_stale_until;
DROP TABLE IF EXISTS vod_detail_cache;
`
