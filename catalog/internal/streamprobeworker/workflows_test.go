package streamprobeworker

import (
	"context"
	"errors"
	"testing"
	"time"

	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/testsuite"
	"go.temporal.io/sdk/workflow"
	"openiptv/server/iptv-catalog/internal/probecontract"
)

func TestNightlyWorkflowWaitsUntilMidnightAndResumesNextNight(t *testing.T) {
	for _, hour := range []int{19, 1} {
		t.Run(time.Duration(hour).String(), func(t *testing.T) {
			var suite testsuite.WorkflowTestSuite
			env := suite.NewTestWorkflowEnvironment()
			start := time.Date(2026, 10, 11, hour, 59, 0, 0, time.UTC)
			env.SetStartTime(start)
			window := probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6}
			var times []time.Time
			env.RegisterWorkflowWithOptions(SweepWorkflow, workflow.RegisterOptions{Name: WorkflowName})
			env.RegisterActivityWithOptions(func(_ context.Context, input BatchInput) (BatchSummary, error) {
				if input.WarmOnly != (len(times)%8 != 7) {
					t.Error("cache priority cadence changed")
				}
				times = append(times, env.Now())
				return BatchSummary{}, nil
			}, activity.RegisterOptions{Name: ActivityName})
			env.ExecuteWorkflow(WorkflowName, window)
			var next *workflow.ContinueAsNewError
			if !errors.As(env.GetWorkflowError(), &next) {
				t.Fatalf("expected bounded history, got %v", env.GetWorkflowError())
			}
			if len(times) != 256 {
				t.Fatalf("activities=%d", len(times))
			}
			for _, now := range times {
				if open, _ := window.Bounds(now); !open {
					t.Errorf("activity scheduled outside window at %s", now)
				}
			}
			if hour == 19 && !times[0].Equal(time.Date(2026, 10, 11, 20, 0, 0, 0, time.UTC)) {
				t.Fatalf("first activity at %s", times[0])
			}
			if hour == 1 && !times[1].Equal(time.Date(2026, 10, 11, 20, 0, 0, 0, time.UTC)) {
				t.Fatalf("did not resume next night: %s", times[1])
			}
		})
	}
}
