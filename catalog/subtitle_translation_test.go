package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/testsuite"
)

// The start of a real OpenSubtitles English file (Ozark S01E03), with its
// advertisement, positioning tags and CRLF line ends.
const ozarkSubRipSample = "\ufeff1\r\n00:00:06,000 --> 00:00:12,074\r\nAdvertise your product or brand here\r\ncontact www.OpenSubtitles.org today\r\n\r\n" +
	"2\r\n00:00:22,648 --> 00:00:24,692\r\n{\\an8}[vultures screeching]\r\n\r\n" +
	"3\r\n00:00:47,506 --> 00:00:48,590\r\n{\\an8}[Marty] Here's what I don't get.\r\n\r\n" +
	"4\r\n00:00:55,264 --> 00:00:57,099\r\n{\\an8}-anyone else's furniture out.\r\n-Right, \"contracted.\"\r\n\r\n"

func TestParseSubRipReadsRealWorldFiles(t *testing.T) {
	cues, err := parseSubRip(ozarkSubRipSample)
	if err != nil {
		t.Fatal(err)
	}
	want := []subtitleCue{
		{StartMS: 22648, EndMS: 24692, Text: `{\an8}[vultures screeching]`},
		{StartMS: 47506, EndMS: 48590, Text: `{\an8}[Marty] Here's what I don't get.`},
		{StartMS: 55264, EndMS: 57099, Text: "{\\an8}-anyone else's furniture out.\n-Right, \"contracted.\""},
	}
	if fmt.Sprint(cues) != fmt.Sprint(want) {
		t.Fatalf("cues=%+v\nwant=%+v", cues, want)
	}

	// No indexes, dot milliseconds, a blank line inside a cue and a number as dialogue.
	loose := "00:00:01.5 --> 00:00:02.25\nFirst line\n\nstill the first cue\n\n7\n00:00:03,000 --> 00:00:04,000\n42\n\n8\n00:00:05,000 --> 00:00:06,000\nLast\n"
	cues, err = parseSubRip(loose)
	if err != nil {
		t.Fatal(err)
	}
	want = []subtitleCue{
		{StartMS: 1500, EndMS: 2250, Text: "First line\nstill the first cue"},
		{StartMS: 3000, EndMS: 4000, Text: "42"},
		{StartMS: 5000, EndMS: 6000, Text: "Last"},
	}
	if fmt.Sprint(cues) != fmt.Sprint(want) {
		t.Fatalf("loose cues=%+v\nwant=%+v", cues, want)
	}

	if _, err := parseSubRip("WEBVTT\n\nno cues here"); !errors.Is(err, ErrUnsupportedSubtitleTranslation) {
		t.Fatalf("no cues error=%v", err)
	}
	if _, err := parseSubRip(string([]byte{0xff, 0xfe, 0x00})); !errors.Is(err, ErrInvalidSubtitleTranslation) {
		t.Fatalf("invalid UTF-8 error=%v", err)
	}
}

func TestFormatSubRipRoundTrips(t *testing.T) {
	cues := []subtitleCue{{StartMS: 3_723_004, EndMS: 3_724_500, Text: "مرحبا\nكيف حالك؟"}, {StartMS: 0, EndMS: 999, Text: `{\an8}[صفير]`}}
	formatted := formatSubRip(cues)
	if !strings.HasPrefix(formatted, "1\n01:02:03,004 --> 01:02:04,500\nمرحبا\nكيف حالك؟\n\n2\n00:00:00,000 --> 00:00:00,999\n") {
		t.Fatalf("formatted=%q", formatted)
	}
	parsed, err := parseSubRip(formatted)
	if err != nil || fmt.Sprint(parsed) != fmt.Sprint(cues) {
		t.Fatalf("round trip=%+v err=%v", parsed, err)
	}

}

func TestSubtitleTranslationIDIsContentAddressed(t *testing.T) {
	first, _ := parseSubRip(ozarkSubRipSample)
	// The same cues with Windows line ends removed and the ad gone are the same source.
	second, _ := parseSubRip(strings.ReplaceAll(ozarkSubRipSample, "\r\n", "\n"))
	translator := subtitleTranslatorVersion("gpt-6.1-sol", "low")
	a := subtitleTranslationID(subtitleSourceFingerprint(first), "ar", translator)
	if a != subtitleTranslationID(subtitleSourceFingerprint(second), "ar", translator) || !subtitleTranslationIDPattern.MatchString(a) {
		t.Fatalf("equal sources gave different ids: %s", a)
	}
	if a == subtitleTranslationID(subtitleSourceFingerprint(first), "fr", translator) ||
		a == subtitleTranslationID(subtitleSourceFingerprint(first), "ar", subtitleTranslatorVersion("gpt-6.1-sol", "high")) {
		t.Fatal("target language and translator must change the id")
	}
	for raw, want := range map[string]string{"AR": "ar", "ar_SA": "ar", "zh-TW": "zh-cn", "ara": "ar"} {
		if got, ok := normalizeSubtitleTranslationTarget(raw); !ok || got != want {
			t.Fatalf("target %q = %q, %t", raw, got, ok)
		}
	}
	if _, ok := normalizeSubtitleTranslationTarget("xx"); ok {
		t.Fatal("unsupported target accepted")
	}
	if label := subtitleTranslationLabel("en", "ar"); label != "Arabic · translated from English" {
		t.Fatalf("label=%q", label)
	}
}

func subtitleTranslationTestInput(count int) subtitleTranslationWorkflowInput {
	input := subtitleTranslationWorkflowInput{
		Version: subtitleTranslatorVersion("gpt-6.1-sol", "low"), SourceLanguage: "en", TargetLanguage: "ar",
		Title: "Ozark", Season: 1, Episode: 3, BatchTimeout: 30 * time.Second,
	}
	for id := 1; id <= count; id++ {
		cue := subtitleTranslationSourceCue{ID: id, StartMS: int64(id) * 1000, EndMS: int64(id)*1000 + 900, Text: fmt.Sprintf("line %d", id)}
		if id == 2 {
			cue.Prefix = `{\an8}`
		}
		input.Cues = append(input.Cues, cue)
	}
	return input
}

func TestSubtitleTranslationWorkflowTranslatesEveryBatchAndKeepsTiming(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	var mu sync.Mutex
	var batches []subtitleTranslationActivityInput
	env.RegisterActivityWithOptions(func(_ context.Context, input subtitleTranslationActivityInput) (subtitleTranslationActivityOutput, error) {
		mu.Lock()
		batches = append(batches, input)
		mu.Unlock()
		output := subtitleTranslationActivityOutput{}
		for _, cue := range input.Cues {
			output.Cues = append(output.Cues, subtitleTranslationCue{ID: cue.ID, Text: "ع " + cue.Text})
		}
		return output, nil
	}, activity.RegisterOptions{Name: subtitleTranslationActivityName})
	env.ExecuteWorkflow(subtitleTranslationWorkflow, subtitleTranslationTestInput(120))
	if err := env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	var output subtitleTranslationWorkflowOutput
	if err := env.GetWorkflowResult(&output); err != nil {
		t.Fatal(err)
	}
	if len(batches) != 3 || len(output.Cues) != 120 {
		t.Fatalf("batches=%d cues=%d", len(batches), len(output.Cues))
	}
	if output.Cues[1] != (subtitleCue{StartMS: 2000, EndMS: 2900, Text: `{\an8}ع line 2`}) || output.Cues[119].Text != "ع line 120" {
		t.Fatalf("cues[1]=%+v cues[119]=%+v", output.Cues[1], output.Cues[119])
	}
	for _, batch := range batches {
		if batch.Cues[0].ID == 51 && strings.Join(batch.Context, "|") != "line 48|line 49|line 50" {
			t.Fatalf("second batch context=%q", batch.Context)
		}
		for _, cue := range batch.Cues {
			if strings.Contains(cue.Text, `\an8`) {
				t.Fatal("positioning tags reached the model")
			}
		}
	}
	var progress subtitleTranslationProgress
	value, err := env.QueryWorkflow(subtitleTranslationProgressName)
	if err != nil || value.Get(&progress) != nil || progress != (subtitleTranslationProgress{Done: 3, Total: 3}) {
		t.Fatalf("progress=%+v err=%v", progress, err)
	}
}

func TestSubtitleTranslationWorkflowFailsInsteadOfReturningAPartialFile(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	attempts := 0
	env.RegisterActivityWithOptions(func(_ context.Context, input subtitleTranslationActivityInput) (subtitleTranslationActivityOutput, error) {
		if input.Cues[0].ID == 51 {
			attempts++
			return subtitleTranslationActivityOutput{}, errors.New("model returned an invalid subtitle translation")
		}
		output := subtitleTranslationActivityOutput{}
		for _, cue := range input.Cues {
			output.Cues = append(output.Cues, subtitleTranslationCue{ID: cue.ID, Text: cue.Text})
		}
		return output, nil
	}, activity.RegisterOptions{Name: subtitleTranslationActivityName})
	env.ExecuteWorkflow(subtitleTranslationWorkflow, subtitleTranslationTestInput(120))
	if env.GetWorkflowError() == nil || attempts != 3 {
		t.Fatalf("attempts=%d error=%v", attempts, env.GetWorkflowError())
	}
}

type fakeBatchTranslator struct {
	version string
	output  []subtitleTranslationCue
	err     error
}

func (f fakeBatchTranslator) Version() string { return f.version }

func (f fakeBatchTranslator) Translate(context.Context, subtitleTranslationActivityInput) (subtitleTranslationActivityOutput, error) {
	return subtitleTranslationActivityOutput{Cues: f.output}, f.err
}

func TestSubtitleTranslationActivityChecksTheModelAnswer(t *testing.T) {
	version := subtitleTranslatorVersion("gpt-6.1-sol", "low")
	input := subtitleTranslationActivityInput{
		Version: version, SourceLanguage: "en", TargetLanguage: "ar",
		Cues: []subtitleTranslationCue{{ID: 7, Text: "Hello."}, {ID: 8, Text: "♪"}},
	}
	for _, tc := range []struct {
		name         string
		translator   fakeBatchTranslator
		want         string
		nonRetryable bool
	}{
		{name: "valid, out of order, empty keeps source", translator: fakeBatchTranslator{version: version,
			output: []subtitleTranslationCue{{ID: 8, Text: " "}, {ID: 7, Text: "مرحبا."}}}, want: "مرحبا.|♪"},
		{name: "missing cue", translator: fakeBatchTranslator{version: version, output: []subtitleTranslationCue{{ID: 7, Text: "مرحبا."}}}},
		{name: "renumbered", translator: fakeBatchTranslator{version: version,
			output: []subtitleTranslationCue{{ID: 1, Text: "a"}, {ID: 2, Text: "b"}}}},
		{name: "wrong version", translator: fakeBatchTranslator{version: "other"}, nonRetryable: true},
		{name: "rejected", translator: fakeBatchTranslator{version: version, err: recommendationAPIHTTPError{Status: 400}}, nonRetryable: true},
		{name: "rate limited", translator: fakeBatchTranslator{version: version, err: recommendationAPIHTTPError{Status: 429}}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			output, err := (&subtitleTranslationTemporalActivity{translator: tc.translator}).Translate(t.Context(), input)
			if tc.want != "" {
				if err != nil || output.Cues[0].Text+"|"+output.Cues[1].Text != tc.want {
					t.Fatalf("output=%+v err=%v", output, err)
				}
				return
			}
			var application *temporal.ApplicationError
			if err == nil || (errors.As(err, &application) && application.NonRetryable()) != tc.nonRetryable {
				t.Fatalf("err=%v nonRetryable want %t", err, tc.nonRetryable)
			}
		})
	}
}

func TestOpenAISubtitleTranslatorSendsCuesAndReadsStructuredOutput(t *testing.T) {
	var request map[string]any
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer test-key" {
			t.Errorf("authorization header missing")
		}
		_ = json.NewDecoder(r.Body).Decode(&request)
		output, _ := json.Marshal(map[string]any{"cues": []map[string]any{{"id": 1, "text": "أين كنت؟"}}})
		_ = json.NewEncoder(w).Encode(map[string]any{
			"status": "completed",
			"output": []map[string]any{{"type": "message", "content": []map[string]any{{"type": "output_text", "text": string(output)}}}},
		})
	}))
	defer server.Close()
	translator, err := NewOpenAISubtitleTranslator("test-key", SubtitleTranslationConfig{
		Enabled: true, Model: "gpt-6.1-sol", ReasoningEffort: "low", BatchTimeout: 30 * time.Second, DailyLimit: 5,
	})
	if err != nil {
		t.Fatal(err)
	}
	translator.endpoint = server.URL
	output, err := translator.Translate(t.Context(), subtitleTranslationActivityInput{
		SourceLanguage: "en", TargetLanguage: "ar", Title: "Ozark", Context: []string{"Earlier line"},
		Cues: []subtitleTranslationCue{{ID: 1, Text: "Where were you?"}},
	})
	if err != nil || len(output.Cues) != 1 || output.Cues[0].Text != "أين كنت؟" {
		t.Fatalf("output=%+v err=%v", output, err)
	}
	encoded, _ := json.Marshal(request)
	for _, want := range []string{`"model":"gpt-6.1-sol"`, `"store":false`, `"effort":"low"`, `Where were you?`, `Modern Standard Arabic`, `Earlier line`} {
		if !strings.Contains(string(encoded), want) {
			t.Fatalf("request lacks %s: %s", want, encoded)
		}
	}
	if strings.Contains(string(encoded), "test-key") {
		t.Fatal("API key leaked into the request body")
	}
}

type fakeSubtitleTranslationRunner struct {
	mu       sync.Mutex
	inputs   map[string]subtitleTranslationWorkflowInput
	starts   int
	startErr error
	release  chan struct{}
}

func (f *fakeSubtitleTranslationRunner) Start(_ context.Context, id string, input subtitleTranslationWorkflowInput) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.starts++
	if f.startErr != nil {
		return f.startErr
	}
	f.inputs[id] = input
	return nil
}

func (f *fakeSubtitleTranslationRunner) Wait(ctx context.Context, id string) ([]subtitleCue, error) {
	select {
	case <-f.release:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	f.mu.Lock()
	input, ok := f.inputs[id]
	f.mu.Unlock()
	if !ok {
		return nil, errSubtitleTranslationNotStarted
	}
	cues := make([]subtitleCue, 0, len(input.Cues))
	for _, cue := range input.Cues {
		cues = append(cues, subtitleCue{StartMS: cue.StartMS, EndMS: cue.EndMS, Text: cue.Prefix + "ترجمة " + cue.Text})
	}
	return cues, nil
}

func (f *fakeSubtitleTranslationRunner) Progress(context.Context, string) (subtitleTranslationProgress, error) {
	return subtitleTranslationProgress{Done: 1, Total: 1}, nil
}

func (f *fakeSubtitleTranslationRunner) Close() {}

func subtitleTranslationTestService(t *testing.T, limit int) (*Service, *fakeSubtitleTranslationRunner, string) {
	t.Helper()
	store, _, _, episodes := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "translation-A"}, "token-b": {Subject: "translation-B"},
	})
	runner := &fakeSubtitleTranslationRunner{inputs: map[string]subtitleTranslationWorkflowInput{}, release: make(chan struct{})}
	service.subtitleTranslations = newSubtitleTranslationService(SubtitleTranslationConfig{
		Enabled: true, Model: "gpt-6.1-sol", ReasoningEffort: "low", BatchTimeout: 30 * time.Second, DailyLimit: limit,
	}, store, runner)
	t.Cleanup(service.subtitleTranslations.Close)
	return service, runner, episodes[0].ID
}

func subtitleTranslationRequestBody(mediaID, content string) string {
	body, _ := json.Marshal(map[string]any{
		"media_id": mediaID, "target_language": "ar",
		"source":  map[string]any{"language": "en", "subtitle_id": "2629503:2703888", "file_id": 2703888, "label": "en · Ozark.S01E03", "format": "srt", "content": content},
		"context": map[string]any{"title": "Ozark", "season": 1, "episode": 3},
	})
	return string(body)
}

func decodeSubtitleTranslation(t *testing.T, response *httptest.ResponseRecorder) SubtitleTranslationResource {
	t.Helper()
	var decoded subtitleTranslationResponse
	if err := json.Unmarshal(response.Body.Bytes(), &decoded); err != nil {
		t.Fatalf("decode %s: %v", response.Body.String(), err)
	}
	return decoded.Translation
}

func TestSubtitleTranslationAPISkipsEmptyStyledCues(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	handler := service.Routes()
	const content = "1\n00:00:01,000 --> 00:00:02,000\nFirst.\n\n" +
		"2\n00:00:02,100 --> 00:00:03,000\n<i></i>\n\n" +
		"3\n00:00:03,100 --> 00:00:04,000\n&nbsp;\n\n" +
		"4\n00:00:04,100 --> 00:00:05,000\n{\\an8}\n\n" +
		"5\n00:00:07,125 --> 00:00:08,750\n<i>Last.</i>\n"
	response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations",
		subtitleTranslationRequestBody(mediaID, content), "token-a")
	if response.Code != http.StatusAccepted {
		t.Fatalf("POST status=%d body=%s", response.Code, response.Body.String())
	}
	translation := decodeSubtitleTranslation(t, response)
	want := []subtitleTranslationSourceCue{
		{ID: 1, StartMS: 1000, EndMS: 2000, Text: "First."},
		{ID: 5, StartMS: 7125, EndMS: 8750, Text: "Last."},
	}
	got := runner.inputs[subtitleTranslationWorkflowID(translation.ID, 1)].Cues
	if !slices.Equal(got, want) || translation.CueCount != len(want) {
		t.Fatalf("worker cues=%+v count=%d", got, translation.CueCount)
	}
}

func TestSubtitleTranslationAPITranslatesOnceAndServesTheSavedFile(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	handler := service.Routes()
	body := subtitleTranslationRequestBody(mediaID, ozarkSubRipSample)

	if response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, ""); response.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized status=%d", response.Code)
	}
	created := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-a")
	if created.Code != http.StatusAccepted {
		t.Fatalf("POST status=%d body=%s", created.Code, created.Body.String())
	}
	assertPrivateNoStore(t, created)
	translation := decodeSubtitleTranslation(t, created)
	if translation.Status != "running" || translation.CueCount != 3 || translation.TotalBatches != 1 ||
		translation.Label != "Arabic · translated from English" || translation.TranslatedBatches != 1 {
		t.Fatalf("created=%+v", translation)
	}
	input := runner.inputs[subtitleTranslationWorkflowID(translation.ID, 1)]
	if input.Title != "Ozark" || input.Season != 1 || input.Cues[0].Prefix != "" || input.Cues[0].Text != "[vultures screeching]" {
		t.Fatalf("workflow input=%+v", input)
	}
	if early := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations/"+translation.ID+"/content", "", "token-a"); early.Code != http.StatusConflict {
		t.Fatalf("content before completion=%d", early.Code)
	}
	// Another account asking for the same file while it runs joins the same run.
	joined := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-b")
	if joined.Code != http.StatusAccepted || decodeSubtitleTranslation(t, joined).ID != translation.ID {
		t.Fatalf("joined status=%d body=%s", joined.Code, joined.Body.String())
	}

	close(runner.release)
	deadline := time.Now().Add(5 * time.Second)
	for {
		status := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations/"+translation.ID, "", "token-a")
		if status.Code != http.StatusOK {
			t.Fatalf("GET status=%d body=%s", status.Code, status.Body.String())
		}
		if current := decodeSubtitleTranslation(t, status); current.Status == "complete" {
			if current.TranslatedBatches != 1 || current.CompletedAt == nil {
				t.Fatalf("complete=%+v", current)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("translation did not complete")
		}
		time.Sleep(10 * time.Millisecond)
	}
	content := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations/"+translation.ID+"/content", "", "token-b")
	if content.Code != http.StatusOK || content.Header().Get("Content-Type") != "application/x-subrip; charset=utf-8" {
		t.Fatalf("content status=%d type=%s", content.Code, content.Header().Get("Content-Type"))
	}
	cues, err := parseSubRip(content.Body.String())
	if err != nil || len(cues) != 3 || cues[0] != (subtitleCue{StartMS: 22648, EndMS: 24692, Text: `ترجمة [vultures screeching]`}) {
		t.Fatalf("translated cues=%+v err=%v", cues, err)
	}

	// The saved translation comes back at once, without another run.
	again := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-a")
	if again.Code != http.StatusOK || decodeSubtitleTranslation(t, again).Status != "complete" || runner.starts != 1 {
		t.Fatalf("again status=%d starts=%d body=%s", again.Code, runner.starts, again.Body.String())
	}
	list := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations?media_id="+mediaID+"&target_language=ar", "", "token-b")
	if list.Code != http.StatusOK || !strings.Contains(list.Body.String(), translation.ID) {
		t.Fatalf("list status=%d body=%s", list.Code, list.Body.String())
	}
	if other := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations?media_id=elsewhere", "", "token-a"); other.Code != http.StatusOK || strings.Contains(other.Body.String(), translation.ID) {
		t.Fatalf("other media list=%s", other.Body.String())
	}
	if missing := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations/"+strings.Repeat("0", 32), "", "token-a"); missing.Code != http.StatusNotFound {
		t.Fatalf("unknown id=%d", missing.Code)
	}
}

func TestSubtitleTranslationAPIRejectsBadRequestsAndLimitsNewRuns(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 1)
	handler := service.Routes()
	post := func(body, token string) *httptest.ResponseRecorder {
		return performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, token)
	}
	sameLanguage := strings.Replace(subtitleTranslationRequestBody(mediaID, ozarkSubRipSample), `"target_language":"ar"`, `"target_language":"en-GB"`, 1)
	vtt := strings.Replace(subtitleTranslationRequestBody(mediaID, ozarkSubRipSample), `"format":"srt"`, `"format":"vtt"`, 1)
	for name, tc := range map[string]struct {
		body string
		want int
	}{
		"unknown field":  {strings.Replace(subtitleTranslationRequestBody(mediaID, "x"), `"media_id"`, `"download_url":"https://x","media_id"`, 1), http.StatusBadRequest},
		"no media":       {subtitleTranslationRequestBody("", ozarkSubRipSample), http.StatusBadRequest},
		"same language":  {sameLanguage, http.StatusUnprocessableEntity},
		"not SubRip":     {vtt, http.StatusUnprocessableEntity},
		"no timed lines": {subtitleTranslationRequestBody(mediaID, "just text"), http.StatusUnprocessableEntity},
		"only markup":    {subtitleTranslationRequestBody(mediaID, "00:00:01,000 --> 00:00:02,000\n<i>&nbsp;</i>"), http.StatusUnprocessableEntity},
		"too large":      {subtitleTranslationRequestBody(mediaID, strings.Repeat("a", maximumSubtitleTranslationSourceBytes+1)), http.StatusRequestEntityTooLarge},
	} {
		if response := post(tc.body, "token-a"); response.Code != tc.want {
			t.Fatalf("%s status=%d want %d body=%s", name, response.Code, tc.want, response.Body.String())
		}
	}
	if runner.starts != 0 {
		t.Fatalf("invalid requests started %d runs", runner.starts)
	}
	if first := post(subtitleTranslationRequestBody(mediaID, ozarkSubRipSample), "token-a"); first.Code != http.StatusAccepted {
		t.Fatalf("first status=%d", first.Code)
	}
	other := "1\n00:00:01,000 --> 00:00:02,000\nA different file\n"
	limited := post(subtitleTranslationRequestBody(mediaID, other), "token-a")
	if limited.Code != http.StatusTooManyRequests || limited.Header().Get("Retry-After") == "" {
		t.Fatalf("limit status=%d body=%s", limited.Code, limited.Body.String())
	}
	if separate := post(subtitleTranslationRequestBody(mediaID, other), "token-b"); separate.Code != http.StatusAccepted {
		t.Fatalf("another account's limit status=%d", separate.Code)
	}
}

func TestSubtitleTranslationAPIReportsAnUnavailableWorkerAndRetriesAfterFailure(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	handler := service.Routes()
	body := subtitleTranslationRequestBody(mediaID, ozarkSubRipSample)
	runner.startErr = errors.New("temporal down")
	if response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-a"); response.Code != http.StatusServiceUnavailable {
		t.Fatalf("unavailable status=%d body=%s", response.Code, response.Body.String())
	}
	runner.mu.Lock()
	runner.startErr = nil
	runner.mu.Unlock()
	retried := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-a")
	if retried.Code != http.StatusAccepted || runner.starts != 2 {
		t.Fatalf("retry status=%d starts=%d body=%s", retried.Code, runner.starts, retried.Body.String())
	}

	disabled := NewService(Config{}, service.store)
	setAccountVerifierForTest(t, disabled, catalogVerifierMap{"token-a": {Subject: "translation-A"}})
	if response := performAccountRequest(disabled.Routes(), http.MethodPost, "/v1/me/subtitle-translations", body, "token-a"); response.Code != http.StatusServiceUnavailable {
		t.Fatalf("disabled status=%d", response.Code)
	}
}

func TestSubtitleTranslationFollowerWaitsForTheStartingRequest(t *testing.T) {
	previous := subtitleTranslationNotStartedRetry
	subtitleTranslationNotStartedRetry = 10 * time.Millisecond
	t.Cleanup(func() { subtitleTranslationNotStartedRetry = previous })
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	close(runner.release)
	translations := service.subtitleTranslations
	request := subtitleTranslationRequest{}
	if err := json.Unmarshal([]byte(subtitleTranslationRequestBody(mediaID, ozarkSubRipSample)), &request); err != nil {
		t.Fatal(err)
	}
	prepared, err := translations.prepare(request)
	if err != nil {
		t.Fatal(err)
	}
	row := prepared.row
	attempt, started, err := service.store.BeginSubtitleTranslation(t.Context(), prepared, "translation-A", 5, time.Now())
	if err != nil || !started || attempt != 1 {
		t.Fatalf("begin attempt=%d started=%t err=%v", attempt, started, err)
	}
	// A second request follows the run before the first has started its workflow.
	translations.follow(row.ID, attempt)
	time.Sleep(30 * time.Millisecond)
	if err := runner.Start(t.Context(), subtitleTranslationWorkflowID(row.ID, attempt), prepared.input); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(5 * time.Second)
	for {
		current, err := service.store.SubtitleTranslation(t.Context(), row.ID)
		if err != nil {
			t.Fatal(err)
		}
		if current.Status == subtitleTranslationComplete {
			break
		}
		if current.Status == subtitleTranslationFailed || time.Now().After(deadline) {
			t.Fatalf("status=%s error=%q", current.Status, current.Error)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestSubtitleTranslationReviewEdgeCases(t *testing.T) {
	// A file's last cue can be a number of dialogue.
	cues, err := parseSubRip("1\n00:00:01,000 --> 00:00:02,000\n1986\n")
	if err != nil || len(cues) != 1 || cues[0].Text != "1986" {
		t.Fatalf("numeric last cue=%+v err=%v", cues, err)
	}
	// Cue text cannot impersonate a cue boundary in the fingerprint.
	two := []subtitleCue{{StartMS: 1000, EndMS: 2000, Text: "Hello"}, {StartMS: 3000, EndMS: 4000, Text: "World"}}
	one := []subtitleCue{{StartMS: 1000, EndMS: 2000, Text: "Hello\n3000\t4000\tWorld"}}
	if subtitleSourceFingerprint(two) == subtitleSourceFingerprint(one) {
		t.Fatal("different cue lists share a fingerprint")
	}

	service, runner, mediaID := subtitleTranslationTestService(t, 2)
	handler := service.Routes()
	long := "1\n00:00:01,000 --> 00:00:02,000\n" + strings.Repeat("word ", 250) + "\n"
	if response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations",
		subtitleTranslationRequestBody(mediaID, long), "token-a"); response.Code != http.StatusUnprocessableEntity {
		t.Fatalf("long cue status=%d body=%s", response.Code, response.Body.String())
	}

	// Each retry is a new attempt that counts against the daily limit, and a
	// late outcome of an earlier attempt cannot change a later one.
	runner.startErr = errors.New("temporal down")
	body := subtitleTranslationRequestBody(mediaID, ozarkSubRipSample)
	for attempt := 1; attempt <= 2; attempt++ {
		if response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-a"); response.Code != http.StatusServiceUnavailable {
			t.Fatalf("attempt %d status=%d body=%s", attempt, response.Code, response.Body.String())
		}
	}
	if response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-a"); response.Code != http.StatusTooManyRequests {
		t.Fatalf("third attempt status=%d body=%s", response.Code, response.Body.String())
	}
	runner.mu.Lock()
	runner.startErr = nil
	runner.mu.Unlock()
	retried := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-b")
	translation := decodeSubtitleTranslation(t, retried)
	row, err := service.store.SubtitleTranslation(t.Context(), translation.ID)
	if retried.Code != http.StatusAccepted || err != nil || row.Attempt != 3 {
		t.Fatalf("retry status=%d attempt=%d err=%v", retried.Code, row.Attempt, err)
	}
	if err := service.store.FailSubtitleTranslation(t.Context(), row.ID, 2, "stale", time.Now()); err != nil {
		t.Fatal(err)
	}
	if err := service.store.CompleteSubtitleTranslation(t.Context(), row.ID, 2, "1\n00:00:00,000 --> 00:00:01,000\nstale\n\n", time.Now()); err != nil {
		t.Fatal(err)
	}
	if current, _ := service.store.SubtitleTranslation(t.Context(), row.ID); current.Status != subtitleTranslationRunning || current.Attempt != 3 {
		t.Fatalf("a stale attempt changed the row: %+v", current)
	}
}

func TestTranslationPreservesNumericDialogueAndRejectsBrokenTiming(t *testing.T) {
	for _, tc := range []struct {
		name, input string
		count       int
	}{
		{"unnumbered", "00:00:01,000 --> 00:00:02,000\n1986\n\n00:00:03,000 --> 00:00:04,000\nNext", 2},
		{"numbered", "1\n00:00:01,000 --> 00:00:02,000\n1986\n\n2\n00:00:03,000 --> 00:00:04,000\nNext", 2},
		{"empty cue before a numbered cue", "00:00:00,000 --> 00:00:00,900\n\n2\n00:00:01,000 --> 00:00:02,000\n1986", 1},
		{"end before start", "00:00:02,000 --> 00:00:01,000\n1986", 0},
		{"out of range minute", "00:72:02,000 --> 02:00:01,000\n1986", 0},
		{"bad second cue", "00:00:01,000 --> 00:00:02,000\n1986\n\n00:00:03,000 --> broken\nNext", 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cues, err := parseSubRip(tc.input)
			if len(cues) != tc.count || (err != nil) != (tc.count == 0) {
				t.Fatalf("cues=%v err=%v", cues, err)
			}
			if len(cues) > 0 && cues[0] != (subtitleCue{1000, 2000, "1986"}) {
				t.Fatal(cues[0])
			}
		})
	}
}

func TestTranslationPlainTextAndWrapping(t *testing.T) {
	for _, tc := range []struct{ name, text, want string }{
		{"inline ASS and HTML", `{\an8}<i>Wait</i>{\i1} here{\i0}\N&amp; listen`, "Wait here\n& listen"},
		{"Persian joining and numbers", "\u200eمی\u200cروم، ساعت ۱۲:۳۰؟\u202c", "می\u200cروم، ساعت ۱۲:۳۰؟"},
		{"Arabic mixed script", "\u2066رحلة A12، الساعة 7:15؟\u2069", "رحلة A12، الساعة 7:15؟"},
		{"two speakers", "- أنت؟<br/>- أنا.", "- أنت؟\n- أنا."},
		{"literal comparison", "1 < 2 &amp; 3 > 2", "1 < 2 & 3 > 2"},
		{"markup only", `{\an8}<i></i>`, ""},
		{"wrap on words", "First group of five words second group of five words", "First group of five words\nsecond group of five words"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := translatedSubtitleText(tc.text); got != tc.want {
				t.Fatalf("got %q want %q", got, tc.want)
			}
		})
	}
}

func TestTranslationAliasesAndStyledSources(t *testing.T) {
	s, _, id := subtitleTranslationTestService(t, 1)
	for _, code := range []string{"per", "fas", "fa-IR"} {
		t.Run(code, func(t *testing.T) {
			_, err := s.subtitleTranslations.prepare(subtitleTranslationRequest{MediaID: id, TargetLanguage: "fa", Source: &subtitleTranslationSourceInput{Language: code, Format: "srt"}})
			if !errors.Is(err, ErrUnsupportedSubtitleTranslation) || !strings.Contains(err.Error(), "already") {
				t.Fatal(err)
			}
			if got := subtitleLanguageName(code); got != "Persian" {
				t.Fatal(got)
			}
		})
	}
	for _, id := range []string{"movie-fixture", "episode-fixture"} {
		p, err := s.subtitleTranslations.prepare(subtitleTranslationRequest{MediaID: id, TargetLanguage: "fa", Source: &subtitleTranslationSourceInput{Language: "eng", Label: "Provider forced", Format: "srt", Content: "00:00:01,000 --> 00:00:02,000\n{\\an8}<b>Sign</b> only"}})
		if err != nil || p.sourceFileID != 0 || p.input.Cues[0] != (subtitleTranslationSourceCue{ID: 1, StartMS: 1000, EndMS: 2000, Text: "Sign only"}) {
			t.Fatalf("prepared=%v err=%v", p, err)
		}
	}
	fake := &fakeBatchTranslator{version: "test", output: []subtitleTranslationCue{{ID: 1, Text: "<i></i>"}}}
	_, err := (&subtitleTranslationTemporalActivity{translator: fake}).Translate(t.Context(), subtitleTranslationActivityInput{Version: "test", TargetLanguage: "fa", Cues: []subtitleTranslationCue{{1, "Dialogue"}}})
	if err == nil {
		t.Fatal("empty dialogue marked translated")
	}
}
