package streamprobeworker

import (
	"time"

	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"
	"openiptv/server/iptv-catalog/internal/probecontract"
)

const (
	WorkflowName     = "openiptv.nightly-episode-enrichment.v1"
	ActivityName     = "openiptv.probe-stream-batch.v1"
	WorkflowID       = "openiptv-nightly-episode-enrichment-v1"
	LegacyWorkflowID = "openiptv-stream-probe-sweep-v1"
	DefaultTaskQueue = "openiptv-stream-probes"
)

func SweepWorkflow(ctx workflow.Context, window probecontract.DailyWindow) error {
	if err := window.Validate(); err != nil {
		return err
	}
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout: 2 * time.Minute,
		HeartbeatTimeout:    2 * time.Minute,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval: 30 * time.Second, BackoffCoefficient: 2,
			MaximumInterval: 5 * time.Minute, MaximumAttempts: 3,
		},
	})
	for batch := 0; batch < 256; batch++ {
		now := workflow.Now(ctx)
		open, boundary := window.Bounds(now)
		if !open {
			if err := workflow.Sleep(ctx, boundary.Sub(now)); err != nil {
				return err
			}
		}
		// Warm eight series for each video probe. When warming is idle, every
		// cycle probes. Each activity completes before another is scheduled.
		var summary BatchSummary
		err := workflow.ExecuteActivity(ctx, ActivityName, BatchInput{WarmOnly: batch%8 != 7}).Get(ctx, &summary)
		if err != nil || summary.Claimed+summary.Warmed+summary.WarmFailed == 0 {
			if err := workflow.Sleep(ctx, time.Minute); err != nil {
				return err
			}
		} else if summary.Failed > 0 || summary.WarmFailed > 0 {
			if err := workflow.Sleep(ctx, 30*time.Second); err != nil {
				return err
			}
		}
	}
	return workflow.NewContinueAsNewError(ctx, WorkflowName, window)
}
