package main

import (
	"database/sql"
	"fmt"
	"testing"
	"time"
)

func TestAccountPlaybackHealthDoesNotAffectAnotherViewer(t *testing.T) {
	for _, migratedDefault := range []bool{false, true} {
		t.Run(fmt.Sprintf("migrated_default_%t", migratedDefault), func(t *testing.T) {
			fixture := newSnapshotFixture(t)
			offer := interactionEffectTestOffer(t, fixture, "personal-health")
			if migratedDefault {
				if _, err := fixture.store.RunDefaultOwnerMigration(t.Context(), DefaultOwnerMigrationOptions{
					Action: defaultOwnerActionApply, MigrationID: "personal-health-owner", OwnerSubject: "alice",
					ServiceStoppedConfirmed: true,
				}); err != nil {
					t.Fatal(err)
				}
			}
			alice, err := fixture.store.EnsureAccountScope(t.Context(), "alice")
			if err != nil {
				t.Fatal(err)
			}
			bob, err := fixture.store.EnsureAccountScope(t.Context(), "bob")
			if err != nil {
				t.Fatal(err)
			}
			apply := func(scope AccountScope, id string, eventType InteractionEventType, at time.Time) WorkflowJob {
				t.Helper()
				event := interactionHealthEvent(id, eventType, offer.OfferID, at)
				event.ProfileID = ""
				if _, err := fixture.store.AccountRecordInteractionBatch(t.Context(), scope, InteractionBatchRequest{Events: []InteractionEvent{event}}); err != nil {
					t.Fatal(err)
				}
				job, err := scanWorkflowJob(fixture.store.db.QueryRowContext(t.Context(), `
					SELECT `+workflowJobColumns+` FROM workflow_jobs WHERE source=? AND dedup_key=?
				`, InteractionEffectWorkflowSource, "profile:"+scope.StorageProfileID+":event:"+id))
				if err != nil {
					t.Fatal(err)
				}
				if failure := mustInteractionEffectHandler(t, fixture.store).HandleWorkflowJob(t.Context(), job); failure != nil {
					t.Fatalf("effect failed: %+v", failure)
				}
				return job
			}
			at := fixture.now.Add(time.Minute)
			apply(alice, "failure-1", InteractionPlaybackFailure, at)
			last := apply(alice, "failure-2", InteractionPlaybackFailure, at.Add(time.Second))
			apply(bob, "same-other-success", InteractionQualifiedPlay, at.Add(2*time.Second))
			if failure := mustInteractionEffectHandler(t, fixture.store).HandleWorkflowJob(t.Context(), last); failure != nil {
				t.Fatalf("replay failed: %+v", failure)
			}
			assertInteractionOfferHealth(t, fixture.store, offer.OfferID, 0, 0, 0)
			assertProfileOfferHealth(t, fixture.store, alice.StorageProfileID, offer.OfferID, 0, at.Add(time.Second).UnixMilli(), 2)
			assertProfileOfferHealth(t, fixture.store, bob.StorageProfileID, offer.OfferID, at.Add(2*time.Second).UnixMilli(), 0, 0)

			for _, test := range []struct {
				scope AccountScope
				want  int
			}{{alice, 0}, {bob, 1}} {
				best, err := fixture.store.loadBestSnapshotOffers(t.Context(), test.scope.StorageProfileID, []string{offer.WorkID}, nil, false, at.Add(time.Minute))
				if err != nil || len(best) != test.want {
					t.Fatalf("%s eligible offers=%d want=%d err=%v", test.scope.Subject, len(best), test.want, err)
				}
			}
			// The derived cache can be rolled back and rebuilt from each viewer's
			// retained immutable outcomes without carrying another viewer's data.
			if err := rollbackMainSchemaAfter(t.Context(), fixture.store.db, 24); err != nil {
				t.Fatal(err)
			}
			if err := applySchemaMigrations(t.Context(), fixture.store.db, mainSchemaMigrations); err != nil {
				t.Fatal(err)
			}
			assertProfileOfferHealth(t, fixture.store, alice.StorageProfileID, offer.OfferID, 0, at.Add(time.Second).UnixMilli(), 2)
			assertProfileOfferHealth(t, fixture.store, bob.StorageProfileID, offer.OfferID, at.Add(2*time.Second).UnixMilli(), 0, 0)
		})
	}
}

func assertProfileOfferHealth(t *testing.T, store *Store, profileID, offerID string, successMS, failureMS int64, failures int) {
	t.Helper()
	var success, failure sql.NullInt64
	var count int
	if err := store.db.QueryRowContext(t.Context(), `
		SELECT last_success_at, last_failure_at, consecutive_failures
		FROM profile_offer_health WHERE profile_id=? AND offer_id=?
	`, profileID, offerID).Scan(&success, &failure, &count); err != nil {
		t.Fatal(err)
	}
	if success.Int64 != successMS || failure.Int64 != failureMS || count != failures {
		t.Fatalf("profile %s health=(%d,%d,%d), want (%d,%d,%d)", profileID, success.Int64, failure.Int64, count, successMS, failureMS, failures)
	}
}

func TestManagedSourceRevisionDoesNotResurrectPreviousPlaybackHealth(t *testing.T) {
	fixture := newSnapshotFixture(t)
	offer := interactionEffectTestOffer(t, fixture, "source-change")
	scope, err := fixture.store.EnsureAccountScope(t.Context(), "source-health-viewer")
	if err != nil {
		t.Fatal(err)
	}
	oldAt := fixture.now.Add(-time.Minute)
	apply := func(id string, at time.Time) {
		t.Helper()
		event := interactionHealthEvent(id, InteractionPlaybackFailure, offer.OfferID, at)
		event.ProfileID = ""
		if _, err := fixture.store.AccountRecordInteractionBatch(t.Context(), scope, InteractionBatchRequest{Events: []InteractionEvent{event}}); err != nil {
			t.Fatal(err)
		}
		job, err := scanWorkflowJob(fixture.store.db.QueryRowContext(t.Context(), `
			SELECT `+workflowJobColumns+` FROM workflow_jobs WHERE source=? AND dedup_key=?
		`, InteractionEffectWorkflowSource, "profile:"+scope.StorageProfileID+":event:"+id))
		if err != nil {
			t.Fatal(err)
		}
		if failure := mustInteractionEffectHandler(t, fixture.store).HandleWorkflowJob(t.Context(), job); failure != nil {
			t.Fatalf("effect failure=%+v", failure)
		}
	}
	apply("old-source-failure", oldAt)
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		INSERT INTO managed_catalog_source_state(id, completed_revision, updated_at) VALUES(1,2,?)
	`, fixture.now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := fixture.store.db.ExecContext(t.Context(), `DELETE FROM profile_offer_health`); err != nil {
		t.Fatal(err)
	}
	// Even a previously queued old-source event received after the edit must
	// not be folded into the new source's failures.
	apply("delayed-old-source-failure", oldAt.Add(time.Second))
	assertProfileOfferHealth(t, fixture.store, scope.StorageProfileID, offer.OfferID, 0, 0, 0)
	newAt := fixture.now.Add(time.Second)
	apply("new-source-failure", newAt)
	assertProfileOfferHealth(t, fixture.store, scope.StorageProfileID, offer.OfferID, 0, newAt.UnixMilli(), 1)
}
