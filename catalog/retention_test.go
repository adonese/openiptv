package main

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"
)

func segmentInput(imdbID, tmdbID string) mediaSegmentSeasonInput {
	return mediaSegmentSeasonInput{SeriesID: "series", SeriesIMDbID: imdbID, SeriesTMDBID: tmdbID,
		SeasonNumber: 1, EpisodeSetSHA256: strings.Repeat("a", 64)}
}

func TestWorkflowRetentionPolicy(t *testing.T) {
	now := time.Now().UTC()
	old := now.Add(-31 * 24 * time.Hour)
	for _, tc := range []struct {
		name, kind  string
		input       any
		newer, want bool
	}{
		{"old catalog", RecommendationIndexWorkflowJobType, recommendationIndexJobInput{ProviderID: 1, ExpectedGeneration: 1}, false, true},
		{"current catalog", RecommendationIndexWorkflowJobType, recommendationIndexJobInput{ProviderID: 1, ExpectedGeneration: 2}, true, false},
		{"unknown provider", RecommendationIndexWorkflowJobType, recommendationIndexJobInput{ProviderID: 9, ExpectedGeneration: 1}, true, false},
		{"old snapshot bucket", RecommendationBuildWorkflowJobType, recommendationBuildJobInput{RefreshEpochMS: old.UnixMilli()}, false, true},
		{"current episode bucket", EpisodeMetadataWorkflowJobType, episodeMetadataSeasonInput{RefreshEpochMS: now.UnixMilli()}, true, false},
		{"old episode bucket", EpisodeMetadataWorkflowJobType, episodeMetadataSeasonInput{RefreshEpochMS: old.UnixMilli()}, false, true},
		{"last segment checkpoint", MediaSegmentResolveWorkflowJobType, segmentInput("", "1396"), false, false},
		{"IMDb-only segment checkpoint", MediaSegmentResolveWorkflowJobType, segmentInput("tt0903747", ""), false, false},
		{"superseded segment", MediaSegmentResolveWorkflowJobType, segmentInput("", "1396"), true, true},
		{"impossible segment", MediaSegmentResolveWorkflowJobType, segmentInput("", "0"), false, true},
		{"last analyzer checkpoint", MediaSegmentAnalyzeWorkflowJobType, nil, false, false},
		{"superseded analyzer", MediaSegmentAnalyzeWorkflowJobType, nil, true, true},
		{"metadata TTL checkpoint", MetadataEnrichmentWorkflowJobType, nil, false, false},
		{"superseded metadata", MetadataEnrichmentWorkflowJobType, nil, true, true},
		{"interaction ledger dedup", InteractionEffectWorkflowJobType, nil, false, true},
		{"unknown type", "future-type", nil, true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			input, _ := json.Marshal(tc.input)
			job := WorkflowJob{JobType: tc.kind, InputJSON: input, UpdatedAt: old}
			for _, state := range []WorkflowJobState{WorkflowJobSucceeded, WorkflowJobDead, WorkflowJobPending, WorkflowJobLeased, WorkflowJobRetryWait} {
				job.State = state
				want := tc.want && (state == WorkflowJobSucceeded || state == WorkflowJobDead)
				if got := workflowRetentionEligible(job, tc.newer, map[int64]int64{1: 2}, now); got != want {
					t.Fatalf("state=%s eligible=%t want=%t", state, got, want)
				}
			}
			job.State, job.UpdatedAt = WorkflowJobSucceeded, now
			if workflowRetentionEligible(job, tc.newer, map[int64]int64{1: 2}, now) {
				t.Fatal("recent job pruned")
			}
		})
	}
}

func TestRetentionWorkflowPreservesDedupAndReferences(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	now := time.Now().UTC()
	old := now.Add(-31 * 24 * time.Hour).UnixMilli()
	enqueue := func(kind, key, value string) (WorkflowJob, EnqueueWorkflowJob) {
		t.Helper()
		input := segmentInput("", "1396")
		if value == "old" {
			input.EpisodeSetSHA256 = strings.Repeat("b", 64)
		}
		request := EnqueueWorkflowJob{JobType: kind, DedupKey: key, AlgorithmVersion: "v1", Input: input}
		job, _, err := store.EnqueueWorkflowJob(t.Context(), request)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := store.db.Exec(`UPDATE workflow_jobs SET state='SUCCEEDED',updated_at=?,completed_at=? WHERE id=?`, old, old, job.ID); err != nil {
			t.Fatal(err)
		}
		return job, request
	}
	older, _ := enqueue(MediaSegmentResolveWorkflowJobType, "season", "old")
	latest, request := enqueue(MediaSegmentResolveWorkflowJobType, "season", "current")
	dead, deadRequest := enqueue(MediaSegmentResolveWorkflowJobType, "dead-season", "current")
	if _, err := store.db.Exec(`UPDATE workflow_jobs SET state='DEAD' WHERE id=?`, dead.ID); err != nil {
		t.Fatal(err)
	}
	ref, _ := enqueue(InteractionEffectWorkflowJobType, "referenced", "current")
	if _, err := store.db.Exec(`UPDATE recommendation_profile_pipeline_state SET current_build_job_id=?,updated_at=? WHERE profile_id='default'`, ref.ID, old); err != nil {
		t.Fatal(err)
	}
	if n, err := store.pruneWorkflowJobs(t.Context(), now); err != nil || n != 1 {
		t.Fatalf("deleted=%d err=%v", n, err)
	}
	for _, pair := range []struct {
		job     WorkflowJob
		request EnqueueWorkflowJob
	}{{latest, request}, {dead, deadRequest}} {
		job, inserted, err := store.EnqueueWorkflowJob(t.Context(), pair.request)
		if err != nil || inserted || job.ID != pair.job.ID {
			t.Fatalf("retention requeued stable work: inserted=%t err=%v", inserted, err)
		}
	}
	var count int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs WHERE id=?`, older.ID).Scan(&count); err != nil || count != 0 {
		t.Fatalf("obsolete row count=%d err=%v", count, err)
	}
}

func TestRetentionSnapshotsPreserveHistoryReferencesAndRevision(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	now := time.Now().UTC()
	old := now.Add(-10 * 24 * time.Hour)
	for i := 1; i <= 9; i++ {
		status := "COMPLETE"
		if i == 7 {
			status = "BUILDING"
		}
		if i == 9 {
			status = "FAILED"
		}
		generated, expires := old, old.Add(48*time.Hour)
		if i == 5 {
			generated = now.Add(-6 * 24 * time.Hour)
			expires = generated.Add(48 * time.Hour)
		}
		if i == 6 {
			expires = now.Add(time.Hour)
		}
		_, err := store.db.Exec(`INSERT INTO recommendation_snapshots(snapshot_id,profile_id,status,revision,model_version,build_key_hash,generated_at,expires_at,created_at)
			VALUES(?,'default',?,?,'test',?,?,?,?)`, fmt.Sprint(i), status, i, strings.Repeat("a", 64), generated.UnixMilli(), expires.UnixMilli(), generated.UnixMilli())
		if err != nil {
			t.Fatal(err)
		}
	}
	if _, err := store.db.Exec(`INSERT INTO recommendation_active_snapshots VALUES('default','2',?)`, now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE recommendation_profile_pipeline_state SET published_snapshot_id='3',updated_at=? WHERE profile_id='default'`, now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO interaction_events(profile_id,event_id,installation_id,session_id,event_type,event_at,client_event_at,received_at,payload_hash,snapshot_id)
		VALUES('default','reference','install','session','details_open',?,?,?,?,'4')`, old.UnixMilli(), old.UnixMilli(), old.UnixMilli(), strings.Repeat("b", 64)); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO recommendation_snapshot_rows VALUES('1',0,'row','EXPLORE','Explore')`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO recommendation_snapshot_items(snapshot_id,row_index,rank,item_id,delivery_id,work_id,offer_id,media_id,provider_id,score,reason_code)
		VALUES('1',0,0,'item','delivery','work','offer','media',1,1,'EXPLORE')`); err != nil {
		t.Fatal(err)
	}
	n, err := store.pruneRecommendationSnapshots(t.Context(), now)
	if err != nil || n != 2 {
		t.Fatalf("deleted=%d err=%v", n, err)
	}
	for _, table := range []string{"recommendation_snapshot_rows", "recommendation_snapshot_items"} {
		var count int
		if err := store.db.QueryRow(`SELECT COUNT(*) FROM ` + table).Scan(&count); err != nil || count != 0 {
			t.Fatalf("%s count=%d err=%v", table, count, err)
		}
	}
}

func TestRetentionHiddenChannelKeepsTombstonesAndClampedEvents(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	live := insertHiddenChannelTestMedia(t, store, "retention-live", ContentLive)
	scope, err := store.EnsureAccountScope(t.Context(), "retention-account")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	old := now.Add(-121 * 24 * time.Hour)
	for i, event := range []string{"old", "clamped", "tombstone"} {
		changed := old.Add(time.Duration(i) * time.Second)
		_, _, err := store.RemoveAccountHiddenChannel(t.Context(), scope, live.ID, HiddenChannelMutationRequest{ChangedAt: changed, EventID: event})
		if err != nil {
			t.Fatal(err)
		}
	}
	if _, err := store.db.Exec(`UPDATE account_hidden_channel_events SET received_at=?`, old.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE account_hidden_channel_events SET client_changed_at=changed_at+1 WHERE event_id='clamped'`); err != nil {
		t.Fatal(err)
	}
	if n, err := store.pruneHiddenChannelEvents(t.Context(), now); err != nil || n != 1 {
		t.Fatalf("deleted=%d err=%v", n, err)
	}
	state, applied, err := store.PutAccountHiddenChannel(t.Context(), scope, live.ID, HiddenChannelMutationRequest{ChangedAt: old, EventID: "old"})
	if err != nil || applied || state.Hidden {
		t.Fatalf("old retry resurrected hide: %+v applied=%t err=%v", state, applied, err)
	}
}

func TestRetentionObservationBoundaryAndAppliedDirtyEvents(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	now := time.Now().UTC().Truncate(time.Millisecond)
	scope, err := store.EnsureAccountScope(t.Context(), "retention-observer")
	if err != nil {
		t.Fatal(err)
	}
	// Recorded two days ago, when all three were within the accepted age.
	old := streamObservationFixture(now.Add(-streamObservationMaxAge - 24*time.Hour))
	boundary := streamObservationFixture(now.Add(-streamObservationMaxAge))
	boundary.EventID = "00000000-0000-0000-0000-000000000005"
	accepted := streamObservationFixture(now.Add(-45 * 24 * time.Hour))
	accepted.EventID = "00000000-0000-0000-0000-000000000006"
	if _, err := store.RecordStreamObservations(t.Context(), scope,
		streamObservationBatch{1, []StreamObservation{old, boundary, accepted}}, now.Add(-48*time.Hour)); err != nil {
		t.Fatal(err)
	}
	if n, err := store.pruneStreamObservations(t.Context(), now); err != nil || n != 1 {
		t.Fatalf("deleted=%d err=%v", n, err)
	}
	// An observation the API still accepts is not pruned, so a re-send is a replay.
	if ids, err := store.RecordStreamObservations(t.Context(), scope,
		streamObservationBatch{1, []StreamObservation{accepted}}, now); err != nil || len(ids) != 1 {
		t.Fatalf("re-sent accepted observation ids=%v err=%v", ids, err)
	}
	var kept int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM stream_observations`).Scan(&kept); err != nil || kept != 2 {
		t.Fatalf("kept=%d err=%v", kept, err)
	}
	oldTime := now.Add(-121 * 24 * time.Hour).UnixMilli()
	for _, event := range []string{"applied", "pending", "recently-applied"} {
		if _, err := store.db.Exec(`INSERT INTO interaction_events(profile_id,event_id,installation_id,session_id,event_type,event_at,client_event_at,received_at,payload_hash)
			VALUES('default',?,'install','session','details_open',?,?,?,?)`, event, oldTime, oldTime, oldTime, strings.Repeat("c", 64)); err != nil {
			t.Fatal(err)
		}
		var applied any = oldTime
		if event == "pending" {
			applied = nil
		}
		if event == "recently-applied" {
			applied = now.UnixMilli()
		}
		if _, err := store.db.Exec(`INSERT INTO interaction_effects(profile_id,event_id,taste_changed,health_status,dirty_applied_at,created_at,updated_at)
			VALUES('default',?,1,'NONE',?,?,?)`, event, applied, oldTime, oldTime); err != nil {
			t.Fatal(err)
		}
		if _, err := store.db.Exec(`INSERT INTO recommendation_profile_dirty_events VALUES('default',?,?)`, "interaction:default:"+event, oldTime); err != nil {
			t.Fatal(err)
		}
		if _, err := store.db.Exec(`INSERT INTO recommendation_exposures VALUES('default','session','delivery',?,?,?)`, event, event, oldTime); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := store.db.Exec(`INSERT INTO recommendation_profile_dirty_events VALUES('default','unknown-key',?)`, oldTime); err != nil {
		t.Fatal(err)
	}
	if n, err := store.pruneRecommendationDirtyEvents(t.Context(), now); err != nil || n != 1 {
		t.Fatalf("dirty deleted=%d err=%v", n, err)
	}
	if n, err := store.pruneRecommendationExposures(t.Context(), now); err != nil || n != 3 {
		t.Fatalf("exposures deleted=%d err=%v", n, err)
	}
	var events int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM interaction_events`).Scan(&events); err != nil || events != 3 {
		t.Fatalf("original events=%d err=%v", events, err)
	}
}
