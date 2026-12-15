package temporalworker

import (
	"time"

	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"
)

const (
	TaskQueueDefault                 = "openiptv-catalog"
	CategoryGroupingWorkflowName     = "openiptv.category-grouping.v1"
	CategoryGroupingActivityName     = "openiptv.group-live-categories.v1"
	FootballLiveWorkflowName         = "openiptv.football-live.v1"
	FootballFixturesWorkflowName     = "openiptv.football-fixtures.v1"
	FootballFixturesActivityName     = "openiptv.sync-football-fixtures.v1"
	CategoryGroupingWorkflowID       = "openiptv-category-grouping-v1"
	FootballFixturesWorkflowIDPrefix = "openiptv-football-fixtures-v1-"
	SportsGuideWorkflowName          = "openiptv.sports-guide.v1"
	SportsGuideActivityName          = "openiptv.sync-sports-guide.v1"
	SportsGuideWorkflowIDPrefix      = "openiptv-sports-guide-v1-"
)

type CategoryGroupingInput struct {
	ProviderID int64 `json:"provider_id"`
}

type FootballFixturesInput struct {
	Source string `json:"source"`
}

type SportsGuideInput struct {
	Source string `json:"source"`
}

func CategoryGroupingWorkflow(ctx workflow.Context, input CategoryGroupingInput) error {
	if input.ProviderID == 0 {
		input.ProviderID = 1
	}
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout: 5 * time.Minute,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval:    10 * time.Second,
			BackoffCoefficient: 2,
			MaximumInterval:    5 * time.Minute,
			MaximumAttempts:    5,
		},
	})
	return workflow.ExecuteActivity(ctx, CategoryGroupingActivityName, input).Get(ctx, nil)
}

func FootballFixturesWorkflow(ctx workflow.Context, input FootballFixturesInput) error {
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout: 3 * time.Minute,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval:    30 * time.Second,
			BackoffCoefficient: 2,
			MaximumInterval:    15 * time.Minute,
			MaximumAttempts:    5,
		},
	})
	return workflow.ExecuteActivity(ctx, FootballFixturesActivityName, input).Get(ctx, nil)
}

func FootballLiveWorkflow(ctx workflow.Context, input FootballFixturesInput) error {
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout: 40 * time.Second,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval: 5 * time.Second, MaximumInterval: 5 * time.Second, MaximumAttempts: 2,
		},
	})
	return workflow.ExecuteActivity(ctx, FootballFixturesActivityName, input).Get(ctx, nil)
}

func SportsGuideWorkflow(ctx workflow.Context, input SportsGuideInput) error {
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout: 3 * time.Minute,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval:    30 * time.Second,
			BackoffCoefficient: 2,
			MaximumInterval:    10 * time.Minute,
			MaximumAttempts:    4,
		},
	})
	return workflow.ExecuteActivity(ctx, SportsGuideActivityName, input).Get(ctx, nil)
}
