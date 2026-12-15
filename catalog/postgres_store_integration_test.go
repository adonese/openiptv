package main

import (
	"context"
	"database/sql"
	"flag"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"testing"
	"time"
)

var (
	postgresIntegrationMainURL = flag.String(
		"postgres-integration-main-url", "", "explicit PostgreSQL main rehearsal database URL",
	)
	postgresIntegrationArchiveURL = flag.String(
		"postgres-integration-archive-url", "", "explicit PostgreSQL archive rehearsal database URL",
	)
)

var rehearsalDatabaseName = regexp.MustCompile(`^iptv_catalog(?:_archive)?_(?:integration_)?rehearsal(?:_[0-9]{8})?$`)

func TestPostgresStoreIntegration(t *testing.T) {
	if *postgresIntegrationMainURL == "" || *postgresIntegrationArchiveURL == "" {
		t.Skip("PostgreSQL rehearsal URLs were not supplied")
	}
	resetPostgresRehearsal(t, *postgresIntegrationMainURL)
	resetPostgresRehearsal(t, *postgresIntegrationArchiveURL)

	mainURL := postgresURLWithParameter(t, *postgresIntegrationMainURL, "lock_timeout", "100ms")
	store, err := OpenStore(mainURL, *postgresIntegrationArchiveURL)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })

	assertPostgresMigrationVersion(t, store.db, 56)
	assertPostgresMigrationVersion(t, store.archive, 1)
	t.Run("invalid TMDB identity repair", func(t *testing.T) { assertPostgresTMDBIdentityRepair(t, store) })
	if err := store.db.PingContext(t.Context()); err != nil {
		t.Fatalf("application pool was closed by golang-migrate: %v", err)
	}

	provider, err := store.EnsureProvider(t.Context(), Config{
		ProviderName: "rehearsal", UpstreamBaseURL: "https://provider.example", UserAgent: "integration-test",
	})
	if err != nil || provider.ID != defaultProviderID {
		t.Fatalf("EnsureProvider = %#v, %v", provider, err)
	}
	assertPostgresCatalogAccess(t, store)
	assertPostgresTenantIsolation(t, store, Config{DatabaseURL: mainURL, ArchiveDatabaseURL: *postgresIntegrationArchiveURL})
	assertPostgresArchiveDeliveryKeyTyping(t, store)
	runID, err := store.StartSyncRun(t.Context(), "postgres-integration")
	if err != nil {
		t.Fatal(err)
	}
	if err := store.FinishSyncRun(t.Context(), runID, "success", "", CountSet{}); err != nil {
		t.Fatal(err)
	}

	queued, inserted, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "integration", DedupKey: "one", Input: map[string]string{"value": "ok"},
		AlgorithmVersion: "v1", RunAfter: time.Now().UTC(),
	})
	if err != nil || !inserted {
		t.Fatalf("EnqueueWorkflowJob = %#v, inserted=%t, err=%v", queued, inserted, err)
	}
	claimed, err := store.ClaimWorkflowJob(t.Context(), "integration-worker", nil, time.Minute, time.Now().UTC())
	if err != nil || claimed == nil || claimed.ID != queued.ID {
		t.Fatalf("ClaimWorkflowJob = %#v, err=%v", claimed, err)
	}
	if err := store.CompleteWorkflowJob(
		t.Context(), claimed.ID, claimed.LeaseOwner, claimed.LeaseToken, time.Now().UTC(),
	); err != nil {
		t.Fatal(err)
	}
	assertPostgresSkipLockedClaim(t, store)
	assertPostgresLockTimeoutClassification(t, store)
	assertPostgresProgressLockTimeoutAPI(t, store)
	assertPostgresAccountSubtitlePreferences(t, store)
	assertPostgresAccountHiddenChannels(t, store)
	assertPostgresStreamObservations(t, store)
	assertPostgresAccountCompletedEpisodeContinuation(t, store)
	assertPostgresRecommendationEngagement(t, store)
	assertPostgresProgressTombstoneRecovery(t, store, mainURL)

	assertPostgresMediaSearch(t, store)
	assertAccountSearchHistory(t, store)
	assertPostgresEpisodeMetadata(t, store)

	// A second initialization proves the embedded migration is idempotent and
	// that the first migration run did not corrupt or strand the database pool.
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	store, err = OpenStore(*postgresIntegrationMainURL, *postgresIntegrationArchiveURL)
	if err != nil {
		t.Fatalf("idempotent OpenStore: %v", err)
	}
}

func assertPostgresCatalogAccess(t *testing.T, store *Store) {
	t.Helper()
	service := NewService(Config{AdminToken: "rehearsal-admin"}, store)
	defer service.Close()
	service.accountVerifier = catalogVerifierMap{
		"rehearsal-owner": {Subject: "postgres-catalog-owner"},
		"rehearsal-other": {Subject: "postgres-catalog-other"},
	}
	handler := service.Routes()
	for _, token := range []string{"rehearsal-owner", "rehearsal-other"} {
		response := performAccountRequest(handler, http.MethodGet, "/v1/media", "", token)
		if response.Code != http.StatusForbidden {
			t.Fatalf("PostgreSQL ungranted catalog response=%d %s", response.Code, response.Body.String())
		}
	}
	if err := store.SetAccountCatalogAccess(t.Context(), "postgres-catalog-owner", true); err != nil {
		t.Fatal(err)
	}
	allowed := performAccountRequest(handler, http.MethodGet, "/v1/media", "", "rehearsal-owner")
	if allowed.Code != http.StatusOK {
		t.Fatalf("PostgreSQL granted catalog response=%d %s", allowed.Code, allowed.Body.String())
	}
	denied := performAccountRequest(handler, http.MethodGet, "/v1/me/home", "", "rehearsal-other")
	if denied.Code != http.StatusForbidden {
		t.Fatalf("PostgreSQL cross-user home response=%d %s", denied.Code, denied.Body.String())
	}
	if err := store.SetAccountCatalogAccess(t.Context(), "postgres-catalog-owner", false); err != nil {
		t.Fatal(err)
	}
	denied = performAccountRequest(handler, http.MethodGet, "/v1/media", "", "rehearsal-owner")
	if denied.Code != http.StatusForbidden {
		t.Fatalf("PostgreSQL revoked catalog response=%d %s", denied.Code, denied.Body.String())
	}
}

func assertPostgresTenantIsolation(t *testing.T, rootStore *Store, cfg Config) {
	t.Helper()
	const providerID = "owned-xtream-provider"
	var opened []*Store
	var schemas []string
	defer func() {
		for _, store := range opened {
			_ = store.Close()
		}
		for _, schema := range schemas {
			_, _ = rootStore.db.Exec(`DROP SCHEMA IF EXISTS "` + schema + `" CASCADE`)
			_, _ = rootStore.archive.Exec(`DROP SCHEMA IF EXISTS "` + schema + `_archive" CASCADE`)
		}
	}()
	for _, subject := range []string{"tenant-alice", "tenant-bob"} {
		schema, err := tenantSchemaName(subject, providerID)
		if err != nil {
			t.Fatal(err)
		}
		// resetPostgresRehearsal verifies the dedicated rehearsal database name;
		// tenant namespaces must also be reset between repeated rehearsal runs.
		if _, err := rootStore.db.Exec(`DROP SCHEMA IF EXISTS "` + schema + `" CASCADE`); err != nil {
			t.Fatal(err)
		}
		if _, err := rootStore.archive.Exec(`DROP SCHEMA IF EXISTS "` + schema + `_archive" CASCADE`); err != nil {
			t.Fatal(err)
		}
		schemas = append(schemas, schema)
		store, actual, err := openTenantStore(t.Context(), cfg, rootStore, subject, providerID)
		if err != nil {
			t.Fatalf("open isolated PostgreSQL tenant %q: %v", subject, err)
		}
		opened = append(opened, store)
		if actual != schema {
			t.Fatalf("namespace=%q want=%q", actual, schema)
		}
		provider, err := store.EnsureProvider(t.Context(), Config{ProviderName: subject, UpstreamBaseURL: "https://" + subject + ".invalid"})
		if err != nil {
			t.Fatal(err)
		}
		_, err = store.ReplaceCatalog(t.Context(), provider, 1, nil, func(writer *CatalogTx) error {
			return writer.UpsertMedia(t.Context(), Media{ID: stableMediaID(provider.ID, ContentMovie, "same-remote-id"), RemoteID: "same-remote-id", Type: ContentMovie, Name: subject + " movie", StreamURL: "https://" + subject + ".invalid/movie/own/secret/1.mp4"})
		})
		if err != nil {
			t.Fatal(err)
		}
		if err := store.SetAccountCatalogAccess(t.Context(), subject, true); err != nil {
			t.Fatal(err)
		}
		if err := store.completeManagedSourceRevision(t.Context(), 3, true); err != nil {
			t.Fatal(err)
		}
	}
	mediaID := stableMediaID(defaultProviderID, ContentMovie, "same-remote-id")
	for index, subject := range []string{"tenant-alice", "tenant-bob"} {
		items, _, _, err := opened[index].ListMedia(t.Context(), ListMediaOptions{Query: "tenant", Limit: 10})
		if err != nil || len(items) != 1 || items[0].Name != subject+" movie" {
			t.Fatalf("tenant %q ParadeDB search=%v err=%v", subject, searchResultNames(items), err)
		}
		media, err := opened[index].MediaByID(t.Context(), mediaID)
		if err != nil || media == nil || media.Name != subject+" movie" || !strings.Contains(media.StreamURL, subject+".invalid") {
			t.Fatalf("tenant %q media=%+v err=%v", subject, media, err)
		}
		other := "tenant-bob"
		if index == 1 {
			other = "tenant-alice"
		}
		if access, err := opened[index].AccountHasCatalogAccess(t.Context(), other); err != nil || access {
			t.Fatalf("tenant %q inherited %q grant=%t err=%v", subject, other, access, err)
		}
		// Missing relations must raise undefined_table, even when public owns
		// that name: no fallback can expose the old operator's catalog.
		if _, err := opened[index].db.Exec(`CREATE TABLE tenant_probe(value TEXT); INSERT INTO tenant_probe VALUES('isolated')`); err != nil {
			t.Fatal(err)
		}
	}
	var publicMedia int
	if err := rootStore.db.QueryRow(`SELECT COUNT(*) FROM media WHERE id=?`, mediaID).Scan(&publicMedia); err != nil || publicMedia != 0 {
		t.Fatalf("tenant media leaked into root count=%d err=%v", publicMedia, err)
	}
	if _, err := rootStore.db.Exec(`CREATE TABLE tenant_root_only(value TEXT); INSERT INTO tenant_root_only VALUES('private')`); err != nil {
		t.Fatal(err)
	}
	defer rootStore.db.Exec(`DROP TABLE tenant_root_only`)
	if _, err := opened[0].db.Exec(`SELECT * FROM tenant_root_only`); err == nil {
		t.Fatal("tenant read a public-only table through search_path fallback")
	}
	if err := opened[0].Close(); err != nil {
		t.Fatal(err)
	}
	reopened, _, err := openTenantStore(t.Context(), cfg, rootStore, "tenant-alice", providerID)
	if err != nil {
		t.Fatalf("reopen tenant: %v", err)
	}
	opened = append(opened, reopened)
	media, err := reopened.MediaByID(t.Context(), mediaID)
	if err != nil || media == nil || media.Name != "tenant-alice movie" {
		t.Fatalf("reopened tenant data=%+v err=%v", media, err)
	}
	if revision, err := reopened.managedSourceRevision(t.Context()); err != nil || revision != 3 {
		t.Fatalf("reopened tenant source revision=%d err=%v", revision, err)
	}
}

func assertPostgresRecommendationEngagement(t *testing.T, store *Store) {
	t.Helper()
	const mediaID = "integration:movie:engagement"
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(id, provider_id, remote_id, type, name, stream_url, generation, created_at, updated_at, last_seen_at)
		VALUES(?, ?, 'engagement', 'MOVIE', 'Engagement (2024)', '', 1, ?, ?, ?)
	`, mediaID, defaultProviderID, now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(t.Context(), "postgres-engagement-viewer")
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, mediaID, ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 100_000, Completed: true,
		PlayedAt: now, EventID: "postgres-engagement-completion",
	}); err != nil {
		t.Fatal(err)
	}
	engaged, err := loadEngagedRecommendationSubjects(t.Context(), store.db, feedOptions{
		ProfileID: scope.StorageProfileID, AccountScope: &scope,
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, found := engaged[mediaID]; !found {
		t.Fatal("completed PostgreSQL playback was not excluded")
	}
	if _, err := store.loadRecentRecommendationCounts(t.Context(), scope.StorageProfileID, now); err != nil {
		t.Fatal(err)
	}
}

func assertPostgresAccountCompletedEpisodeContinuation(t *testing.T, store *Store) {
	t.Helper()
	const seriesID = "integration:series:account-continuation"
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url,
			generation, created_at, updated_at, last_seen_at
		) VALUES(?, ?, 'account-continuation', 'SERIES', 'Account Continuation', '', 1, ?, ?, ?)
	`, seriesID, defaultProviderID, now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	duration := int64(2_400_000)
	series := Media{
		ID: seriesID, ProviderID: defaultProviderID, RemoteID: "account-continuation",
		Type: ContentSeries, Name: "Account Continuation",
	}
	episodes := []Episode{
		{ID: "integration:episode:account-continuation-1", ProviderID: defaultProviderID,
			SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: 1,
			Name: "First", StreamURL: "https://stream.invalid/account-continuation-1", DurationMS: &duration},
		{ID: "integration:episode:account-continuation-2", ProviderID: defaultProviderID,
			SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: 2,
			Name: "Second", StreamURL: "https://stream.invalid/account-continuation-2", DurationMS: &duration},
	}
	if err := store.CacheEpisodes(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(t.Context(), "postgres-account-continuation")
	if err != nil {
		t.Fatal(err)
	}
	if _, applied, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 2_300_000, DurationMS: duration, Completed: true,
		PlayedAt: now, EventID: "postgres-account-episode-complete",
	}); err != nil || !applied {
		t.Fatalf("completed account episode applied=%t err=%v", applied, err)
	}
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{Limit: 10})
	if err != nil {
		t.Fatalf("PostgreSQL account continuation: %v", err)
	}
	if len(feed.Sections) != 1 || len(feed.Sections[0].Items) != 1 ||
		feed.Sections[0].Items[0].ContinuationType != ContinuationTypeNext ||
		feed.Sections[0].Items[0].Episode == nil ||
		feed.Sections[0].Items[0].Episode.ID != episodes[1].ID {
		t.Fatalf("PostgreSQL account continuation feed=%+v", feed)
	}
}

func assertPostgresProgressTombstoneRecovery(t *testing.T, store *Store, databaseURL string) {
	t.Helper()
	var schemaVersion int
	if err := store.db.QueryRowContext(t.Context(), `SELECT version FROM schema_migrations`).Scan(&schemaVersion); err != nil {
		t.Fatal(err)
	}
	if schemaVersion != progressTombstoneRecoverySchemaVersion {
		t.Logf("skipping one-time schema-v%d recovery rehearsal on schema v%d",
			progressTombstoneRecoverySchemaVersion, schemaVersion)
		return
	}
	playedAt := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond).UnixMilli()
	for _, source := range []struct {
		mediaID string
		eventID string
	}{
		{mediaID: "postgres-recovery-a", eventID: "postgres-source-a"},
		{mediaID: "postgres-recovery-b", eventID: "postgres-source-b"},
		{mediaID: "postgres-intentional-remove", eventID: "postgres-source-intentional"},
	} {
		insertLegacyPlaybackForMigration(t, store, source.mediaID, source.eventID, playedAt)
	}
	const owner = "postgres-progress-recovery-owner"
	const migrationID = "postgres-progress-recovery"
	if _, err := store.RunDefaultOwnerMigration(t.Context(), DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: migrationID,
		OwnerSubject: owner, ServiceStoppedConfirmed: true,
	}); err != nil {
		t.Fatal(err)
	}
	scope := AccountScope{Subject: owner, ProfileID: defaultProfileID, StorageProfileID: defaultProfileID}
	for _, removal := range []struct {
		mediaID string
		eventID string
		when    int64
	}{
		{mediaID: "postgres-recovery-a", eventID: "zz-postgres-remove-a", when: playedAt},
		{mediaID: "postgres-recovery-b", eventID: "zz-postgres-remove-b", when: playedAt},
		{mediaID: "postgres-intentional-remove", eventID: "zz-postgres-remove-intentional", when: playedAt + 1},
	} {
		state, applied, err := store.AccountRemoveProgress(t.Context(), scope, removal.mediaID, RemoveProgressRequest{
			PlayedAt: time.UnixMilli(removal.when).UTC(), EventID: removal.eventID,
		})
		if err != nil || !applied || !state.Removed {
			t.Fatalf("PostgreSQL recovery fixture state=%+v applied=%t err=%v", state, applied, err)
		}
	}
	options := ProgressTombstoneRecoveryOptions{
		Action: progressTombstoneRecoveryActionDryRun, MigrationID: migrationID,
		OwnerSubject: owner, ExpectedCount: 2,
		ServiceStoppedConfirmed: true, BackupVerified: true,
	}
	dryRunStore, err := OpenProgressTombstoneRecoveryStore(databaseURL, true)
	if err != nil {
		t.Fatal(err)
	}
	dryRun, err := dryRunStore.RunProgressTombstoneRecovery(t.Context(), options)
	if closeErr := dryRunStore.Close(); err == nil && closeErr != nil {
		err = closeErr
	}
	if err != nil || dryRun.CandidateCount != 2 || !dryRun.ReadyForApply {
		t.Fatalf("PostgreSQL recovery dry-run=%+v err=%v", dryRun, err)
	}
	options.Action = progressTombstoneRecoveryActionApply
	options.ExpectedDigest = dryRun.CandidateDigest
	applyStore, err := OpenProgressTombstoneRecoveryStore(databaseURL, false)
	if err != nil {
		t.Fatal(err)
	}
	applied, err := applyStore.RunProgressTombstoneRecovery(t.Context(), options)
	if closeErr := applyStore.Close(); err == nil && closeErr != nil {
		err = closeErr
	}
	if err != nil || applied.AppliedCount != 2 || applied.RemainingCandidates != 0 {
		t.Fatalf("PostgreSQL recovery apply=%+v err=%v", applied, err)
	}
}

func assertPostgresAccountSubtitlePreferences(t *testing.T, store *Store) {
	t.Helper()
	const mediaID = "integration:movie:subtitle-preference"
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url,
			generation, created_at, updated_at, last_seen_at
		) VALUES(?, ?, 'subtitle-preference', 'MOVIE', 'Subtitle Preference',
			'https://stream.invalid/subtitle-preference', 1, ?, ?, ?)
	`, mediaID, defaultProviderID, now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(t.Context(), "postgres-subtitle-account")
	if err != nil {
		t.Fatal(err)
	}
	request := SubtitlePreferencePutRequest{
		Selection: openSubtitlesTestSelection(), DelayMS: 125,
		ChangedAt: now, EventID: "postgres-subtitle-put",
	}
	preference, applied, err := store.PutAccountSubtitlePreference(t.Context(), scope, mediaID, request)
	if err != nil || !applied || preference.Selection.OpenSubtitles == nil ||
		preference.Selection.OpenSubtitles.FileID != 4201 {
		t.Fatalf("PostgreSQL subtitle preference=%+v applied=%t err=%v", preference, applied, err)
	}
	preference, applied, err = store.PutAccountSubtitlePreference(t.Context(), scope, mediaID, request)
	if err != nil || applied || preference.Revision != 1 {
		t.Fatalf("PostgreSQL subtitle replay=%+v applied=%t err=%v", preference, applied, err)
	}
	preference, applied, err = store.RemoveAccountSubtitlePreference(t.Context(), scope, mediaID,
		SubtitlePreferenceDeleteRequest{ChangedAt: now.Add(time.Second), EventID: "postgres-subtitle-delete"})
	if err != nil || !applied || !preference.Removed || preference.DelayMS != 125 {
		t.Fatalf("PostgreSQL subtitle tombstone=%+v applied=%t err=%v", preference, applied, err)
	}
	var preferenceRows, eventRows, mediaForeignKeys int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM account_subtitle_preferences
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, mediaID).Scan(&preferenceRows); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM account_subtitle_preference_events
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, mediaID).Scan(&eventRows); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*)
		FROM pg_constraint
		WHERE conrelid='account_subtitle_preferences'::regclass
			AND confrelid='media'::regclass
	`).Scan(&mediaForeignKeys); err != nil {
		t.Fatal(err)
	}
	if preferenceRows != 1 || eventRows != 2 || mediaForeignKeys != 0 {
		t.Fatalf("PostgreSQL subtitle schema rows preference=%d events=%d media_fk=%d",
			preferenceRows, eventRows, mediaForeignKeys)
	}
}

func assertPostgresAccountHiddenChannels(t *testing.T, store *Store) {
	t.Helper()
	const mediaID = "integration:live:hidden-channel"
	const olderMediaID = "integration:live:hidden-channel-older"
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url,
			generation, created_at, updated_at, last_seen_at
		) VALUES(?, ?, 'hidden-channel', 'LIVE', 'Hidden Channel',
			'https://stream.invalid/hidden-channel', 1, ?, ?, ?)
	`, mediaID, defaultProviderID, now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url,
			generation, created_at, updated_at, last_seen_at
		) VALUES(?, ?, 'hidden-channel-older', 'LIVE', 'Older Hidden Channel',
			'https://stream.invalid/hidden-channel-older', 1, ?, ?, ?)
	`, olderMediaID, defaultProviderID, now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(t.Context(), "postgres-hidden-channel-account")
	if err != nil {
		t.Fatal(err)
	}
	request := HiddenChannelMutationRequest{ChangedAt: now, EventID: "postgres-hidden-channel-put"}
	state, applied, err := store.PutAccountHiddenChannel(t.Context(), scope, mediaID, request)
	if err != nil || !applied || !state.Hidden || state.Revision != 1 {
		t.Fatalf("PostgreSQL hidden channel=%+v applied=%t err=%v", state, applied, err)
	}
	state, applied, err = store.PutAccountHiddenChannel(t.Context(), scope, mediaID, request)
	if err != nil || applied || !state.Hidden || state.Revision != 1 {
		t.Fatalf("PostgreSQL hidden replay=%+v applied=%t err=%v", state, applied, err)
	}
	state, applied, err = store.RemoveAccountHiddenChannel(t.Context(), scope, mediaID,
		HiddenChannelMutationRequest{
			ChangedAt: now.Add(time.Second), EventID: "postgres-hidden-channel-delete",
		})
	if err != nil || !applied || state.Hidden || state.Revision != 2 {
		t.Fatalf("PostgreSQL hidden tombstone=%+v applied=%t err=%v", state, applied, err)
	}
	if _, applied, err := store.PutAccountHiddenChannel(t.Context(), scope, olderMediaID,
		HiddenChannelMutationRequest{
			ChangedAt: now.Add(-time.Second), EventID: "postgres-hidden-channel-older",
		}); err != nil || !applied {
		t.Fatalf("PostgreSQL older hidden state applied=%t err=%v", applied, err)
	}
	firstPage, nextCursor, err := store.AccountHiddenChannelsPage(
		t.Context(), scope, 1, accountHiddenChannelCursor{},
	)
	if err != nil || len(firstPage) != 1 || firstPage[0].MediaID != mediaID || nextCursor == "" {
		t.Fatalf("PostgreSQL hidden first page=%+v next=%q err=%v", firstPage, nextCursor, err)
	}
	cursor, err := parseAccountHiddenChannelCursor(nextCursor, scope)
	if err != nil {
		t.Fatal(err)
	}
	secondPage, finalCursor, err := store.AccountHiddenChannelsPage(t.Context(), scope, 1, cursor)
	if err != nil || len(secondPage) != 1 || secondPage[0].MediaID != olderMediaID || finalCursor != "" {
		t.Fatalf("PostgreSQL hidden second page=%+v next=%q err=%v", secondPage, finalCursor, err)
	}
	var stateRows, eventRows, mediaForeignKeys int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM account_hidden_channels
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, mediaID).Scan(&stateRows); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM account_hidden_channel_events
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, mediaID).Scan(&eventRows); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*)
		FROM pg_constraint
		WHERE conrelid='account_hidden_channels'::regclass
			AND confrelid='media'::regclass
	`).Scan(&mediaForeignKeys); err != nil {
		t.Fatal(err)
	}
	if stateRows != 1 || eventRows != 2 || mediaForeignKeys != 0 {
		t.Fatalf("PostgreSQL hidden schema rows state=%d events=%d media_fk=%d",
			stateRows, eventRows, mediaForeignKeys)
	}
}

func assertPostgresArchiveDeliveryKeyTyping(t *testing.T, store *Store) {
	t.Helper()
	tx, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	now := time.Now().UTC().UnixMilli()
	if _, err := tx.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url,
			generation, created_at, updated_at, last_seen_at
		) VALUES('integration:archive:key', ?, 'archive-key', 'MOVIE', 'Archive Key',
			'https://stream.invalid/archive-key', 1, ?, ?, ?)
	`, defaultProviderID, now, now, now); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.ExecContext(t.Context(), `
		INSERT INTO categories(provider_id, remote_id, type, name, generation, updated_at)
		VALUES(?, 'archive-key', 'MOVIE', 'Archive Key', 1, ?)
	`, defaultProviderID, now); err != nil {
		t.Fatal(err)
	}
	media, categories, err := enqueueRemovedArchives(
		t.Context(), tx, defaultProviderID, 730, now,
	)
	if err != nil {
		t.Fatal(err)
	}
	if media != 1 || categories != 1 {
		t.Fatalf("archive-key enqueue media=%d categories=%d", media, categories)
	}
}

func assertPostgresProgressLockTimeoutAPI(t *testing.T, store *Store) {
	t.Helper()
	const mediaID = "integration:movie:lock-timeout"
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(),
		`UPDATE providers SET generation=1, updated_at=? WHERE id=?`, now.UnixMilli(), defaultProviderID,
	); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url, duration_ms,
			generation, created_at, updated_at, last_seen_at
		) VALUES(?, ?, ?, 'MOVIE', 'Lock Timeout', 'https://stream.invalid/lock-timeout', 60000, 1, ?, ?, ?)
	`, mediaID, defaultProviderID, "lock-timeout", now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	assertPostgresCatalogStatusCounts(t, store, 1, 1, 0, 0)
	if err := store.UpdateCheck(t.Context(), mediaID, Health{Status: "warning"}); err != nil {
		t.Fatal(err)
	}
	assertPostgresCatalogStatusCounts(t, store, 1, 0, 1, 0)
	if err := store.UpdateCheck(t.Context(), mediaID, Health{Status: "ok"}); err != nil {
		t.Fatal(err)
	}
	assertPostgresCatalogStatusCounts(t, store, 1, 0, 0, 1)
	if _, err := store.db.ExecContext(t.Context(), `DELETE FROM stream_checks WHERE media_id=?`, mediaID); err != nil {
		t.Fatal(err)
	}
	assertPostgresCatalogStatusCounts(t, store, 1, 1, 0, 0)
	if _, _, err := store.PutProgress(t.Context(), mediaID, ProgressMutationRequest{
		PositionMS: 1, DurationMS: 60000, PlayedAt: now, EventID: "integration-lock-initial",
	}); err != nil {
		t.Fatal(err)
	}

	locker, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer locker.Rollback()
	var locked string
	if err := locker.QueryRowContext(t.Context(),
		`SELECT media_id FROM playback_progress WHERE media_id=? FOR UPDATE`, mediaID,
	).Scan(&locked); err != nil {
		t.Fatal(err)
	}

	service := NewService(withLegacyPersonalizationForTest(Config{}), store)
	defer service.Close()
	body := `{"position_ms":1000,"duration_ms":60000,"completed":false,"played_at":"` +
		now.Add(time.Second).Format(time.RFC3339Nano) + `","event_id":"integration-lock-retry"}`
	request := httptest.NewRequest(http.MethodPut, "/v1/progress/"+mediaID, strings.NewReader(body))
	request.SetBasicAuth("household", "read-secret")
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, request)
	if response.Code != http.StatusServiceUnavailable || response.Header().Get("Retry-After") != "1" {
		t.Fatalf("locked progress response = %d headers=%v body=%s", response.Code, response.Header(), response.Body.String())
	}
	if err := locker.Rollback(); err != nil {
		t.Fatal(err)
	}

	retry := httptest.NewRequest(http.MethodPut, "/v1/progress/"+mediaID, strings.NewReader(body))
	retry.SetBasicAuth("household", "read-secret")
	retryResponse := httptest.NewRecorder()
	service.Routes().ServeHTTP(retryResponse, retry)
	if retryResponse.Code != http.StatusOK {
		t.Fatalf("progress retry response = %d body=%s", retryResponse.Code, retryResponse.Body.String())
	}
}

func assertPostgresCatalogStatusCounts(
	t *testing.T,
	store *Store,
	movies, unknown, warning, ok int64,
) {
	t.Helper()
	counts, health, err := store.Counts(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if counts["MOVIE"] != movies || health["unknown"] != unknown ||
		health["warning"] != warning || health["ok"] != ok {
		t.Fatalf("catalog status counts=%v health=%v", counts, health)
	}
}

func postgresURLWithParameter(t *testing.T, raw, name, value string) string {
	t.Helper()
	parsed, err := url.Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	query := parsed.Query()
	query.Set(name, value)
	parsed.RawQuery = query.Encode()
	return parsed.String()
}

func assertPostgresSkipLockedClaim(t *testing.T, store *Store) {
	t.Helper()
	now := time.Now().UTC()
	first, inserted, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "integration-skip-locked", DedupKey: "first", Input: map[string]string{"job": "first"},
		AlgorithmVersion: "v1", RunAfter: now,
	})
	if err != nil || !inserted {
		t.Fatalf("enqueue first SKIP LOCKED job: inserted=%t err=%v", inserted, err)
	}
	second, inserted, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "integration-skip-locked", DedupKey: "second", Input: map[string]string{"job": "second"},
		AlgorithmVersion: "v1", RunAfter: now,
	})
	if err != nil || !inserted {
		t.Fatalf("enqueue second SKIP LOCKED job: inserted=%t err=%v", inserted, err)
	}

	locker, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer locker.Rollback()
	var lockedID int64
	if err := locker.QueryRowContext(t.Context(),
		`SELECT id FROM workflow_jobs WHERE id=? FOR UPDATE`, first.ID,
	).Scan(&lockedID); err != nil {
		t.Fatal(err)
	}

	claimContext, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	claimed, err := store.ClaimWorkflowJob(claimContext, "skip-locked-worker", nil, time.Minute, now)
	if err != nil {
		t.Fatalf("claim around locked head job: %v", err)
	}
	if claimed == nil || claimed.ID != second.ID {
		t.Fatalf("SKIP LOCKED claim = %#v, want job %d", claimed, second.ID)
	}
	if err := locker.Rollback(); err != nil {
		t.Fatal(err)
	}
	claimed, err = store.ClaimWorkflowJob(t.Context(), "unlocked-worker", nil, time.Minute, now)
	if err != nil || claimed == nil || claimed.ID != first.ID {
		t.Fatalf("claim formerly locked job = %#v, err=%v", claimed, err)
	}
}

func assertPostgresLockTimeoutClassification(t *testing.T, store *Store) {
	t.Helper()
	locker, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer locker.Rollback()
	if _, err := locker.ExecContext(t.Context(), `UPDATE providers SET updated_at=updated_at WHERE id=?`, defaultProviderID); err != nil {
		t.Fatal(err)
	}

	connection, err := store.db.Conn(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer connection.Close()
	if _, err := connection.ExecContext(t.Context(), `SET lock_timeout = '50ms'`); err != nil {
		t.Fatal(err)
	}
	_, err = connection.ExecContext(t.Context(),
		`UPDATE providers SET updated_at=updated_at+1 WHERE id=?`, defaultProviderID,
	)
	if got := storageFailureKind(err); got != "postgres_lock_timeout" {
		t.Fatalf("storageFailureKind(%v) = %q, want postgres_lock_timeout", err, got)
	}
}

func resetPostgresRehearsal(t *testing.T, databaseURL string) {
	t.Helper()
	registerPostgresDriver()
	db, err := sql.Open(postgresDriverName, databaseURL)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	var databaseName string
	if err := db.QueryRowContext(ctx, `SELECT current_database()`).Scan(&databaseName); err != nil {
		t.Fatal(err)
	}
	if !rehearsalDatabaseName.MatchString(databaseName) {
		t.Fatalf("refusing to reset non-rehearsal database %q", databaseName)
	}
	if _, err := db.ExecContext(ctx, `DROP SCHEMA public CASCADE`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.ExecContext(ctx, `CREATE SCHEMA public`); err != nil {
		t.Fatal(err)
	}
}

func assertPostgresMigrationVersion(t *testing.T, db *sql.DB, want int) {
	t.Helper()
	var version int
	var dirty bool
	if err := db.QueryRowContext(t.Context(), `SELECT version, dirty FROM schema_migrations`).Scan(&version, &dirty); err != nil {
		t.Fatal(err)
	}
	if version != want || dirty {
		t.Fatalf("schema_migrations = version %d dirty %t, want version %d clean", version, dirty, want)
	}
	var databaseName string
	if err := db.QueryRowContext(t.Context(), `SELECT current_database()`).Scan(&databaseName); err != nil {
		t.Fatal(fmt.Errorf("verify live migration pool: %w", err))
	}
}

func assertPostgresStreamObservations(t *testing.T, store *Store) {
	t.Helper()
	scope, err := store.EnsureAccountScope(t.Context(), "stream-observation-postgres")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	event := streamObservationFixture(now.Add(-time.Minute))
	batch := streamObservationBatch{SchemaVersion: 1, Observations: []StreamObservation{event}}
	for range 2 {
		if _, err := store.RecordStreamObservations(t.Context(), scope, batch, now); err != nil {
			t.Fatal(err)
		}
	}
	service := NewService(Config{AdminUsername: "admin", AdminPassword: "test-admin"}, store)
	request := httptest.NewRequest(http.MethodGet, "/admin/stream-observations/summary?group_by=upstream", nil)
	request.SetBasicAuth("admin", "test-admin")
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, request)
	if response.Code != 200 || !strings.Contains(response.Body.String(), `"requests":1`) || !strings.Contains(response.Body.String(), `"avg_ttfb_ms":150`) {
		t.Fatalf("Postgres summary=%d %s", response.Code, response.Body.String())
	}
}
