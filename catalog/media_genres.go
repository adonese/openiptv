package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"
)

// Movie and series genres are resolved per canonical work (genres.go) and
// stored per media row, so browsing by genre is an indexed filter. The catalog
// refreshes them after each publish, every few minutes for works whose genre
// facts (TMDB or the model) or cached movie details changed, and periodically
// for rows whose provider inputs or work changed. A refresh rewrites only the
// rows whose result changed, a few hundred works per transaction.

// mediaGenresSelectColumn follows liveKindSelectColumn in mediaSelectColumns.
const mediaGenresSelectColumn = `CASE WHEN m.type IN ('MOVIE', 'SERIES') THEN (SELECT gs.genres FROM media_genre_state gs WHERE gs.media_id=m.id) END`

const (
	mediaGenreWorkBatch       = 400
	mediaGenreWriteBatch      = 200
	mediaGenreRefreshTimeout  = 30 * time.Minute
	mediaGenreRefreshInterval = 2 * time.Minute
	// Check for a missed catalog publication at this interval.
	mediaGenreScanIntervals = 8
)

// mediaGenreChanges are the works whose genre facts and the movies whose
// cached details changed since the last refresh.
type mediaGenreChanges struct {
	mu    sync.Mutex
	works map[string]struct{}
	media map[string]struct{}
}

func (s *Store) noteMediaGenreChange(workIDs, mediaIDs []string) {
	changes := &s.mediaGenreChanges
	changes.mu.Lock()
	defer changes.mu.Unlock()
	if changes.works == nil {
		changes.works, changes.media = make(map[string]struct{}), make(map[string]struct{})
	}
	for _, id := range workIDs {
		if id != "" {
			changes.works[id] = struct{}{}
		}
	}
	for _, id := range mediaIDs {
		if id != "" {
			changes.media[id] = struct{}{}
		}
	}
}

func (s *Store) takeMediaGenreChanges() (works, media []string) {
	changes := &s.mediaGenreChanges
	changes.mu.Lock()
	defer changes.mu.Unlock()
	for id := range changes.works {
		works = append(works, id)
	}
	for id := range changes.media {
		media = append(media, id)
	}
	changes.works, changes.media = nil, nil
	return works, media
}

// noteMetadataGenreFacts records the works whose facts can change genres.
func (s *Store) noteMetadataGenreFacts(facts []MetadataFact) {
	var works []string
	for _, fact := range facts {
		switch MetadataField(strings.ToLower(strings.TrimSpace(string(fact.Field)))) {
		case MetadataGenres, MetadataLanguage, MetadataCountry:
			works = append(works, strings.TrimSpace(fact.WorkID))
		}
	}
	if len(works) > 0 {
		s.noteMediaGenreChange(works, nil)
	}
}

// mediaGenreRow is one movie or series row as its genres were resolved.
type mediaGenreRow struct {
	MediaID          string
	WorkKey          string
	CopyRank         int
	Name             string
	Genre            string
	CategoryRemoteID string
	Locked           int64
	DetailsHash      string
	Genres           string
}

type mediaGenreRefreshCounts struct {
	works, media, changed, removed int
}

// Read the queue before resolving. A concurrent change has a different stamp
// and survives acknowledgement. Failed or interrupted batches are retried.
type pendingGenreChange struct{ kind, id, stamp string }

func (s *Store) pendingGenreChanges(ctx context.Context) ([]pendingGenreChange, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT kind,item_id,stamp FROM media_genre_pending`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var pending []pendingGenreChange
	for rows.Next() {
		var entry pendingGenreChange
		if err := rows.Scan(&entry.kind, &entry.id, &entry.stamp); err != nil {
			return nil, err
		}
		pending = append(pending, entry)
	}
	return pending, rows.Err()
}

func (s *Store) acknowledgeGenreChanges(ctx context.Context, pending []pendingGenreChange) error {
	for start := 0; start < len(pending); start += mediaGenreWriteBatch {
		batch := pending[start:min(start+mediaGenreWriteBatch, len(pending))]
		args := make([]any, 0, 3*len(batch))
		for _, entry := range batch {
			args = append(args, entry.kind, entry.id, entry.stamp)
		}
		if _, err := s.db.ExecContext(ctx, `DELETE FROM media_genre_pending WHERE (kind,item_id,stamp) IN (`+
			strings.TrimSuffix(strings.Repeat("(?,?,?),", len(batch)), ",")+`)`, args...); err != nil {
			return err
		}
	}
	return nil
}

// refreshMediaGenres resolves the works that changed. With scan it compares
// every movie and series with the inputs its genres were resolved from; with
// facts it also looks for genre facts received since (the in-memory change
// list does not survive a restart).
func (s *Store) refreshMediaGenres(ctx context.Context, scan, facts bool, now time.Time) (mediaGenreRefreshCounts, error) {
	var counts mediaGenreRefreshCounts
	pending, err := s.pendingGenreChanges(ctx)
	if err != nil {
		return counts, err
	}
	works := make(map[string]struct{})
	changedWorks, changedMedia := s.takeMediaGenreChanges()
	restore := func() { s.noteMediaGenreChange(changedWorks, changedMedia) }
	for _, id := range changedWorks {
		works[id] = struct{}{}
	}
	for _, entry := range pending {
		if entry.kind == "work" {
			works[entry.id] = struct{}{}
		} else {
			changedMedia = append(changedMedia, entry.id)
		}
	}
	for start := 0; start < len(changedMedia); start += mediaGenreWorkBatch {
		batch := changedMedia[start:min(start+mediaGenreWorkBatch, len(changedMedia))]
		rows, err := s.db.QueryContext(ctx, `
			SELECT COALESCE(o.work_id, m.id), COALESCE(gs.work_key, '') FROM media m
			LEFT JOIN catalog_offerings o ON o.media_id=m.id
			LEFT JOIN media_genre_state gs ON gs.media_id=m.id
			WHERE m.id IN (`+placeholders(len(batch))+`)`, stringArguments(batch)...)
		if err != nil {
			restore()
			return counts, err
		}
		if err := scanMediaGenreKeys(rows, works); err != nil {
			restore()
			return counts, err
		}
	}
	var removed []string
	if scan {
		factsCheck := ""
		if facts {
			factsCheck = ` OR EXISTS(SELECT 1 FROM metadata_facts f WHERE f.work_id=gs.work_key
				AND f.field IN ('genres', 'language', 'country') AND f.source IN ('tmdb', 'ai')
				AND f.received_at>gs.resolved_at)`
		}
		rows, err := s.db.QueryContext(ctx, `
			SELECT COALESCE(o.work_id, m.id), COALESCE(gs.work_key, '')
			FROM media m
			JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
			LEFT JOIN catalog_offerings o ON o.media_id=m.id
			LEFT JOIN vod_detail_cache c ON m.type='MOVIE' AND c.media_id=m.id AND c.source_hash=m.source_hash
			LEFT JOIN media_genre_state gs ON gs.media_id=m.id
			WHERE m.type IN ('MOVIE', 'SERIES') AND (gs.media_id IS NULL
				OR gs.work_key<>COALESCE(o.work_id, m.id) OR gs.name<>m.name OR gs.genre<>m.genre
				OR gs.category_remote_id<>m.category_remote_id OR gs.locked<>m.locked
				OR gs.details_hash<>COALESCE(c.details_hash, '')`+factsCheck+`)`)
		if err != nil {
			restore()
			return counts, fmt.Errorf("find changed media genres: %w", err)
		}
		if err := scanMediaGenreKeys(rows, works); err != nil {
			restore()
			return counts, err
		}
		rows, err = s.db.QueryContext(ctx, `
			SELECT gs.media_id, gs.work_key FROM media_genre_state gs
			WHERE NOT EXISTS(
				SELECT 1 FROM media m JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
				WHERE m.id=gs.media_id
			)`)
		if err != nil {
			restore()
			return counts, err
		}
		for rows.Next() {
			var mediaID, workKey string
			if err := rows.Scan(&mediaID, &workKey); err != nil {
				_ = rows.Close()
				restore()
				return counts, err
			}
			removed = append(removed, mediaID)
			works[workKey] = struct{}{}
		}
		if err := rows.Close(); err != nil {
			restore()
			return counts, err
		}
	}
	if err := s.deleteMediaGenreRows(ctx, removed); err != nil {
		restore()
		return counts, err
	}
	counts.removed = len(removed)
	keys := make([]string, 0, len(works))
	for key := range works {
		keys = append(keys, key)
	}
	slices.Sort(keys)
	for start := 0; start < len(keys); start += mediaGenreWorkBatch {
		if err := ctx.Err(); err != nil {
			s.noteMediaGenreChange(keys[start:], nil)
			return counts, err
		}
		batch := keys[start:min(start+mediaGenreWorkBatch, len(keys))]
		media, changed, err := s.resolveMediaGenreWorks(ctx, batch, now)
		if err != nil {
			s.noteMediaGenreChange(keys[start:], nil)
			return counts, err
		}
		counts.works += len(batch)
		counts.media += media
		counts.changed += changed
	}
	return counts, s.acknowledgeGenreChanges(ctx, pending)
}

// scanMediaGenreKeys adds each row's current and previous work keys.
func scanMediaGenreKeys(rows *sql.Rows, works map[string]struct{}) error {
	defer rows.Close()
	for rows.Next() {
		var current, previous string
		if err := rows.Scan(&current, &previous); err != nil {
			return err
		}
		for _, key := range []string{current, previous} {
			if key != "" {
				works[key] = struct{}{}
			}
		}
	}
	return rows.Err()
}

func (s *Store) deleteMediaGenreRows(ctx context.Context, mediaIDs []string) error {
	for start := 0; start < len(mediaIDs); start += mediaGenreWriteBatch {
		batch := stringArguments(mediaIDs[start:min(start+mediaGenreWriteBatch, len(mediaIDs))])
		err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
			if err := replaceMediaGenreMemberships(ctx, tx, batch, nil); err != nil {
				return err
			}
			_, err := tx.ExecContext(ctx, `DELETE FROM media_genre_state WHERE media_id IN (`+placeholders(len(batch))+`)`, batch...)
			return err
		})
		if err != nil {
			return err
		}
	}
	return nil
}

type mediaGenreCopyInput struct {
	row      mediaGenreRow
	category string
	details  string
}

// resolveMediaGenreWorks resolves every current copy of the given works (a
// work key is a canonical work, or the media ID of a copy no work lists yet)
// and stores the rows whose inputs or result changed. It returns how many
// rows it resolved and how many results changed.
func (s *Store) resolveMediaGenreWorks(ctx context.Context, workKeys []string, now time.Time) (int, int, error) {
	wanted := make(map[string]struct{}, len(workKeys))
	seen := make(map[string]struct{}, len(workKeys))
	for _, key := range workKeys {
		wanted[key], seen[key] = struct{}{}, struct{}{}
	}
	// A key with no offering is itself the media ID of its only copy.
	mediaIDs := append([]string(nil), workKeys...)
	rows, err := s.db.QueryContext(ctx, `
		SELECT media_id FROM catalog_offerings WHERE work_id IN (`+placeholders(len(workKeys))+`)`,
		stringArguments(workKeys)...)
	if err != nil {
		return 0, 0, err
	}
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			_ = rows.Close()
			return 0, 0, err
		}
		if _, duplicate := seen[id]; !duplicate {
			seen[id] = struct{}{}
			mediaIDs = append(mediaIDs, id)
		}
	}
	if err := rows.Close(); err != nil {
		return 0, 0, err
	}
	copies := make(map[string][]mediaGenreCopyInput)
	for start := 0; start < len(mediaIDs); start += mediaGenreWriteBatch {
		batch := mediaIDs[start:min(start+mediaGenreWriteBatch, len(mediaIDs))]
		// A movie's cached details are read only when its listing has no genre.
		rows, err := s.db.QueryContext(ctx, `
			SELECT m.id, COALESCE(o.work_id, m.id), m.name, m.genre, m.category_remote_id, m.locked,
				COALESCE(c.name, ''), COALESCE(d.details_hash, ''),
				CASE WHEN m.genre='' THEN COALESCE(d.details_json, '') ELSE '' END
			FROM media m
			JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
			LEFT JOIN catalog_offerings o ON o.media_id=m.id
			LEFT JOIN categories c ON c.provider_id=m.provider_id AND c.type=m.type
				AND c.remote_id=m.category_remote_id AND c.generation=p.generation
			LEFT JOIN vod_detail_cache d ON m.type='MOVIE' AND d.media_id=m.id AND d.source_hash=m.source_hash
			WHERE m.type IN ('MOVIE', 'SERIES') AND m.id IN (`+placeholders(len(batch))+`)`,
			stringArguments(batch)...)
		if err != nil {
			return 0, 0, err
		}
		for rows.Next() {
			var in mediaGenreCopyInput
			if err := rows.Scan(&in.row.MediaID, &in.row.WorkKey, &in.row.Name, &in.row.Genre,
				&in.row.CategoryRemoteID, &in.row.Locked, &in.category, &in.row.DetailsHash, &in.details); err != nil {
				_ = rows.Close()
				return 0, 0, err
			}
			if _, found := wanted[in.row.WorkKey]; !found {
				continue
			}
			copies[in.row.WorkKey] = append(copies[in.row.WorkKey], in)
		}
		if err := rows.Close(); err != nil {
			return 0, 0, err
		}
	}
	facts, factsAt, err := loadMediaGenreFacts(ctx, s.db, workKeys)
	if err != nil {
		return 0, 0, err
	}

	var desired []mediaGenreRow
	for _, key := range workKeys {
		workCopies := copies[key]
		if len(workCopies) == 0 {
			continue
		}
		// The copy a genre lists: unlocked first, then a stable order. Edition
		// preference stays with the movie versions list (edition_preference.go),
		// which Details shows whichever copy it opens from.
		slices.SortFunc(workCopies, func(a, b mediaGenreCopyInput) int {
			if a.row.Locked != b.row.Locked {
				return int(a.row.Locked - b.row.Locked)
			}
			return strings.Compare(a.row.MediaID, b.row.MediaID)
		})
		inputs := make([]mediaGenreCopy, 0, len(workCopies))
		for _, copy := range workCopies {
			genre := copy.row.Genre
			if genre == "" && copy.details != "" {
				var details VODDetails
				if json.Unmarshal([]byte(copy.details), &details) == nil {
					genre = details.Genre
				}
			}
			inputs = append(inputs, mediaGenreCopy{Genre: genre, Category: copy.category, Name: copy.row.Name})
		}
		genres := strings.Join(resolveWorkGenres(facts[key], inputs), ",")
		for index, copy := range workCopies {
			row := copy.row
			row.CopyRank = index + 1
			row.Genres = genres
			desired = append(desired, row)
		}
	}
	if len(desired) == 0 {
		return 0, 0, nil
	}
	stored := make(map[string]mediaGenreRow, len(desired))
	resolvedAt := make(map[string]int64, len(desired))
	for start := 0; start < len(desired); start += mediaGenreWriteBatch {
		batch := desired[start:min(start+mediaGenreWriteBatch, len(desired))]
		arguments := make([]any, len(batch))
		for index, row := range batch {
			arguments[index] = row.MediaID
		}
		rows, err := s.db.QueryContext(ctx, `
			SELECT media_id, work_key, copy_rank, name, genre, category_remote_id, locked, details_hash, genres, resolved_at
			FROM media_genre_state WHERE media_id IN (`+placeholders(len(batch))+`)`, arguments...)
		if err != nil {
			return 0, 0, err
		}
		for rows.Next() {
			var row mediaGenreRow
			var at int64
			if err := rows.Scan(&row.MediaID, &row.WorkKey, &row.CopyRank, &row.Name, &row.Genre,
				&row.CategoryRemoteID, &row.Locked, &row.DetailsHash, &row.Genres, &at); err != nil {
				_ = rows.Close()
				return 0, 0, err
			}
			stored[row.MediaID] = row
			resolvedAt[row.MediaID] = at
		}
		if err := rows.Close(); err != nil {
			return 0, 0, err
		}
	}
	var writes []mediaGenreRow
	results := make(map[string]bool)
	for _, row := range desired {
		previous, found := stored[row.MediaID]
		if found && previous == row && resolvedAt[row.MediaID] >= factsAt[row.WorkKey] {
			continue
		}
		writes = append(writes, row)
		if !found || previous.Genres != row.Genres || previous.CopyRank != row.CopyRank || previous.WorkKey != row.WorkKey {
			results[row.MediaID] = true
		}
	}
	if err := s.writeMediaGenreRows(ctx, writes, results, now); err != nil {
		return 0, 0, err
	}
	return len(desired), len(results), nil
}

// loadMediaGenreFacts reads the works' TMDB and model genre facts, and the
// latest time any of them was received. Expired facts still name the right
// genres until their refresh replaces them.
func loadMediaGenreFacts(ctx context.Context, queryer sqlQueryer, workKeys []string) (map[string]mediaGenreFacts, map[string]int64, error) {
	rows, err := queryer.QueryContext(ctx, `
		SELECT work_id, field, source, value_json, confidence, observed_at, received_at
		FROM metadata_facts
		WHERE work_id IN (`+placeholders(len(workKeys))+`)
			AND field IN ('genres', 'language', 'country') AND source IN ('tmdb', 'ai')`,
		stringArguments(workKeys)...)
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	type best struct {
		value      string
		confidence float64
		observedAt int64
	}
	chosen := make(map[[3]string]best)
	received := make(map[string]int64)
	for rows.Next() {
		var workID, field, source string
		var candidate best
		var receivedAt int64
		if err := rows.Scan(&workID, &field, &source, &candidate.value, &candidate.confidence,
			&candidate.observedAt, &receivedAt); err != nil {
			return nil, nil, err
		}
		received[workID] = max(received[workID], receivedAt)
		key := [3]string{workID, field, source}
		if current, found := chosen[key]; found && (current.confidence > candidate.confidence ||
			current.confidence == candidate.confidence && current.observedAt >= candidate.observedAt) {
			continue
		}
		chosen[key] = candidate
	}
	if err := rows.Err(); err != nil {
		return nil, nil, err
	}
	result := make(map[string]mediaGenreFacts)
	for key, value := range chosen {
		facts := result[key[0]]
		switch {
		case key[1] == string(MetadataGenres):
			var values []string
			if decoded, err := decodeRecommendationMetadataStrings(json.RawMessage(value.value)); err == nil {
				values = decoded
			}
			if key[2] == tmdbMetadataSourceName {
				facts.TMDBGenres = values
			} else {
				facts.AIGenres = values
			}
		case key[2] == tmdbMetadataSourceName && key[1] == string(MetadataLanguage):
			_ = json.Unmarshal([]byte(value.value), &facts.Language)
		case key[2] == tmdbMetadataSourceName && key[1] == string(MetadataCountry):
			_ = json.Unmarshal([]byte(value.value), &facts.Country)
		}
		result[key[0]] = facts
	}
	return result, received, nil
}

// writeMediaGenreRows stores the rows' inputs and rewrites the genre rows of
// those whose result changed, a batch per short transaction.
func (s *Store) writeMediaGenreRows(ctx context.Context, writes []mediaGenreRow, results map[string]bool, now time.Time) error {
	nowMS := now.UnixMilli()
	for start := 0; start < len(writes); start += mediaGenreWriteBatch {
		batch := writes[start:min(start+mediaGenreWriteBatch, len(writes))]
		state := make([]any, 0, len(batch)*10)
		var changed, genres []any
		for _, row := range batch {
			state = append(state, row.MediaID, row.WorkKey, row.CopyRank, row.Name, row.Genre,
				row.CategoryRemoteID, row.Locked, row.DetailsHash, row.Genres, nowMS)
			if !results[row.MediaID] {
				continue
			}
			changed = append(changed, row.MediaID)
			for rank, genre := range parseStoredMediaGenres(row.Genres) {
				genres = append(genres, row.MediaID, genre, rank+1, row.WorkKey, row.CopyRank)
			}
		}
		err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
			if err := replaceMediaGenreMemberships(ctx, tx, changed, genres); err != nil {
				return err
			}
			_, err := tx.ExecContext(ctx, `
				INSERT INTO media_genre_state(
					media_id, work_key, copy_rank, name, genre, category_remote_id, locked, details_hash, genres, resolved_at
				) VALUES `+strings.TrimSuffix(strings.Repeat("(?, ?, ?, ?, ?, ?, ?, ?, ?, ?),", len(batch)), ",")+`
				ON CONFLICT(media_id) DO UPDATE SET
					work_key=excluded.work_key, copy_rank=excluded.copy_rank, name=excluded.name,
					genre=excluded.genre, category_remote_id=excluded.category_remote_id, locked=excluded.locked,
					details_hash=excluded.details_hash, genres=excluded.genres, resolved_at=excluded.resolved_at`,
				state...)
			return err
		})
		if err != nil {
			return err
		}
	}
	return nil
}

// A publish can change the visibility of every membership while the resolver
// changes a batch. Serialize their summary updates, then read the current
// inputs in the same write transaction as the catalog or membership change.
func lockMediaGenreCounts(ctx context.Context, tx *sql.Tx) error {
	_, err := tx.ExecContext(ctx, `UPDATE media_genre_count_lock SET id=1 WHERE id=1`)
	return err
}

const insertMediaGenreCounts = `INSERT INTO media_genre_counts(provider_id, generation, type, locked, genre, work_count) `
const selectMediaGenreCounts = `SELECT provider_id, generation, type, locked, genre, COUNT(*) AS work_count FROM media_genre_count_inputs`
const groupMediaGenreCounts = ` GROUP BY provider_id, generation, type, locked, genre`

func rebuildMediaGenreCounts(ctx context.Context, tx *sql.Tx, providerID int64) error {
	if err := lockMediaGenreCounts(ctx, tx); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM media_genre_counts WHERE provider_id=?`, providerID); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, insertMediaGenreCounts+selectMediaGenreCounts+` WHERE provider_id=?`+groupMediaGenreCounts, providerID)
	return err
}

// Subtract only the old contributions of these IDs and add their replacements.
// A resolver-only refresh therefore never needs to recount the catalog.
func replaceMediaGenreMemberships(ctx context.Context, tx *sql.Tx, ids, genres []any) error {
	if len(ids) == 0 {
		return nil
	}
	if err := lockMediaGenreCounts(ctx, tx); err != nil {
		return err
	}
	idFilter := ` WHERE media_id IN (` + placeholders(len(ids)) + `)`
	batchCounts := selectMediaGenreCounts + idFilter + groupMediaGenreCounts
	if _, err := tx.ExecContext(ctx, `
		UPDATE media_genre_counts AS c SET work_count=c.work_count-old.work_count
		FROM (`+batchCounts+`) AS old
		WHERE (c.provider_id, c.generation, c.type, c.locked, c.genre)
		    = (old.provider_id, old.generation, old.type, old.locked, old.genre)`, ids...); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM media_genres`+idFilter, ids...); err != nil {
		return err
	}
	if len(genres) == 0 {
		return nil
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO media_genres(media_id, genre, rank, work_key, copy_rank) VALUES `+
		strings.TrimSuffix(strings.Repeat("(?, ?, ?, ?, ?),", len(genres)/5), ","), genres...); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, insertMediaGenreCounts+batchCounts+`
		ON CONFLICT(provider_id, generation, type, locked, genre) DO UPDATE
		SET work_count=media_genre_counts.work_count+excluded.work_count`, ids...)
	return err
}

// Capture before the scan, so a concurrent publish still requires another pass.
func (s *Store) genreCatalogGenerations(ctx context.Context) (map[int64]int64, bool, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id,generation,0 FROM providers
		UNION ALL SELECT provider_id,generation,1 FROM media_genre_checkpoint`)
	if err != nil {
		return nil, false, err
	}
	defer rows.Close()
	current, previous := map[int64]int64{}, map[int64]int64{}
	for rows.Next() {
		var id, gen int64
		var saved int
		if err := rows.Scan(&id, &gen, &saved); err != nil {
			return nil, false, err
		}
		if saved == 1 {
			previous[id] = gen
		} else {
			current[id] = gen
		}
	}
	return current, maps.Equal(previous, current), rows.Err()
}

func (s *Store) checkpointGenreCatalog(ctx context.Context, generations map[int64]int64) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM media_genre_checkpoint`); err != nil {
			return err
		}
		for id, gen := range generations {
			if _, err := tx.ExecContext(ctx, `INSERT INTO media_genre_checkpoint(provider_id,generation) VALUES(?,?)`, id, gen); err != nil {
				return err
			}
		}
		return nil
	})
}

// RefreshMediaGenres resolves changed works now; only one refresh runs at a
// time per store.
func (s *Service) RefreshMediaGenres(ctx context.Context, reason string, scan, facts bool) error {
	s.mediaGenreMu.Lock()
	defer s.mediaGenreMu.Unlock()
	started := time.Now()
	var generations map[int64]int64
	if scan {
		var err error
		var current bool
		generations, current, err = s.store.genreCatalogGenerations(ctx)
		if err != nil {
			return err
		}
		if current && (reason == "schedule" || reason == "startup" || reason == "account-startup" || reason == "account-schedule") {
			scan = false
		}
	}
	counts, err := s.store.refreshMediaGenres(ctx, scan, facts, started.UTC())
	if err != nil {
		return err
	}
	if scan {
		if err := s.store.checkpointGenreCatalog(ctx, generations); err != nil {
			return err
		}
	}
	if scan || counts.works > 0 {
		log.Printf("event=media_genres reason=%s works=%d media=%d changed=%d removed=%d duration=%s",
			reason, counts.works, counts.media, counts.changed, counts.removed, time.Since(started).Round(time.Millisecond))
	}
	return nil
}

// wakeMediaGenreRefresh asks runMediaGenreRefresh to compare every row with
// its inputs now, after a publish. It never blocks.
func (s *Service) wakeMediaGenreRefresh() {
	select {
	case s.mediaGenreWake <- struct{}{}:
	default:
	}
}

// runMediaGenreRefresh drains changed inputs, reconciles publications and
// periodically checks for a generation missed while the scheduler was down.
func (s *Service) runMediaGenreRefresh(ctx context.Context) {
	refresh := func(reason string, scan, facts bool) {
		runCtx, cancel := context.WithTimeout(ctx, mediaGenreRefreshTimeout)
		defer cancel()
		if err := s.RefreshMediaGenres(runCtx, reason, scan, facts); err != nil && !errors.Is(err, context.Canceled) {
			log.Printf("event=media_genres reason=%s error=%q", reason, redactError(err))
		}
	}
	ticker := time.NewTicker(mediaGenreRefreshInterval)
	defer ticker.Stop()
	for tick := 1; ; tick++ {
		select {
		case <-ctx.Done():
			return
		case <-s.mediaGenreWake:
			refresh("publish", true, false)
		case <-ticker.C:
			if tick%mediaGenreScanIntervals == 0 {
				refresh("schedule", true, false)
			} else {
				refresh("changes", false, false)
			}
		}
	}
}

// MediaGenreCount is one genre of GET /v1/genres.
type MediaGenreCount struct {
	ID    string `json:"id"`
	Name  string `json:"name"`
	Count int64  `json:"count"`
}

// ListMediaGenres counts the works of each genre that /v1/media?type=..&genre=..
// lists: current rows, each work's best copy once.
func (s *Store) ListMediaGenres(ctx context.Context, typ string, includeLocked bool) ([]MediaGenreCount, int64, error) {
	locked := ""
	if !includeLocked {
		locked = " AND g.locked=0"
	}
	// A single snapshot also returns the generation when this type has no genres.
	rows, err := s.db.QueryContext(ctx, `
		SELECT p.generation, COALESCE(g.genre, ''), COALESCE(SUM(g.work_count), 0)
		FROM providers p LEFT JOIN media_genre_counts g
		  ON g.provider_id=p.id AND g.generation=p.generation AND g.type=?`+locked+`
		WHERE p.id=? GROUP BY p.generation, g.genre`, typ, defaultProviderID)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	var generation sql.NullInt64
	items := make([]MediaGenreCount, 0, len(mediaGenres))
	for rows.Next() {
		var item MediaGenreCount
		if err := rows.Scan(&generation, &item.ID, &item.Count); err != nil {
			return nil, 0, err
		}
		if item.Name = mediaGenreName(item.ID); item.Name != "" && item.Count > 0 {
			items = append(items, item)
		}
	}
	if err := rows.Err(); err != nil {
		return nil, 0, err
	}
	if !generation.Valid {
		return nil, 0, sql.ErrNoRows
	}
	slices.SortFunc(items, func(a, b MediaGenreCount) int {
		if a.Count != b.Count {
			if a.Count > b.Count {
				return -1
			}
			return 1
		}
		return mediaGenreOrder[a.ID] - mediaGenreOrder[b.ID]
	})
	return items, generation.Int64, nil
}

// smallGenreMediaIDs bounds sparse genre lookups using the browse index. The
// count and IDs are read in the listing's repeatable-read transaction. If a
// legacy ID sorts outside the stableMediaID range the count will differ, and
// the caller uses the unrestricted filter. A nil slice requests that fallback.
func smallGenreMediaIDs(ctx context.Context, tx *sql.Tx, generation int64, opts ListMediaOptions) ([]string, error) {
	const maxMembers = 500
	locked := ""
	if !opts.IncludeLocked {
		locked = " AND locked=0"
	}
	var count int
	if err := tx.QueryRowContext(ctx, `SELECT COALESCE(SUM(work_count),0) FROM media_genre_counts
		WHERE provider_id=? AND generation=? AND type=? AND genre=?`+locked,
		defaultProviderID, generation, opts.Type, opts.Genre).Scan(&count); err != nil {
		return nil, err
	}
	if count > maxMembers {
		return nil, nil
	}
	ids := make([]string, 0, count)
	if count == 0 {
		return ids, nil
	}
	first := stableMediaID(defaultProviderID, opts.Type, "")
	end := strings.TrimSuffix(first, ":") + ";"
	rows, err := tx.QueryContext(ctx, `WITH members AS MATERIALIZED (
		SELECT media_id FROM media_genres WHERE genre=? AND copy_rank=1 AND media_id>=? AND media_id<? LIMIT 501
	) SELECT m.id FROM members JOIN media m ON m.id=members.media_id
	WHERE m.provider_id=? AND m.generation=? AND m.type=?`+locked,
		opts.Genre, first, end, defaultProviderID, generation, opts.Type)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(ids) != count {
		return nil, nil
	}
	return ids, nil
}

// appendMediaGenreFilter keeps the rows of one genre, each work once: its best
// copy, or with a category filter its best copy among that filter's rows.
// categoryClauses are the category filter's clauses on m with their args.
func appendMediaGenreFilter(clauses []string, args []any, genre string, categoryClauses []string, categoryArgs []any) ([]string, []any) {
	if genre == "" {
		return clauses, args
	}
	if len(categoryClauses) == 0 {
		return append(clauses, `EXISTS(SELECT 1 FROM media_genres mg
			WHERE mg.media_id=m.id AND mg.genre=? AND mg.copy_rank=1)`), append(args, genre)
	}
	sibling := make([]string, len(categoryClauses))
	for index, clause := range categoryClauses {
		sibling[index] = strings.ReplaceAll(clause, "m.", "m2.")
	}
	args = append(args, genre)
	args = append(args, categoryArgs...)
	return append(clauses, `EXISTS(SELECT 1 FROM media_genres mg
		WHERE mg.media_id=m.id AND mg.genre=? AND NOT EXISTS(
			SELECT 1 FROM media_genres better JOIN media m2 ON m2.id=better.media_id
			WHERE better.work_key=mg.work_key AND better.genre=mg.genre AND better.copy_rank<mg.copy_rank
				AND m2.provider_id=m.provider_id AND m2.generation=m.generation AND `+strings.Join(sibling, " AND ")+`))`), args
}
