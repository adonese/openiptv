package main

import (
	"context"
	"database/sql"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
	_ "time/tzdata" // sports guide sources name IANA timezones

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/stdlib"
	"go.temporal.io/api/serviceerror"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/worker"
	"go.temporal.io/sdk/workflow"

	"openiptv/server/iptv-catalog/internal/myanimelist"
	"openiptv/server/iptv-catalog/internal/temporalworker"
)

func main() {
	log.SetFlags(log.LstdFlags | log.Lmicroseconds | log.LUTC)
	var configPath string
	flag.StringVar(&configPath, "config", "/etc/iptv-temporal-worker/config.yaml", "path to worker YAML configuration")
	flag.Parse()

	cfg, err := temporalworker.LoadConfig(configPath)
	if err != nil {
		log.Fatal(err)
	}
	databaseURL, err := temporalworker.ReadSecretFile(cfg.DatabaseURLFile, "database URL file")
	if err != nil {
		log.Fatal(err)
	}
	databaseConfig, err := pgx.ParseConfig(databaseURL)
	if err != nil {
		log.Fatal("parse catalog database URL: invalid value")
	}
	db := sql.OpenDB(stdlib.GetConnector(*databaseConfig))
	defer db.Close()
	pingCtx, cancelPing := context.WithTimeout(context.Background(), 10*time.Second)
	if err := db.PingContext(pingCtx); err != nil {
		cancelPing()
		log.Fatal("connect to catalog database: unavailable")
	}
	cancelPing()

	tlsConfig, err := cfg.TLSConfig()
	if err != nil {
		log.Fatal(err)
	}
	clientOptions := client.Options{
		HostPort:  cfg.Temporal.HostPort,
		Namespace: cfg.Temporal.Namespace,
		ConnectionOptions: client.ConnectionOptions{
			TLS: tlsConfig,
		},
	}
	if cfg.Temporal.BearerTokenFile != "" {
		clientOptions.Credentials = client.NewAPIKeyDynamicCredentials(func(context.Context) (string, error) {
			return temporalworker.ReadSecretFile(cfg.Temporal.BearerTokenFile, "Temporal bearer token file")
		})
	}
	temporalClient, err := client.Dial(clientOptions)
	if err != nil {
		log.Fatalf("connect to Temporal: %v", err)
	}
	defer temporalClient.Close()

	sources := make(map[string]temporalworker.SourceConfig, len(cfg.Sources))
	for _, source := range cfg.Sources {
		sources[source.Name] = source
	}
	sportsGuideSources := make(map[string]temporalworker.SportsGuideSourceConfig, len(cfg.SportsGuideSources))
	for _, source := range cfg.SportsGuideSources {
		sportsGuideSources[source.Name] = source
	}
	activities := &temporalworker.Activities{
		DB: db,
		HTTPClient: &http.Client{
			Timeout: cfg.HTTPRequestTimeout,
			CheckRedirect: func(request *http.Request, via []*http.Request) error {
				if len(via) >= 5 {
					return errors.New("football fixture source exceeded five redirects")
				}
				if request.URL.Scheme != "https" || request.URL.User != nil {
					return errors.New("football fixture source redirected outside credential-free HTTPS")
				}
				return nil
			},
		},
		Sources:            sources,
		SportsGuideSources: sportsGuideSources,
	}
	temporalWorker := worker.New(temporalClient, cfg.Temporal.TaskQueue, worker.Options{})
	temporalWorker.RegisterWorkflowWithOptions(temporalworker.CategoryGroupingWorkflow, workflow.RegisterOptions{
		Name: temporalworker.CategoryGroupingWorkflowName,
	})
	temporalWorker.RegisterWorkflowWithOptions(temporalworker.FootballFixturesWorkflow, workflow.RegisterOptions{
		Name: temporalworker.FootballFixturesWorkflowName,
	})
	temporalWorker.RegisterWorkflowWithOptions(temporalworker.FootballLiveWorkflow, workflow.RegisterOptions{
		Name: temporalworker.FootballLiveWorkflowName,
	})
	temporalWorker.RegisterWorkflowWithOptions(temporalworker.SportsGuideWorkflow, workflow.RegisterOptions{
		Name: temporalworker.SportsGuideWorkflowName,
	})
	temporalWorker.RegisterActivityWithOptions(activities.SyncSportsGuide, activity.RegisterOptions{
		Name: temporalworker.SportsGuideActivityName,
	})
	temporalWorker.RegisterActivityWithOptions(activities.GroupLiveCategories, activity.RegisterOptions{
		Name: temporalworker.CategoryGroupingActivityName,
	})
	temporalWorker.RegisterActivityWithOptions(activities.SyncFootballFixtures, activity.RegisterOptions{
		Name: temporalworker.FootballFixturesActivityName,
	})
	temporalWorker.RegisterWorkflowWithOptions(temporalworker.MyAnimeListWorkflow, workflow.RegisterOptions{Name: myanimelist.FetchWorkflow})
	temporalWorker.RegisterWorkflowWithOptions(temporalworker.JikanWorkflow, workflow.RegisterOptions{Name: temporalworker.JikanWorkflowName})
	temporalWorker.RegisterWorkflowWithOptions(temporalworker.MALHTMLWorkflow, workflow.RegisterOptions{Name: temporalworker.MALHTMLWorkflowName})
	workers := append(temporalworker.NewMyAnimeListPageWorkers(temporalClient, cfg.Temporal.TaskQueue), temporalWorker)
	if err := runWorkers(temporalClient, cfg, workers); err != nil {
		log.Fatal(err)
	}
}

func runWorkers(temporalClient client.Client, cfg temporalworker.Config, workers []worker.Worker) error {
	for _, w := range workers {
		if err := w.Start(); err != nil {
			return fmt.Errorf("start Temporal worker: %w", err)
		}
		defer w.Stop()
	}
	startupCtx, cancelStartup := context.WithTimeout(context.Background(), 30*time.Second)
	err := ensureCronWorkflows(startupCtx, temporalClient, cfg)
	cancelStartup()
	if err != nil {
		return fmt.Errorf("ensure Temporal cron workflows: %w", err)
	}
	log.Printf("Temporal worker started namespace=%s task_queue=%s sources=%d sports_guide_sources=%d",
		cfg.Temporal.Namespace, cfg.Temporal.TaskQueue, len(cfg.Sources), len(cfg.SportsGuideSources))

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	<-ctx.Done()
	return nil
}

func ensureCronWorkflows(ctx context.Context, temporalClient client.Client, cfg temporalworker.Config) error {
	if err := ensureCronWorkflow(ctx, temporalClient, client.StartWorkflowOptions{
		ID:                                       temporalworker.CategoryGroupingWorkflowID,
		TaskQueue:                                cfg.Temporal.TaskQueue,
		CronSchedule:                             cfg.CategoryGroupingCron,
		WorkflowRunTimeout:                       10 * time.Minute,
		WorkflowExecutionErrorWhenAlreadyStarted: true,
	}, temporalworker.CategoryGroupingWorkflowName, temporalworker.CategoryGroupingInput{ProviderID: 1}); err != nil {
		return err
	}
	for _, source := range cfg.Sources {
		workflowName, cron, runTimeout := temporalworker.FootballFixturesWorkflowName, cfg.FootballFixturesCron, 10*time.Minute
		if source.LiveUpdates {
			workflowName, cron, runTimeout = temporalworker.FootballLiveWorkflowName, "* * * * *", 90*time.Second
		}
		if err := ensureCronWorkflow(ctx, temporalClient, client.StartWorkflowOptions{
			ID:                                       temporalworker.FootballFixturesWorkflowIDPrefix + source.Name,
			TaskQueue:                                cfg.Temporal.TaskQueue,
			CronSchedule:                             cron,
			WorkflowRunTimeout:                       runTimeout,
			WorkflowExecutionErrorWhenAlreadyStarted: true,
		}, workflowName, temporalworker.FootballFixturesInput{Source: source.Name}); err != nil {
			return err
		}
	}
	for _, source := range cfg.SportsGuideSources {
		if err := ensureCronWorkflow(ctx, temporalClient, client.StartWorkflowOptions{
			ID:                                       temporalworker.SportsGuideWorkflowIDPrefix + source.Name,
			TaskQueue:                                cfg.Temporal.TaskQueue,
			CronSchedule:                             cfg.SportsGuideCron,
			WorkflowRunTimeout:                       15 * time.Minute,
			WorkflowExecutionErrorWhenAlreadyStarted: true,
		}, temporalworker.SportsGuideWorkflowName, temporalworker.SportsGuideInput{Source: source.Name}); err != nil {
			return err
		}
	}
	return nil
}

func ensureCronWorkflow(
	ctx context.Context,
	temporalClient client.Client,
	options client.StartWorkflowOptions,
	workflowName string,
	input any,
) error {
	_, err := temporalClient.ExecuteWorkflow(ctx, options, workflowName, input)
	var alreadyStarted *serviceerror.WorkflowExecutionAlreadyStarted
	if errors.As(err, &alreadyStarted) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("start %s: %w", workflowName, err)
	}
	return nil
}
