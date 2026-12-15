package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"
	"unicode"

	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/api/serviceerror"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"

	"openiptv/server/iptv-catalog/internal/configloader"
)

const (
	subtitleTranslationWorkflowName = "openiptv.subtitle-translation.v1"
	subtitleTranslationActivityName = "openiptv.subtitle-translation-openai.v1"
	subtitleTranslationProgressName = "progress"
	maximumOpenAISubtitleResponse   = 2 << 20
)

// subtitleTranslationSourceCue is one cue as the workflow receives it. Only
// ID and Text reach the model; timing and positioning tags stay in the
// workflow so the result is a complete file.
type subtitleTranslationSourceCue struct {
	ID      int    `json:"id"`
	StartMS int64  `json:"start_ms"`
	EndMS   int64  `json:"end_ms"`
	Prefix  string `json:"prefix,omitempty"`
	Text    string `json:"text"`
}

type subtitleTranslationWorkflowInput struct {
	Version        string        `json:"version"`
	SourceLanguage string        `json:"source_language"`
	TargetLanguage string        `json:"target_language"`
	Title          string        `json:"title,omitempty"`
	Season         int           `json:"season,omitempty"`
	Episode        int           `json:"episode,omitempty"`
	BatchTimeout   time.Duration `json:"batch_timeout"`
	// Context holds source lines just before the first cue (read-only), for
	// batches cut from a longer track.
	Context []string                       `json:"context,omitempty"`
	Cues    []subtitleTranslationSourceCue `json:"cues"`
}

type subtitleTranslationWorkflowOutput struct {
	Cues []subtitleCue `json:"cues"`
}

type subtitleTranslationProgress struct {
	Done  int `json:"done"`
	Total int `json:"total"`
}

// subtitleTranslationCue is the model's unit: an id it must return unchanged
// and the text to translate.
type subtitleTranslationCue struct {
	ID   int    `json:"id"`
	Text string `json:"text"`
}

type subtitleTranslationActivityInput struct {
	Version        string                   `json:"version"`
	SourceLanguage string                   `json:"source_language"`
	TargetLanguage string                   `json:"target_language"`
	Title          string                   `json:"title,omitempty"`
	Season         int                      `json:"season,omitempty"`
	Episode        int                      `json:"episode,omitempty"`
	Context        []string                 `json:"context,omitempty"`
	Cues           []subtitleTranslationCue `json:"cues"`
}

type subtitleTranslationActivityOutput struct {
	Cues []subtitleTranslationCue `json:"cues"`
}

// subtitleTranslationWorkflowID names one attempt's workflow.
func subtitleTranslationWorkflowID(id string, attempt int) string {
	return fmt.Sprintf("subtitle-translation-%s-%d", id, attempt)
}

// subtitleTranslationBatches splits the cues into model requests, each with
// the few lines before it as read-only context.
func subtitleTranslationBatches(input subtitleTranslationWorkflowInput) []subtitleTranslationActivityInput {
	var batches []subtitleTranslationActivityInput
	for start := 0; start < len(input.Cues); start += subtitleTranslationBatchSize {
		end := min(start+subtitleTranslationBatchSize, len(input.Cues))
		batch := subtitleTranslationActivityInput{
			Version: input.Version, SourceLanguage: input.SourceLanguage, TargetLanguage: input.TargetLanguage,
			Title: input.Title, Season: input.Season, Episode: input.Episode,
		}
		if start == 0 {
			batch.Context = append(batch.Context, input.Context[max(0, len(input.Context)-subtitleTranslationContextCues):]...)
		}
		for _, cue := range input.Cues[max(0, start-subtitleTranslationContextCues):start] {
			batch.Context = append(batch.Context, cue.Text)
		}
		for _, cue := range input.Cues[start:end] {
			batch.Cues = append(batch.Cues, subtitleTranslationCue{ID: cue.ID, Text: cue.Text})
		}
		batches = append(batches, batch)
	}
	return batches
}

// subtitleTranslationWorkflow translates every batch, a few at a time, and
// returns the whole file's cues. Any batch that still fails after its retries
// fails the translation; a partly translated file is never returned.
func subtitleTranslationWorkflow(ctx workflow.Context, input subtitleTranslationWorkflowInput) (subtitleTranslationWorkflowOutput, error) {
	invalid := func(message string) (subtitleTranslationWorkflowOutput, error) {
		return subtitleTranslationWorkflowOutput{}, temporal.NewNonRetryableApplicationError(message, "InvalidInput", nil)
	}
	if input.BatchTimeout < 10*time.Second || input.BatchTimeout > 3*time.Minute {
		return invalid("invalid subtitle translation batch timeout")
	}
	if len(input.Cues) == 0 || len(input.Cues) > maximumSubtitleTranslationCues {
		return invalid("invalid subtitle translation cue count")
	}
	batches := subtitleTranslationBatches(input)
	progress := subtitleTranslationProgress{Total: len(batches)}
	if err := workflow.SetQueryHandler(ctx, subtitleTranslationProgressName, func() (subtitleTranslationProgress, error) {
		return progress, nil
	}); err != nil {
		return subtitleTranslationWorkflowOutput{}, err
	}
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		StartToCloseTimeout:    input.BatchTimeout,
		ScheduleToCloseTimeout: 3*input.BatchTimeout + time.Minute,
		RetryPolicy: &temporal.RetryPolicy{
			InitialInterval: 2 * time.Second, MaximumInterval: 10 * time.Second,
			BackoffCoefficient: 2, MaximumAttempts: 3,
		},
	})
	translated := make(map[int]string, len(input.Cues))
	selector := workflow.NewSelector(ctx)
	var failure error
	inFlight, next := 0, 0
	start := func(index int) {
		future := workflow.ExecuteActivity(ctx, subtitleTranslationActivityName, batches[index])
		selector.AddFuture(future, func(f workflow.Future) {
			inFlight--
			var output subtitleTranslationActivityOutput
			if err := f.Get(ctx, &output); err != nil {
				if failure == nil {
					failure = err
				}
				return
			}
			for _, cue := range output.Cues {
				translated[cue.ID] = cue.Text
			}
			progress.Done++
		})
		inFlight++
	}
	for ; next < len(batches) && inFlight < subtitleTranslationConcurrency; next++ {
		start(next)
	}
	for inFlight > 0 {
		selector.Select(ctx)
		if failure != nil {
			return subtitleTranslationWorkflowOutput{}, failure
		}
		if next < len(batches) {
			start(next)
			next++
		}
	}
	output := subtitleTranslationWorkflowOutput{Cues: make([]subtitleCue, 0, len(input.Cues))}
	for _, cue := range input.Cues {
		text, ok := translated[cue.ID]
		if !ok {
			return invalid("a translated batch omitted a cue")
		}
		if cue.Prefix != "" {
			text = cue.Prefix + text
		}
		output.Cues = append(output.Cues, subtitleCue{StartMS: cue.StartMS, EndMS: cue.EndMS, Text: text})
	}
	return output, nil
}

// OpenAISubtitleTranslator translates one batch with the Responses API.
type OpenAISubtitleTranslator struct {
	apiKey          string
	model           string
	reasoningEffort string
	endpoint        string
	client          *http.Client
}

func NewOpenAISubtitleTranslator(apiKey string, cfg SubtitleTranslationConfig) (*OpenAISubtitleTranslator, error) {
	apiKey = strings.TrimSpace(apiKey)
	if apiKey == "" || strings.ContainsAny(apiKey, "\r\n\t ") {
		return nil, errors.New("subtitle translation requires recommendations.ai_reranker.api_key")
	}
	if err := validateSubtitleTranslationConfig(cfg, configloader.RecommendationTemporalValues{HostPort: "127.0.0.1:7233", Namespace: "default", TaskQueue: "check"}); err != nil {
		return nil, err
	}
	return &OpenAISubtitleTranslator{
		apiKey: apiKey, model: cfg.Model, reasoningEffort: recommendationReasoningEffort(cfg.ReasoningEffort),
		endpoint: openAIResponsesEndpoint,
		client: &http.Client{
			Timeout: cfg.BatchTimeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return errors.New("OpenAI subtitle translation redirects are disabled")
			},
		},
	}, nil
}

func (t *OpenAISubtitleTranslator) Version() string {
	return subtitleTranslatorVersion(t.model, t.reasoningEffort)
}

const subtitleTranslationSystemPrompt = `You are a professional film and TV subtitle translator.
Translate each cue in "cues" from source_language into target_language, the way a streaming service's subtitles read: natural, idiomatic and concise, faithful to meaning and tone rather than word for word.
Rules:
- Return exactly one translation for every input id, with the same id. Never merge, split, drop or reorder cues.
- Each cue is read on its own while it is on screen; a sentence may continue in the next cue, so keep its continuation natural.
- Keep it short enough to read quickly: at most two lines, using "\n" for the line break. Keep a leading "-" for each speaker in dialogue cues.
- Keep the names of people, places and brands; write them in the target script the way that language's subtitles usually do.
- Translate sound and speaker descriptions in [brackets] or (parentheses) and keep the brackets. Keep music marks such as ♪ and tags such as <i>…</i> around the matching words.
- Translate profanity and slang faithfully but in the register professional subtitles use in that language.
- Lines in "context" come just before these cues and are only there to help; do not translate or return them.
- Output only the translations, without notes or explanations.`

func subtitleTranslationLanguageGuidance(target string) string {
	switch target {
	case "ar":
		return "Write Modern Standard Arabic as used in professional Arabic subtitles (not a dialect), with Arabic punctuation (، ؟) and Arabic-script names."
	case "fa", "ur":
		return "Use the standard written language with its own punctuation."
	case "zh-cn":
		return "Use Simplified Chinese characters and full-width punctuation."
	}
	return ""
}

func subtitleTranslationOutputSchema() map[string]any {
	return map[string]any{
		"type": "object", "additionalProperties": false, "required": []string{"cues"},
		"properties": map[string]any{"cues": map[string]any{
			"type": "array",
			"items": map[string]any{
				"type": "object", "additionalProperties": false, "required": []string{"id", "text"},
				"properties": map[string]any{"id": map[string]any{"type": "integer"}, "text": map[string]any{"type": "string"}},
			},
		}},
	}
}

func (t *OpenAISubtitleTranslator) Translate(ctx context.Context, input subtitleTranslationActivityInput) (subtitleTranslationActivityOutput, error) {
	request := map[string]any{
		"source_language": subtitleLanguageName(input.SourceLanguage),
		"target_language": subtitleLanguageName(input.TargetLanguage),
		"cues":            input.Cues,
	}
	if input.Title != "" {
		request["title"] = input.Title
	}
	if input.Season > 0 && input.Episode > 0 {
		request["season"], request["episode"] = input.Season, input.Episode
	}
	if len(input.Context) > 0 {
		request["context"] = input.Context
	}
	if guidance := subtitleTranslationLanguageGuidance(input.TargetLanguage); guidance != "" {
		request["target_language_notes"] = guidance
	}
	inputJSON, err := json.Marshal(request)
	if err != nil {
		return subtitleTranslationActivityOutput{}, fmt.Errorf("marshal subtitle translation input: %w", err)
	}
	payload := openAIResponsesRequest{
		Model: t.model, Store: false,
		Reasoning: openAIRecommendationReasoning{Effort: t.reasoningEffort},
		Input: []openAIRecommendationMessage{
			{Role: "system", Content: []openAIRecommendationContent{{Type: "input_text", Text: subtitleTranslationSystemPrompt}}},
			{Role: "user", Content: []openAIRecommendationContent{{Type: "input_text", Text: string(inputJSON)}}},
		},
		Text: openAIRecommendationTextConfig{Format: openAIRecommendationTextFormat{
			Type: "json_schema", Name: "subtitle_translation", Strict: true, Schema: subtitleTranslationOutputSchema(),
		}},
		MaxOutputTokens: 16384,
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return subtitleTranslationActivityOutput{}, fmt.Errorf("marshal OpenAI subtitle request: %w", err)
	}
	httpRequest, err := http.NewRequestWithContext(ctx, http.MethodPost, t.endpoint, bytes.NewReader(body))
	if err != nil {
		return subtitleTranslationActivityOutput{}, fmt.Errorf("create OpenAI subtitle request: %w", err)
	}
	httpRequest.Header.Set("Authorization", "Bearer "+t.apiKey)
	httpRequest.Header.Set("Content-Type", "application/json")
	httpRequest.Header.Set("Accept", "application/json")
	response, err := t.client.Do(httpRequest)
	if err != nil {
		return subtitleTranslationActivityOutput{}, fmt.Errorf("execute OpenAI subtitle request: %w", err)
	}
	defer response.Body.Close()
	if response.StatusCode < http.StatusOK || response.StatusCode >= http.StatusMultipleChoices {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
		return subtitleTranslationActivityOutput{}, recommendationAPIHTTPError{Status: response.StatusCode}
	}
	responseBody, err := io.ReadAll(io.LimitReader(response.Body, maximumOpenAISubtitleResponse+1))
	if err != nil || len(responseBody) > maximumOpenAISubtitleResponse {
		return subtitleTranslationActivityOutput{}, errors.New("read OpenAI subtitle response failed or exceeded its limit")
	}
	var decoded openAIResponsesResponse
	if err := json.Unmarshal(responseBody, &decoded); err != nil {
		return subtitleTranslationActivityOutput{}, fmt.Errorf("decode OpenAI subtitle response: %w", err)
	}
	outputText := decoded.outputText()
	if outputText == "" {
		return subtitleTranslationActivityOutput{}, errors.New("OpenAI subtitle response did not contain structured output")
	}
	var output subtitleTranslationActivityOutput
	decoder := json.NewDecoder(strings.NewReader(outputText))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&output); err != nil {
		return subtitleTranslationActivityOutput{}, fmt.Errorf("decode structured subtitle translation: %w", err)
	}
	log.Printf("subtitle translation model response model=%s cues=%d input_tokens=%d output_tokens=%d",
		t.model, len(input.Cues), decoded.Usage.InputTokens, decoded.Usage.OutputTokens)
	return output, nil
}

// alignSubtitleTranslation checks the model returned every cue once and
// nothing else, and puts the result in input order. An empty translation
// keeps the source text rather than blanking a line.
func alignSubtitleTranslation(input []subtitleTranslationCue, output []subtitleTranslationCue) ([]subtitleTranslationCue, error) {
	byID := make(map[int]string, len(output))
	for _, cue := range output {
		if _, duplicate := byID[cue.ID]; duplicate {
			return nil, errors.New("model returned a cue twice")
		}
		byID[cue.ID] = strings.TrimSpace(cue.Text)
	}
	if len(byID) != len(input) {
		return nil, errors.New("model returned a different number of cues")
	}
	aligned := make([]subtitleTranslationCue, 0, len(input))
	for _, cue := range input {
		text, ok := byID[cue.ID]
		if !ok {
			return nil, errors.New("model omitted or renumbered a cue")
		}
		if plainSubtitleText(text) == "" {
			if strings.ContainsFunc(cue.Text, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsNumber(r) }) {
				return nil, errors.New("model returned empty dialogue")
			}
			text = cue.Text
		}
		if len(text) > 8*len(cue.Text)+200 {
			return nil, errors.New("model returned an implausibly long cue")
		}
		aligned = append(aligned, subtitleTranslationCue{ID: cue.ID, Text: text})
	}
	return aligned, nil
}

type subtitleTranslationBatchTranslator interface {
	Version() string
	Translate(context.Context, subtitleTranslationActivityInput) (subtitleTranslationActivityOutput, error)
}

type subtitleTranslationTemporalActivity struct {
	translator subtitleTranslationBatchTranslator
}

func (a *subtitleTranslationTemporalActivity) Translate(ctx context.Context, input subtitleTranslationActivityInput) (subtitleTranslationActivityOutput, error) {
	invalid := func(message string) (subtitleTranslationActivityOutput, error) {
		return subtitleTranslationActivityOutput{}, temporal.NewNonRetryableApplicationError(message, "InvalidInput", nil)
	}
	if input.Version != a.translator.Version() {
		return invalid("subtitle translation model configuration does not match the worker")
	}
	if _, ok := subtitleTranslationLanguages[input.TargetLanguage]; !ok {
		return invalid("unsupported subtitle translation target")
	}
	if len(input.Cues) == 0 || len(input.Cues) > 2*subtitleTranslationBatchSize || len(input.Context) > 10 {
		return invalid("invalid subtitle translation batch size")
	}
	for _, cue := range input.Cues {
		if cue.Text == "" || len(cue.Text) > maximumSubtitleTranslationCueTextLength {
			return invalid("invalid subtitle translation cue")
		}
	}
	output, err := a.translator.Translate(ctx, input)
	if err != nil {
		var httpError recommendationAPIHTTPError
		if errors.As(err, &httpError) && httpError.Status >= 400 && httpError.Status < 500 && httpError.Status != 429 && httpError.Status != 408 {
			return subtitleTranslationActivityOutput{}, temporal.NewNonRetryableApplicationError(httpError.Error(), "OpenAIRejected", nil)
		}
		// Never record API response bodies, request headers or subtitle text in errors.
		return subtitleTranslationActivityOutput{}, errors.New("OpenAI subtitle translation request failed")
	}
	aligned, err := alignSubtitleTranslation(input.Cues, output.Cues)
	if err != nil {
		// A malformed answer is usually a one-off; Temporal retries the batch.
		return subtitleTranslationActivityOutput{}, fmt.Errorf("model returned an invalid subtitle translation: %w", err)
	}
	return subtitleTranslationActivityOutput{Cues: aligned}, nil
}

// subtitleTranslationRunner starts and follows translation workflows by
// workflow ID. The catalog uses Temporal; tests use an in-memory runner.
type subtitleTranslationRunner interface {
	Start(ctx context.Context, workflowID string, input subtitleTranslationWorkflowInput) error
	Wait(ctx context.Context, workflowID string) ([]subtitleCue, error)
	Progress(ctx context.Context, workflowID string) (subtitleTranslationProgress, error)
	Close()
}

type temporalSubtitleTranslationRunner struct {
	temporal configloader.RecommendationTemporalValues
	mu       sync.Mutex
	client   client.Client
}

func newTemporalSubtitleTranslationRunner(temporal configloader.RecommendationTemporalValues) *temporalSubtitleTranslationRunner {
	return &temporalSubtitleTranslationRunner{temporal: temporal}
}

func (r *temporalSubtitleTranslationRunner) connection(ctx context.Context) (client.Client, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.client != nil {
		return r.client, nil
	}
	c, err := dialRecommendationTemporal(ctx, r.temporal)
	if err != nil {
		return nil, errSubtitleTranslationUnavailable
	}
	r.client = c
	return c, nil
}

func (r *temporalSubtitleTranslationRunner) Start(ctx context.Context, workflowID string, input subtitleTranslationWorkflowInput) error {
	c, err := r.connection(ctx)
	if err != nil {
		return err
	}
	_, err = c.ExecuteWorkflow(ctx, client.StartWorkflowOptions{
		ID: workflowID, TaskQueue: r.temporal.TaskQueue,
		WorkflowExecutionTimeout: subtitleTranslationWorkflowTimeout,
		// Each attempt has its own ID; a repeated start of it joins the run.
		WorkflowIDConflictPolicy: enumspb.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING,
		WorkflowIDReusePolicy:    enumspb.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE,
	}, subtitleTranslationWorkflowName, input)
	if err != nil {
		var alreadyStarted *serviceerror.WorkflowExecutionAlreadyStarted
		var unavailable *serviceerror.Unavailable
		var deadline *serviceerror.DeadlineExceeded
		switch {
		case errors.As(err, &alreadyStarted):
			return nil
		case ctx.Err() != nil, errors.As(err, &deadline), errors.As(err, &unavailable):
			// The server may have committed the start before losing its reply.
			return errSubtitleTranslationStartUnconfirmed
		default:
			return errSubtitleTranslationUnavailable
		}
	}
	return nil
}

func (r *temporalSubtitleTranslationRunner) Wait(ctx context.Context, workflowID string) ([]subtitleCue, error) {
	c, err := r.connection(ctx)
	if err != nil {
		return nil, err
	}
	var output subtitleTranslationWorkflowOutput
	if err := c.GetWorkflow(ctx, workflowID, "").Get(ctx, &output); err != nil {
		var notFound *serviceerror.NotFound
		if errors.As(err, &notFound) {
			return nil, errSubtitleTranslationNotStarted
		}
		var terminal *temporal.WorkflowExecutionError
		if !errors.As(err, &terminal) {
			return nil, errSubtitleTranslationUnavailable
		}
		return nil, err
	}
	return output.Cues, nil
}

func (r *temporalSubtitleTranslationRunner) Progress(ctx context.Context, workflowID string) (subtitleTranslationProgress, error) {
	c, err := r.connection(ctx)
	if err != nil {
		return subtitleTranslationProgress{}, err
	}
	value, err := c.QueryWorkflow(ctx, workflowID, "", subtitleTranslationProgressName)
	if err != nil {
		return subtitleTranslationProgress{}, err
	}
	var progress subtitleTranslationProgress
	err = value.Get(&progress)
	return progress, err
}

func (r *temporalSubtitleTranslationRunner) Close() {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.client != nil {
		r.client.Close()
		r.client = nil
	}
}

func subtitleTranslationConfigFromValues(values configloader.SubtitleTranslationValues) SubtitleTranslationConfig {
	return SubtitleTranslationConfig{
		Enabled: values.Enabled, Model: values.Model, ReasoningEffort: values.ReasoningEffort,
		BatchTimeout: values.BatchTimeout, DailyLimit: values.DailyLimit,
	}
}

// runSubtitleTranslationCheck translates three synthetic cues through the
// worker, for deployment checks, or the English SubRip file at sourcePath
// into Arabic to judge a whole episode. Nothing is saved.
func runSubtitleTranslationCheck(ctx context.Context, values configloader.Values, sourcePath string) error {
	cfg := subtitleTranslationConfigFromValues(values.SubtitleTranslation)
	temporalValues := values.Recommendations.AIReranker.Temporal
	if err := validateSubtitleTranslationConfig(cfg, temporalValues); err != nil {
		return err
	}
	if !cfg.Enabled {
		return errors.New("subtitle_translation is disabled")
	}
	runner := newTemporalSubtitleTranslationRunner(temporalValues)
	defer runner.Close()
	input := subtitleTranslationWorkflowInput{
		Version: subtitleTranslatorVersion(cfg.Model, cfg.ReasoningEffort), SourceLanguage: "en", TargetLanguage: "ar",
		Title: "A Quiet Journey", BatchTimeout: cfg.BatchTimeout,
		Cues: []subtitleTranslationSourceCue{
			{ID: 1, StartMS: 1000, EndMS: 2500, Text: "Where were you last night?"},
			{ID: 2, StartMS: 2600, EndMS: 4000, Text: "[door slams]"},
			{ID: 3, StartMS: 4100, EndMS: 6000, Text: "-I told you.\n-No, you didn't."},
		},
	}
	if sourcePath != "" {
		content, err := os.ReadFile(sourcePath)
		if err != nil {
			return err
		}
		cues, err := parseSubRip(string(content))
		if err != nil {
			return err
		}
		input.Title = ""
		input.Cues, err = prepareSubRipTranslationCues(cues)
		if err != nil {
			return err
		}
	}
	id := subtitleTranslationWorkflowID(fmt.Sprintf("check%027x", time.Now().UnixNano())[:32], 1)
	ctx, cancel := context.WithTimeout(ctx, subtitleTranslationWorkflowTimeout)
	defer cancel()
	started := time.Now()
	if err := runner.Start(ctx, id, input); err != nil {
		return err
	}
	cues, err := runner.Wait(ctx, id)
	if err != nil {
		return fmt.Errorf("subtitle translation check failed: %w", err)
	}
	log.Printf("subtitle translation check passed model=%s duration=%s", cfg.Model, time.Since(started).Round(time.Millisecond))
	fmt.Print(formatSubRip(cues))
	return nil
}
