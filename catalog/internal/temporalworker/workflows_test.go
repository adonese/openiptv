package temporalworker

import (
	"context"
	"fmt"
	"testing"

	"github.com/stretchr/testify/mock"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/testsuite"
)

func TestCategoryGroupingWorkflowRunsActivity(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	environment := suite.NewTestWorkflowEnvironment()
	environment.RegisterActivityWithOptions(
		func(context.Context, CategoryGroupingInput) error { return nil },
		activity.RegisterOptions{Name: CategoryGroupingActivityName},
	)
	environment.OnActivity(CategoryGroupingActivityName, mock.Anything, CategoryGroupingInput{ProviderID: 1}).Return(nil).Once()
	environment.ExecuteWorkflow(CategoryGroupingWorkflow, CategoryGroupingInput{})
	if err := environment.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	environment.AssertExpectations(t)
}

func TestFootballFixturesWorkflowRunsNamedSourceActivity(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	environment := suite.NewTestWorkflowEnvironment()
	environment.RegisterActivityWithOptions(
		func(context.Context, FootballFixturesInput) error { return nil },
		activity.RegisterOptions{Name: FootballFixturesActivityName},
	)
	input := FootballFixturesInput{Source: "bbc"}
	environment.OnActivity(FootballFixturesActivityName, mock.Anything, input).Return(nil).Once()
	environment.ExecuteWorkflow(FootballFixturesWorkflow, input)
	if err := environment.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	environment.AssertExpectations(t)
}

func TestFootballLiveWorkflowRetriesTransientFailureWithinNextRefresh(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	environment := suite.NewTestWorkflowEnvironment()
	environment.RegisterActivityWithOptions(
		func(context.Context, FootballFixturesInput) error { return nil },
		activity.RegisterOptions{Name: FootballFixturesActivityName},
	)
	input := FootballFixturesInput{Source: "bbc-live"}
	environment.OnActivity(FootballFixturesActivityName, mock.Anything, input).Return(fmt.Errorf("temporary source failure")).Once()
	environment.OnActivity(FootballFixturesActivityName, mock.Anything, input).Return(nil).Once()
	environment.ExecuteWorkflow(FootballLiveWorkflow, input)
	if err := environment.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	environment.AssertExpectations(t)
}
