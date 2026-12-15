package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestOpenProgressTombstoneRecoveryStoreRegistersDriverInFreshProcess(t *testing.T) {
	if os.Getenv("OPENIPTV_RECOVERY_DRIVER_HELPER") == "1" {
		store, err := OpenProgressTombstoneRecoveryStore(
			"postgres://127.0.0.1:1/openiptv_driver_registration?connect_timeout=1",
			true,
		)
		if store != nil {
			_ = store.Close()
		}
		registered := false
		for _, name := range sql.Drivers() {
			if name == postgresDriverName {
				registered = true
				break
			}
		}
		if !registered {
			t.Fatal("recovery opener returned without registering its PostgreSQL driver")
		}
		if err == nil {
			t.Fatal("unexpected PostgreSQL server on the closed-loop registration probe")
		}
		if strings.Contains(err.Error(), `unknown driver "`+postgresDriverName+`"`) {
			t.Fatalf("recovery opener used an unregistered driver: %v", err)
		}
		return
	}

	command := exec.Command(os.Args[0], "-test.run=^TestOpenProgressTombstoneRecoveryStoreRegistersDriverInFreshProcess$")
	command.Env = append(os.Environ(), "OPENIPTV_RECOVERY_DRIVER_HELPER=1")
	output, err := command.CombinedOutput()
	if err != nil {
		t.Fatalf("fresh-process recovery driver regression failed: %v\n%s", err, output)
	}
}

func TestProgressTombstoneRecoveryDatabaseURLPinsTransactionMode(t *testing.T) {
	for _, test := range []struct {
		name     string
		readOnly bool
		want     string
	}{
		{name: "dry run", readOnly: true, want: "on"},
		{name: "apply", readOnly: false, want: "off"},
	} {
		t.Run(test.name, func(t *testing.T) {
			raw := "postgres:///catalog?host=%2Frun%2Fpostgresql&default_transaction_read_only=wrong"
			got, err := progressTombstoneRecoveryDatabaseURL(raw, test.readOnly)
			if err != nil {
				t.Fatal(err)
			}
			parsed, err := url.Parse(got)
			if err != nil {
				t.Fatal(err)
			}
			if mode := parsed.Query().Get("default_transaction_read_only"); mode != test.want {
				t.Fatalf("transaction mode=%q, want %q", mode, test.want)
			}
			if host := parsed.Query().Get("host"); host != "/run/postgresql" {
				t.Fatalf("host changed to %q", host)
			}
		})
	}
	if _, err := progressTombstoneRecoveryDatabaseURL("sqlite:///catalog", true); err == nil {
		t.Fatal("non-PostgreSQL recovery URL was accepted")
	}
}

func TestProgressTombstoneRecoveryDryRunApplyAndAuditTrail(t *testing.T) {
	store, options, playedAt := newProgressTombstoneRecoveryFixture(t)
	defer store.Close()

	dryRun, err := store.RunProgressTombstoneRecovery(t.Context(), options)
	if err != nil {
		t.Fatal(err)
	}
	if !dryRun.DryRun || dryRun.Action != progressTombstoneRecoveryActionDryRun ||
		dryRun.CandidateCount != progressTombstoneRecoveryExpectedRows ||
		dryRun.ExpectedCount != progressTombstoneRecoveryExpectedRows ||
		!dryRun.ReadyForApply || dryRun.AppliedCount != 0 || dryRun.RemainingCandidates != 2 ||
		!isLowerHexDigest(dryRun.CandidateDigest) || !isLowerHexDigest(dryRun.SourceDigest) ||
		!isLowerHexDigest(dryRun.OwnerSubjectSHA256) {
		t.Fatalf("unexpected dry-run result: %+v", dryRun)
	}
	repeated, err := store.RunProgressTombstoneRecovery(t.Context(), options)
	if err != nil || repeated.CandidateDigest != dryRun.CandidateDigest {
		t.Fatalf("repeat dry-run digest=%q err=%v", repeated.CandidateDigest, err)
	}

	encoded, err := json.Marshal(dryRun)
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{
		"movie-recovery-a", "movie-recovery-b", "source-a", "source-b", "zz-remove-a", "zz-remove-b",
	} {
		if strings.Contains(string(encoded), secret) {
			t.Fatalf("dry-run output leaked a candidate identifier: %s", encoded)
		}
	}

	options.Action = progressTombstoneRecoveryActionApply
	options.ExpectedDigest = dryRun.CandidateDigest
	applied, err := store.RunProgressTombstoneRecovery(t.Context(), options)
	if err != nil {
		t.Fatal(err)
	}
	if applied.DryRun || applied.AppliedCount != 2 || applied.RemainingCandidates != 0 ||
		!applied.ReadyForApply || applied.CandidateDigest != dryRun.CandidateDigest {
		t.Fatalf("unexpected apply result: %+v", applied)
	}

	scope := AccountScope{Subject: options.OwnerSubject, ProfileID: defaultProfileID, StorageProfileID: defaultProfileID}
	for _, mediaID := range []string{"movie-recovery-a", "movie-recovery-b"} {
		state, stateErr := store.AccountPlaybackState(t.Context(), scope, mediaID)
		if stateErr != nil {
			t.Fatal(stateErr)
		}
		if state.Removed || state.PositionMS != 100 || state.DurationMS != 1000 ||
			state.Completed || state.Revision != 3 || !strings.HasPrefix(state.EventID, progressTombstoneRecoveryEventPrefix) ||
			state.PlayedAt.UnixMilli() <= playedAt {
			t.Fatalf("repaired state for %s: %+v", mediaID, state)
		}
	}
	intentional, err := store.AccountPlaybackState(t.Context(), scope, "movie-intentional-remove")
	if err != nil {
		t.Fatal(err)
	}
	if !intentional.Removed || intentional.Revision != 2 {
		t.Fatalf("non-matching tombstone was changed: %+v", intentional)
	}

	var allEvents, removeEvents, backupProgress, backupEvents int
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE subject_id=?`, options.OwnerSubject).Scan(&allEvents); err != nil {
		t.Fatal(err)
	}
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE subject_id=? AND operation='REMOVE'`, options.OwnerSubject).Scan(&removeEvents); err != nil {
		t.Fatal(err)
	}
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM default_owner_progress_backup WHERE migration_id=?`, options.MigrationID).Scan(&backupProgress); err != nil {
		t.Fatal(err)
	}
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM default_owner_event_backup WHERE migration_id=?`, options.MigrationID).Scan(&backupEvents); err != nil {
		t.Fatal(err)
	}
	if allEvents != 8 || removeEvents != 3 || backupProgress != 3 || backupEvents != 3 {
		t.Fatalf("audit rows events=%d removes=%d backup_progress=%d backup_events=%d", allEvents, removeEvents, backupProgress, backupEvents)
	}

	if _, err = store.RunProgressTombstoneRecovery(t.Context(), options); err == nil || !strings.Contains(err.Error(), "candidate count") {
		t.Fatalf("repeat apply error=%v", err)
	}
	var eventsAfterRepeat int
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE subject_id=?`, options.OwnerSubject).Scan(&eventsAfterRepeat); err != nil || eventsAfterRepeat != allEvents {
		t.Fatalf("repeat apply changed ledger count=%d err=%v", eventsAfterRepeat, err)
	}
}

func TestProgressTombstoneRecoveryWrongDigestIsAtomic(t *testing.T) {
	store, options, _ := newProgressTombstoneRecoveryFixture(t)
	defer store.Close()
	options.Action = progressTombstoneRecoveryActionApply
	options.ExpectedDigest = strings.Repeat("0", 64)

	var before int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events`).Scan(&before); err != nil {
		t.Fatal(err)
	}
	if _, err := store.RunProgressTombstoneRecovery(t.Context(), options); err == nil || !strings.Contains(err.Error(), "reviewed dry-run digest") {
		t.Fatalf("wrong digest error=%v", err)
	}
	var after, removed int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events`).Scan(&after); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_progress WHERE removed=1`).Scan(&removed); err != nil {
		t.Fatal(err)
	}
	if after != before || removed != 3 {
		t.Fatalf("failed apply mutated state: before=%d after=%d removed=%d", before, after, removed)
	}
}

func TestProgressTombstoneRecoveryRefusesChangedCandidate(t *testing.T) {
	store, options, _ := newProgressTombstoneRecoveryFixture(t)
	defer store.Close()
	dryRun, err := store.RunProgressTombstoneRecovery(t.Context(), options)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = store.db.Exec(`
		UPDATE account_playback_progress SET revision=revision+1
		WHERE subject_id=? AND profile_id=? AND media_id='movie-recovery-a'
	`, options.OwnerSubject, defaultProfileID); err != nil {
		t.Fatal(err)
	}

	options.Action = progressTombstoneRecoveryActionApply
	options.ExpectedDigest = dryRun.CandidateDigest
	if _, err = store.RunProgressTombstoneRecovery(t.Context(), options); err == nil || !strings.Contains(err.Error(), "candidate count") {
		t.Fatalf("changed candidate error=%v", err)
	}
	var recoveryEvents int
	if err = store.db.QueryRow(`
		SELECT COUNT(*) FROM account_playback_events WHERE event_id LIKE 'progress-recovery-v1:%'
	`).Scan(&recoveryEvents); err != nil || recoveryEvents != 0 {
		t.Fatalf("changed candidate appended rows=%d err=%v", recoveryEvents, err)
	}
}

func TestValidateProgressTombstoneRecoveryOptionsBeforeStoreOpen(t *testing.T) {
	valid := ProgressTombstoneRecoveryOptions{
		Action: progressTombstoneRecoveryActionDryRun, MigrationID: "migration-recovery",
		OwnerSubject: "account-owner", ExpectedCount: 2,
		ServiceStoppedConfirmed: true, BackupVerified: true,
	}
	tests := []struct {
		name      string
		mutate    func(*ProgressTombstoneRecoveryOptions)
		wantError string
	}{
		{name: "valid dry run"},
		{name: "valid apply", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.Action = " APPLY "
			options.ExpectedDigest = strings.Repeat("a", 64)
		}},
		{name: "bad action", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.Action = "resume"
		}, wantError: "unsupported"},
		{name: "missing migration", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.MigrationID = ""
		}, wantError: "migration ID"},
		{name: "wrong count", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.ExpectedCount = 3
		}, wantError: "exactly"},
		{name: "apply needs digest", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.Action = progressTombstoneRecoveryActionApply
		}, wantError: "exact reviewed"},
		{name: "bad digest", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.ExpectedDigest = "ABC"
		}, wantError: "lowercase SHA-256"},
		{name: "uppercase digest", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.ExpectedDigest = strings.Repeat("A", 64)
		}, wantError: "lowercase SHA-256"},
		{name: "legacy enabled", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.LegacyCompatibilityEnabled = true
		}, wantError: "disable legacy"},
		{name: "writers running", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.ServiceStoppedConfirmed = false
		}, wantError: "writers are stopped"},
		{name: "backup missing", mutate: func(options *ProgressTombstoneRecoveryOptions) {
			options.BackupVerified = false
		}, wantError: "verified PostgreSQL backup"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			options := valid
			if test.mutate != nil {
				test.mutate(&options)
			}
			validated, err := validateProgressTombstoneRecoveryOptions(options)
			if test.wantError != "" {
				if err == nil || !strings.Contains(err.Error(), test.wantError) {
					t.Fatalf("validation error=%v, want %q", err, test.wantError)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if validated.Action != strings.ToLower(strings.TrimSpace(options.Action)) {
				t.Fatalf("action=%q", validated.Action)
			}
		})
	}
}

func TestProgressTombstoneRecoveryRejectsBackupCountDivergence(t *testing.T) {
	store, options, _ := newProgressTombstoneRecoveryFixture(t)
	defer store.Close()
	if _, err := store.db.Exec(`
		DELETE FROM default_owner_event_backup
		WHERE migration_id=? AND event_id='source-intentional'
	`, options.MigrationID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.RunProgressTombstoneRecovery(t.Context(), options); err == nil || !strings.Contains(err.Error(), "row counts diverged") {
		t.Fatalf("backup divergence error=%v", err)
	}
}

func TestProgressTombstoneRecoveryTimestampAdvancesFutureCandidate(t *testing.T) {
	candidates := []progressTombstoneRecoveryCandidate{{BackupPlayedAt: 2000}, {BackupPlayedAt: 3000}}
	got, err := progressTombstoneRecoveryTimestamp(candidates, time.UnixMilli(1000))
	if err != nil || got != 3001 {
		t.Fatalf("timestamp=%d err=%v", got, err)
	}
}

func newProgressTombstoneRecoveryFixture(
	t *testing.T,
) (*Store, ProgressTombstoneRecoveryOptions, int64) {
	t.Helper()
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	playedAt := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond).UnixMilli()
	for _, source := range []struct {
		mediaID string
		eventID string
	}{
		{mediaID: "movie-recovery-a", eventID: "source-a"},
		{mediaID: "movie-recovery-b", eventID: "source-b"},
		{mediaID: "movie-intentional-remove", eventID: "source-intentional"},
	} {
		insertLegacyPlaybackForMigration(t, store, source.mediaID, source.eventID, playedAt)
	}

	owner := "account-owner"
	migrationID := "migration-progress-recovery"
	if _, err = store.RunDefaultOwnerMigration(context.Background(), DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: migrationID,
		OwnerSubject: owner, ServiceStoppedConfirmed: true,
	}); err != nil {
		store.Close()
		t.Fatal(err)
	}
	scope := AccountScope{Subject: owner, ProfileID: defaultProfileID, StorageProfileID: defaultProfileID}
	for _, removal := range []struct {
		mediaID string
		eventID string
		when    int64
	}{
		{mediaID: "movie-recovery-a", eventID: "zz-remove-a", when: playedAt},
		{mediaID: "movie-recovery-b", eventID: "zz-remove-b", when: playedAt},
		{mediaID: "movie-intentional-remove", eventID: "zz-remove-intentional", when: playedAt + 1},
	} {
		state, applied, removeErr := store.AccountRemoveProgress(context.Background(), scope, removal.mediaID, RemoveProgressRequest{
			PlayedAt: time.UnixMilli(removal.when).UTC(), EventID: removal.eventID,
		})
		if removeErr != nil || !applied || !state.Removed {
			store.Close()
			t.Fatalf("create tombstone %s: state=%+v applied=%t err=%v", removal.mediaID, state, applied, removeErr)
		}
	}
	return store, ProgressTombstoneRecoveryOptions{
		Action: progressTombstoneRecoveryActionDryRun, MigrationID: migrationID,
		OwnerSubject: owner, ExpectedCount: progressTombstoneRecoveryExpectedRows,
		ServiceStoppedConfirmed: true, BackupVerified: true,
	}, playedAt
}
