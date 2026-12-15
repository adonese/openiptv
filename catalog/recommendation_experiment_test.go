package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"testing"
	"time"
)

func TestProfileHoldoutAASaltAndAllocation(t *testing.T) {
	// Fixed vectors pin the allocation across restarts, platforms and releases.
	for profile, want := range map[string]string{"example-0": "b", "example-1": "a", "example-2": "b"} {
		if arm := fixedProfileArm(profile); arm != want {
			t.Fatalf("%s arm %s want %s", profile, arm, want)
		}
	}
	b := recommendationBuildJobInput{ModelVersion: recommendationPipelineModelVersion, ProfileID: "example"}
	keys := map[string]bool{}
	for _, arm := range []string{"a", "b", "baseline"} {
		a := b
		a.ModelVersion = modelInArm(b.ModelVersion, arm)
		if publishedArm(a.ModelVersion) != arm || recommendationRankSalt(a) != recommendationBuildKey(b) {
			t.Fatal("arm changed scoring seed", arm)
		}
		keys[recommendationBuildKey(a)] = true
	}
	if len(keys) != 3 {
		t.Fatal("build keys collided")
	}
}
func TestProfileHoldoutRebuildAndSameDayRollback(t *testing.T) {
	f := newRecommendationPipelineFixture(t, "aa.db", 4, 8)
	p := f.pipeline
	ctx := t.Context()
	if _, _, err := p.EnqueueCurrentCatalog(ctx); err != nil {
		t.Fatal(err)
	}
	runRecommendationPipelineUntilSettled(t, f.store, p)
	load := func() MaterializedRecommendationSnapshot {
		t.Helper()
		s, err := f.store.LoadActiveRecommendationSnapshot(ctx, defaultProfileID, *f.now)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	old := load()
	for _, enabled := range []bool{true, false, true} {
		f.store.profileHoldout = enabled
		feed, err := f.store.Feed(ctx, feedOptions{ProfileID: defaultProfileID})
		if err != nil || feed.SnapshotID != "" {
			t.Fatal("served mismatched snapshot", err)
		}
		opt := feedOptions{ProfileID: defaultProfileID, Limit: 30}
		opt.RecommendationCursor = recommendationCursor{SnapshotID: old.SnapshotID, SectionID: "explore", Offset: 1, Binding: recommendationCursorBinding(opt)}
		_, err = f.store.Feed(ctx, opt)
		var stale *StaleRecommendationCursorError
		if !errors.As(err, &stale) {
			t.Fatal("old cursor accepted", err)
		}
		job, inserted, err := p.EnqueueProfileSnapshot(ctx, defaultProfileID)
		if err != nil || !inserted {
			t.Fatal("missing replacement build", err)
		}
		runRecommendationBuildClaim(t, f.store, p, job.ID)
		fresh := load()
		arm := fixedProfileArm(defaultProfileID)
		if !enabled {
			arm = "baseline"
		}
		if fresh.SnapshotID == old.SnapshotID || publishedArm(fresh.ModelVersion) != arm {
			t.Fatal("wrong publication", enabled)
		}
		status, err := f.store.RecommendationSnapshotStatus(ctx, defaultProfileID, *f.now)
		if err != nil || status.AssignedArm != arm || status.PublishedArm != arm {
			t.Fatal("status", err)
		}
		engagement, err := f.store.RecommendationEngagementStatus(ctx)
		if err != nil || engagement.PublishedProfilesByArm[arm] != 1 {
			t.Fatal("arm counts", err)
		}
		old = fresh
	}
}
func TestVerifiedArmChangesAccountHomeETag(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	cfg := Config{Recommendations: RecommendationConfig{ProfileHoldout: true}}
	svc := NewService(cfg, store)
	setAccountVerifierForTest(t, svc, catalogVerifierMap{"viewer": {Subject: "viewer"}})
	h := svc.Routes()
	ctx := t.Context()
	scope, err := store.EnsureAccountScope(ctx, "viewer")
	if err != nil {
		t.Fatal(err)
	}
	home := func() (AccountHomeResponse, string) {
		t.Helper()
		r := viewerRequest(h, "GET", "/v1/me/home", "", "viewer", "")
		var body AccountHomeResponse
		if r.Code != 200 || json.Unmarshal(r.Body.Bytes(), &body) != nil {
			t.Fatal("home", r.Code)
		}
		return body, r.Header().Get("ETag")
	}
	build := func(arm string) {
		t.Helper()
		_, err := store.BuildRecommendationSnapshot(ctx, RecommendationSnapshotBuildRequest{ProfileID: scope.StorageProfileID, ModelVersion: modelInArm(recommendationPipelineModelVersion, arm), BuildKey: fmt.Sprintf("test-%s", arm), GeneratedAt: time.Now().UTC()})
		if err != nil {
			t.Fatal(err)
		}
	}
	want := fixedProfileArm(scope.StorageProfileID)
	wrong := "a"
	if want == "a" {
		wrong = "b"
	}
	build(wrong)
	before, first := home()
	if before.SnapshotID != "" || before.ExperimentArm != "" {
		t.Fatal("wrong arm advertised")
	}
	build(want)
	after, second := home()
	if second == first || after.ExperimentArm != want || after.SnapshotID == "" {
		t.Fatal("assignment missing from representation")
	}
	_, third := home()
	if second != third {
		t.Fatal("unstable ETag")
	}
}

func TestClaimedDefaultArmMatchesOtherDevicesAndProviders(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	profile := accountStorageProfileID("household", "default")
	if _, err := store.db.Exec("INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at) VALUES(?,?,?,0,0)", "household", "default", defaultProfileID); err != nil {
		t.Fatal(err)
	}
	store.profileHoldout = true
	for _, id := range []string{defaultProfileID, profile} {
		arm, err := store.recommendationArm(t.Context(), store.db, id)
		if err != nil || arm != fixedProfileArm(profile) {
			t.Fatal(arm, err)
		}
	}
	if publishedArm("content-v10~profile-aa-v1-c") == "baseline" {
		t.Fatal("malformed arm classified as baseline")
	}
}
