package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/testsuite"

	"openiptv/server/iptv-catalog/internal/configloader"
)

func temporalRecommendationTestInput() recommendationTemporalInput {
	return recommendationTemporalInput{
		Version: recommendationAIVersion("gpt-6.1-sol", "low"), Timeout: 10 * time.Second,
		Input: aiRecommendationInput{Rows: []aiRecommendationRow{{
			Kind: RowYourGenres, Title: "Your Genres", Candidates: []aiRecommendationCandidate{
				{WorkID: "a", Title: "First", LocalScore: 2}, {WorkID: "b", Title: "Second", LocalScore: 1},
			},
		}}},
	}
}

func TestRecommendationTemporalWorkflowRetriesTransientFailure(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	var attempts int
	env.RegisterActivityWithOptions(func(context.Context, recommendationTemporalInput) (aiRecommendationOutput, error) {
		attempts++
		if attempts == 1 {
			return aiRecommendationOutput{}, errors.New("temporary network failure")
		}
		return aiRecommendationOutput{Rows: []aiRecommendationOutputRow{{Kind: RowYourGenres, WorkIDs: []string{"b", "a"}}}}, nil
	}, activity.RegisterOptions{Name: recommendationTemporalActivityName})
	env.ExecuteWorkflow(recommendationRerankWorkflow, temporalRecommendationTestInput())
	if err := env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	var result aiRecommendationOutput
	if err := env.GetWorkflowResult(&result); err != nil {
		t.Fatal(err)
	}
	if attempts != 2 || result.Rows[0].WorkIDs[0] != "b" {
		t.Fatalf("attempts=%d result=%v", attempts, result)
	}
}

func TestRecommendationTemporalWorkflowDoesNotRetryRejectedRequest(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	var attempts int
	env.RegisterActivityWithOptions(func(context.Context, recommendationTemporalInput) (aiRecommendationOutput, error) {
		attempts++
		return aiRecommendationOutput{}, temporal.NewNonRetryableApplicationError("rejected", "OpenAIRejected", nil)
	}, activity.RegisterOptions{Name: recommendationTemporalActivityName})
	env.ExecuteWorkflow(recommendationRerankWorkflow, temporalRecommendationTestInput())
	if env.GetWorkflowError() == nil || attempts != 1 {
		t.Fatalf("attempts=%d error=%v", attempts, env.GetWorkflowError())
	}
}

func TestRecommendationTemporalActivityValidatesModelAndRanking(t *testing.T) {
	for _, tc := range []struct {
		name, output, version string
		status                int
		wantCalls             int
		wantError             bool
	}{
		{name: "valid", output: `{"rows":[{"kind":"YOUR_GENRES","work_ids":["b","a"]}]}`, status: 200, wantCalls: 1},
		{name: "invented ID", output: `{"rows":[{"kind":"YOUR_GENRES","work_ids":["unknown"]}]}`, status: 200, wantCalls: 1, wantError: true},
		{name: "wrong model", version: "wrong-version", status: 200, wantError: true},
		{name: "unauthorized", status: 401, wantCalls: 1, wantError: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var calls atomic.Int32
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				var payload openAIResponsesRequest
				if err := json.NewDecoder(r.Body).Decode(&payload); err != nil {
					t.Error(err)
				}
				if payload.Reasoning.Effort != "low" || payload.Model != "gpt-6.1-sol" || payload.Store {
					t.Error("wrong model request controls")
				}
				w.WriteHeader(tc.status)
				_ = json.NewEncoder(w).Encode(map[string]any{"status": "completed", "output": []any{map[string]any{
					"type": "message", "content": []any{map[string]any{"type": "output_text", "text": tc.output}},
				}}})
			}))
			defer server.Close()
			a := &recommendationTemporalActivity{reranker: &OpenAIRecommendationReranker{
				apiKey: "fixture-key", model: "gpt-6.1-sol", reasoningEffort: "low", endpoint: server.URL, candidateLimit: 30, client: server.Client(),
			}}
			var suite testsuite.WorkflowTestSuite
			env := suite.NewTestActivityEnvironment()
			env.RegisterActivity(a.Rerank)
			input := temporalRecommendationTestInput()
			if tc.version != "" {
				input.Version = tc.version
			}
			_, err := env.ExecuteActivity(a.Rerank, input)
			if (err != nil) != tc.wantError || int(calls.Load()) != tc.wantCalls {
				t.Fatalf("calls=%d err=%v", calls.Load(), err)
			}
			if err != nil {
				var applicationError *temporal.ApplicationError
				if !errors.As(err, &applicationError) || !applicationError.NonRetryable() {
					t.Fatalf("rejection should not retry: %v", err)
				}
				if strings.Contains(err.Error(), "fixture-key") {
					t.Fatal("credential in activity error")
				}
			}
		})
	}
}

func TestRecommendationTemporalDeduplicatesWithinUTCDay(t *testing.T) {
	input := temporalRecommendationTestInput()
	day := time.Date(2026, 10, 30, 1, 0, 0, 0, time.UTC)
	first, err := recommendationTemporalWorkflowID(input, day)
	if err != nil {
		t.Fatal(err)
	}
	second, _ := recommendationTemporalWorkflowID(input, day.Add(time.Hour))
	nextDay, _ := recommendationTemporalWorkflowID(input, day.Add(24*time.Hour))
	input.Version = "new-model"
	newModel, _ := recommendationTemporalWorkflowID(input, day)
	if first != second || first == nextDay || first == newModel {
		t.Fatal("workflow deduplication lost date/model boundaries")
	}
	input.Input.Rows[0].Title = strings.Repeat("x", maximumRecommendationTemporalInput)
	if _, err := recommendationTemporalWorkflowID(input, day); err == nil {
		t.Fatal("oversized Temporal input accepted")
	}
}

// fakeRecommendationTemporal models the server's workflow-ID rules documented on
// enumspb.WorkflowIdReusePolicy and WorkflowIdConflictPolicy, plus the SDK's
// handling of WorkflowExecutionAlreadyStarted (internal_workflow_client.go):
// a refused start returns the existing run rather than an error.
type fakeRecommendationTemporal struct {
	runs    map[string]*fakeRecommendationRun
	starts  int
	outcome func(start int) (aiRecommendationOutput, error)
}

type fakeRecommendationRun struct {
	id     string
	runID  string
	output aiRecommendationOutput
	err    error
}

func (f *fakeRecommendationTemporal) ExecuteWorkflow(
	_ context.Context, options client.StartWorkflowOptions, _ any, _ ...any,
) (client.WorkflowRun, error) {
	if options.WorkflowExecutionErrorWhenAlreadyStarted {
		return nil, errors.New("fake supports only the reuse-the-existing-run start mode")
	}
	if previous, found := f.runs[options.ID]; found {
		failed := previous.err != nil // every closed run in this fake is completed or failed
		allowed := options.WorkflowIDReusePolicy == enumspb.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE ||
			options.WorkflowIDReusePolicy == enumspb.WORKFLOW_ID_REUSE_POLICY_UNSPECIFIED ||
			(options.WorkflowIDReusePolicy == enumspb.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY && failed)
		if !allowed {
			return previous, nil
		}
	}
	f.starts++
	output, err := f.outcome(f.starts)
	run := &fakeRecommendationRun{id: options.ID, runID: fmt.Sprintf("run-%d", f.starts), output: output, err: err}
	f.runs[options.ID] = run
	return run, nil
}

func (r *fakeRecommendationRun) GetID() string                  { return r.id }
func (r *fakeRecommendationRun) GetRunID() string               { return r.runID }
func (r *fakeRecommendationRun) GetFirstExecutionRunID() string { return r.runID }
func (r *fakeRecommendationRun) Get(_ context.Context, valuePtr any) error {
	if r.err != nil {
		return r.err
	}
	*(valuePtr.(*aiRecommendationOutput)) = r.output
	return nil
}
func (r *fakeRecommendationRun) GetWithOptions(ctx context.Context, valuePtr any, _ client.WorkflowRunGetOptions) error {
	return r.Get(ctx, valuePtr)
}

func TestRecommendationTemporalRetriesFailedRunAndReusesCompletedRun(t *testing.T) {
	cfg := AIRecommendationConfig{RequestTimeout: time.Minute,
		Temporal: configloader.RecommendationTemporalValues{TaskQueue: "openiptv-recommendations"}}
	payload := temporalRecommendationTestInput()
	id, err := recommendationTemporalWorkflowID(payload, time.Date(2026, 10, 30, 1, 0, 0, 0, time.UTC))
	if err != nil {
		t.Fatal(err)
	}
	options := recommendationTemporalStartOptions(id, cfg)
	if options.WorkflowIDConflictPolicy != enumspb.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING {
		t.Fatalf("a running identical request must be joined, conflict policy=%v", options.WorkflowIDConflictPolicy)
	}
	ranked := aiRecommendationOutput{Rows: []aiRecommendationOutputRow{{Kind: RowYourGenres, WorkIDs: []string{"b", "a"}}}}
	fake := &fakeRecommendationTemporal{runs: map[string]*fakeRecommendationRun{}, outcome: func(start int) (aiRecommendationOutput, error) {
		if start == 1 {
			return aiRecommendationOutput{}, errors.New("workflow execution timed out")
		}
		return ranked, nil
	}}
	if _, err := executeRecommendationTemporalWorkflow(t.Context(), fake, options, payload); err == nil {
		t.Fatal("timed-out run reported a ranking")
	}
	got, err := executeRecommendationTemporalWorkflow(t.Context(), fake, options, payload)
	if err != nil || fake.starts != 2 || got.Rows[0].WorkIDs[0] != "b" {
		t.Fatalf("identical request after a failed run: starts=%d ranking=%v err=%v", fake.starts, got, err)
	}
	got, err = executeRecommendationTemporalWorkflow(t.Context(), fake, options, payload)
	if err != nil || fake.starts != 2 || got.Rows[0].WorkIDs[0] != "b" {
		t.Fatalf("completed run was not reused: starts=%d ranking=%v err=%v", fake.starts, got, err)
	}
}

func TestRecommendationTemporalConfigRequiresPrivateTransportAndNoSubmitterKey(t *testing.T) {
	cfg := AIRecommendationConfig{Enabled: true, Model: "gpt-6.1-sol", ReasoningEffort: "low", RequestTimeout: time.Minute, CandidateLimit: 300,
		Temporal: configloader.RecommendationTemporalValues{HostPort: "100.64.0.15:7233", Namespace: "default", TaskQueue: "openiptv-recommendations"}}
	if _, err := NewTemporalRecommendationReranker(cfg); err != nil {
		t.Fatal(err)
	}
	if _, err := NewOpenAIRecommendationReranker(cfg); err == nil {
		t.Fatal("activity worker accepted a missing API key")
	}
	for _, address := range []string{"1.1.1.1:7233", "https://public.example:7233", "100.64.0.15:0", "100.64.0.15:99999"} {
		cfg.Temporal.HostPort = address
		if _, err := NewTemporalRecommendationReranker(cfg); err == nil {
			t.Fatalf("unsafe address accepted: %s", address)
		}
	}
}

func TestRecommendationTemporalInputContainsOnlySanitizedCandidates(t *testing.T) {
	item := aiTestPlannedItem("work-a", "A Film", 2)
	input, _ := buildAIRecommendationInput(RecommendationRerankRequest{
		Rows:    []plannedSnapshotRow{{Spec: RecommendationSnapshotRowSpec{Kind: RowYourGenres}, Items: []plannedSnapshotItem{item}}},
		Profile: TasteProfile{WatchedWorkID: map[string]struct{}{"private-history-id": {}}},
	}, 30)
	encoded, err := json.Marshal(recommendationTemporalInput{Version: "test", Timeout: time.Minute, Input: input})
	if err != nil {
		t.Fatal(err)
	}
	for _, private := range []string{"private-history-id", "profile_id", "provider_id", "api_key", "stream_url"} {
		if strings.Contains(string(encoded), private) {
			t.Fatalf("private field entered Temporal payload: %s", private)
		}
	}
}
