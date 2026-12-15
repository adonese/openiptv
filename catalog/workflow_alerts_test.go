package main

import (
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestDeadWorkflowAlertsGroupNewTransitions(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	now := time.Now().UTC().Truncate(time.Millisecond)
	clock := newFakeTelegramClock(now)
	sender := &recordingTelegramSender{messages: make(chan string, 4)}
	reporter := &IncidentReporter{telegram: newTelegramAlerterWithTimer(TelegramAlertConfig{DedupeWindow: 15 * time.Minute, MinimumInterval: time.Minute, RequestTimeout: time.Second}, sender, clock.Now, clock.NewTimer)}
	t.Cleanup(reporter.Close)
	service := &Service{store: store, incidents: reporter, lastWorkflowDeadCheck: now.Add(-workflowDeadAlertInterval)}
	var firstID int64
	for i, kind := range []string{EpisodeMetadataWorkflowJobType, EpisodeMetadataWorkflowJobType, MediaSegmentResolveWorkflowJobType, "old", "future"} {
		job, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{JobType: kind, DedupKey: fmt.Sprint(i), AlgorithmVersion: "v1", Input: map[string]string{"value": "private-input"}})
		if err != nil {
			t.Fatal(err)
		}
		if i == 0 {
			firstID = job.ID
		}
		at := now
		if kind == "old" {
			at = service.lastWorkflowDeadCheck
		}
		if kind == "future" {
			at = now.Add(2 * time.Hour)
		}
		if _, err := store.db.Exec(`UPDATE workflow_jobs SET state='DEAD',last_error_category='SOURCE_REJECTED',last_error='private-error',updated_at=? WHERE id=?`, at.UnixMilli(), job.ID); err != nil {
			t.Fatal(err)
		}
	}
	service.checkDeadWorkflowJobs(t.Context(), now)
	message := receiveTelegramMessage(t, sender.messages)
	for _, want := range []string{"New DEAD workflow jobs: 3", EpisodeMetadataWorkflowJobType + " / SOURCE_REJECTED: 2", MediaSegmentResolveWorkflowJobType + " / SOURCE_REJECTED: 1"} {
		if !strings.Contains(message, want) {
			t.Fatalf("missing %q: %s", want, message)
		}
	}
	if strings.Contains(message, "private-") {
		t.Fatal("alert leaked payload/error")
	}
	service.checkDeadWorkflowJobs(t.Context(), now.Add(time.Minute))
	clock.Advance(workflowDeadAlertInterval)
	service.checkDeadWorkflowJobs(t.Context(), clock.Now())
	assertNoTelegramMessage(t, sender.messages)
	// Old IDs must alert again if they fail following an explicit requeue.
	if err := store.RequeueDeadWorkflowJob(t.Context(), firstID, clock.Now()); err != nil {
		t.Fatal(err)
	}
	clock.Advance(time.Minute)
	if _, err := store.db.Exec(`UPDATE workflow_jobs SET state='DEAD',last_error_category='AGAIN',updated_at=? WHERE id=?`, clock.Now().UnixMilli(), firstID); err != nil {
		t.Fatal(err)
	}
	clock.Advance(workflowDeadAlertInterval)
	service.checkDeadWorkflowJobs(t.Context(), clock.Now())
	if message := receiveTelegramMessage(t, sender.messages); !strings.Contains(message, "New DEAD workflow jobs: 1") || !strings.Contains(message, "AGAIN: 1") {
		t.Fatalf("requeued failure=%s", message)
	}
}

func TestWorkflowDeadSummaryIsBoundedAndSafe(t *testing.T) {
	groups := []workflowDeadGroup{{JobType: "http://host/live/alice/password/1.ts", Category: "password=private-value", Count: 2}}
	for range 100 {
		groups = append(groups, workflowDeadGroup{JobType: strings.Repeat("x", 64), Category: strings.Repeat("Y", 64), Count: 1})
	}
	message := formatWorkflowDeadGroups(groups)
	if len(message) > 3100 || !strings.Contains(message, "UNKNOWN / UNKNOWN: 2") || !strings.Contains(message, "Additional groups:") || strings.Contains(message, "private-value") {
		t.Fatalf("unsafe/unbounded summary: %s", message)
	}
}

func TestTMDBPauseAlertsOncePerPause(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	clock := newFakeTelegramClock(time.Now().UTC())
	sender := &recordingTelegramSender{messages: make(chan string, 4)}
	reporter := &IncidentReporter{telegram: newTelegramAlerterWithTimer(TelegramAlertConfig{DedupeWindow: 15 * time.Minute, MinimumInterval: time.Minute, RequestTimeout: time.Second}, sender, clock.Now, clock.NewTimer)}
	t.Cleanup(reporter.Close)
	pipeline := &EpisodeMetadataPipeline{store: store, now: clock.Now, incidents: reporter}
	pipeline.sourceFailure(t.Context(), &MetadataSourceHTTPError{StatusCode: 401})
	if message := receiveTelegramMessage(t, sender.messages); !strings.Contains(message, "kind: tmdb_paused") {
		t.Fatalf("pause alert=%s", message)
	}
	pipeline.sourceFailure(t.Context(), &MetadataSourceHTTPError{StatusCode: 403})
	assertNoTelegramMessage(t, sender.messages)
	clock.Advance(episodeMetadataCredentialPause + time.Second)
	if !pipeline.suspended().IsZero() {
		t.Fatal("pause did not expire")
	}
	pipeline.sourceFailure(t.Context(), &MetadataSourceHTTPError{StatusCode: 403})
	_ = receiveTelegramMessage(t, sender.messages)
}
