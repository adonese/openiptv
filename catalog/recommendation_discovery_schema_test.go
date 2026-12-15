package main

// SQLite is used only by focused migration and store tests. Keep this additive
// migration equivalent to PostgreSQL v11 so the serving queries exercise the
// same immutable snapshot payload and metadata field allow-list.
const recommendationDiscoveryPaginationSQLiteUpSQL = `
DROP INDEX IF EXISTS metadata_facts_source_expiry;
DROP INDEX IF EXISTS metadata_facts_work_resolution;
CREATE TABLE metadata_facts_v19(
	work_id TEXT NOT NULL CHECK(length(work_id) BETWEEN 1 AND 128),
	field TEXT NOT NULL CHECK(field IN (
		'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
		'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
		'rating', 'popularity', 'backdrop_url'
	)),
	value_json TEXT NOT NULL CHECK(json_valid(value_json)),
	value_hash TEXT NOT NULL CHECK(length(value_hash)=64 AND value_hash NOT GLOB '*[^0-9a-f]*'),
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
INSERT INTO metadata_facts_v19
SELECT * FROM metadata_facts;
DROP TABLE metadata_facts;
ALTER TABLE metadata_facts_v19 RENAME TO metadata_facts;
CREATE INDEX metadata_facts_work_resolution
	ON metadata_facts(work_id, field, confidence DESC, observed_at DESC, source, source_record_id);
CREATE INDEX metadata_facts_source_expiry
	ON metadata_facts(source, expires_at, work_id, field);

CREATE TABLE metadata_overrides_v19(
	work_id TEXT NOT NULL CHECK(length(work_id) BETWEEN 1 AND 128),
	field TEXT NOT NULL CHECK(field IN (
		'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
		'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
		'rating', 'popularity', 'backdrop_url'
	)),
	value_json TEXT NOT NULL CHECK(json_valid(value_json)),
	value_hash TEXT NOT NULL CHECK(length(value_hash)=64 AND value_hash NOT GLOB '*[^0-9a-f]*'),
	updated_at INTEGER NOT NULL,
	updated_by TEXT NOT NULL CHECK(length(updated_by) BETWEEN 1 AND 128),
	revision INTEGER NOT NULL CHECK(revision > 0),
	PRIMARY KEY(work_id, field),
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE CASCADE
);
INSERT INTO metadata_overrides_v19
SELECT * FROM metadata_overrides;
DROP TABLE metadata_overrides;
ALTER TABLE metadata_overrides_v19 RENAME TO metadata_overrides;

DROP INDEX IF EXISTS recommendation_snapshot_items_serving;
CREATE TABLE recommendation_snapshot_items_v19(
	snapshot_id TEXT NOT NULL,
	row_index INTEGER NOT NULL CHECK(row_index BETWEEN 0 AND 7),
	rank INTEGER NOT NULL CHECK(rank BETWEEN 0 AND 99),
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
	media_type TEXT NOT NULL DEFAULT '' CHECK(media_type IN ('', 'MOVIE', 'SERIES')),
	genres_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(genres_json) AND json_type(genres_json)='array'),
	original_language TEXT NOT NULL DEFAULT '' CHECK(length(original_language) <= 64),
	origin_country TEXT NOT NULL DEFAULT '' CHECK(length(origin_country) <= 128),
	rating REAL NOT NULL DEFAULT 0 CHECK(rating BETWEEN 0 AND 10),
	popularity REAL NOT NULL DEFAULT 0 CHECK(popularity BETWEEN 0 AND 1),
	added_at INTEGER,
	attributions_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(attributions_json) AND json_type(attributions_json)='array'),
	PRIMARY KEY(snapshot_id, row_index, rank),
	UNIQUE(snapshot_id, item_id),
	UNIQUE(snapshot_id, work_id),
	FOREIGN KEY(snapshot_id, row_index)
		REFERENCES recommendation_snapshot_rows(snapshot_id, row_index) ON DELETE CASCADE
);
INSERT INTO recommendation_snapshot_items_v19(
	snapshot_id, row_index, rank, item_id, delivery_id, work_id, offer_id,
	media_id, provider_id, score, reason_code, reason_params_json, allowed_actions_json
)
SELECT snapshot_id, row_index, rank, item_id, delivery_id, work_id, offer_id,
	media_id, provider_id, score, reason_code, reason_params_json, allowed_actions_json
FROM recommendation_snapshot_items;
DROP TABLE recommendation_snapshot_items;
ALTER TABLE recommendation_snapshot_items_v19 RENAME TO recommendation_snapshot_items;
CREATE INDEX recommendation_snapshot_items_serving
	ON recommendation_snapshot_items(snapshot_id, row_index, rank);
`

const recommendationDiscoveryPaginationSQLiteDownSQL = `
CREATE TABLE recommendation_discovery_rollback_guard_v19(
	value INTEGER NOT NULL CHECK(value=0)
);
INSERT INTO recommendation_discovery_rollback_guard_v19(value)
SELECT COUNT(*) FROM (
	SELECT 1 FROM metadata_facts WHERE field='popularity'
	UNION ALL
	SELECT 1 FROM metadata_overrides WHERE field='popularity'
	UNION ALL
	SELECT 1 FROM recommendation_snapshot_items
	WHERE rank>29 OR media_type<>'' OR genres_json<>'[]'
		OR original_language<>'' OR origin_country<>'' OR rating<>0
		OR popularity<>0 OR added_at IS NOT NULL OR attributions_json<>'[]'
);
DROP TABLE recommendation_discovery_rollback_guard_v19;

DROP INDEX IF EXISTS recommendation_snapshot_items_serving;
CREATE TABLE recommendation_snapshot_items_v18(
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
INSERT INTO recommendation_snapshot_items_v18
SELECT snapshot_id, row_index, rank, item_id, delivery_id, work_id, offer_id,
	media_id, provider_id, score, reason_code, reason_params_json, allowed_actions_json
FROM recommendation_snapshot_items;
DROP TABLE recommendation_snapshot_items;
ALTER TABLE recommendation_snapshot_items_v18 RENAME TO recommendation_snapshot_items;
CREATE INDEX recommendation_snapshot_items_serving
	ON recommendation_snapshot_items(snapshot_id, row_index, rank);

CREATE TABLE metadata_overrides_v18(
	work_id TEXT NOT NULL CHECK(length(work_id) BETWEEN 1 AND 128),
	field TEXT NOT NULL CHECK(field IN (
		'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
		'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
		'rating', 'backdrop_url'
	)),
	value_json TEXT NOT NULL CHECK(json_valid(value_json)),
	value_hash TEXT NOT NULL CHECK(length(value_hash)=64 AND value_hash NOT GLOB '*[^0-9a-f]*'),
	updated_at INTEGER NOT NULL,
	updated_by TEXT NOT NULL CHECK(length(updated_by) BETWEEN 1 AND 128),
	revision INTEGER NOT NULL CHECK(revision > 0),
	PRIMARY KEY(work_id, field),
	FOREIGN KEY(work_id) REFERENCES content_works(work_id) ON DELETE CASCADE
);
INSERT INTO metadata_overrides_v18 SELECT * FROM metadata_overrides;
DROP TABLE metadata_overrides;
ALTER TABLE metadata_overrides_v18 RENAME TO metadata_overrides;

DROP INDEX IF EXISTS metadata_facts_source_expiry;
DROP INDEX IF EXISTS metadata_facts_work_resolution;
CREATE TABLE metadata_facts_v18(
	work_id TEXT NOT NULL CHECK(length(work_id) BETWEEN 1 AND 128),
	field TEXT NOT NULL CHECK(field IN (
		'title', 'aliases', 'genres', 'tags', 'plot', 'cast', 'director', 'creator',
		'year', 'runtime_ms', 'language', 'country', 'franchise', 'collection',
		'rating', 'backdrop_url'
	)),
	value_json TEXT NOT NULL CHECK(json_valid(value_json)),
	value_hash TEXT NOT NULL CHECK(length(value_hash)=64 AND value_hash NOT GLOB '*[^0-9a-f]*'),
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
INSERT INTO metadata_facts_v18 SELECT * FROM metadata_facts;
DROP TABLE metadata_facts;
ALTER TABLE metadata_facts_v18 RENAME TO metadata_facts;
CREATE INDEX metadata_facts_work_resolution
	ON metadata_facts(work_id, field, confidence DESC, observed_at DESC, source, source_record_id);
CREATE INDEX metadata_facts_source_expiry
	ON metadata_facts(source, expires_at, work_id, field);
`
