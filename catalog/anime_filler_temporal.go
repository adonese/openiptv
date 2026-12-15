package main

import (
	"context"
	"errors"
	"time"

	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/temporal"

	"openiptv/server/iptv-catalog/internal/configloader"
	"openiptv/server/iptv-catalog/internal/myanimelist"
)

var errMyAnimeListPending = errors.New("MyAnimeList workflow is still pending")

type myAnimeListRunner interface {
	Fetch(context.Context, string, myanimelist.Input) (myanimelist.Result, error)
	Close()
}

type temporalMyAnimeListRunner struct {
	client client.Client
	queue  string
}

func newTemporalMyAnimeListRunner(cfg configloader.RecommendationTemporalValues) (*temporalMyAnimeListRunner, error) {
	c, err := client.NewLazyClient(client.Options{HostPort: cfg.HostPort, Namespace: cfg.Namespace})
	if err != nil {
		return nil, err
	}
	return &temporalMyAnimeListRunner{client: c, queue: cfg.TaskQueue}, nil
}

func (r *temporalMyAnimeListRunner) Fetch(ctx context.Context, id string, in myanimelist.Input) (myanimelist.Result, error) {
	var result myanimelist.Result
	startCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	run, err := r.client.ExecuteWorkflow(startCtx, client.StartWorkflowOptions{
		ID: id, TaskQueue: r.queue, WorkflowExecutionTimeout: time.Hour,
		WorkflowIDConflictPolicy: enumspb.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING,
		WorkflowIDReusePolicy:    enumspb.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY,
	}, myanimelist.FetchWorkflow, in)
	cancel()
	if err == nil {
		// The durable run continues while a later catalog attempt rejoins it.
		waitCtx, stop := context.WithTimeout(ctx, 5*time.Minute)
		err = run.Get(waitCtx, &result)
		pending := err != nil && errors.Is(waitCtx.Err(), context.DeadlineExceeded)
		stop()
		if pending {
			return result, errMyAnimeListPending
		}
	}
	if err != nil {
		if until := myanimelist.PausedUntil(err); !until.IsZero() {
			return result, &animeSourceError{Source: AnimeSourceMyAnimeList, Message: "paused", RetryAfter: max(time.Minute, time.Until(until))}
		}
		var workflowErr *temporal.WorkflowExecutionError
		if errors.As(err, &workflowErr) {
			return result, &animeSourceError{Source: AnimeSourceMyAnimeList, Message: "workflow failed", RetryAfter: animeSourcePause}
		}
		return result, &animeSourceError{Source: "temporal", Message: "unavailable", RetryAfter: time.Minute}
	}
	return result, nil
}

func (r *temporalMyAnimeListRunner) Close() { r.client.Close() }
