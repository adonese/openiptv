package streamprobeworker

import (
	"context"
	"errors"
	"time"

	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"
	"openiptv/server/iptv-catalog/internal/probecontract"
)

const (
	MovieWarmWorkflowName = "openiptv.movie-detail-warm.v1"
	MovieWarmActivityName = "openiptv.warm-movie-detail.v1"
	MaximumMovieWarmItems = 500
)

type MovieWarmInput struct {
	Limit    int       `json:"limit"`
	RunUntil time.Time `json:"run_until"`
}

type MovieWarmSummary struct {
	Attempted int `json:"attempted"`
	Refreshed int `json:"refreshed"`
	Failed    int `json:"failed"`
}

// WarmMoviesWorkflow is started explicitly through the private Temporal API.
// It shares the worker's single activity slot and the catalog's background lock.
// Only counts and an absolute deadline enter Temporal history; no media data does.
func WarmMoviesWorkflow(ctx workflow.Context, input MovieWarmInput) (MovieWarmSummary, error) {
	var summary MovieWarmSummary
	remaining := input.RunUntil.Sub(workflow.Now(ctx))
	if input.Limit < 1 || input.Limit > MaximumMovieWarmItems || remaining <= 0 || remaining > probecontract.MaximumMovieWarmRun {
		return summary, errors.New("movie warming requires a limit of 1..500 and a deadline within 30 minutes")
	}
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout:    30 * time.Second,
		ScheduleToCloseTimeout: 2 * time.Minute,
		RetryPolicy:            &temporal.RetryPolicy{MaximumAttempts: 1},
	})
	for summary.Attempted < input.Limit && workflow.Now(ctx).Before(input.RunUntil) {
		var result probecontract.WarmResponse
		err := workflow.ExecuteActivity(ctx, MovieWarmActivityName, probecontract.MovieWarmRequest{RunUntil: input.RunUntil}).Get(ctx, &result)
		if err != nil {
			if !workflow.Now(ctx).Before(input.RunUntil) {
				return summary, nil
			}
			return summary, err
		}
		summary.Attempted += result.Attempted
		summary.Refreshed += result.Refreshed
		summary.Failed += result.Failed
		if !result.WindowOpen || (!result.Busy && result.Attempted == 0) || summary.Attempted >= input.Limit {
			break
		}
		pause := time.Second
		if result.Busy {
			pause = 5 * time.Second
		} else if result.Failed > 0 {
			pause = 30 * time.Second
		}
		if remaining := input.RunUntil.Sub(workflow.Now(ctx)); remaining < pause {
			pause = remaining
		}
		if pause > 0 {
			if err := workflow.Sleep(ctx, pause); err != nil {
				return summary, err
			}
		}
	}
	return summary, nil
}

func (a *Activities) WarmMovie(ctx context.Context, request probecontract.MovieWarmRequest) (probecontract.WarmResponse, error) {
	now := time.Now()
	if a.Now != nil {
		now = a.Now()
	}
	ctx, cancel, open, err := request.Context(ctx, a.Window, now)
	defer cancel()
	if err != nil || !open {
		return probecontract.WarmResponse{}, err
	}
	return a.Catalog.WarmMovie(ctx, request)
}
