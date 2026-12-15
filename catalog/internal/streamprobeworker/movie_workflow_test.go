package streamprobeworker

import (
	"context"
	"testing"
	"time"

	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/testsuite"
	"openiptv/server/iptv-catalog/internal/probecontract"
)

func TestManualMovieWorkflowCountsAttemptsAndWaitsForBackgroundLane(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	start := time.Date(2026, 10, 13, 9, 0, 0, 0, time.UTC)
	env.SetStartTime(start)
	input := MovieWarmInput{Limit: 2, RunUntil: start.Add(time.Minute)}
	calls := 0
	env.RegisterActivityWithOptions(func(_ context.Context, request probecontract.MovieWarmRequest) (probecontract.WarmResponse, error) {
		if !request.RunUntil.Equal(input.RunUntil) {
			t.Error("manual deadline changed")
		}
		calls++
		switch calls {
		case 1:
			return probecontract.WarmResponse{WindowOpen: true, Busy: true}, nil
		case 2:
			return probecontract.WarmResponse{WindowOpen: true, Attempted: 1, Failed: 1}, nil
		default:
			return probecontract.WarmResponse{WindowOpen: true, Attempted: 1, Refreshed: 1}, nil
		}
	}, activity.RegisterOptions{Name: MovieWarmActivityName})
	env.ExecuteWorkflow(WarmMoviesWorkflow, input)
	if err := env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	var summary MovieWarmSummary
	if err := env.GetWorkflowResult(&summary); err != nil {
		t.Fatal(err)
	}
	if calls != 3 || summary.Attempted != 2 || summary.Refreshed != 1 || summary.Failed != 1 {
		t.Fatalf("calls=%d summary=%+v", calls, summary)
	}
	if elapsed := env.Now().Sub(start); elapsed != 35*time.Second {
		t.Fatalf("backoff=%s", elapsed)
	}
}

func TestManualMovieWorkflowStopsAtDeadlineOrEmptyQueue(t *testing.T) {
	for _, busy := range []bool{false, true} {
		var suite testsuite.WorkflowTestSuite
		env := suite.NewTestWorkflowEnvironment()
		start := time.Date(2026, 10, 13, 9, 0, 0, 0, time.UTC)
		env.SetStartTime(start)
		calls := 0
		env.RegisterActivityWithOptions(func(context.Context, probecontract.MovieWarmRequest) (probecontract.WarmResponse, error) {
			calls++
			return probecontract.WarmResponse{WindowOpen: true, Busy: busy}, nil
		}, activity.RegisterOptions{Name: MovieWarmActivityName})
		env.ExecuteWorkflow(WarmMoviesWorkflow, MovieWarmInput{Limit: 10, RunUntil: start.Add(7 * time.Second)})
		if err := env.GetWorkflowError(); err != nil {
			t.Fatal(err)
		}
		if busy {
			if calls != 2 || env.Now().Sub(start) != 7*time.Second {
				t.Fatalf("deadline calls=%d now=%s", calls, env.Now())
			}
		} else if calls != 1 {
			t.Fatalf("empty queue calls=%d", calls)
		}
	}
}

func TestManualMovieWorkflowRejectsUnboundedInput(t *testing.T) {
	start := time.Now().UTC()
	for _, input := range []MovieWarmInput{
		{Limit: 0, RunUntil: start.Add(time.Minute)},
		{Limit: 501, RunUntil: start.Add(time.Minute)},
		{Limit: 1},
		{Limit: 1, RunUntil: start.Add(time.Hour)},
	} {
		var suite testsuite.WorkflowTestSuite
		env := suite.NewTestWorkflowEnvironment()
		env.SetStartTime(start)
		env.ExecuteWorkflow(WarmMoviesWorkflow, input)
		if env.GetWorkflowError() == nil {
			t.Fatalf("accepted %+v", input)
		}
	}
}

func TestManualMovieActivityRejectsExpiredDeadlineWithoutIO(t *testing.T) {
	now := time.Date(2026, 10, 13, 9, 0, 0, 0, time.UTC)
	a := &Activities{Window: probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6}, Now: func() time.Time { return now }}
	for _, request := range []probecontract.MovieWarmRequest{{}, {RunUntil: now.Add(-time.Second)}} {
		result, err := a.WarmMovie(t.Context(), request)
		if err != nil || result.WindowOpen {
			t.Fatalf("closed activity=%+v err=%v", result, err)
		}
	}
}
