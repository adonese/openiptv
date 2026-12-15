package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

const maximumVODDetailJSONBytes = 64 << 10
const maximumVODDetailOverlayItems = 500

// vodDetailServableFor is how long fetched movie details stay usable while
// the listing fingerprint (source_hash) is unchanged. Plot, artwork, year and
// runtime of an unchanged listing rarely change, and a changed listing drops
// the entry at once. Technical info keeps its own 30-day TTL, a detail view
// still revalidates after a day, and the refresh queue makes each entry due
// after 30 days, so the remaining five months only bridge a refresh backlog
// or provider outage. Reads apply it to stored entries too: entries written
// under the former 30-day window stay usable for the current one.
const vodDetailServableFor = 180 * 24 * time.Hour

var (
	ErrVODDetailTargetNotFound = errors.New("VOD detail target not found")
	ErrEmptyVODDetails         = errors.New("VOD details contain no usable fields")
)

type cachedVODDetails struct {
	Details    VODDetails
	FetchedAt  time.Time
	ExpiresAt  time.Time
	StaleUntil time.Time
}

type vodDetailCacheTarget struct {
	MediaID    string `json:"media_id"`
	SourceHash string `json:"source_hash"`
}

func (entry cachedVODDetails) fresh(now time.Time) bool {
	return now.Before(entry.ExpiresAt)
}

func (s *Store) CachedVODDetails(
	ctx context.Context,
	mediaID string,
	sourceHash string,
	now time.Time,
) (*cachedVODDetails, error) {
	mediaID = strings.TrimSpace(mediaID)
	sourceHash = strings.TrimSpace(sourceHash)
	if mediaID == "" || sourceHash == "" {
		return nil, ErrVODDetailTargetNotFound
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	var raw string
	var fetchedAt, expiresAt, staleUntil int64
	nowMS, servableFromMS := vodDetailServableBounds(now)
	err := s.db.QueryRowContext(ctx, `
		SELECT c.details_json, c.fetched_at, c.expires_at, c.stale_until
		FROM vod_detail_cache c
		JOIN media m ON m.id=c.media_id AND m.provider_id=c.provider_id
		WHERE c.media_id=? AND c.source_hash=? AND m.source_hash=?
			AND (c.stale_until>? OR c.fetched_at>?)
	`, mediaID, sourceHash, sourceHash, nowMS, servableFromMS).Scan(
		&raw, &fetchedAt, &expiresAt, &staleUntil,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if len(raw) > maximumVODDetailJSONBytes {
		return nil, errors.New("cached VOD details exceed the size limit")
	}
	var details VODDetails
	if err := json.Unmarshal([]byte(raw), &details); err != nil {
		return nil, fmt.Errorf("decode cached VOD details: %w", err)
	}
	fetchedAtTime := time.UnixMilli(fetchedAt).UTC()
	expiresAtTime := time.UnixMilli(expiresAt).UTC()
	details = normalizeVODDetails(details)
	details.TechnicalInfo = technicalInfoWithFreshness(
		details.TechnicalInfo, fetchedAtTime,
		technicalInfoExpiresAt(details.TechnicalInfo, expiresAtTime), now,
	)
	if vodDetailsEmpty(details) {
		return nil, nil
	}
	return &cachedVODDetails{
		Details: details, FetchedAt: fetchedAtTime,
		ExpiresAt: expiresAtTime, StaleUntil: vodDetailStaleUntil(fetchedAt, staleUntil),
	}, nil
}

// vodDetailServableBounds returns now and the earliest fetch time still
// servable, in Unix milliseconds.
func vodDetailServableBounds(now time.Time) (int64, int64) {
	nowMS := now.UTC().Truncate(time.Millisecond).UnixMilli()
	return nowMS, nowMS - vodDetailServableFor.Milliseconds()
}

// vodDetailStaleUntil is the later of the stored stale bound and the current
// servable window.
func vodDetailStaleUntil(fetchedAt, staleUntil int64) time.Time {
	return time.UnixMilli(max(staleUntil, fetchedAt+vodDetailServableFor.Milliseconds())).UTC()
}

// CachedVODDetailsForMedia reads a whole bounded list page in one query. It
// deliberately includes both fresh and still-usable stale entries, but never
// performs or schedules upstream work.
func (s *Store) CachedVODDetailsForMedia(
	ctx context.Context,
	targets []vodDetailCacheTarget,
	now time.Time,
) (map[string]cachedVODDetails, error) {
	if len(targets) == 0 {
		return map[string]cachedVODDetails{}, nil
	}
	if len(targets) > maximumVODDetailOverlayItems {
		return nil, fmt.Errorf("VOD detail overlay exceeds %d media IDs", maximumVODDetailOverlayItems)
	}
	unique := make([]vodDetailCacheTarget, 0, len(targets))
	seen := make(map[string]struct{}, len(targets))
	for _, target := range targets {
		target.MediaID = strings.TrimSpace(target.MediaID)
		target.SourceHash = strings.TrimSpace(target.SourceHash)
		if target.MediaID == "" || len(target.MediaID) > 256 || target.SourceHash == "" || len(target.SourceHash) > 128 {
			return nil, ErrVODDetailTargetNotFound
		}
		key := target.MediaID + "\x00" + target.SourceHash
		if _, duplicate := seen[key]; duplicate {
			continue
		}
		seen[key] = struct{}{}
		unique = append(unique, target)
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	valueRows := make([]string, 0, len(unique))
	queryArgs := make([]any, 0, len(unique)*2+1)
	for _, target := range unique {
		valueRows = append(valueRows, "(?, ?)")
		queryArgs = append(queryArgs, target.MediaID, target.SourceHash)
	}
	nowMS, servableFromMS := vodDetailServableBounds(now)
	queryArgs = append(queryArgs, nowMS, servableFromMS)
	rows, err := s.db.QueryContext(ctx, `
		WITH requested(media_id, source_hash) AS (
			VALUES `+strings.Join(valueRows, ",")+`
		)
		SELECT c.media_id, c.details_json, c.fetched_at, c.expires_at, c.stale_until
		FROM vod_detail_cache c
		JOIN requested r ON r.media_id=c.media_id AND r.source_hash=c.source_hash
		JOIN media m ON m.id=c.media_id AND m.provider_id=c.provider_id AND m.source_hash=c.source_hash
		WHERE c.stale_until>? OR c.fetched_at>?
	`, queryArgs...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make(map[string]cachedVODDetails, len(unique))
	for rows.Next() {
		var mediaID, raw string
		var fetchedAt, expiresAt, staleUntil int64
		if err := rows.Scan(&mediaID, &raw, &fetchedAt, &expiresAt, &staleUntil); err != nil {
			return nil, err
		}
		if len(raw) > maximumVODDetailJSONBytes {
			continue
		}
		var details VODDetails
		if json.Unmarshal([]byte(raw), &details) != nil {
			continue
		}
		fetchedAtTime := time.UnixMilli(fetchedAt).UTC()
		expiresAtTime := time.UnixMilli(expiresAt).UTC()
		details = normalizeVODDetails(details)
		details.TechnicalInfo = technicalInfoWithFreshness(
			details.TechnicalInfo, fetchedAtTime,
			technicalInfoExpiresAt(details.TechnicalInfo, expiresAtTime), now,
		)
		if vodDetailsEmpty(details) {
			continue
		}
		result[mediaID] = cachedVODDetails{
			Details: details, FetchedAt: fetchedAtTime,
			ExpiresAt: expiresAtTime, StaleUntil: vodDetailStaleUntil(fetchedAt, staleUntil),
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return result, nil
}

func (s *Store) PutVODDetails(
	ctx context.Context,
	media Media,
	details VODDetails,
	fetchedAt time.Time,
	freshFor time.Duration,
	staleFor time.Duration,
) (cachedVODDetails, error) {
	if media.Type != ContentMovie || strings.TrimSpace(media.ID) == "" || media.ProviderID <= 0 ||
		strings.TrimSpace(media.SourceHash) == "" {
		return cachedVODDetails{}, ErrVODDetailTargetNotFound
	}
	if freshFor <= 0 || staleFor < freshFor {
		return cachedVODDetails{}, errors.New("invalid VOD detail cache lifetime")
	}
	if fetchedAt.IsZero() {
		fetchedAt = time.Now().UTC()
	}
	fetchedAt = fetchedAt.UTC().Truncate(time.Millisecond)
	expiresAt := fetchedAt.Add(freshFor).UTC().Truncate(time.Millisecond)
	staleUntil := fetchedAt.Add(staleFor).UTC().Truncate(time.Millisecond)
	details = normalizeVODDetails(details)
	details.TechnicalInfo = technicalInfoWithFreshness(
		details.TechnicalInfo, fetchedAt, fetchedAt.Add(technicalInfoFreshFor), fetchedAt,
	)
	if vodDetailsEmpty(details) {
		return cachedVODDetails{}, ErrEmptyVODDetails
	}
	payload, err := json.Marshal(details)
	if err != nil {
		return cachedVODDetails{}, fmt.Errorf("encode VOD details: %w", err)
	}
	if len(payload) > maximumVODDetailJSONBytes {
		return cachedVODDetails{}, fmt.Errorf("VOD detail JSON exceeds %d bytes", maximumVODDetailJSONBytes)
	}
	hash := sha256.Sum256(payload)
	if err := s.ensureContentIdentities(ctx); err != nil {
		return cachedVODDetails{}, err
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return cachedVODDetails{}, err
	}
	defer tx.Rollback()
	result, err := tx.ExecContext(ctx, `
		INSERT INTO vod_detail_cache(
			media_id, provider_id, source_hash, source_action, details_json, details_hash,
			fetched_at, expires_at, stale_until
		) SELECT m.id, m.provider_id, m.source_hash, 'get_vod_info', ?, ?, ?, ?, ?
		FROM media m
		WHERE m.id=? AND m.provider_id=? AND m.type='MOVIE' AND m.source_hash=?
		ON CONFLICT(media_id) DO UPDATE SET
			provider_id=excluded.provider_id,
			source_hash=excluded.source_hash,
			source_action=excluded.source_action,
			details_json=excluded.details_json,
			details_hash=excluded.details_hash,
			fetched_at=excluded.fetched_at,
			expires_at=excluded.expires_at,
			stale_until=excluded.stale_until
		WHERE excluded.fetched_at>=vod_detail_cache.fetched_at
	`, string(payload), hex.EncodeToString(hash[:]), fetchedAt.UnixMilli(), expiresAt.UnixMilli(),
		staleUntil.UnixMilli(), media.ID, media.ProviderID, media.SourceHash)
	if err != nil {
		return cachedVODDetails{}, err
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return cachedVODDetails{}, err
	}
	var identitiesChanged int64
	if changed > 0 {
		// A newer fetch always updates the cache row, but only a changed
		// effective identity may advance the epoch. The advance logs this
		// movie's work keys before and after, so the next progress reconcile
		// re-checks only progress that may alias either.
		before, err := storedContentIdentities(ctx, tx, media.ID)
		if err != nil {
			return cachedVODDetails{}, err
		}
		identitiesChanged, err = refreshEffectiveVODIdentities(ctx, tx, media.ProviderID, media.ID)
		if err != nil {
			return cachedVODDetails{}, err
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO technical_info_refresh_queue(
				media_id, provider_id, source_hash, due_at, attempt_count, priority, last_attempt_at
			) VALUES(?, ?, ?, ?, 0, 0, ?)
			ON CONFLICT(media_id) DO UPDATE SET
				provider_id=excluded.provider_id,
				source_hash=excluded.source_hash,
				due_at=excluded.due_at,
				attempt_count=0,
				priority=0,
				last_attempt_at=excluded.last_attempt_at
		`, media.ID, media.ProviderID, media.SourceHash,
			fetchedAt.Add(technicalInfoFreshFor).UnixMilli(), fetchedAt.UnixMilli()); err != nil {
			return cachedVODDetails{}, err
		}
		// The epoch row is locked last, as by catalog publication and episode
		// refreshes: a transaction holding it then waits on no other row, so
		// it can never complete a deadlock with them.
		if identitiesChanged > 0 {
			after, err := storedContentIdentities(ctx, tx, media.ID)
			if err != nil {
				return cachedVODDetails{}, err
			}
			if err := bumpContentIdentityEpochFor(ctx, tx, append(before, after...)); err != nil {
				return cachedVODDetails{}, err
			}
		}
	}
	if err := tx.Commit(); err != nil {
		return cachedVODDetails{}, err
	}
	if changed > 0 {
		s.noteRecommendationCatalogChange(nil, []string{media.ID})
	}
	if changed == 0 {
		existing, loadErr := s.CachedVODDetails(ctx, media.ID, media.SourceHash, fetchedAt)
		if loadErr != nil {
			return cachedVODDetails{}, loadErr
		}
		if existing != nil {
			return *existing, nil
		}
		return cachedVODDetails{}, ErrVODDetailTargetNotFound
	}
	if identitiesChanged > 0 {
		s.markContentIdentityChange()
	}
	return cachedVODDetails{
		Details: details, FetchedAt: fetchedAt, ExpiresAt: expiresAt, StaleUntil: staleUntil,
	}, nil
}

// Detail IDs/year are the same effective identity published on media responses.
// Retain those stable facts while their source fingerprint matches, independently
// of the short-lived technical/stream facts in this cache. A changed listing
// fingerprint automatically falls back to its new listing identity.
// It returns how many identities were inserted or changed.
func refreshEffectiveVODIdentities(ctx context.Context, tx *sql.Tx, providerID int64, mediaID string) (int64, error) {
	filter := ""
	var args []any
	if providerID != 0 {
		filter += " AND m.provider_id=?"
		args = append(args, providerID)
	}
	if mediaID != "" {
		filter += " AND m.id=?"
		args = append(args, mediaID)
	}
	rows, err := tx.QueryContext(ctx, `SELECT m.id, m.provider_id, m.type, m.name,
		m.year, m.release_date, m.metadata_json, c.details_json
		FROM media m JOIN vod_detail_cache c ON c.media_id=m.id
			AND c.provider_id=m.provider_id AND c.source_hash=m.source_hash
		WHERE m.type='MOVIE'`+filter+` ORDER BY m.id`, args...)
	if err != nil {
		return 0, err
	}
	var identities []contentIdentity
	for rows.Next() {
		var media Media
		var year sql.NullInt64
		var metadata, raw string
		if err := rows.Scan(&media.ID, &media.ProviderID, &media.Type, &media.Name,
			&year, &media.ReleaseDate, &metadata, &raw); err != nil {
			_ = rows.Close()
			return 0, err
		}
		if year.Valid {
			value := int(year.Int64)
			media.Year = &value
		}
		media.Metadata = parseStringMap(metadata)
		if identity, usable := effectiveVODIdentity(media, raw); usable {
			identities = append(identities, identity)
		}
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return 0, err
	}
	if err := rows.Close(); err != nil {
		return 0, err
	}
	return putContentIdentitiesCountingChanges(ctx, tx, identities)
}

// effectiveVODIdentity is a movie listing's identity with its cached details
// merged in. It reports false for details that cannot be used, in which case
// the listing identity stands.
func effectiveVODIdentity(media Media, rawDetails string) (contentIdentity, bool) {
	var details VODDetails
	if len(rawDetails) > maximumVODDetailJSONBytes || json.Unmarshal([]byte(rawDetails), &details) != nil {
		return contentIdentity{}, false
	}
	mergeVODDetails(&media, details)
	return identityForMedia(media), true
}
