package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"go.temporal.io/api/serviceerror"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/worker"
	"go.temporal.io/sdk/workflow"

	"openiptv/server/iptv-catalog/internal/streamprobeworker"
)

func main() {
	log.SetFlags(log.LstdFlags | log.Lmicroseconds | log.LUTC)
	var configPath string
	flag.StringVar(&configPath, "config", "/etc/iptv-stream-probe-worker/config.yaml", "path to worker YAML configuration")
	flag.Parse()
	cfg, err := streamprobeworker.LoadConfig(configPath)
	if err != nil {
		log.Fatal(err)
	}
	catalogToken, err := streamprobeworker.ReadSecretFile(cfg.Catalog.TokenFile, "catalog probe token")
	if err != nil {
		log.Fatal(err)
	}
	tlsConfig, err := cfg.TLSConfig()
	if err != nil {
		log.Fatal(err)
	}
	clientOptions := client.Options{
		HostPort: cfg.Temporal.HostPort, Namespace: cfg.Temporal.Namespace,
		ConnectionOptions: client.ConnectionOptions{TLS: tlsConfig},
	}
	if cfg.Temporal.BearerTokenFile != "" {
		clientOptions.Credentials = client.NewAPIKeyDynamicCredentials(func(context.Context) (string, error) {
			return streamprobeworker.ReadSecretFile(cfg.Temporal.BearerTokenFile, "Temporal bearer token")
		})
	}
	temporalClient, err := client.Dial(clientOptions)
	if err != nil {
		log.Fatalf("connect to Temporal: %v", err)
	}
	defer temporalClient.Close()
	catalogHTTPClient := &http.Client{Timeout: 30 * time.Second}
	streamHTTPClient := &http.Client{
		Timeout: cfg.Probe.Timeout,
		CheckRedirect: func(request *http.Request, via []*http.Request) error {
			if len(via) >= 5 {
				return errors.New("stream exceeded five redirects")
			}
			if request.URL.Scheme != "http" && request.URL.Scheme != "https" {
				return errors.New("stream redirected to an unsupported protocol")
			}
			return nil
		},
	}
	activities := &streamprobeworker.Activities{
		Catalog: &streamprobeworker.CatalogClient{
			BaseURL: cfg.Catalog.BaseURL, Token: catalogToken, HTTPClient: catalogHTTPClient,
		},
		Runner: &streamprobeworker.FFprobeRunner{
			Path: cfg.Probe.FFprobePath, Timeout: cfg.Probe.Timeout, HTTPClient: streamHTTPClient,
		},
		WorkerID: cfg.WorkerID, BatchSize: cfg.Probe.BatchSize,
		Concurrency: cfg.Probe.Concurrency, LeaseDuration: cfg.Probe.LeaseDuration,
		Window: cfg.Window, WarmEpisodeCache: cfg.WarmEpisodeCache, WarmMovieCache: cfg.WarmMovieCache,
	}
	temporalWorker := worker.New(temporalClient, cfg.Temporal.TaskQueue, probeWorkerOptions())
	temporalWorker.RegisterWorkflowWithOptions(streamprobeworker.SweepWorkflow, workflow.RegisterOptions{
		Name: streamprobeworker.WorkflowName,
	})
	temporalWorker.RegisterActivityWithOptions(activities.ProbeBatch, activity.RegisterOptions{
		Name: streamprobeworker.ActivityName,
	})
	temporalWorker.RegisterWorkflowWithOptions(streamprobeworker.WarmMoviesWorkflow, workflow.RegisterOptions{
		Name: streamprobeworker.MovieWarmWorkflowName,
	})
	temporalWorker.RegisterActivityWithOptions(activities.WarmMovie, activity.RegisterOptions{
		Name: streamprobeworker.MovieWarmActivityName,
	})
	startupCtx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	err = ensureNightlyWorkflow(startupCtx, temporalClient, cfg)
	cancel()
	if err != nil {
		log.Fatal(err)
	}
	if err := temporalWorker.Start(); err != nil {
		log.Fatalf("start stream probe worker: %v", err)
	}
	log.Printf("stream probe worker started namespace=%s task_queue=%s batch=%d concurrency=%d timezone=%s start_hour=%d end_hour=%d warm_cache=%t warm_movies=%t",
		cfg.Temporal.Namespace, cfg.Temporal.TaskQueue, cfg.Probe.BatchSize, cfg.Probe.Concurrency, cfg.Window.Timezone, cfg.Window.StartHour, cfg.Window.EndHour, cfg.WarmEpisodeCache, cfg.WarmMovieCache)
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	<-ctx.Done()
	temporalWorker.Stop()
}

func probeWorkerOptions() worker.Options {
	return worker.Options{
		// Retries and restarts must never overlap provider stream connections.
		MaxConcurrentActivityExecutionSize: 1,
	}
}

func ensureNightlyWorkflow(ctx context.Context, temporalClient client.Client, cfg streamprobeworker.Config) error {
	if err := temporalClient.TerminateWorkflow(ctx, streamprobeworker.LegacyWorkflowID, "", "replaced by bounded overnight enrichment"); err != nil {
		var missing *serviceerror.NotFound
		if !errors.As(err, &missing) {
			return fmt.Errorf("retire legacy stream probe workflow: %w", err)
		}
	}
	_, err := temporalClient.ExecuteWorkflow(ctx, client.StartWorkflowOptions{
		ID: streamprobeworker.WorkflowID, TaskQueue: cfg.Temporal.TaskQueue,
		WorkflowExecutionErrorWhenAlreadyStarted: true,
	}, streamprobeworker.WorkflowName, cfg.Window)
	var alreadyStarted *serviceerror.WorkflowExecutionAlreadyStarted
	if errors.As(err, &alreadyStarted) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("start nightly episode workflow: %w", err)
	}
	return nil
}
