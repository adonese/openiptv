package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/worker"
	"go.temporal.io/sdk/workflow"

	"openiptv/server/iptv-catalog/internal/configloader"
)

const (
	recommendationTemporalWorkflowName = "openiptv.recommendation-rerank.v1"
	recommendationTemporalActivityName = "openiptv.recommendation-openai.v1"
	maximumRecommendationTemporalInput = 512 << 10
)

// Only this sanitized contract enters Temporal history. The original profile,
// provider offers, playback URLs and API key stay out of workflow payloads.
type recommendationTemporalInput struct {
	Version string                `json:"version"`
	Timeout time.Duration         `json:"timeout"`
	Input   aiRecommendationInput `json:"input"`
}

func validateRecommendationTemporalConfig(cfg configloader.RecommendationTemporalValues) error {
	if cfg.HostPort == "" {
		return nil
	}
	host, port, err := net.SplitHostPort(cfg.HostPort)
	ip := net.ParseIP(host)
	_, tailnet, _ := net.ParseCIDR("100.64.0.0/10")
	number, portErr := strconv.Atoi(port)
	if err != nil || portErr != nil || number < 1 || number > 65535 || ip == nil ||
		(!ip.IsLoopback() && !tailnet.Contains(ip)) {
		return errors.New("recommendation Temporal address must use loopback or a Tailscale IP and valid port")
	}
	if cfg.Namespace == "" || len(cfg.Namespace) > 128 || !safeSnapshotIdentifier(cfg.Namespace) ||
		cfg.TaskQueue == "" || len(cfg.TaskQueue) > 128 || !safeSnapshotIdentifier(cfg.TaskQueue) {
		return errors.New("recommendation Temporal namespace and task queue must be safe identifiers")
	}
	return nil
}

type TemporalRecommendationReranker struct {
	config AIRecommendationConfig
}

func NewTemporalRecommendationReranker(cfg AIRecommendationConfig) (*TemporalRecommendationReranker, error) {
	if err := validateAIRecommendationConfig(cfg); err != nil {
		return nil, err
	}
	if !cfg.Enabled || cfg.Temporal.HostPort == "" {
		return nil, errors.New("Temporal recommendation reranker is disabled or missing its address")
	}
	cfg.APIKey = "" // The submitting catalog never needs to retain a model credential here.
	return &TemporalRecommendationReranker{config: cfg}, nil
}

func (r *TemporalRecommendationReranker) Version() string {
	return recommendationAIVersion(r.config.Model, r.config.ReasoningEffort)
}

func recommendationTemporalWorkflowID(input recommendationTemporalInput, now time.Time) (string, error) {
	encoded, err := json.Marshal(input)
	if err != nil || len(encoded) > maximumRecommendationTemporalInput {
		return "", errors.New("recommendation Temporal input exceeds its size limit or is invalid")
	}
	return fmt.Sprintf("recommendation-%s-%x", now.UTC().Format("20060102"), sha256.Sum256(encoded)), nil
}

func dialRecommendationTemporal(ctx context.Context, cfg configloader.RecommendationTemporalValues) (client.Client, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	return client.DialContext(ctx, client.Options{HostPort: cfg.HostPort, Namespace: cfg.Namespace})
}

func (r *TemporalRecommendationReranker) Rerank(ctx context.Context, request RecommendationRerankRequest) ([]plannedSnapshotRow, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	input, allowed := buildAIRecommendationInput(request, r.config.CandidateLimit)
	if len(input.Rows) == 0 {
		return clonePlannedSnapshotRows(request.Rows), nil
	}
	payload := recommendationTemporalInput{Version: r.Version(), Timeout: r.config.RequestTimeout, Input: input}
	id, err := recommendationTemporalWorkflowID(payload, time.Now())
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, r.config.RequestTimeout+30*time.Second)
	defer cancel()
	c, err := dialRecommendationTemporal(ctx, r.config.Temporal)
	if err != nil {
		return nil, errors.New("recommendation Temporal service is unavailable")
	}
	defer c.Close()
	ranking, err := executeRecommendationTemporalWorkflow(
		ctx, c, recommendationTemporalStartOptions(id, r.config), payload,
	)
	if err != nil {
		return nil, err
	}
	// Validate independently at the catalog, even when the worker has validated it.
	return applyAIRecommendationRanking(request.Rows, ranking, allowed)
}

// recommendationWorkflowStarter is the part of the Temporal client the
// reranker uses; client.Client satisfies it.
type recommendationWorkflowStarter interface {
	ExecuteWorkflow(context.Context, client.StartWorkflowOptions, any, ...any) (client.WorkflowRun, error)
}

// Identical requests share a workflow ID. A running request is joined and a
// completed one is reused: the server refuses the duplicate start and the SDK
// returns that run instead. A failed, timed-out, cancelled or terminated run may
// be replaced, so one bad attempt is not served for the rest of the UTC day.
func recommendationTemporalStartOptions(id string, cfg AIRecommendationConfig) client.StartWorkflowOptions {
	return client.StartWorkflowOptions{
		ID: id, TaskQueue: cfg.Temporal.TaskQueue,
		WorkflowExecutionTimeout: cfg.RequestTimeout + 25*time.Second,
		WorkflowIDConflictPolicy: enumspb.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING,
		WorkflowIDReusePolicy:    enumspb.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY,
	}
}

func executeRecommendationTemporalWorkflow(
	ctx context.Context,
	starter recommendationWorkflowStarter,
	options client.StartWorkflowOptions,
	payload recommendationTemporalInput,
) (aiRecommendationOutput, error) {
	run, err := starter.ExecuteWorkflow(ctx, options, recommendationTemporalWorkflowName, payload)
	if err != nil {
		return aiRecommendationOutput{}, errors.New("recommendation Temporal workflow could not start")
	}
	var ranking aiRecommendationOutput
	if err := run.Get(ctx, &ranking); err != nil {
		return aiRecommendationOutput{}, errors.New("recommendation Temporal workflow failed or timed out")
	}
	return ranking, nil
}

func recommendationRerankWorkflow(ctx workflow.Context, input recommendationTemporalInput) (aiRecommendationOutput, error) {
	if input.Timeout < 5*time.Second || input.Timeout > 2*time.Minute {
		return aiRecommendationOutput{}, temporal.NewNonRetryableApplicationError("invalid recommendation timeout", "InvalidInput", nil)
	}
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout:    input.Timeout,
		ScheduleToCloseTimeout: input.Timeout + 15*time.Second,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval: 2 * time.Second, MaximumInterval: 5 * time.Second,
			BackoffCoefficient: 2, MaximumAttempts: 2,
		},
	})
	var output aiRecommendationOutput
	err := workflow.ExecuteActivity(ctx, recommendationTemporalActivityName, input).Get(ctx, &output)
	return output, err
}

type recommendationTemporalActivity struct {
	reranker *OpenAIRecommendationReranker
}

func (a *recommendationTemporalActivity) Rerank(ctx context.Context, input recommendationTemporalInput) (aiRecommendationOutput, error) {
	invalid := func(message string) (aiRecommendationOutput, error) {
		return aiRecommendationOutput{}, temporal.NewNonRetryableApplicationError(message, "InvalidInput", nil)
	}
	if input.Version != a.reranker.Version() {
		return invalid("recommendation model configuration does not match the worker")
	}
	if _, err := recommendationTemporalWorkflowID(input, time.Time{}); err != nil {
		return invalid("recommendation input exceeds its size limit")
	}
	if len(input.Input.Rows) == 0 || len(input.Input.Rows) > 128 || len(input.Input.Taste.Seeds) > 20 {
		return invalid("invalid recommendation row or seed count")
	}
	allowed := make(map[RecommendationRowKind]map[string]struct{})
	count := 0
	for _, row := range input.Input.Rows {
		if _, found := allowed[row.Kind]; found || len(row.Candidates) == 0 {
			return invalid("duplicate or empty recommendation row")
		}
		allowed[row.Kind] = make(map[string]struct{})
		for _, candidate := range row.Candidates {
			if _, found := allowed[row.Kind][candidate.WorkID]; found || candidate.WorkID == "" {
				return invalid("duplicate or empty recommendation candidate")
			}
			allowed[row.Kind][candidate.WorkID] = struct{}{}
			count++
		}
	}
	if count > a.reranker.candidateLimit {
		return invalid("recommendation candidate limit exceeded")
	}
	output, err := a.reranker.rankInput(ctx, input.Input)
	if err != nil {
		var httpError recommendationAPIHTTPError
		if errors.As(err, &httpError) && httpError.Status >= 400 && httpError.Status < 500 && httpError.Status != 429 && httpError.Status != 408 {
			return aiRecommendationOutput{}, temporal.NewNonRetryableApplicationError(httpError.Error(), "OpenAIRejected", nil)
		}
		// Never record API response bodies, request headers or input data in errors.
		return aiRecommendationOutput{}, errors.New("OpenAI recommendation request failed")
	}
	if _, err := applyAIRecommendationRanking(nil, output, allowed); err != nil {
		return invalid("model returned an invalid recommendation ranking")
	}
	activity.GetLogger(ctx).Info("Recommendation rerank completed", "model", a.reranker.model, "rows", len(output.Rows), "candidates", count)
	return output, nil
}

func runRecommendationWorker(paths configloader.Paths, check bool) error {
	values, err := configloader.Load(paths)
	if err != nil {
		return err
	}
	v := values.Recommendations.AIReranker
	cfg := AIRecommendationConfig{
		Enabled: v.Enabled, APIKey: v.APIKey, Model: v.Model, ReasoningEffort: v.ReasoningEffort,
		RequestTimeout: v.RequestTimeout, CandidateLimit: v.CandidateLimit, Temporal: v.Temporal,
	}
	if err := validateAIRecommendationConfig(cfg); err != nil {
		return err
	}
	if !cfg.Enabled || cfg.Temporal.HostPort == "" {
		return errors.New("recommendation worker requires an enabled reranker and Temporal address")
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if check {
		reranker, err := NewTemporalRecommendationReranker(cfg)
		if err != nil {
			return err
		}
		rows, err := reranker.Rerank(ctx, RecommendationRerankRequest{Rows: []plannedSnapshotRow{{
			Spec: RecommendationSnapshotRowSpec{Kind: RowYourGenres, Title: "Your Genres", Limit: 2},
			Items: []plannedSnapshotItem{
				{Ranked: RankedRecommendation{WorkID: "check-drama", Score: 2}, Features: RecommendationWorkFeatures{WorkID: "check-drama", Title: "A Quiet Journey", MediaType: ContentMovie, Genres: []string{"Drama"}}},
				{Ranked: RankedRecommendation{WorkID: "check-comedy", Score: 1}, Features: RecommendationWorkFeatures{WorkID: "check-comedy", Title: "A Funny Evening", MediaType: ContentMovie, Genres: []string{"Comedy"}}},
			},
		}}})
		if err != nil {
			return err
		}
		log.Printf("recommendation check passed model=%s rows=%d", cfg.Model, len(rows))
		return nil
	}
	reranker, err := NewOpenAIRecommendationReranker(cfg)
	if err != nil {
		return err
	}
	c, err := dialRecommendationTemporal(ctx, cfg.Temporal)
	if err != nil {
		return errors.New("connect to recommendation Temporal service: unavailable")
	}
	defer c.Close()
	translation := subtitleTranslationConfigFromValues(values.SubtitleTranslation)
	var translator *OpenAISubtitleTranslator
	if translation.Enabled {
		if translator, err = NewOpenAISubtitleTranslator(cfg.APIKey, translation); err != nil {
			return err
		}
	}
	genres := genreClassificationConfigFromValues(values.GenreClassification)
	var genreClassifier *OpenAIGenreClassifier
	if genres.Enabled {
		if genreClassifier, err = NewOpenAIGenreClassifier(cfg.APIKey, genres); err != nil {
			return err
		}
	}
	activities := 1
	if translator != nil {
		// Translation batches wait on the model, not on this host.
		activities += subtitleTranslationConcurrency
	}
	if genreClassifier != nil {
		// The catalog sends one genre batch at a time.
		activities++
	}
	w := worker.New(c, cfg.Temporal.TaskQueue, worker.Options{
		MaxConcurrentActivityExecutionSize:     activities,
		MaxConcurrentWorkflowTaskExecutionSize: 2,
		WorkerStopTimeout:                      15 * time.Second,
	})
	w.RegisterWorkflowWithOptions(recommendationRerankWorkflow, workflow.RegisterOptions{Name: recommendationTemporalWorkflowName})
	a := &recommendationTemporalActivity{reranker: reranker}
	w.RegisterActivityWithOptions(a.Rerank, activity.RegisterOptions{Name: recommendationTemporalActivityName})
	if translator != nil {
		w.RegisterWorkflowWithOptions(subtitleTranslationWorkflow, workflow.RegisterOptions{Name: subtitleTranslationWorkflowName})
		translation := &subtitleTranslationTemporalActivity{translator: translator}
		w.RegisterActivityWithOptions(translation.Translate, activity.RegisterOptions{Name: subtitleTranslationActivityName})
	}
	if genreClassifier != nil {
		w.RegisterWorkflowWithOptions(genreClassificationWorkflow, workflow.RegisterOptions{Name: genreClassificationWorkflowName})
		classification := &genreClassificationTemporalActivity{classifier: genreClassifier}
		w.RegisterActivityWithOptions(classification.Classify, activity.RegisterOptions{Name: genreClassificationActivityName})
	}
	if err := w.Start(); err != nil {
		return errors.New("start recommendation Temporal worker: unavailable")
	}
	defer w.Stop()
	log.Printf("recommendation worker ready model=%s reasoning=%s task_queue=%s subtitle_translation=%t genre_classification=%t",
		cfg.Model, cfg.ReasoningEffort, cfg.Temporal.TaskQueue, translator != nil, genreClassifier != nil)
	<-ctx.Done()
	return nil
}
