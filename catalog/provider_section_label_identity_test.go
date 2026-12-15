package main

import (
	"database/sql"
	"slices"
	"testing"
	"time"
)

// The owner's My list held both of these production copies (2026-11-06).
func blackBirdCopies() (Media, Media) {
	ids := map[string]string{"tmdb_id": "155537"}
	return versionMedia("13368", "4K-A+ - \u0650\u0650Black Bird", 2022, ids),
		versionMedia("14447", "4K-AR - Black Bird (US)", 2022, ids)
}

func TestProviderSectionLabelCopiesShareTitleKeyAndExactWork(t *testing.T) {
	plus, arabic := blackBirdCopies()
	left, right := identityForMedia(plus), identityForMedia(arabic)
	if left.TitleKey != "black bird" || right.TitleKey != left.TitleKey {
		t.Fatalf("title keys = %q, %q", left.TitleKey, right.TitleKey)
	}
	// The title key alone now groups them; a shared TMDB ID is not required.
	plus.Metadata, arabic.Metadata = nil, nil
	if left, right := identityForMedia(plus), identityForMedia(arabic); !sameExactWork(left, right, []contentIdentity{left, right}) {
		t.Fatalf("copies without external IDs are different works: %+v %+v", left, right)
	}
	signature := func(media Media) string {
		return recommendationEditionSignature(RecommendationWorkFeatures{MediaType: media.Type, Title: media.Name, Year: *media.Year})
	}
	if signature(plus) == "" || signature(plus) != signature(arabic) {
		t.Fatalf("edition signatures = %q, %q", signature(plus), signature(arabic))
	}

	plus, arabic = blackBirdCopies()
	film := func(remote, name string) Media {
		media := versionMedia(remote, name, 0, nil)
		media.Type, media.CategoryRemoteID, media.ID = ContentMovie, "movies", stableMediaID(1, ContentMovie, remote)
		return media
	}
	top, english := film("top", "TOP - Drive-Away Dolls (2024)"), film("en", "EN - Drive-Away Dolls (2024)")
	store := newVersionFixture(t, []Media{plus, arabic, top, english})
	for anchor, want := range map[string]string{plus.ID: arabic.ID, top.ID: english.ID} {
		versions, err := store.SeriesVersions(t.Context(), anchor, true)
		if err != nil {
			t.Fatal(err)
		}
		if len(versions) != 1 || versions[0].ID != want {
			t.Fatalf("other versions of %s = %+v, want %s", anchor, versions, want)
		}
	}
}

// legacyTitleKeys puts a work, its episodes and the progress recorded on them
// back under the key provider-title-v4 derived, as a database written before
// this parser has them.
func legacyTitleKeys(t *testing.T, store *Store, workID, legacyKey string) {
	t.Helper()
	err := withSQLTransaction(t.Context(), store.db, func(tx *sql.Tx) error {
		for _, statement := range []string{
			`UPDATE content_identity_snapshots SET title_key=? WHERE media_id=? OR parent_series_id=?`,
			`UPDATE content_progress_origins SET title_key=? WHERE media_id=? OR parent_series_id=?`,
		} {
			if _, err := tx.ExecContext(t.Context(), statement, legacyKey, workID, workID); err != nil {
				return err
			}
		}
		rows, err := tx.QueryContext(t.Context(), `SELECT subject_id, profile_id, `+progressWorkColumns+`
			FROM content_progress_work_states WHERE media_id=? OR parent_series_id=?`, workID, workID)
		if err != nil {
			return err
		}
		var works []scopedProgressWorkState
		for rows.Next() {
			var subject, profile string
			var mediaID, parentID, mediaType, titleKey, imdb, tmdb, tvdb, eventID string
			var providerID, year, season, episode, position, duration, completed, removed, playedAt, updatedAt, revision int64
			if err := rows.Scan(&subject, &profile, &mediaID, &providerID, &mediaType, &parentID, &titleKey, &year,
				&imdb, &tmdb, &tvdb, &season, &episode, &position, &duration, &completed, &removed, &playedAt,
				&eventID, &updatedAt, &revision); err != nil {
				_ = rows.Close()
				return err
			}
			identity := contentIdentity{MediaID: mediaID, ProviderID: providerID, MediaType: mediaType, ParentSeriesID: parentID,
				TitleKey: legacyKey, Year: int(year), IMDbID: imdb, TMDBID: tmdb, TVDBID: tvdb, Season: int(season), Episode: int(episode)}
			works = append(works, scopedProgressWorkState{Subject: subject, Profile: profile, Work: progressWorkState{
				Identity: identity, State: PlaybackState{MediaID: mediaID, MediaType: mediaType, ParentSeriesID: parentID,
					PositionMS: position, DurationMS: duration, Completed: completed != 0, Removed: removed != 0,
					PlayedAt: time.UnixMilli(playedAt).UTC(), EventID: eventID, UpdatedAt: time.UnixMilli(updatedAt).UTC(), Revision: revision},
			}})
		}
		if err := rows.Close(); err != nil {
			return err
		}
		if _, err := tx.ExecContext(t.Context(), `DELETE FROM content_progress_work_states WHERE media_id=? OR parent_series_id=?`, workID, workID); err != nil {
			return err
		}
		return putProgressWorkStates(t.Context(), tx, works)
	})
	if err != nil {
		t.Fatal(err)
	}
}

func storedTitleKeys(t *testing.T, store *Store, table, workID string) []string {
	t.Helper()
	rows, err := store.db.QueryContext(t.Context(), `SELECT DISTINCT title_key FROM `+table+`
		WHERE media_id=? OR parent_series_id=? ORDER BY title_key`, workID, workID)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var keys []string
	for rows.Next() {
		var key string
		if err := rows.Scan(&key); err != nil {
			t.Fatal(err)
		}
		keys = append(keys, key)
	}
	return keys
}

func TestStartupRederivesTitleKeysAndCarriesProgressWithThem(t *testing.T) {
	plus, _ := blackBirdCopies()
	// No external IDs: only the title key ties this progress to its film.
	dolls := versionMedia("dolls", "TOP - Drive-Away Dolls (2024)", 0, nil)
	dolls.Type, dolls.CategoryRemoteID, dolls.ID = ContentMovie, "movies", stableMediaID(1, ContentMovie, "dolls")
	store := newVersionFixture(t, []Media{plus, dolls})
	episodes := cacheVersionEpisodes(t, store, plus)
	scope := versionScope(t, store, "owner")
	playedAt := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	for _, played := range []struct{ id, event string }{{dolls.ID, "watch-dolls"}, {episodes[0].ID, "watch-black-bird"}} {
		if _, _, err := store.AccountPutProgress(t.Context(), scope, played.id, ProgressMutationRequest{
			PositionMS: 120000, DurationMS: 600000, PlayedAt: playedAt, EventID: played.event,
		}); err != nil {
			t.Fatal(err)
		}
	}
	legacyTitleKeys(t, store, dolls.ID, "top - drive-away dolls")
	legacyTitleKeys(t, store, plus.ID, "4k-a+ - \u0650\u0650black bird")
	if _, err := store.db.ExecContext(t.Context(), `UPDATE content_identity_epoch SET parser_version='provider-title-v4' WHERE id=1`); err != nil {
		t.Fatal(err)
	}
	before := identityEpochForTest(t, store)

	if err := store.refreshContentIdentitiesForParser(t.Context()); err != nil {
		t.Fatal(err)
	}
	for workID, want := range map[string]string{dolls.ID: "drive-away dolls", plus.ID: "black bird"} {
		for _, table := range []string{"content_identity_snapshots", "content_progress_origins", "content_progress_work_states"} {
			if keys := storedTitleKeys(t, store, table, workID); !slices.Equal(keys, []string{want}) {
				t.Fatalf("%s keys of %s = %q, want %q", table, workID, keys, want)
			}
		}
	}
	var version string
	if err := store.db.QueryRowContext(t.Context(), `SELECT parser_version FROM content_identity_epoch WHERE id=1`).Scan(&version); err != nil || version != providerTitleParserVersion {
		t.Fatalf("parser version = %q, %v", version, err)
	}
	after := identityEpochForTest(t, store)
	if after <= before {
		t.Fatalf("identity epoch did not advance: %d -> %d", before, after)
	}
	// Each work state still sits under the key its identity hashes to.
	rows, err := store.db.QueryContext(t.Context(), `SELECT identity_key, `+progressWorkColumns+` FROM content_progress_work_states`)
	if err != nil {
		t.Fatal(err)
	}
	for rows.Next() {
		var key string
		var work progressWorkState
		identity, state := &work.Identity, &work.State
		var completed, removed int
		var played, updated int64
		if err := rows.Scan(&key, &identity.MediaID, &identity.ProviderID, &identity.MediaType, &identity.ParentSeriesID,
			&identity.TitleKey, &identity.Year, &identity.IMDbID, &identity.TMDBID, &identity.TVDBID, &identity.Season,
			&identity.Episode, &state.PositionMS, &state.DurationMS, &completed, &removed, &played, &state.EventID,
			&updated, &state.Revision); err != nil {
			t.Fatal(err)
		}
		if key != progressIdentityKey(*identity) {
			t.Fatalf("work state key %s does not match identity %+v", key, *identity)
		}
	}
	if err := rows.Close(); err != nil {
		t.Fatal(err)
	}

	store.markContentIdentityChange()
	for _, kind := range []string{ContentMovie, ContentSeries} {
		feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: kind, Limit: 30, IncludeLocked: true})
		if err != nil {
			t.Fatal(err)
		}
		if len(feed.Sections) == 0 || len(feed.Sections[0].Items) != 1 || feed.Sections[0].Items[0].Progress == nil ||
			feed.Sections[0].Items[0].Progress.PositionMS != 120000 {
			t.Fatalf("%s continue watching after re-derivation = %+v", kind, feed.Sections)
		}
	}

	// Once per parser version: a second start changes nothing.
	if err := store.refreshContentIdentitiesForParser(t.Context()); err != nil {
		t.Fatal(err)
	}
	if again := identityEpochForTest(t, store); again != after {
		t.Fatalf("second start advanced the identity epoch: %d -> %d", after, again)
	}
}
