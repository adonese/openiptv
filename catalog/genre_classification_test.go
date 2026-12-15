package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/testsuite"

	"openiptv/server/iptv-catalog/internal/configloader"
)

type fakeGenreClassificationRunner struct {
	inputs []genreClassificationInput
	answer func(genreClassificationInput) []genreClassificationAnswer
	err    error
}

func (f *fakeGenreClassificationRunner) Classify(_ context.Context, input genreClassificationInput) (genreClassificationOutput, error) {
	f.inputs = append(f.inputs, input)
	if f.err != nil {
		return genreClassificationOutput{}, f.err
	}
	return genreClassificationOutput{Items: f.answer(input), InputTokens: 1200, OutputTokens: 90}, nil
}

func (f *fakeGenreClassificationRunner) Close() {}

func genreClassificationTestConfig(limit int) Config {
	return Config{GenreClassification: GenreClassificationConfig{
		Enabled: true, Model: "gpt-6.1-sol", ReasoningEffort: "low", BatchSize: 80,
		BatchTimeout: 90 * time.Second, DailyBatchLimit: limit,
	}, MetadataEnrichment: MetadataEnrichmentConfig{TMDB: TMDBMetadataConfig{Enabled: true, Discovery: true}}}
}

func TestGenreClassificationAsksOnlyAfterTMDBAndStoresAnswers(t *testing.T) {
	f := newMediaGenreFixture(t)
	ctx := t.Context()
	now := time.Now().UTC().UnixMilli()
	if _, err := f.store.db.ExecContext(ctx, `
		INSERT INTO content_works(work_id, media_type, display_title, normalized_title, match_algorithm_version, created_at, updated_at)
		VALUES('w-unknown', 'MOVIE', 'A Film Nobody Knows', 'a film nobody knows', 'test', ?, ?)`, now, now); err != nil {
		t.Fatal(err)
	}
	if _, err := f.store.db.ExecContext(ctx, `
		INSERT INTO catalog_offerings(offer_id, work_id, provider_id, media_id, match_method,
			match_confidence, match_algorithm_version, created_at, updated_at)
		VALUES('offer-m3', 'w-unknown', ?, '1:movie:m3', 'test', 1, 'test', ?, ?)`, f.provider.ID, now, now); err != nil {
		t.Fatal(err)
	}
	f.refresh(t, true)
	runner := &fakeGenreClassificationRunner{answer: func(input genreClassificationInput) []genreClassificationAnswer {
		return []genreClassificationAnswer{{ID: input.Items[0].ID, Genres: []string{"comedy", "romance"}}}
	}}
	f.service.genreClassifier = newGenreClassifier(genreClassificationTestConfig(1), runner)

	// TMDB has not tried the work yet: nothing to ask.
	if delay := f.service.runGenreClassificationBatch(ctx); delay != genreClassificationIdleDelay || len(runner.inputs) != 0 {
		t.Fatalf("delay=%s batches=%d before TMDB finished", delay, len(runner.inputs))
	}
	job, _, err := enqueueWorkflowJob(ctx, f.store.db, EnqueueWorkflowJob{
		JobType: MetadataEnrichmentWorkflowJobType, Source: tmdbMetadataSourceName,
		DedupKey: metadataEnrichmentDedupKey(tmdbMetadataSourceName, []string{"w-unknown"}),
		Input:    map[string]any{"requests": []any{}}, AlgorithmVersion: tmdbMetadataAlgorithmVersion,
	}, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.store.db.ExecContext(ctx, `UPDATE workflow_jobs SET state='SUCCEEDED' WHERE id=?`, job.ID); err != nil {
		t.Fatal(err)
	}
	if delay := f.service.runGenreClassificationBatch(ctx); delay != genreClassificationSpacing || len(runner.inputs) != 1 {
		t.Fatalf("delay=%s batches=%d after TMDB finished", delay, len(runner.inputs))
	}
	input := runner.inputs[0]
	if input.Mode != genreClassificationModeTitles || input.Version != "openai-gpt-6.1-sol-low-genre-v1" || len(input.Items) != 1 {
		t.Fatalf("input = %+v", input)
	}
	item := input.Items[0]
	if item.Title != "A Film Nobody Knows" || item.ProviderTitle != "EN - A Film Nobody Knows" || item.Type != "movie" ||
		item.Category != "EN| MOVIES" {
		t.Errorf("item = %+v", item)
	}
	encoded, _ := json.Marshal(input)
	if strings.Contains(string(encoded), "http") || strings.Contains(string(encoded), "private-pass") {
		t.Fatalf("the model input carries a URL or credential: %s", encoded)
	}
	f.refresh(t, false)
	if got := f.media(t, "1:movie:m3").Genres; !slices.Equal(got, []string{"comedy", "romance"}) {
		t.Errorf("classified genres = %q", got)
	}
	facts, err := f.store.MetadataFactsForWork(ctx, "w-unknown", false, time.Now())
	if err != nil || len(facts) != 1 || facts[0].Source != "ai" || facts[0].Confidence >= 0.9 ||
		string(facts[0].ValueJSON) != `["Comedy","Romance"]` || facts[0].ExpiresAt == nil {
		t.Fatalf("facts = %+v err=%v", facts, err)
	}

	// The next batch would be live channels, but the day's limit is spent.
	f.service.liveDirectory.Store(&liveDirectory{unclassified: []liveDirectoryUnclassified{
		{Key: "al majd", Name: "Al Majd", Category: "AR| GENERAL", Region: "Arabic"},
	}})
	if delay := f.service.runGenreClassificationBatch(ctx); delay <= genreClassificationSpacing || len(runner.inputs) != 1 {
		t.Fatalf("delay=%s batches=%d past the daily limit", delay, len(runner.inputs))
	}
	runner.answer = func(input genreClassificationInput) []genreClassificationAnswer {
		return []genreClassificationAnswer{{ID: input.Items[0].ID, Genres: []string{"religion"}}}
	}
	f.service.genreClassifier = newGenreClassifier(genreClassificationTestConfig(5), runner)
	if delay := f.service.runGenreClassificationBatch(ctx); delay != genreClassificationSpacing || len(runner.inputs) != 2 {
		t.Fatalf("delay=%s batches=%d for live channels", delay, len(runner.inputs))
	}
	if live := runner.inputs[1]; live.Mode != genreClassificationModeLive || live.Items[0].Title != "Al Majd" || live.Items[0].Region != "Arabic" {
		t.Errorf("live input = %+v", live)
	}
	genres, err := f.store.liveChannelModelGenres(ctx)
	if err != nil || genres["al majd"] != "religion" {
		t.Fatalf("live genres = %v err=%v", genres, err)
	}
	// Answered titles and channels are not asked again.
	if delay := f.service.runGenreClassificationBatch(ctx); delay != genreClassificationIdleDelay || len(runner.inputs) != 2 {
		t.Fatalf("delay=%s batches=%d when everything is answered", delay, len(runner.inputs))
	}

	// A failed batch stores nothing and waits.
	runner.err = errors.New("genre classification workflow failed or timed out")
	f.service.liveDirectory.Store(&liveDirectory{unclassified: []liveDirectoryUnclassified{{Key: "xyz", Name: "XYZ"}}})
	if delay := f.service.runGenreClassificationBatch(ctx); delay != genreClassificationRetryDelay {
		t.Fatalf("delay after a failure = %s", delay)
	}
}

func TestLiveDirectoryUsesModelGenresOnlyWhenNoRuleMatches(t *testing.T) {
	inputs := []liveKindInput{
		{MediaID: "1", ProviderID: 1, Name: "AR: ROTANA KHALIJIA HD", Category: "AR| GENERAL"},
		{MediaID: "2", ProviderID: 1, Name: "UK: SKY NEWS HD", Category: "UK| GENERAL"},
		{MediaID: "3", ProviderID: 1, Name: "AR: ZXQ TV", Category: "AR| GENERAL"},
	}
	decisions := map[string]liveKindDecision{"1": {Kind: liveKindLinear}, "2": {Kind: liveKindLinear}, "3": {Kind: liveKindLinear}}
	// "AR| GENERAL" names the entertainment rule; use a category no rule reads.
	for index := range inputs {
		inputs[index].Category = strings.Replace(inputs[index].Category, "GENERAL", "VIP", 1)
	}
	without := buildLiveDirectory(inputs, decisions, nil, time.Now())
	keys := make([]string, 0)
	for _, channel := range without.unclassified {
		keys = append(keys, channel.Key)
	}
	if !slices.Equal(keys, []string{"rotana khalijia", "zxq tv"}) {
		t.Fatalf("unclassified = %+v", without.unclassified)
	}
	with := buildLiveDirectory(inputs, decisions, map[string]string{"rotana khalijia": liveGenreMusic, "sky news": liveGenreMovies}, time.Now())
	genres := make(map[string]string)
	for _, channel := range with.channels {
		genres[channel.Key] = channel.Genre
	}
	// The model never overrides a rule ("news" matches Sky News).
	if genres["rotana khalijia"] != liveGenreMusic || genres["sky news"] != liveGenreNews || genres["zxq tv"] != liveGenreEntertainment {
		t.Errorf("genres = %v", genres)
	}
	if len(with.unclassified) != 1 || with.unclassified[0].Key != "zxq tv" || with.unclassified[0].Region != "Arabic" {
		t.Errorf("unclassified = %+v", with.unclassified)
	}
}

func TestGenreClassificationWorkflowAndActivityCheckTheAnswer(t *testing.T) {
	input := genreClassificationInput{
		Version: "openai-gpt-6.1-sol-low-genre-v1", Mode: genreClassificationModeTitles, BatchTimeout: 30 * time.Second,
		Items: []genreClassificationItem{{ID: "1", Title: "Heat"}, {ID: "2", Title: "Unknown"}, {ID: "3", Title: "Missing"}},
	}
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	env.RegisterActivityWithOptions(func(_ context.Context, got genreClassificationInput) (genreClassificationOutput, error) {
		return genreClassificationOutput{Items: []genreClassificationAnswer{{ID: "1", Genres: []string{"crime"}}}, InputTokens: 10}, nil
	}, activity.RegisterOptions{Name: genreClassificationActivityName})
	env.ExecuteWorkflow(genreClassificationWorkflow, input)
	var output genreClassificationOutput
	if err := env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	if err := env.GetWorkflowResult(&output); err != nil || len(output.Items) != 1 || output.InputTokens != 10 {
		t.Fatalf("output=%+v err=%v", output, err)
	}
	invalid := input
	invalid.Items = append(slices.Clone(input.Items), genreClassificationItem{ID: "1", Title: "Duplicate"})
	env = suite.NewTestWorkflowEnvironment()
	env.ExecuteWorkflow(genreClassificationWorkflow, invalid)
	if env.GetWorkflowError() == nil {
		t.Fatal("a batch with a repeated id was accepted")
	}

	classifier := &fakeGenreBatchClassifier{version: input.Version, output: genreClassificationOutput{Items: []genreClassificationAnswer{
		{ID: "1", Genres: []string{"crime", "drama", "crime", "news", "thriller", "action"}},
		{ID: "2", Genres: []string{}},
		{ID: "1", Genres: []string{"comedy"}},
		{ID: "99", Genres: []string{"drama"}},
	}}}
	activity := &genreClassificationTemporalActivity{classifier: classifier}
	output, err := activity.Classify(t.Context(), input)
	if err != nil {
		t.Fatal(err)
	}
	if len(output.Items) != 2 || !slices.Equal(output.Items[0].Genres, []string{"crime", "drama", "thriller"}) ||
		output.Items[1].ID != "2" || len(output.Items[1].Genres) != 0 {
		t.Fatalf("aligned = %+v", output.Items)
	}
	live := input
	live.Mode = genreClassificationModeLive
	classifier.output.Items = []genreClassificationAnswer{{ID: "1", Genres: []string{"drama", "news", "sports"}}}
	if output, err := activity.Classify(t.Context(), live); err != nil || !slices.Equal(output.Items[0].Genres, []string{"news"}) {
		t.Fatalf("live = %+v err=%v", output, err)
	}
	stale := input
	stale.Version = "openai-other-low-genre-v1"
	if _, err := activity.Classify(t.Context(), stale); err == nil {
		t.Fatal("a batch for another model configuration was accepted")
	}
	classifier.err = recommendationAPIHTTPError{Status: http.StatusBadRequest}
	if _, err := activity.Classify(t.Context(), input); err == nil || !strings.Contains(err.Error(), "400") {
		t.Fatalf("a rejected request = %v", err)
	}
}

type fakeGenreBatchClassifier struct {
	version string
	output  genreClassificationOutput
	err     error
}

func (f *fakeGenreBatchClassifier) Version() string { return f.version }

func (f *fakeGenreBatchClassifier) Classify(context.Context, genreClassificationInput) (genreClassificationOutput, error) {
	return f.output, f.err
}

func TestOpenAIGenreClassifierSendsAStrictVocabularySchema(t *testing.T) {
	var request map[string]any
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer test-key" {
			t.Errorf("authorization header missing")
		}
		_ = json.NewDecoder(r.Body).Decode(&request)
		output, _ := json.Marshal(map[string]any{"items": []map[string]any{{"id": "1", "genres": []string{"crime", "drama"}}}})
		_ = json.NewEncoder(w).Encode(map[string]any{
			"status": "completed", "usage": map[string]any{"input_tokens": 900, "output_tokens": 40},
			"output": []map[string]any{{"type": "message", "content": []map[string]any{{"type": "output_text", "text": string(output)}}}},
		})
	}))
	defer server.Close()
	classifier, err := NewOpenAIGenreClassifier("test-key", GenreClassificationConfig{
		Enabled: true, Model: "gpt-6.1-sol", ReasoningEffort: "low", BatchSize: 80, BatchTimeout: 30 * time.Second, DailyBatchLimit: 300,
	})
	if err != nil {
		t.Fatal(err)
	}
	classifier.endpoint = server.URL
	output, err := classifier.Classify(t.Context(), genreClassificationInput{
		Mode: genreClassificationModeTitles, Items: []genreClassificationItem{{ID: "1", Title: "Heat", Year: 1995, Plot: "A thief and a detective."}},
	})
	if err != nil || len(output.Items) != 1 || !slices.Equal(output.Items[0].Genres, []string{"crime", "drama"}) ||
		output.InputTokens != 900 || output.OutputTokens != 40 {
		t.Fatalf("output=%+v err=%v", output, err)
	}
	encoded, _ := json.Marshal(request)
	for _, want := range []string{`"model":"gpt-6.1-sol"`, `"store":false`, `"effort":"low"`, `"strict":true`,
		`"enum":["action","adventure"`, `science_fiction`, `A thief and a detective.`, `year\":1995`, `wrong genre is worse than none`} {
		if !strings.Contains(string(encoded), want) {
			t.Fatalf("request lacks %s: %s", want, encoded)
		}
	}
	if strings.Contains(string(encoded), "test-key") {
		t.Fatal("API key leaked into the request body")
	}
}

func TestGenreClassificationConfigValidation(t *testing.T) {
	temporal := configloader.RecommendationTemporalValues{HostPort: "127.0.0.1:7233", Namespace: "default", TaskQueue: "openiptv-recommendations"}
	valid := GenreClassificationConfig{Enabled: true, Model: "gpt-6.1-sol", ReasoningEffort: "low", BatchSize: 80,
		BatchTimeout: 90 * time.Second, DailyBatchLimit: 300}
	if err := validateGenreClassificationConfig(valid, temporal); err != nil {
		t.Fatal(err)
	}
	if err := validateGenreClassificationConfig(GenreClassificationConfig{}, temporal); err != nil {
		t.Fatalf("disabled config = %v", err)
	}
	for name, change := range map[string]func(*GenreClassificationConfig){
		"batch size":   func(c *GenreClassificationConfig) { c.BatchSize = 500 },
		"timeout":      func(c *GenreClassificationConfig) { c.BatchTimeout = time.Second },
		"daily limit":  func(c *GenreClassificationConfig) { c.DailyBatchLimit = 0 },
		"effort":       func(c *GenreClassificationConfig) { c.ReasoningEffort = "max" },
		"unsafe model": func(c *GenreClassificationConfig) { c.Model = "gpt 6" },
	} {
		cfg := valid
		change(&cfg)
		if err := validateGenreClassificationConfig(cfg, temporal); err == nil {
			t.Errorf("%s: invalid config accepted", name)
		}
	}
	valid.Enabled = true
	temporal.HostPort = ""
	if err := validateGenreClassificationConfig(valid, temporal); err == nil {
		t.Error("enabled without Temporal accepted")
	}
}
