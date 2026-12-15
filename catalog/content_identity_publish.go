package main

import (
	"context"
	"database/sql"
)

// contentIdentityChange is one stored identity a catalog publish inserts or
// rewrites. before is nil when no identity was stored for the media ID.
type contentIdentityChange struct {
	before *contentIdentity
	after  contentIdentity
}

// changedIdentities lists the identities on both sides of each change: the
// work keys bumpContentIdentityEpochFor logs must cover where progress may
// alias before the change as well as after it.
func changedIdentities(changes []contentIdentityChange) []contentIdentity {
	identities := make([]contentIdentity, 0, 2*len(changes))
	for _, change := range changes {
		if change.before != nil {
			identities = append(identities, *change.before)
		}
		identities = append(identities, change.after)
	}
	return identities
}

// publishContentIdentities stores the identities of a staged catalog generation
// and returns the rows it changed. Only an inserted or different identity is
// written, so republishing an unchanged catalog writes no identity row.
//
// The stored result is what publication always produced:
//
//   - A movie of the provider with cached details for its current listing
//     fingerprint has its effective detail identity (refreshEffectiveVODIdentities),
//     including a movie this generation is about to remove.
//   - Every other staged movie and series has its listing identity. Publication
//     sets the listing columns and keeps a stored row's episode coordinates.
//   - An episode whose parent series is staged inherits that series' listing
//     identity.
//
// Publication used to write every listing identity, overwrite the movie
// detail identities with them and then restore those: about 1.26M rewritten
// rows an hour for a handful of real changes.
func publishContentIdentities(ctx context.Context, tx *sql.Tx, providerID, generation int64) ([]contentIdentityChange, error) {
	changes, err := publishedMovieIdentityChanges(ctx, tx, providerID, generation)
	if err != nil {
		return nil, err
	}
	listed, err := listedIdentityChanges(ctx, tx, providerID, generation)
	if err != nil {
		return nil, err
	}
	changes = append(changes, listed...)
	if err := writeContentIdentityChanges(ctx, tx, changes); err != nil {
		return nil, err
	}
	// Read after the works are written: a reused ID that stops being an
	// episode no longer inherits a series identity.
	episodes, err := inheritedEpisodeIdentityChanges(ctx, tx, providerID, generation)
	if err != nil {
		return nil, err
	}
	if err := writeContentIdentityChanges(ctx, tx, episodes); err != nil {
		return nil, err
	}
	return append(changes, episodes...), nil
}

func writeContentIdentityChanges(ctx context.Context, tx *sql.Tx, changes []contentIdentityChange) error {
	if len(changes) == 0 {
		return nil
	}
	identities := make([]contentIdentity, len(changes))
	for index, change := range changes {
		identities[index] = change.after
	}
	_, err := putContentIdentitiesCountingChanges(ctx, tx, identities)
	return err
}

// storedIdentityColumns selects the stored identity joined as i, or a missing
// flag of 0 with placeholder values when the media ID has none.
const storedIdentityColumns = `CASE WHEN i.media_id IS NULL THEN 0 ELSE 1 END,
	COALESCE(i.provider_id, 0), COALESCE(i.media_type, ''), COALESCE(i.parent_series_id, ''),
	COALESCE(i.title_key, ''), COALESCE(i.release_year, 0), COALESCE(i.imdb_id, ''),
	COALESCE(i.tmdb_id, ''), COALESCE(i.tvdb_id, ''), COALESCE(i.season_number, -1),
	COALESCE(i.episode_number, -1)`

type storedIdentityScan struct {
	found    int
	identity contentIdentity
}

func (scan *storedIdentityScan) targets() []any {
	i := &scan.identity
	return []any{&scan.found, &i.ProviderID, &i.MediaType, &i.ParentSeriesID, &i.TitleKey, &i.Year,
		&i.IMDbID, &i.TMDBID, &i.TVDBID, &i.Season, &i.Episode}
}

func (scan *storedIdentityScan) stored(mediaID string) *contentIdentity {
	if scan.found == 0 {
		return nil
	}
	identity := scan.identity
	identity.MediaID = mediaID
	return &identity
}

// listedIdentity is what publishing a staged listing identity stores: the
// listing columns over the stored row, or over the schema defaults for a new one.
func listedIdentity(stored *contentIdentity, listing contentIdentity) contentIdentity {
	identity := contentIdentity{MediaID: listing.MediaID, Season: -1, Episode: -1}
	if stored != nil {
		identity = *stored
	}
	identity.ProviderID, identity.MediaType = listing.ProviderID, listing.MediaType
	identity.TitleKey, identity.Year = listing.TitleKey, listing.Year
	identity.IMDbID, identity.TMDBID, identity.TVDBID = listing.IMDbID, listing.TMDBID, listing.TVDBID
	return identity
}

func identityChange(stored *contentIdentity, desired contentIdentity) (contentIdentityChange, bool) {
	if stored != nil && *stored == desired {
		return contentIdentityChange{}, false
	}
	return contentIdentityChange{before: stored, after: desired}, true
}

// publishedMovieIdentityChanges decides every movie of the provider that has
// cached details for its listing fingerprint or a staged listing identity, in
// one statement, so a detail fetch committing meanwhile cannot leave a movie
// to neither rule. It reads the same details refreshEffectiveVODIdentities
// reads on each publish.
func publishedMovieIdentityChanges(ctx context.Context, tx *sql.Tx, providerID, generation int64) ([]contentIdentityChange, error) {
	rows, err := tx.QueryContext(ctx, `SELECT m.id, m.provider_id, m.type, m.name, m.year, m.release_date, m.metadata_json,
		CASE WHEN c.media_id IS NULL THEN 0 ELSE 1 END, COALESCE(c.details_json, ''),
		CASE WHEN s.media_id IS NULL THEN 0 ELSE 1 END, COALESCE(s.provider_id, 0), COALESCE(s.media_type, ''),
		COALESCE(s.title_key, ''), COALESCE(s.release_year, 0), COALESCE(s.imdb_id, ''),
		COALESCE(s.tmdb_id, ''), COALESCE(s.tvdb_id, ''),
		`+storedIdentityColumns+`
		FROM media m
		LEFT JOIN vod_detail_cache c ON c.media_id=m.id AND c.provider_id=m.provider_id AND c.source_hash=m.source_hash
		LEFT JOIN staged_content_identities s ON s.provider_id=? AND s.generation=? AND s.media_id=m.id
		LEFT JOIN content_identity_snapshots i ON i.media_id=m.id
		WHERE m.type='MOVIE' AND m.provider_id=? AND (c.media_id IS NOT NULL OR s.media_id IS NOT NULL)
		ORDER BY m.id`, providerID, generation, providerID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var changes []contentIdentityChange
	for rows.Next() {
		var media Media
		var year sql.NullInt64
		var metadata, details string
		var cached, staged int
		var listing contentIdentity
		var stored storedIdentityScan
		targets := []any{&media.ID, &media.ProviderID, &media.Type, &media.Name, &year, &media.ReleaseDate, &metadata,
			&cached, &details, &staged, &listing.ProviderID, &listing.MediaType, &listing.TitleKey, &listing.Year,
			&listing.IMDbID, &listing.TMDBID, &listing.TVDBID}
		if err := rows.Scan(append(targets, stored.targets()...)...); err != nil {
			return nil, err
		}
		if year.Valid {
			value := int(year.Int64)
			media.Year = &value
		}
		media.Metadata = parseStringMap(metadata)
		listing.MediaID = media.ID
		current := stored.stored(media.ID)
		var desired contentIdentity
		decided := false
		if cached != 0 {
			desired, decided = effectiveVODIdentity(media, details)
		}
		if !decided && staged != 0 {
			desired, decided = listedIdentity(current, listing), true
		}
		if !decided {
			continue // unusable details of a movie leaving the catalog: left as stored
		}
		if change, changed := identityChange(current, desired); changed {
			changes = append(changes, change)
		}
	}
	return changes, rows.Err()
}

// listedIdentityChanges returns the staged listing identities that differ from
// the stored ones, except movies publishedMovieIdentityChanges decides. The
// publish holds every staged media row, so the two sets cannot shift between
// the statements.
func listedIdentityChanges(ctx context.Context, tx *sql.Tx, providerID, generation int64) ([]contentIdentityChange, error) {
	rows, err := tx.QueryContext(ctx, `SELECT s.media_id, s.provider_id, s.media_type, s.title_key, s.release_year,
		s.imdb_id, s.tmdb_id, s.tvdb_id, `+storedIdentityColumns+`
		FROM staged_content_identities s
		LEFT JOIN content_identity_snapshots i ON i.media_id=s.media_id
		WHERE s.provider_id=? AND s.generation=?
			AND (i.media_id IS NULL OR i.provider_id<>s.provider_id OR i.media_type<>s.media_type
				OR i.title_key<>s.title_key OR i.release_year<>s.release_year OR i.imdb_id<>s.imdb_id
				OR i.tmdb_id<>s.tmdb_id OR i.tvdb_id<>s.tvdb_id)
			AND NOT EXISTS(SELECT 1 FROM media m WHERE m.id=s.media_id AND m.type='MOVIE' AND m.provider_id=?)
		ORDER BY s.media_id`, providerID, generation, providerID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var changes []contentIdentityChange
	for rows.Next() {
		var listing contentIdentity
		var stored storedIdentityScan
		targets := []any{&listing.MediaID, &listing.ProviderID, &listing.MediaType, &listing.TitleKey, &listing.Year,
			&listing.IMDbID, &listing.TMDBID, &listing.TVDBID}
		if err := rows.Scan(append(targets, stored.targets()...)...); err != nil {
			return nil, err
		}
		current := stored.stored(listing.MediaID)
		if change, changed := identityChange(current, listedIdentity(current, listing)); changed {
			changes = append(changes, change)
		}
	}
	return changes, rows.Err()
}

// inheritedEpisodeIdentityChanges returns the stored episodes of staged series
// whose inherited series identity differs from that series' listing identity.
// Their coordinates are kept.
func inheritedEpisodeIdentityChanges(ctx context.Context, tx *sql.Tx, providerID, generation int64) ([]contentIdentityChange, error) {
	rows, err := tx.QueryContext(ctx, `SELECT e.media_id, e.provider_id, e.media_type, e.parent_series_id,
		e.title_key, e.release_year, e.imdb_id, e.tmdb_id, e.tvdb_id, e.season_number, e.episode_number,
		s.title_key, s.release_year, s.imdb_id, s.tmdb_id, s.tvdb_id
		FROM content_identity_snapshots e
		JOIN staged_content_identities s ON s.provider_id=? AND s.generation=? AND s.media_id=e.parent_series_id
		WHERE e.media_type='EPISODE' AND (e.title_key<>s.title_key OR e.release_year<>s.release_year
			OR e.imdb_id<>s.imdb_id OR e.tmdb_id<>s.tmdb_id OR e.tvdb_id<>s.tvdb_id)
		ORDER BY e.media_id`, providerID, generation)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var changes []contentIdentityChange
	for rows.Next() {
		var before, series contentIdentity
		if err := rows.Scan(&before.MediaID, &before.ProviderID, &before.MediaType, &before.ParentSeriesID,
			&before.TitleKey, &before.Year, &before.IMDbID, &before.TMDBID, &before.TVDBID, &before.Season, &before.Episode,
			&series.TitleKey, &series.Year, &series.IMDbID, &series.TMDBID, &series.TVDBID); err != nil {
			return nil, err
		}
		after := before
		after.TitleKey, after.Year = series.TitleKey, series.Year
		after.IMDbID, after.TMDBID, after.TVDBID = series.IMDbID, series.TMDBID, series.TVDBID
		if change, changed := identityChange(&before, after); changed {
			changes = append(changes, change)
		}
	}
	return changes, rows.Err()
}
