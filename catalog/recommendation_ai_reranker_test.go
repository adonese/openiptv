package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestOpenAIRecommendationRerankerUsesStructuredOutputAndReordersOnlyListedCandidates(t *testing.T) {
	var captured openAIResponsesRequest
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		if request.Method != http.MethodPost || request.Header.Get("Authorization") != "Bearer fixture-secret" {
			t.Errorf("request method/auth = %s/%q", request.Method, request.Header.Get("Authorization"))
		}
		if err := json.NewDecoder(request.Body).Decode(&captured); err != nil {
			t.Errorf("decode request: %v", err)
		}
		output := `{"rows":[{"kind":"YOUR_GENRES","work_ids":["work-b","work-a"]}]}`
		_ = json.NewEncoder(w).Encode(map[string]any{"output": []any{map[string]any{
			"type": "message", "content": []any{map[string]any{"type": "output_text", "text": output}},
		}}})
	}))
	defer server.Close()

	seed := RecommendationWorkFeatures{WorkID: "seed", Title: "Seed Drama", MediaType: ContentMovie, Genres: []string{"Crime / Drama"}}
	rows := []plannedSnapshotRow{{
		Spec: RecommendationSnapshotRowSpec{Kind: RowYourGenres, Title: "Your Genres", Limit: 3},
		Items: []plannedSnapshotItem{
			aiTestPlannedItem("work-a", "Local First", 3.2),
			aiTestPlannedItem("work-b", "Better Match", 3.1),
			aiTestPlannedItem("work-c", "Local Tail", 3.0),
		},
	}}
	profile := TasteProfile{
		ShortTerm: map[string]float64{"genre:drama": 2}, LongTerm: map[string]float64{"genre:drama": 1},
		SeedWeights: map[string]float64{"seed": 3}, SuppressedWorkID: map[string]struct{}{},
		WatchedWorkID: map[string]struct{}{}, shortNormalizer: 2, longNormalizer: 1,
	}
	reranker := &OpenAIRecommendationReranker{
		apiKey: "fixture-secret", model: defaultRecommendationAIModel, endpoint: server.URL,
		candidateLimit: 30, client: server.Client(),
	}
	result, err := reranker.Rerank(t.Context(), RecommendationRerankRequest{
		Profile: profile, Weights: DefaultRecommendationWeights(), Rows: rows,
		WorkByID: map[string]RecommendationWorkFeatures{"seed": seed},
	})
	if err != nil {
		t.Fatal(err)
	}
	got := []string{
		result[0].Items[0].Ranked.WorkID,
		result[0].Items[1].Ranked.WorkID,
		result[0].Items[2].Ranked.WorkID,
	}
	if strings.Join(got, ",") != "work-b,work-a,work-c" {
		t.Fatalf("reranked work order = %v", got)
	}
	if captured.Model != defaultRecommendationAIModel || captured.Store ||
		captured.Reasoning.Effort != "none" || captured.Text.Format.Type != "json_schema" ||
		!captured.Text.Format.Strict {
		t.Fatalf("Responses request controls = %#v", captured)
	}
	if len(captured.Input) != 2 || strings.Contains(captured.Input[1].Content[0].Text, "fixture-secret") ||
		strings.Contains(captured.Input[1].Content[0].Text, "profile_id") {
		t.Fatalf("AI input contained credentials or account identity: %s", captured.Input[1].Content[0].Text)
	}
	if !strings.Contains(captured.Input[1].Content[0].Text, `"title":"Better Match"`) ||
		!strings.Contains(captured.Input[1].Content[0].Text, `"genres":["crime","drama"]`) ||
		!strings.Contains(captured.Input[1].Content[0].Text, `"language":"es"`) ||
		!strings.Contains(captured.Input[1].Content[0].Text, `"country":"MX"`) {
		t.Fatalf("AI input omitted bounded catalog context: %s", captured.Input[1].Content[0].Text)
	}
}

func TestOpenAIRecommendationRerankerRejectsHallucinatedOrCrossRowIDs(t *testing.T) {
	rows := []plannedSnapshotRow{
		{Spec: RecommendationSnapshotRowSpec{Kind: RowYourGenres}, Items: []plannedSnapshotItem{aiTestPlannedItem("genre-a", "A", 2)}},
		{Spec: RecommendationSnapshotRowSpec{Kind: RowExplore}, Items: []plannedSnapshotItem{aiTestPlannedItem("explore-b", "B", 1)}},
	}
	_, allowed := buildAIRecommendationInput(RecommendationRerankRequest{Rows: rows}, 30)
	tests := []struct {
		name   string
		output aiRecommendationOutput
	}{
		{name: "hallucinated", output: aiRecommendationOutput{Rows: []aiRecommendationOutputRow{{Kind: RowYourGenres, WorkIDs: []string{"unknown"}}}}},
		{name: "cross row", output: aiRecommendationOutput{Rows: []aiRecommendationOutputRow{{Kind: RowYourGenres, WorkIDs: []string{"explore-b"}}}}},
		{name: "duplicate row", output: aiRecommendationOutput{Rows: []aiRecommendationOutputRow{
			{Kind: RowYourGenres, WorkIDs: []string{"genre-a"}}, {Kind: RowYourGenres, WorkIDs: []string{"genre-a"}},
		}}},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if _, err := applyAIRecommendationRanking(rows, test.output, allowed); err == nil {
				t.Fatalf("invalid AI output was accepted: %#v", test.output)
			}
		})
	}
}

func TestAIRecommendationCandidateLimitIsDistributedAcrossRows(t *testing.T) {
	rows := make([]plannedSnapshotRow, 3)
	for rowIndex := range rows {
		rows[rowIndex].Spec = RecommendationSnapshotRowSpec{
			Kind: []RecommendationRowKind{RowBecauseYouWatched, RowYourGenres, RowExplore}[rowIndex],
		}
		for itemIndex := range 20 {
			workID := string(rune('a'+rowIndex)) + "-" + string(rune('a'+itemIndex))
			rows[rowIndex].Items = append(rows[rowIndex].Items, aiTestPlannedItem(workID, workID, float64(20-itemIndex)))
		}
	}
	input, _ := buildAIRecommendationInput(RecommendationRerankRequest{Rows: rows}, 30)
	if len(input.Rows) != 3 {
		t.Fatalf("AI rows = %d, want 3", len(input.Rows))
	}
	for _, row := range input.Rows {
		if len(row.Candidates) != 10 {
			t.Fatalf("candidate distribution for %s = %d, want 10", row.Kind, len(row.Candidates))
		}
	}
}

func aiTestPlannedItem(workID, title string, score float64) plannedSnapshotItem {
	return plannedSnapshotItem{
		Ranked: RankedRecommendation{WorkID: workID, Score: score, ReasonCode: ReasonBecauseGenre},
		Features: RecommendationWorkFeatures{
			WorkID: workID, Title: title, MediaType: ContentMovie, Genres: []string{"Crime / Drama"},
			Tags: []string{"mystery"}, Language: "es", Country: "MX", Year: 2024, Rating: 8, Active: true,
		},
	}
}

func TestNewOpenAIRecommendationRerankerRequiresEnabledValidatedConfiguration(t *testing.T) {
	valid := AIRecommendationConfig{
		Enabled: true, APIKey: "fixture-key", Model: defaultRecommendationAIModel,
		RequestTimeout: 10 * time.Second, CandidateLimit: 100,
	}
	if _, err := NewOpenAIRecommendationReranker(valid); err != nil {
		t.Fatalf("valid reranker config rejected: %v", err)
	}
	valid.Enabled = false
	if _, err := NewOpenAIRecommendationReranker(valid); err == nil {
		t.Fatal("disabled reranker was constructed")
	}
}

type failingRecommendationReranker struct{}

func (failingRecommendationReranker) Version() string { return "failing-v1" }

func (failingRecommendationReranker) Rerank(
	context.Context,
	RecommendationRerankRequest,
) ([]plannedSnapshotRow, error) {
	return nil, errors.New("injected reranker failure")
}

func TestSnapshotBuildPublishesDeterministicFallbackWhenAIRerankerFails(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("fallback-a", "Fallback A", "Drama", 2024, 8, fixture.now),
		snapshotMovie("fallback-b", "Fallback B", "Drama", 2023, 7, fixture.now),
	})
	fixture.index(t, "fallback-a", CatalogOfferingIndexInput{Genres: []string{"Drama"}})
	fixture.index(t, "fallback-b", CatalogOfferingIndexInput{Genres: []string{"Drama"}})
	snapshot, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v2~failing-v1", BuildKey: "fallback",
		GeneratedAt: fixture.now, ExpiresAt: fixture.now.Add(time.Hour), CandidateLimit: 10,
		Rows:     []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 2}},
		Reranker: failingRecommendationReranker{},
	})
	if err != nil {
		t.Fatalf("snapshot fallback failed: %v", err)
	}
	if len(snapshot.Rows) != 1 || len(snapshot.Rows[0].Items) != 2 {
		t.Fatalf("deterministic fallback snapshot = %#v", snapshot)
	}
}
