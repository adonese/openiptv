package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"sort"
	"strconv"
	"strings"

	"golang.org/x/text/unicode/norm"
)

// Identities deliberately have no catalog foreign key: a cached episode or
// provider offer may disappear before another version is discovered. Keeping
// the last nonsecret work identity lets its progress and removal tombstones
// follow a replacement without depending on an expired stream URL.
const contentIdentitySchemaSQL = `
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
`

const contentIdentityDownSQL = `
CREATE TABLE content_identity_down_guard(n BIGINT CHECK(n=0));
INSERT INTO content_identity_down_guard(n) SELECT COUNT(*) FROM content_progress_work_states;
DROP TABLE content_identity_down_guard;
DROP TABLE IF EXISTS staged_content_identities;
DROP TABLE IF EXISTS content_progress_work_states;
DROP TABLE IF EXISTS content_progress_origins;
DROP TABLE IF EXISTS content_identity_snapshots;
DROP TABLE IF EXISTS content_identity_epoch;
`

type contentIdentity struct {
	MediaID, MediaType, ParentSeriesID, TitleKey string
	ProviderID                                   int64
	Year                                         int
	IMDbID, TMDBID, TVDBID                       string
	Season, Episode                              int
}

func identityForMedia(media Media) contentIdentity {
	presentation := parseProviderIdentityTitle(media.Name)
	identity := contentIdentity{
		MediaID: media.ID, MediaType: media.Type, ProviderID: media.ProviderID,
		TitleKey: exactTitleKey(presentation.CanonicalTitle), Season: -1, Episode: -1,
	}
	if presentation.Year != nil {
		identity.Year = *presentation.Year
	} else if media.Year != nil && *media.Year > 0 {
		identity.Year = *media.Year
	} else if len(media.ReleaseDate) >= 4 {
		identity.Year, _ = strconv.Atoi(media.ReleaseDate[:4])
	}
	ids := externalIDsFromMetadata(media.Metadata)
	// Explicit API identities are useful for internally constructed Media rows;
	// provider metadata remains the durable authority for catalog writes.
	for namespace, value := range media.ExternalIDs {
		if ids == nil {
			ids = make(map[string]string)
		}
		if ids[namespace] == "" {
			ids[namespace] = value
		}
	}
	imdbID := normalizeVersionExternalID("imdb", ids["imdb"])
	if validIMDbID.MatchString(imdbID) && strings.TrimLeft(strings.TrimPrefix(imdbID, "tt"), "0") != "" {
		identity.IMDbID = imdbID
	}
	identity.TMDBID = positiveExternalID(normalizeVersionExternalID("tmdb", ids["tmdb"]))
	identity.TVDBID = positiveExternalID(normalizeVersionExternalID("tvdb", ids["tvdb"]))
	return identity
}

func normalizeVersionExternalID(namespace, value string) string {
	value = strings.ToLower(strings.TrimSpace(value))
	return strings.TrimSpace(strings.TrimPrefix(value, namespace+":"))
}

func exactTitleKey(title string) string {
	return strings.Join(strings.Fields(strings.ToLower(norm.NFKC.String(title))), " ")
}

func positiveExternalID(value string) string {
	parsed, err := strconv.ParseUint(strings.TrimSpace(value), 10, 64)
	if err != nil || parsed == 0 {
		return ""
	}
	return strconv.FormatUint(parsed, 10)
}

func (identity contentIdentity) asWork() contentIdentity {
	if identity.MediaType == MediaTypeEpisode {
		identity.MediaType = ContentSeries
		identity.MediaID = identity.ParentSeriesID
	}
	return identity
}

func comparableIdentityConflict(left, right contentIdentity) bool {
	return left.Year > 0 && right.Year > 0 && left.Year != right.Year ||
		left.IMDbID != "" && right.IMDbID != "" && left.IMDbID != right.IMDbID ||
		left.TMDBID != "" && right.TMDBID != "" && left.TMDBID != right.TMDBID ||
		left.TVDBID != "" && right.TVDBID != "" && left.TVDBID != right.TVDBID
}

func sharedExternalIdentity(left, right contentIdentity) bool {
	return left.IMDbID != "" && left.IMDbID == right.IMDbID ||
		left.TMDBID != "" && left.TMDBID == right.TMDBID ||
		left.TVDBID != "" && left.TVDBID == right.TVDBID
}

// Exact matching never uses genres, fuzzy title similarity, or recommendation
// work IDs. A missing year/ID cannot become a bridge between distinct remakes
// or conflicting identified works with the same title.
func sameExactWork(left, right contentIdentity, universe []contentIdentity) bool {
	left, right = left.asWork(), right.asWork()
	if left.MediaType != right.MediaType || comparableIdentityConflict(left, right) {
		return false
	}
	strongMatch := sharedExternalIdentity(left, right)
	if !strongMatch && (left.TitleKey == "" || left.TitleKey != right.TitleKey) {
		return false
	}
	years := make(map[int]struct{})
	ids := [3]map[string]struct{}{{}, {}, {}}
	for _, candidate := range universe {
		candidate = candidate.asWork()
		if candidate.MediaType != left.MediaType {
			continue
		}
		// A shared ID can resolve an unrelated title-only remake, but cannot
		// let a partially identified offer bridge conflicting IDs or years in
		// the shared-ID cohort, including offers with translated titles.
		if strongMatch {
			if !sharedExternalIdentity(left, candidate) && !sharedExternalIdentity(right, candidate) {
				continue
			}
		} else if candidate.TitleKey != left.TitleKey {
			continue
		}
		if candidate.Year > 0 {
			years[candidate.Year] = struct{}{}
		}
		if left.Year > 0 && candidate.Year > 0 && left.Year != candidate.Year ||
			right.Year > 0 && candidate.Year > 0 && right.Year != candidate.Year {
			continue
		}
		for index, value := range []string{candidate.IMDbID, candidate.TMDBID, candidate.TVDBID} {
			if value != "" {
				ids[index][value] = struct{}{}
			}
		}
	}
	if (left.Year == 0 || right.Year == 0) && len(years) > 1 {
		return false
	}
	leftIDs, rightIDs := []string{left.IMDbID, left.TMDBID, left.TVDBID}, []string{right.IMDbID, right.TMDBID, right.TVDBID}
	for index, values := range ids {
		if len(values) > 1 && (leftIDs[index] == "" || rightIDs[index] == "") {
			return false
		}
	}
	return true
}

const contentIdentityColumns = `media_id, provider_id, media_type, parent_series_id, title_key,
	release_year, imdb_id, tmdb_id, tvdb_id, season_number, episode_number`

func scanContentIdentity(row rowScanner) (contentIdentity, error) {
	var identity contentIdentity
	err := row.Scan(&identity.MediaID, &identity.ProviderID, &identity.MediaType, &identity.ParentSeriesID,
		&identity.TitleKey, &identity.Year, &identity.IMDbID, &identity.TMDBID, &identity.TVDBID, &identity.Season, &identity.Episode)
	return identity, err
}

func contentIdentityByID(ctx context.Context, queryer sqlQueryer, id string) (contentIdentity, error) {
	identity, err := readContentIdentity(ctx, queryer, id)
	if err == nil && !catalogProviderVisible(ctx, identity.ProviderID) {
		return contentIdentity{}, sql.ErrNoRows
	}
	return identity, err
}

func putContentIdentity(ctx context.Context, tx *sql.Tx, identity contentIdentity) error {
	return putContentIdentities(ctx, tx, []contentIdentity{identity})
}

// Keep startup backfill and catalog hydration to bounded multi-row writes. The
// production database may be remote; one round trip per existing offer would
// turn the migration into an unnecessarily long serving outage.
func putContentIdentities(ctx context.Context, tx *sql.Tx, identities []contentIdentity) error {
	_, err := putContentIdentitiesCountingChanges(ctx, tx, identities)
	return err
}

// putContentIdentitiesCountingChanges upserts identities and reports how many
// rows were inserted or actually changed. Unchanged rows are not rewritten, so
// callers can skip advancing the content identity epoch: every advance forces
// a full shared-progress reconciliation on the next progress read.
func putContentIdentitiesCountingChanges(ctx context.Context, tx *sql.Tx, identities []contentIdentity) (int64, error) {
	indexed := make(map[string]contentIdentity, len(identities))
	for _, identity := range identities {
		indexed[identity.MediaID] = identity
	}
	ids := make([]string, 0, len(indexed))
	for id := range indexed {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	const batchSize = 250
	var changed int64
	for start := 0; start < len(ids); start += batchSize {
		end := min(start+batchSize, len(ids))
		values := make([]string, 0, end-start)
		args := make([]any, 0, (end-start)*11)
		for _, id := range ids[start:end] {
			identity := indexed[id]
			values = append(values, "("+placeholders(11)+")")
			args = append(args, identity.MediaID, identity.ProviderID, identity.MediaType, identity.ParentSeriesID,
				identity.TitleKey, identity.Year, identity.IMDbID, identity.TMDBID, identity.TVDBID, identity.Season, identity.Episode)
		}
		result, err := tx.ExecContext(ctx, `
		INSERT INTO content_identity_snapshots(`+contentIdentityColumns+`)
		VALUES `+strings.Join(values, ",")+`
		ON CONFLICT(media_id) DO UPDATE SET
			provider_id=excluded.provider_id, media_type=excluded.media_type,
			parent_series_id=excluded.parent_series_id, title_key=excluded.title_key,
			release_year=excluded.release_year, imdb_id=excluded.imdb_id,
			tmdb_id=excluded.tmdb_id, tvdb_id=excluded.tvdb_id,
			season_number=excluded.season_number, episode_number=excluded.episode_number
		WHERE content_identity_snapshots.provider_id IS DISTINCT FROM excluded.provider_id
			OR content_identity_snapshots.media_type IS DISTINCT FROM excluded.media_type
			OR content_identity_snapshots.parent_series_id IS DISTINCT FROM excluded.parent_series_id
			OR content_identity_snapshots.title_key IS DISTINCT FROM excluded.title_key
			OR content_identity_snapshots.release_year IS DISTINCT FROM excluded.release_year
			OR content_identity_snapshots.imdb_id IS DISTINCT FROM excluded.imdb_id
			OR content_identity_snapshots.tmdb_id IS DISTINCT FROM excluded.tmdb_id
			OR content_identity_snapshots.tvdb_id IS DISTINCT FROM excluded.tvdb_id
			OR content_identity_snapshots.season_number IS DISTINCT FROM excluded.season_number
			OR content_identity_snapshots.episode_number IS DISTINCT FROM excluded.episode_number
	`, args...)
		if err != nil {
			return changed, err
		}
		affected, err := result.RowsAffected()
		if err != nil {
			return changed, err
		}
		changed += affected
	}
	return changed, nil
}

func putStagedContentIdentities(ctx context.Context, tx *sql.Tx, providerID, generation int64, indexed map[string]contentIdentity) error {
	ids := make([]string, 0, len(indexed))
	for id := range indexed {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	const batchSize = 250
	for start := 0; start < len(ids); start += batchSize {
		end := min(start+batchSize, len(ids))
		values := make([]string, 0, end-start)
		args := make([]any, 0, (end-start)*9)
		for _, id := range ids[start:end] {
			identity := indexed[id]
			values = append(values, "("+placeholders(9)+")")
			args = append(args, providerID, generation, identity.MediaID, identity.MediaType, identity.TitleKey,
				identity.Year, identity.IMDbID, identity.TMDBID, identity.TVDBID)
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO staged_content_identities(provider_id, generation, media_id, media_type, title_key, release_year, imdb_id, tmdb_id, tvdb_id)
			VALUES `+strings.Join(values, ",")+`
			ON CONFLICT(provider_id, generation, media_id) DO UPDATE SET
				media_type=excluded.media_type, title_key=excluded.title_key, release_year=excluded.release_year,
				imdb_id=excluded.imdb_id, tmdb_id=excluded.tmdb_id, tvdb_id=excluded.tvdb_id`, args...); err != nil {
			return err
		}
	}
	return nil
}

// Existing deployments are backfilled once per Store before reading identity
// groups; catalog publication and episode hydration maintain the index after
// that. Stream URLs and credentials are never copied into this table.
func (s *Store) ensureContentIdentities(ctx context.Context) error {
	s.contentIdentityMu.Lock()
	defer s.contentIdentityMu.Unlock()
	if s.contentIdentitiesReady {
		return nil
	}
	var initialized int
	if err := s.db.QueryRowContext(ctx, `SELECT initialized FROM content_identity_epoch WHERE id=1`).Scan(&initialized); err != nil {
		return err
	}
	if initialized != 0 {
		s.contentIdentitiesReady = true
		return nil
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// Serialize the one-time migration backfill, including SQLite's first
	// write, before reading identities which publication might replace.
	if _, err := tx.ExecContext(ctx, `UPDATE content_identity_epoch SET revision=revision WHERE id=1`); err != nil {
		return err
	}
	if err := tx.QueryRowContext(ctx, `SELECT initialized FROM content_identity_epoch WHERE id=1`).Scan(&initialized); err != nil {
		return err
	}
	if initialized != 0 {
		s.contentIdentitiesReady = true
		return tx.Commit()
	}
	rows, err := tx.QueryContext(ctx, `
		SELECT m.id, m.provider_id, m.type, m.name, m.year, m.release_date, m.metadata_json
		FROM media m WHERE m.type IN ('MOVIE', 'SERIES')
			AND NOT EXISTS(SELECT 1 FROM content_identity_snapshots i WHERE i.media_id=m.id)
		ORDER BY m.id
	`)
	if err != nil {
		return err
	}
	identities := make([]contentIdentity, 0)
	for rows.Next() {
		var media Media
		var year sql.NullInt64
		var metadata string
		if err := rows.Scan(&media.ID, &media.ProviderID, &media.Type, &media.Name, &year, &media.ReleaseDate, &metadata); err != nil {
			_ = rows.Close()
			return err
		}
		if year.Valid {
			value := int(year.Int64)
			media.Year = &value
		}
		media.Metadata = parseStringMap(metadata)
		identities = append(identities, identityForMedia(media))
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return err
	}
	if err := rows.Close(); err != nil {
		return err
	}
	if err := putContentIdentities(ctx, tx, identities); err != nil {
		return err
	}
	rows, err = tx.QueryContext(ctx, `
		SELECT e.id, e.provider_id, e.series_id, e.series_name, e.season_number, e.episode_number,
			i.title_key, i.release_year, i.imdb_id, i.tmdb_id, i.tvdb_id
		FROM episodes e LEFT JOIN content_identity_snapshots i ON i.media_id=e.series_id
		WHERE NOT EXISTS(SELECT 1 FROM content_identity_snapshots existing WHERE existing.media_id=e.id)
		ORDER BY e.id
	`)
	if err != nil {
		return err
	}
	identities = nil
	for rows.Next() {
		var identity contentIdentity
		var seriesName string
		var title, imdbID, tmdbID, tvdbID sql.NullString
		var year sql.NullInt64
		if err := rows.Scan(&identity.MediaID, &identity.ProviderID, &identity.ParentSeriesID, &seriesName,
			&identity.Season, &identity.Episode, &title, &year, &imdbID, &tmdbID, &tvdbID); err != nil {
			_ = rows.Close()
			return err
		}
		identity.MediaType = MediaTypeEpisode
		identity.TitleKey, identity.Year = title.String, int(year.Int64)
		identity.IMDbID, identity.TMDBID, identity.TVDBID = imdbID.String, tmdbID.String, tvdbID.String
		if !title.Valid {
			parsed := identityForMedia(Media{Name: seriesName, Type: ContentSeries})
			identity.TitleKey, identity.Year = parsed.TitleKey, parsed.Year
		}
		identities = append(identities, identity)
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return err
	}
	if err := rows.Close(); err != nil {
		return err
	}
	if err := putContentIdentities(ctx, tx, identities); err != nil {
		return err
	}
	if _, err := refreshEffectiveVODIdentities(ctx, tx, 0, ""); err != nil {
		return err
	}
	if err := backfillProgressOrigins(ctx, tx); err != nil {
		return err
	}
	if err := backfillProgressWorkStates(ctx, tx); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `UPDATE content_identity_epoch SET initialized=1, revision=revision+1 WHERE id=1`); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	s.contentIdentitiesReady = true
	s.progressReconciled = nil
	return nil
}

func (s *Store) markContentIdentityChange() {
	s.contentIdentityMu.Lock()
	s.progressReconciled = nil
	s.contentIdentityMu.Unlock()
}

func exactWorkCandidates(ctx context.Context, queryer sqlQueryer, anchor contentIdentity) ([]contentIdentity, error) {
	anchor = anchor.asWork()
	cache := progressIdentityReads(ctx)
	key := exactWorkCandidateCacheKey(anchor)
	if cache != nil {
		if candidates, found := cache.candidates[key]; found {
			return candidates, nil
		}
	}
	clauses := []string{"title_key=?"}
	args := []any{anchor.MediaType, anchor.TitleKey}
	for _, external := range []struct{ column, value string }{
		{"imdb_id", anchor.IMDbID}, {"tmdb_id", anchor.TMDBID}, {"tvdb_id", anchor.TVDBID},
	} {
		if external.value != "" {
			clauses = append(clauses, external.column+"=?")
			args = append(args, external.value)
		}
	}
	rows, err := queryer.QueryContext(ctx, `SELECT `+contentIdentityColumns+`
		FROM content_identity_snapshots WHERE media_type=? AND (`+strings.Join(clauses, " OR ")+`) ORDER BY media_id`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var candidates []contentIdentity
	for rows.Next() {
		candidate, err := scanContentIdentity(rows)
		if err != nil {
			return nil, err
		}
		if catalogProviderVisible(ctx, candidate.ProviderID) {
			candidates = append(candidates, candidate)
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	expanded := map[string][]contentIdentity{key: candidates}
	if err := expandExactWorkCandidateNamespaces(ctx, queryer, map[string]contentIdentity{key: anchor}, []string{key}, expanded); err != nil {
		return nil, err
	}
	candidates = expanded[key]
	if cache != nil {
		cache.candidates[key] = candidates
	}
	return candidates, nil
}

func withExactWorkReads(ctx context.Context) context.Context {
	var scope *AccountScope
	if account, found := ctx.Value(accountScopeContextKey{}).(AccountScope); found {
		scope = &account
	}
	subject, profile := progressScopeKeys(scope)
	if cache := progressIdentityReads(ctx); cache != nil && cache.subject == subject && cache.profile == profile {
		return ctx
	}
	return withProgressIdentityReads(ctx, scope)
}

func identityExternalIDs(identity contentIdentity) map[string]string {
	ids := make(map[string]string)
	for namespace, value := range map[string]string{"imdb": identity.IMDbID, "tmdb": identity.TMDBID, "tvdb": identity.TVDBID} {
		if value != "" {
			ids[namespace] = value
		}
	}
	return ids
}

// Root DTOs deliberately select no URLs, request headers, provider credentials,
// or arbitrary metadata. Historical identity witnesses do not make a retired
// or hidden root a current playable offer.
func preloadExactWorkRoots(ctx context.Context, queryer sqlQueryer, ids map[string]bool) error {
	cache := progressIdentityReads(ctx)
	missing := make(map[string]bool)
	for id := range ids {
		if _, found := cache.exactRoots[id]; !found {
			missing[id] = true
		}
	}
	ordered := sortedReadKeys(missing)
	const batchSize = 250
	for start := 0; start < len(ordered); start += batchSize {
		batch := ordered[start:min(start+batchSize, len(ordered))]
		args := make([]any, 0, len(batch))
		for _, id := range batch {
			args = append(args, id)
			cache.exactRoots[id] = nil
		}
		rows, err := queryer.QueryContext(ctx, `SELECT m.id, m.provider_id, m.type, m.remote_id, m.name, m.generation,
			CASE WHEN m.locked<>0 OR COALESCE(c.locked,0)<>0 THEN 1 ELSE 0 END,
			i.title_key, i.release_year, i.imdb_id, i.tmdb_id, i.tvdb_id
			FROM media m JOIN providers p ON p.id=m.provider_id
			JOIN content_identity_snapshots i ON i.media_id=m.id AND i.provider_id=m.provider_id AND i.media_type=m.type
			LEFT JOIN categories c ON c.provider_id=m.provider_id AND c.generation=p.generation
				AND c.type=m.type AND c.remote_id=m.category_remote_id
			WHERE m.generation=p.generation AND m.hidden=0 AND COALESCE(c.hidden,0)=0
				AND m.type IN ('MOVIE','SERIES') AND m.id IN (`+placeholders(len(batch))+`)`, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			var root ExactWorkRoot
			identity := contentIdentity{Season: -1, Episode: -1}
			var locked int
			if err := rows.Scan(&root.ID, &root.ProviderID, &root.MediaType, &root.RemoteID, &root.Name,
				&root.CurrentGeneration, &locked, &identity.TitleKey, &identity.Year,
				&identity.IMDbID, &identity.TMDBID, &identity.TVDBID); err != nil {
				_ = rows.Close()
				return err
			}
			if !catalogProviderVisible(ctx, root.ProviderID) {
				continue
			}
			identity.MediaID, identity.ProviderID, identity.MediaType = root.ID, root.ProviderID, root.MediaType
			root.Locked, root.CanonicalTitle, root.Year = locked != 0, identity.TitleKey, identity.Year
			root.ExternalIDs = identityExternalIDs(identity)
			cache.exactRoots[root.ID], cache.identities[root.ID] = &root, &identity
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return err
		}
		if err := rows.Close(); err != nil {
			return err
		}
	}
	return nil
}

func exactWorkContexts(ctx context.Context, queryer sqlQueryer, rootIDs map[string]bool) (map[string]*ExactWorkContext, error) {
	return loadExactWorkContexts(ctx, queryer, rootIDs, false)
}

// A missing value does not contradict a known one. Keep the first known value
// in each namespace so a partial row cannot mask a conflict between two peers.
func conflictingWorkFacts(candidates []contentIdentity) bool {
	var known contentIdentity
	for _, row := range candidates {
		if comparableIdentityConflict(known, row) {
			return true
		}
		if row.Year > 0 {
			known.Year = row.Year
		}
		if row.IMDbID != "" {
			known.IMDbID = row.IMDbID
		}
		if row.TMDBID != "" {
			known.TMDBID = row.TMDBID
		}
		if row.TVDBID != "" {
			known.TVDBID = row.TVDBID
		}
	}
	return false
}

func loadExactWorkContexts(ctx context.Context, queryer sqlQueryer, rootIDs map[string]bool, conflictsOnly bool) (map[string]*ExactWorkContext, error) {
	ctx = withExactWorkReads(ctx)
	cache := progressIdentityReads(ctx)
	if err := preloadExactWorkRoots(ctx, queryer, rootIDs); err != nil {
		return nil, err
	}
	anchors := make([]contentIdentity, 0, len(rootIDs))
	for _, id := range sortedReadKeys(rootIDs) {
		if _, found := cache.exactWorks[id]; !found && cache.exactRoots[id] != nil {
			anchors = append(anchors, *cache.identities[id])
		}
	}
	if err := preloadExactWorkCandidates(ctx, queryer, anchors); err != nil {
		return nil, err
	}
	if conflictsOnly {
		// Browse omits unambiguous matches. Inspect all authorized candidates
		// (including their other ID namespaces) before comparing every pair,
		// fetching playable peers or encoding witnesses. Never cache an omitted
		// context as a denial. Details may still need it in this transaction.
		needed := make(map[string]bool)
		for id := range rootIDs {
			if cache.exactRoots[id] == nil {
				continue
			}
			key := exactWorkCandidateCacheKey(*cache.identities[id])
			if conflictingWorkFacts(cache.candidates[key]) {
				needed[id] = true
			}
		}
		if len(needed) == 0 {
			return nil, nil
		}
		rootIDs = needed
		anchors = slices.DeleteFunc(anchors, func(row contentIdentity) bool { return !needed[row.MediaID] })
	}
	matched := make(map[string][]string, len(anchors))
	currentIDs := make(map[string]bool)
	for _, anchor := range anchors {
		candidates := cache.candidates[exactWorkCandidateCacheKey(anchor)]
		// The full cohort is consulted only to resolve contradictory facts.
		// On a large unambiguous title avoid rescanning it for every pair.
		evidence := candidates
		if !conflictingWorkFacts(candidates) {
			evidence = nil
		}
		matched[anchor.MediaID] = []string{anchor.MediaID}
		for _, candidate := range candidates {
			if candidate.MediaID != anchor.MediaID && candidate.ProviderID == anchor.ProviderID && sameExactWork(anchor, candidate, evidence) {
				matched[anchor.MediaID] = append(matched[anchor.MediaID], candidate.MediaID)
				currentIDs[candidate.MediaID] = true
			}
		}
	}
	if err := preloadExactWorkRoots(ctx, queryer, currentIDs); err != nil {
		return nil, err
	}
	if len(anchors) > 0 && cache.identityEpoch == nil {
		revision, err := contentIdentityEpoch(ctx, queryer)
		if err != nil {
			return nil, err
		}
		cache.identityEpoch = &revision
	}
	// A response can contain many copies with the same candidate universe.
	// Their ordered witnesses are immutable, even when the roots differ.
	witnesses := make(map[string][]ExactWorkWitness)
	for _, anchor := range anchors {
		root := cache.exactRoots[anchor.MediaID]
		context := &ExactWorkContext{Revision: *cache.identityEpoch, Root: *root, RootIDs: []string{}, Witnesses: []ExactWorkWitness{}}
		for _, id := range matched[anchor.MediaID] {
			if cache.exactRoots[id] != nil {
				context.RootIDs = append(context.RootIDs, id)
			}
		}
		sort.Strings(context.RootIDs)
		cohort := exactWorkCandidateCacheKey(anchor)
		if shared, ok := witnesses[cohort]; ok {
			context.Witnesses = shared
			cache.exactWorks[anchor.MediaID] = context
			continue
		}
		// Include the entire authorized potential cohort, not just matches.
		// Otherwise an unplayed conflicting ID/year disappears on a cold client.
		unique := make(map[string]ExactWorkWitness)
		keys := make(map[string]bool)
		for _, candidate := range cache.candidates[cohort] {
			witness := ExactWorkWitness{MediaType: candidate.MediaType, CanonicalTitle: candidate.TitleKey,
				Year: candidate.Year, ExternalIDs: identityExternalIDs(candidate)}
			encoded, err := json.Marshal(witness)
			if err != nil {
				return nil, err
			}
			key := string(encoded)
			unique[key], keys[key] = witness, true
		}
		for _, key := range sortedReadKeys(keys) {
			context.Witnesses = append(context.Witnesses, unique[key])
		}
		witnesses[cohort] = context.Witnesses
		cache.exactWorks[anchor.MediaID] = context
	}
	contexts := make(map[string]*ExactWorkContext, len(rootIDs))
	for id := range rootIDs {
		contexts[id] = cache.exactWorks[id]
	}
	return contexts, nil
}

func attachPlaybackExactWork(ctx context.Context, queryer sqlQueryer, states []PlaybackState) error {
	ctx = withExactWorkReads(ctx)
	roots := make(map[string]bool)
	targetRoots := make([]string, len(states))
	targets := make([]contentIdentity, len(states))
	for i, state := range states {
		states[i].SeasonNumber, states[i].EpisodeNumber = nil, nil
		identity, err := contentIdentityByID(ctx, queryer, state.MediaID)
		if errors.Is(err, sql.ErrNoRows) {
			continue
		}
		if err != nil {
			return err
		}
		root := identity.asWork()
		if root.MediaType == ContentMovie || root.MediaType == ContentSeries {
			targetRoots[i], roots[root.MediaID] = root.MediaID, true
			targets[i] = identity
		}
	}
	contexts, err := exactWorkContexts(ctx, queryer, roots)
	if err != nil {
		return err
	}
	for i := range states {
		state, target := &states[i], targets[i]
		state.ExactWork = contexts[targetRoots[i]]
		if state.ExactWork == nil || state.MediaType != MediaTypeEpisode || target.MediaType != MediaTypeEpisode ||
			state.ParentSeriesID != target.ParentSeriesID || target.ParentSeriesID != state.ExactWork.Root.ID ||
			target.ProviderID != state.ExactWork.Root.ProviderID || target.Season < 0 || target.Episode <= 0 {
			continue
		}
		root := progressIdentityReads(ctx).identities[targetRoots[i]]
		if root == nil || !sameExactWork(target, *root, []contentIdentity{target.asWork(), *root}) {
			continue
		}
		// These are current target identity hints, including retained episode
		// facts. Availability still requires the guarded one-target lookup.
		season, episode := target.Season, target.Episode
		state.SeasonNumber, state.EpisodeNumber = &season, &episode
	}
	return nil
}

func attachMediaExactWork(ctx context.Context, queryer sqlQueryer, items []Media) error {
	return attachMediaWorkContexts(ctx, queryer, items, false)
}

// An omitted context on browse pages is unknown, never an empty denial.
// Selected details, progress, Home and the versions anchor retain full context.
func attachBrowseExactWork(ctx context.Context, queryer sqlQueryer, items []Media) error {
	return attachMediaWorkContexts(ctx, queryer, items, true)
}

func attachMediaWorkContexts(ctx context.Context, queryer sqlQueryer, items []Media, conflictsOnly bool) error {
	roots := make(map[string]bool)
	for _, item := range items {
		if item.Type == ContentMovie || item.Type == ContentSeries {
			roots[item.ID] = true
		}
	}
	contexts, err := loadExactWorkContexts(ctx, queryer, roots, conflictsOnly)
	if err != nil {
		return err
	}
	for i := range items {
		context := contexts[items[i].ID]
		if context != nil && (context.Root.ProviderID != items[i].ProviderID || context.Root.MediaType != items[i].Type ||
			context.Root.RemoteID != items[i].RemoteID || context.Root.Name != items[i].Name || context.Root.CurrentGeneration != items[i].Generation) {
			context = nil
		}
		items[i].ExactWork = context
	}
	return nil
}

func (s *Store) annotateMediaExactWork(ctx context.Context, items []Media) error {
	if err := s.ensureContentIdentities(ctx); err != nil {
		return err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return err
	}
	defer tx.Rollback()
	ctx = withProgressIdentityReads(ctx, nil)
	if err := attachMediaExactWork(ctx, tx, items); err != nil {
		return err
	}
	return tx.Commit()
}

func attachFeedExactWork(ctx context.Context, queryer sqlQueryer, sections []FeedSection) error {
	ctx = withExactWorkReads(ctx)
	roots := make(map[string]bool)
	for _, section := range sections {
		for _, item := range section.Items {
			if item.ExactWork == nil && item.Media != nil && (item.Media.Type == ContentMovie || item.Media.Type == ContentSeries) {
				roots[item.Media.ID] = true
			}
		}
	}
	contexts, err := exactWorkContexts(ctx, queryer, roots)
	if err != nil {
		return err
	}
	for i := range sections {
		for j := range sections[i].Items {
			item := &sections[i].Items[j]
			if item.ExactWork == nil && item.Media != nil {
				item.ExactWork = contexts[item.Media.ID]
				item.Media.ExactWork = item.ExactWork
			}
		}
	}
	return nil
}

func (s *Store) SeriesVersions(ctx context.Context, id string, includeLocked bool) ([]Media, error) {
	response, err := s.seriesVersionsResponse(ctx, id, versionOptions{includeLocked: includeLocked})
	return response.Items, err
}

type versionOptions struct {
	includeLocked bool
	audioLanguage string
	sourcesOnly   bool
}

func (s *Store) seriesVersionsResponse(ctx context.Context, id string, opts versionOptions) (ListResponse[Media], error) {
	if err := s.ensureContentIdentities(ctx); err != nil {
		return ListResponse[Media]{}, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return ListResponse[Media]{}, err
	}
	defer tx.Rollback()
	response, err := readSourceVersions(ctx, tx, id, opts)
	if err != nil {
		return ListResponse[Media]{}, err
	}
	if err := tx.Commit(); err != nil {
		return ListResponse[Media]{}, err
	}
	selected, items := response.ExactWork.Root, response.Items
	// A film's copies are listed best first for Details: no burned-in
	// subtitles, then the largest picture, then measured selectable subtitles.
	// Series keep their established order.
	preference := make(map[string]int, len(items))
	audio := make(map[string]int, len(items))
	if selected.MediaType == ContentMovie {
		for _, item := range items {
			audio[item.ID] = movieAudioPreference(item, opts.audioLanguage)
			preference[item.ID] = editionPreferenceScore(item.Name, mediaVideoWidth(item), mediaHasSelectableSubtitles(item))
		}
	}
	sort.SliceStable(items, func(i, j int) bool {
		if audio[items[i].ID] != audio[items[j].ID] {
			return audio[items[i].ID] > audio[items[j].ID]
		}
		if preference[items[i].ID] != preference[items[j].ID] {
			return preference[items[i].ID] > preference[items[j].ID]
		}
		if items[i].ProviderID != items[j].ProviderID {
			return items[i].ProviderID < items[j].ProviderID
		}
		return items[i].ID < items[j].ID
	})
	return response, nil
}

func readSourceVersions(ctx context.Context, tx sqlQueryer, id string, opts versionOptions) (ListResponse[Media], error) {
	ctx = withExactWorkReads(ctx)
	var provider int64
	var mediaType, providerName string
	err := tx.QueryRowContext(ctx, `SELECT m.provider_id,m.type,p.name FROM media m
		JOIN providers p ON p.id=m.provider_id AND m.generation=p.generation
		WHERE m.id=? AND m.hidden=0`, id).Scan(&provider, &mediaType, &providerName)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && !catalogProviderVisible(ctx, provider)) {
		return ListResponse[Media]{}, ErrProgressTargetNotFound
	}
	if err != nil {
		return ListResponse[Media]{}, err
	}
	if mediaType != ContentSeries && mediaType != ContentMovie {
		return ListResponse[Media]{}, ErrUnsupportedProgressType
	}
	// Use exactly the same checked, current roots as playback and Details.
	// The preload already joins category flags and excludes hidden entries.
	contexts, err := exactWorkContexts(ctx, tx, map[string]bool{id: true})
	if err != nil {
		return ListResponse[Media]{}, err
	}
	selected := contexts[id]
	if selected == nil {
		return ListResponse[Media]{}, ErrProgressTargetNotFound
	}
	roots := progressIdentityReads(ctx).exactRoots
	ids := make([]string, 0, len(selected.RootIDs))
	for _, peer := range selected.RootIDs {
		if root := roots[peer]; peer != id && root != nil && root.ProviderID == provider && (opts.includeLocked || !root.Locked) {
			ids = append(ids, peer)
		}
	}
	items := make([]Media, 0, len(ids))
	for batch := range slices.Chunk(ids, progressIdentityReadBatch) {
		loaded, err := loadCurrentSnapshotMedia(ctx, tx, batch)
		if err != nil {
			return ListResponse[Media]{}, err
		}
		for _, peer := range batch {
			media, ok := loaded[peer]
			if !ok {
				continue
			}
			media.Locked = roots[peer].Locked
			if !opts.sourcesOnly {
				if media.Metadata == nil {
					media.Metadata = make(map[string]string)
				}
				media.Metadata["openiptv:server_provider_name"] = providerName
			}
			items = append(items, media)
		}
	}
	// A chooser only needs the selected work's proof. Each peer's own
	// context can contain the entire cohort again, quadratic on the wire.
	if !opts.sourcesOnly {
		if err := attachMediaExactWork(ctx, tx, items); err != nil {
			return ListResponse[Media]{}, err
		}
	}
	return ListResponse[Media]{Items: items, ExactWork: selected}, nil
}

// Source labels need neither a playable URL nor arbitrary provider metadata.
// Keep this projection explicit as fields are added to Media.
type versionSource struct {
	ID                 string         `json:"id"`
	ProviderID         int64          `json:"provider_id"`
	Type               string         `json:"type"`
	Active             bool           `json:"active"`
	Hidden             bool           `json:"hidden"`
	Locked             bool           `json:"locked"`
	Generation         int64          `json:"generation"`
	DurationMS         *int64         `json:"duration_ms,omitempty"`
	ContainerExtension string         `json:"container_extension,omitempty"`
	TechnicalInfo      *TechnicalInfo `json:"technical_info,omitempty"`
	VideoMetadata      *VideoMetadata `json:"video_metadata,omitempty"`
	Presentation       struct {
		Tags []string `json:"tags,omitempty"`
	} `json:"presentation"`
}

func versionSources(page ListResponse[Media]) ListResponse[versionSource] {
	items := make([]versionSource, len(page.Items))
	for i, m := range page.Items {
		items[i] = versionSource{
			ID: m.ID, ProviderID: m.ProviderID, Type: m.Type, Active: m.Active, Hidden: m.Hidden,
			Locked: m.Locked, Generation: m.Generation, DurationMS: m.DurationMS,
			ContainerExtension: m.ContainerExtension, TechnicalInfo: m.TechnicalInfo, VideoMetadata: m.VideoMetadata,
		}
		items[i].Presentation.Tags = m.Presentation.Tags
	}
	return ListResponse[versionSource]{Items: items, ExactWork: page.ExactWork}
}

func (s *Service) seriesVersions(w http.ResponseWriter, r *http.Request) {
	id := strings.TrimSpace(r.PathValue("series_id"))
	if id == "" || len(id) > 512 || strings.Contains(id, "/") {
		writeErrorMessage(w, http.StatusNotFound, "series not found")
		return
	}
	opts := versionOptions{includeLocked: queryBool(r, "include_locked", true)}
	if values, supplied := r.URL.Query()["fields"]; supplied {
		if len(values) != 1 || values[0] != "sources" {
			writeErrorMessage(w, http.StatusBadRequest, "Use fields=sources or omit fields for the full list.")
			return
		}
		opts.sourcesOnly = true
	}
	if values, supplied := r.URL.Query()["audio_language"]; supplied {
		if len(values) != 1 || knownTrackLanguage(values[0]) == "" {
			writeErrorMessage(w, http.StatusBadRequest, "Choose one audio language, such as en or fa.")
			return
		}
		opts.audioLanguage = knownTrackLanguage(values[0])
	}
	response, err := s.store.seriesVersionsResponse(r.Context(), id, opts)
	if err != nil {
		switch {
		case errors.Is(err, ErrProgressTargetNotFound):
			writeErrorMessage(w, http.StatusNotFound, "series not found")
		case errors.Is(err, ErrUnsupportedProgressType):
			writeErrorMessage(w, http.StatusBadRequest, "media is not a movie or series")
		default:
			writeError(w, http.StatusInternalServerError, err)
		}
		return
	}
	if opts.sourcesOnly {
		writeJSON(w, http.StatusOK, versionSources(response))
		return
	}
	response.Items = s.mediaListWithPlaybackHeaders(response.Items)
	writeJSON(w, http.StatusOK, response)
}
