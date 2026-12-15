package probecontract

import (
	"context"
	"testing"
	"time"
)

func TestDailyWindowDubaiBoundaries(t *testing.T) {
	w := DailyWindow{Timezone: "Asia/Dubai", EndHour: 6}
	for _, tc := range []struct {
		now, boundary string
		open          bool
	}{
		{"2026-10-11T19:59:59Z", "2026-10-11T20:00:00Z", false},
		{"2026-10-11T20:00:00Z", "2026-10-12T02:00:00Z", true},
		{"2026-10-12T01:59:59Z", "2026-10-12T02:00:00Z", true},
		{"2026-10-12T02:00:00Z", "2026-10-12T20:00:00Z", false},
	} {
		now, _ := time.Parse(time.RFC3339, tc.now)
		open, boundary := w.Bounds(now)
		if open != tc.open || boundary.UTC().Format(time.RFC3339) != tc.boundary {
			t.Errorf("%s: open=%t boundary=%s", tc.now, open, boundary)
		}
	}
}

func TestDailyWindowCancelsAtClosingTime(t *testing.T) {
	w := DailyWindow{Timezone: "Asia/Dubai", EndHour: 6}
	now := time.Date(2026, 10, 12, 2, 0, 0, 0, time.UTC).Add(-20 * time.Millisecond)
	ctx, cancel, open := w.Context(context.Background(), now)
	defer cancel()
	if !open {
		t.Fatal("expected open window")
	}
	select {
	case <-ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("work did not stop at closing time")
	}
}

func TestDailyWindowRejectsMissingOrInvalidConfiguration(t *testing.T) {
	for _, w := range []DailyWindow{
		{}, {Timezone: "invalid", EndHour: 6}, {Timezone: "Asia/Dubai", StartHour: 6, EndHour: 6},
		{Timezone: "Asia/Dubai", StartHour: -1, EndHour: 6}, {Timezone: "Asia/Dubai", EndHour: 25},
	} {
		if w.Validate() == nil {
			t.Fatalf("accepted invalid window: %+v", w)
		}
		if open, _ := w.Bounds(time.Now()); open {
			t.Fatal("invalid window failed open")
		}
	}
}
