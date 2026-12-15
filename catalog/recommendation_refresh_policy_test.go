package main

import (
	"testing"
	"time"
)

func TestRecommendationFeedbackRefreshPolicy(t *testing.T) {
	published := time.Date(2026, 9, 20, 8, 0, 0, 0, time.UTC).UnixMilli()
	for _, tc := range []struct {
		name                string
		age                 time.Duration
		dirty, acknowledged int64
		want                bool
	}{
		{"unchanged", time.Hour, 4, 4, false},
		{"old_revision", time.Hour, 3, 4, false},
		{"feedback_burst", time.Second, 1000, 4, false},
		{"before_boundary", 30*time.Minute - time.Millisecond, 5, 4, false},
		{"boundary", 30 * time.Minute, 5, 4, true},
		{"later", time.Hour, 5, 4, true},
		{"clock_rollback", -time.Hour, 5, 4, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := recommendationFeedbackRefreshDue(published+tc.age.Milliseconds(), published, tc.dirty, tc.acknowledged); got != tc.want {
				t.Fatalf("due=%v, want %v", got, tc.want)
			}
		})
	}
	if recommendationFeedbackRefreshDue(published, 0, 1, 0) {
		t.Fatal("an absent publication must use the initial-build path")
	}
}
