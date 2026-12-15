package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"

	"openiptv/server/iptv-catalog/internal/configloader"
)

const (
	genreClassificationWorkflowName = "openiptv.genre-classification.v1"
	genreClassificationActivityName = "openiptv.genre-classification-openai.v1"
	genreClassificationModeTitles   = "titles"
	genreClassificationModeLive     = "live"
	maximumGenreClassificationBatch = 200
	maximumGenreClassificationPlot  = 400 // characters
	maximumGenreClassificationText  = 512 // bytes, every other field
	maximumOpenAIGenreResponse      = 1 << 20
)

// genreClassificationItem is everything the model reads about one title or
// live channel. ID is a short number local to the batch. Stream URLs,
// provider credentials and account data are never part of it.
type genreClassificationItem struct {
	ID            string `json:"id"`
	Title         string `json:"title"`
	ProviderTitle string `json:"provider_title,omitempty"`
	Type          string `json:"type,omitempty"`
	Year          int    `json:"year,omitempty"`
	Plot          string `json:"plot,omitempty"`
	ProviderGenre string `json:"provider_genre,omitempty"`
	Category      string `json:"category,omitempty"`
	Region        string `json:"region,omitempty"`
	Language      string `json:"language,omitempty"`
	Country       string `json:"country,omitempty"`
}

type genreClassificationInput struct {
	Version      string                    `json:"version"`
	Mode         string                    `json:"mode"`
	BatchTimeout time.Duration             `json:"batch_timeout"`
	Items        []genreClassificationItem `json:"items"`
}

// genreClassificationAnswer is the model's answer for one item: up to three
// title genres or one live genre, none when it is unsure.
type genreClassificationAnswer struct {
	ID     string   `json:"id"`
	Genres []string `json:"genres"`
}

type genreClassificationOutput struct {
	Items        []genreClassificationAnswer `json:"items"`
	InputTokens  int                         `json:"input_tokens"`
	OutputTokens int                         `json:"output_tokens"`
}

func genreClassifierVersion(model, effort string) string {
	return "openai-" + model + "-" + recommendationReasoningEffort(effort) + "-" + genreClassificationPromptVersion
}

// genreClassificationVocabulary is the ids a mode may answer and how many.
func genreClassificationVocabulary(mode string) ([]string, int) {
	if mode == genreClassificationModeLive {
		ids := make([]string, 0, len(liveDirectoryGenres))
		for _, genre := range liveDirectoryGenres {
			ids = append(ids, genre.ID)
		}
		return ids, 1
	}
	ids := make([]string, 0, len(mediaGenres))
	for _, genre := range mediaGenres {
		ids = append(ids, genre.ID)
	}
	return ids, maximumMediaGenres
}

// genreClassificationWorkflowID names a batch by its content, so a batch sent
// again (after a catalog restart) joins or reuses the earlier run.
func genreClassificationWorkflowID(input genreClassificationInput) (string, error) {
	encoded, err := json.Marshal(input)
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("genre-classification-%s-%x", input.Mode, sha256.Sum256(encoded)), nil
}

func validateGenreClassificationInput(input genreClassificationInput) error {
	if input.Mode != genreClassificationModeTitles && input.Mode != genreClassificationModeLive {
		return errors.New("invalid genre classification mode")
	}
	if input.BatchTimeout < 10*time.Second || input.BatchTimeout > 3*time.Minute {
		return errors.New("invalid genre classification batch timeout")
	}
	if len(input.Items) == 0 || len(input.Items) > maximumGenreClassificationBatch {
		return errors.New("invalid genre classification batch size")
	}
	seen := make(map[string]struct{}, len(input.Items))
	for _, item := range input.Items {
		if _, duplicate := seen[item.ID]; duplicate || item.ID == "" || len(item.ID) > 16 ||
			strings.TrimSpace(item.Title) == "" || utf8.RuneCountInString(item.Plot) > maximumGenreClassificationPlot {
			return errors.New("invalid genre classification item")
		}
		seen[item.ID] = struct{}{}
		for _, text := range []string{item.Title, item.ProviderTitle, item.Type, item.ProviderGenre,
			item.Category, item.Region, item.Language, item.Country} {
			if len(text) > maximumGenreClassificationText {
				return errors.New("invalid genre classification item")
			}
		}
	}
	return nil
}

// genreClassificationWorkflow classifies one batch with one model request,
// retried a few times.
func genreClassificationWorkflow(ctx workflow.Context, input genreClassificationInput) (genreClassificationOutput, error) {
	if err := validateGenreClassificationInput(input); err != nil {
		return genreClassificationOutput{}, temporal.NewNonRetryableApplicationError(err.Error(), "InvalidInput", nil)
	}
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout:    input.BatchTimeout,
		ScheduleToCloseTimeout: 3*input.BatchTimeout + time.Minute,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval: 2 * time.Second, MaximumInterval: 10 * time.Second,
			BackoffCoefficient: 2, MaximumAttempts: 3,
		},
	})
	var output genreClassificationOutput
	err := workflow.ExecuteActivity(ctx, genreClassificationActivityName, input).Get(ctx, &output)
	return output, err
}

const genreClassificationPromptVersion = "genre-v1"

const genreClassificationTitlesPrompt = `You label the films and TV series of a household's IPTV catalog with genres for browsing.
For each entry in "items", return its id and up to three genre ids from "allowed_genres", most fitting first.
Rules:
- Rely first on what you know about the title itself (the same film or series under any language or transliteration, with its year when given), then on the plot, the provider's genre text and category, and the language or country.
- Titles can be Arabic, English, Turkish, French or other languages, transliterated, and can carry provider tags such as "AR-SUBS", "4K", "EN -" or a year; ignore the tags.
- "anime" is Japanese animation or a series made in that style; other animated works are "animation". Use "kids" only for works made for children, "family" for works made for all ages.
- "reality" is unscripted reality and competition shows, "talk" is talk, chat and variety shows, "documentary" is non-fiction.
- When you do not recognize the title and nothing in the entry is real evidence of its genre, return an empty list: a wrong genre is worse than none.
- Return every id exactly once, and nothing else.`

const genreClassificationLivePrompt = `You file the live TV channels of a household's IPTV lineup under one browsing genre each.
For each entry in "items" (a channel name, its provider category and the country or language group it is listed under), return its id and at most one genre id from "allowed_genres".
Genres: sports; news (news and current affairs); entertainment (general, drama and variety channels); movies; kids; documentary (also nature, history, science and travel); music; lifestyle (food, home, fashion, shopping); religion; loops (a channel replaying one show or one film series around the clock); radio.
Rely on what you know about the channel and its broadcaster, then on the name and category. When you do not recognize the channel and nothing in the entry is real evidence, return an empty list: a wrong genre is worse than none.
Return every id exactly once, and nothing else.`

func genreClassificationOutputSchema(allowed []string) map[string]any {
	return map[string]any{
		"type": "object", "additionalProperties": false, "required": []string{"items"},
		"properties": map[string]any{"items": map[string]any{
			"type": "array",
			"items": map[string]any{
				"type": "object", "additionalProperties": false, "required": []string{"id", "genres"},
				"properties": map[string]any{
					"id":     map[string]any{"type": "string"},
					"genres": map[string]any{"type": "array", "items": map[string]any{"type": "string", "enum": allowed}},
				},
			},
		}},
	}
}

// OpenAIGenreClassifier classifies one batch with the Responses API.
type OpenAIGenreClassifier struct {
	apiKey          string
	model           string
	reasoningEffort string
	endpoint        string
	client          *http.Client
}

func NewOpenAIGenreClassifier(apiKey string, cfg GenreClassificationConfig) (*OpenAIGenreClassifier, error) {
	apiKey = strings.TrimSpace(apiKey)
	if apiKey == "" || strings.ContainsAny(apiKey, "\r\n\t ") {
		return nil, errors.New("genre classification requires recommendations.ai_reranker.api_key")
	}
	if err := validateGenreClassificationConfig(cfg, configloader.RecommendationTemporalValues{HostPort: "127.0.0.1:7233", Namespace: "default", TaskQueue: "check"}); err != nil {
		return nil, err
	}
	return &OpenAIGenreClassifier{
		apiKey: apiKey, model: cfg.Model, reasoningEffort: recommendationReasoningEffort(cfg.ReasoningEffort),
		endpoint: openAIResponsesEndpoint,
		client: &http.Client{
			Timeout: cfg.BatchTimeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return errors.New("OpenAI genre classification redirects are disabled")
			},
		},
	}, nil
}

func (c *OpenAIGenreClassifier) Version() string {
	return genreClassifierVersion(c.model, c.reasoningEffort)
}

func (c *OpenAIGenreClassifier) Classify(ctx context.Context, input genreClassificationInput) (genreClassificationOutput, error) {
	allowed, _ := genreClassificationVocabulary(input.Mode)
	prompt := genreClassificationTitlesPrompt
	if input.Mode == genreClassificationModeLive {
		prompt = genreClassificationLivePrompt
	}
	inputJSON, err := json.Marshal(map[string]any{"allowed_genres": allowed, "items": input.Items})
	if err != nil {
		return genreClassificationOutput{}, fmt.Errorf("marshal genre classification input: %w", err)
	}
	payload := openAIResponsesRequest{
		Model: c.model, Store: false,
		Reasoning: openAIRecommendationReasoning{Effort: c.reasoningEffort},
		Input: []openAIRecommendationMessage{
			{Role: "system", Content: []openAIRecommendationContent{{Type: "input_text", Text: prompt}}},
			{Role: "user", Content: []openAIRecommendationContent{{Type: "input_text", Text: string(inputJSON)}}},
		},
		Text: openAIRecommendationTextConfig{Format: openAIRecommendationTextFormat{
			Type: "json_schema", Name: "genre_classification", Strict: true, Schema: genreClassificationOutputSchema(allowed),
		}},
		MaxOutputTokens: 16384,
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return genreClassificationOutput{}, fmt.Errorf("marshal OpenAI genre request: %w", err)
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(body))
	if err != nil {
		return genreClassificationOutput{}, fmt.Errorf("create OpenAI genre request: %w", err)
	}
	request.Header.Set("Authorization", "Bearer "+c.apiKey)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Accept", "application/json")
	response, err := c.client.Do(request)
	if err != nil {
		return genreClassificationOutput{}, fmt.Errorf("execute OpenAI genre request: %w", err)
	}
	defer response.Body.Close()
	if response.StatusCode < http.StatusOK || response.StatusCode >= http.StatusMultipleChoices {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
		return genreClassificationOutput{}, recommendationAPIHTTPError{Status: response.StatusCode}
	}
	responseBody, err := io.ReadAll(io.LimitReader(response.Body, maximumOpenAIGenreResponse+1))
	if err != nil || len(responseBody) > maximumOpenAIGenreResponse {
		return genreClassificationOutput{}, errors.New("read OpenAI genre response failed or exceeded its limit")
	}
	var decoded openAIResponsesResponse
	if err := json.Unmarshal(responseBody, &decoded); err != nil {
		return genreClassificationOutput{}, fmt.Errorf("decode OpenAI genre response: %w", err)
	}
	outputText := decoded.outputText()
	if outputText == "" {
		return genreClassificationOutput{}, errors.New("OpenAI genre response did not contain structured output")
	}
	var answers struct {
		Items []genreClassificationAnswer `json:"items"`
	}
	decoder := json.NewDecoder(strings.NewReader(outputText))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&answers); err != nil {
		return genreClassificationOutput{}, fmt.Errorf("decode structured genre classification: %w", err)
	}
	log.Printf("genre classification model response model=%s mode=%s items=%d answers=%d input_tokens=%d output_tokens=%d",
		c.model, input.Mode, len(input.Items), len(answers.Items), decoded.Usage.InputTokens, decoded.Usage.OutputTokens)
	return genreClassificationOutput{
		Items: answers.Items, InputTokens: decoded.Usage.InputTokens, OutputTokens: decoded.Usage.OutputTokens,
	}, nil
}

// alignGenreClassification keeps one answer per input id with only allowed,
// distinct genres, at most the mode's limit. An answer for an unknown or
// repeated id is dropped; an item without an answer stays unclassified and
// is asked again in a later batch.
func alignGenreClassification(input genreClassificationInput, answers []genreClassificationAnswer) []genreClassificationAnswer {
	allowed, limit := genreClassificationVocabulary(input.Mode)
	wanted := make(map[string]bool, len(input.Items))
	for _, item := range input.Items {
		wanted[item.ID] = true
	}
	aligned := make([]genreClassificationAnswer, 0, len(answers))
	for _, answer := range answers {
		if !wanted[answer.ID] {
			continue
		}
		wanted[answer.ID] = false
		genres := make([]string, 0, limit)
		for _, genre := range answer.Genres {
			if slices.Contains(allowed, genre) && !slices.Contains(genres, genre) && len(genres) < limit {
				genres = append(genres, genre)
			}
		}
		aligned = append(aligned, genreClassificationAnswer{ID: answer.ID, Genres: genres})
	}
	return aligned
}

type genreBatchClassifier interface {
	Version() string
	Classify(context.Context, genreClassificationInput) (genreClassificationOutput, error)
}

type genreClassificationTemporalActivity struct {
	classifier genreBatchClassifier
}

func (a *genreClassificationTemporalActivity) Classify(ctx context.Context, input genreClassificationInput) (genreClassificationOutput, error) {
	invalid := func(message string) (genreClassificationOutput, error) {
		return genreClassificationOutput{}, temporal.NewNonRetryableApplicationError(message, "InvalidInput", nil)
	}
	if input.Version != a.classifier.Version() {
		return invalid("genre classification model configuration does not match the worker")
	}
	if err := validateGenreClassificationInput(input); err != nil {
		return invalid(err.Error())
	}
	output, err := a.classifier.Classify(ctx, input)
	if err != nil {
		var httpError recommendationAPIHTTPError
		if errors.As(err, &httpError) && httpError.Status >= 400 && httpError.Status < 500 && httpError.Status != 429 && httpError.Status != 408 {
			return genreClassificationOutput{}, temporal.NewNonRetryableApplicationError(httpError.Error(), "OpenAIRejected", nil)
		}
		// Never record API response bodies, request headers or titles in errors.
		return genreClassificationOutput{}, errors.New("OpenAI genre classification request failed")
	}
	output.Items = alignGenreClassification(input, output.Items)
	return output, nil
}

// genreClassificationRunner runs one batch's workflow. The catalog uses
// Temporal; tests use an in-memory runner.
type genreClassificationRunner interface {
	Classify(ctx context.Context, input genreClassificationInput) (genreClassificationOutput, error)
	Close()
}

type temporalGenreClassificationRunner struct {
	temporal configloader.RecommendationTemporalValues
	mu       sync.Mutex
	client   client.Client
}

func newTemporalGenreClassificationRunner(temporal configloader.RecommendationTemporalValues) *temporalGenreClassificationRunner {
	return &temporalGenreClassificationRunner{temporal: temporal}
}

func (r *temporalGenreClassificationRunner) connection(ctx context.Context) (client.Client, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.client != nil {
		return r.client, nil
	}
	c, err := dialRecommendationTemporal(ctx, r.temporal)
	if err != nil {
		return nil, errors.New("genre classification Temporal service is unavailable")
	}
	r.client = c
	return c, nil
}

func (r *temporalGenreClassificationRunner) Classify(ctx context.Context, input genreClassificationInput) (genreClassificationOutput, error) {
	id, err := genreClassificationWorkflowID(input)
	if err != nil {
		return genreClassificationOutput{}, err
	}
	c, err := r.connection(ctx)
	if err != nil {
		return genreClassificationOutput{}, err
	}
	// A batch sent again joins its running workflow or reuses its result; a
	// failed one may run again.
	run, err := c.ExecuteWorkflow(ctx, client.StartWorkflowOptions{
		ID: id, TaskQueue: r.temporal.TaskQueue,
		WorkflowExecutionTimeout: 3*input.BatchTimeout + 2*time.Minute,
		WorkflowIDConflictPolicy: enumspb.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING,
		WorkflowIDReusePolicy:    enumspb.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY,
	}, genreClassificationWorkflowName, input)
	if err != nil {
		return genreClassificationOutput{}, errors.New("genre classification workflow could not start")
	}
	var output genreClassificationOutput
	if err := run.Get(ctx, &output); err != nil {
		return genreClassificationOutput{}, errors.New("genre classification workflow failed or timed out")
	}
	return output, nil
}

func (r *temporalGenreClassificationRunner) Close() {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.client != nil {
		r.client.Close()
		r.client = nil
	}
}

func genreClassificationConfigFromValues(values configloader.GenreClassificationValues) GenreClassificationConfig {
	return GenreClassificationConfig{
		Enabled: values.Enabled, Model: values.Model, ReasoningEffort: values.ReasoningEffort,
		BatchSize: values.BatchSize, BatchTimeout: values.BatchTimeout, DailyBatchLimit: values.DailyBatchLimit,
	}
}
