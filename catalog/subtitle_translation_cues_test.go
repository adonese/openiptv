package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"
)

func subtitleCueRequestBody(mediaID string, cues ...subtitleCueInput) string {
	body, _ := json.Marshal(map[string]any{
		"media_id": mediaID, "target_language": "ar",
		"track":    map[string]any{"key": "3|en|english", "language": "en", "label": "English"},
		"context":  map[string]any{"title": "Ozark", "season": 1, "episode": 3},
		"previous": []string{"Earlier line."},
		"cues":     cues,
	})
	return string(body)
}

func decodeSubtitleCues(t *testing.T, body []byte) subtitleCueTranslationResponse {
	t.Helper()
	var decoded subtitleCueTranslationResponse
	if err := json.Unmarshal(body, &decoded); err != nil {
		t.Fatalf("decode %s: %v", body, err)
	}
	return decoded
}

func TestSubtitleCueTranslationTranslatesOnlyNewLinesAndSavesThem(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	close(runner.release)
	handler := service.Routes()
	first := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations/cues", subtitleCueRequestBody(mediaID,
		subtitleCueInput{StartMS: 2000, EndMS: 3000, Text: "Second line.\r\n"},
		subtitleCueInput{StartMS: 1000, EndMS: 1900, Text: "First line.  \n\n-And more."},
	), "token-a")
	if first.Code != http.StatusOK {
		t.Fatalf("POST status=%d body=%s", first.Code, first.Body.String())
	}
	assertPrivateNoStore(t, first)
	got := decodeSubtitleCues(t, first.Body.Bytes())
	if got.Label != "Arabic · translated from English" || len(got.Cues) != 2 ||
		got.Cues[0] != (SubtitleTranslatedCue{StartMS: 2000, EndMS: 3000, SourceText: "Second line.", Text: "ترجمة Second line."}) ||
		got.Cues[1].SourceText != "First line.\n-And more." {
		t.Fatalf("first=%+v", got)
	}
	var input subtitleTranslationWorkflowInput
	for _, value := range runner.inputs {
		input = value
	}
	if input.Title != "Ozark" || strings.Join(input.Context, "|") != "Earlier line." || len(input.Cues) != 2 {
		t.Fatalf("workflow input=%+v", input)
	}

	// An overlapping batch translates only the line not seen before.
	second := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations/cues", subtitleCueRequestBody(mediaID,
		subtitleCueInput{StartMS: 2000, EndMS: 3000, Text: "Second line."},
		subtitleCueInput{StartMS: 4000, EndMS: 5000, Text: "Third line."},
	), "token-b")
	if second.Code != http.StatusOK || runner.starts != 2 {
		t.Fatalf("second status=%d starts=%d body=%s", second.Code, runner.starts, second.Body.String())
	}
	for _, value := range runner.inputs {
		if len(value.Cues) == 1 && value.Cues[0].Text != "Third line." {
			t.Fatalf("re-translated a saved line: %+v", value.Cues)
		}
	}
	// A batch of saved lines needs no model call.
	again := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations/cues", subtitleCueRequestBody(mediaID,
		subtitleCueInput{StartMS: 4000, EndMS: 5000, Text: "Third line."},
	), "token-a")
	if again.Code != http.StatusOK || runner.starts != 2 || decodeSubtitleCues(t, again.Body.Bytes()).Cues[0].Text != "ترجمة Third line." {
		t.Fatalf("again status=%d starts=%d body=%s", again.Code, runner.starts, again.Body.String())
	}

	saved := performAccountRequest(handler, http.MethodGet,
		"/v1/me/subtitle-translations/cues?media_id="+mediaID+"&track_key=3|en|english&target_language=ar", "", "token-b")
	cues := decodeSubtitleCues(t, saved.Body.Bytes())
	if saved.Code != http.StatusOK || len(cues.Cues) != 3 || cues.Cues[0].StartMS != 1000 || cues.Cues[2].StartMS != 4000 ||
		cues.Label != "Arabic · translated from English" {
		t.Fatalf("saved status=%d body=%s", saved.Code, saved.Body.String())
	}
	other := performAccountRequest(handler, http.MethodGet,
		"/v1/me/subtitle-translations/cues?media_id="+mediaID+"&track_key=4|en|sdh&target_language=ar", "", "token-a")
	if other.Code != http.StatusOK || len(decodeSubtitleCues(t, other.Body.Bytes()).Cues) != 0 {
		t.Fatalf("other track=%s", other.Body.String())
	}
}

func TestSubtitleCueTranslationSkipsEmptyStyledCues(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	close(runner.release)
	service.subtitleTranslations.cueLimit = 2
	handler := service.Routes()
	cues := []subtitleCueInput{
		{StartMS: 1000, EndMS: 2000, Text: "First."},
		{StartMS: 2100, EndMS: 3000, Text: "<i></i>"},
		{StartMS: 3100, EndMS: 4000, Text: "&nbsp;"},
		{StartMS: 4100, EndMS: 5000, Text: `{\an8}`},
		{StartMS: 7125, EndMS: 8750, Text: "<i>Last.</i>"},
	}
	post := func(batch []subtitleCueInput) []SubtitleTranslatedCue {
		t.Helper()
		response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations/cues",
			subtitleCueRequestBody(mediaID, batch...), "token-a")
		if response.Code != http.StatusOK {
			t.Fatalf("POST status=%d body=%s", response.Code, response.Body.String())
		}
		return decodeSubtitleCues(t, response.Body.Bytes()).Cues
	}
	want := []SubtitleTranslatedCue{
		{StartMS: 1000, EndMS: 2000, SourceText: "First.", Text: "ترجمة First."},
		{StartMS: 7125, EndMS: 8750, SourceText: "<i>Last.</i>", Text: "ترجمة Last."},
	}
	if got := post(cues); !slices.Equal(got, want) {
		t.Fatalf("translated cues=%+v", got)
	}
	if got := post(cues[1:4]); got == nil || len(got) != 0 || runner.starts != 1 {
		t.Fatalf("formatting-only batch returned %+v, total starts=%d", got, runner.starts)
	}
}

func TestSubtitleCueTranslationValidatesAndLimits(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	close(runner.release)
	handler := service.Routes()
	post := func(body string) int {
		return performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations/cues", body, "token-a").Code
	}
	line := subtitleCueInput{StartMS: 1000, EndMS: 2000, Text: "Hello."}
	many := make([]subtitleCueInput, maximumSubtitleCueBatch+1)
	for index := range many {
		many[index] = subtitleCueInput{StartMS: int64(index) * 1000, EndMS: int64(index)*1000 + 900, Text: fmt.Sprint("line ", index)}
	}
	for name, tc := range map[string]struct {
		body string
		want int
	}{
		"bad track key":  {strings.Replace(subtitleCueRequestBody(mediaID, line), `3|en|english`, `a/b`, 1), http.StatusBadRequest},
		"same language":  {strings.Replace(subtitleCueRequestBody(mediaID, line), `"language":"en"`, `"language":"ar-EG"`, 1), http.StatusUnprocessableEntity},
		"no cues":        {subtitleCueRequestBody(mediaID), http.StatusBadRequest},
		"too many":       {subtitleCueRequestBody(mediaID, many...), http.StatusRequestEntityTooLarge},
		"bad timing":     {subtitleCueRequestBody(mediaID, subtitleCueInput{StartMS: 5, EndMS: 1, Text: "x"}), http.StatusBadRequest},
		"blank text":     {subtitleCueRequestBody(mediaID, subtitleCueInput{StartMS: 1, EndMS: 2, Text: " \n "}), http.StatusOK},
		"unknown fields": {strings.Replace(subtitleCueRequestBody(mediaID, line), `"media_id"`, `"stream_url":"x","media_id"`, 1), http.StatusBadRequest},
	} {
		if got := post(tc.body); got != tc.want {
			t.Fatalf("%s status=%d want %d", name, got, tc.want)
		}
	}
	if runner.starts != 0 {
		t.Fatalf("invalid batches started %d runs", runner.starts)
	}
	service.subtitleTranslations.cueLimit = 2
	if got := post(subtitleCueRequestBody(mediaID, line, subtitleCueInput{StartMS: 3000, EndMS: 4000, Text: "Two."})); got != http.StatusOK {
		t.Fatalf("within limit status=%d", got)
	}
	limited := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations/cues",
		subtitleCueRequestBody(mediaID, subtitleCueInput{StartMS: 5000, EndMS: 6000, Text: "Three."}), "token-a")
	if limited.Code != http.StatusTooManyRequests || limited.Header().Get("Retry-After") == "" {
		t.Fatalf("limit status=%d", limited.Code)
	}
	// Saved lines are still served after the limit.
	if got := post(subtitleCueRequestBody(mediaID, line)); got != http.StatusOK {
		t.Fatalf("saved line after limit status=%d", got)
	}
}

func TestSubtitleCueTranslationReportsASlowModel(t *testing.T) {
	previous := subtitleCueTranslationWaitBudget
	subtitleCueTranslationWaitBudget = 50 * time.Millisecond
	t.Cleanup(func() { subtitleCueTranslationWaitBudget = previous })
	service, _, mediaID := subtitleTranslationTestService(t, 5) // release stays closed: Wait blocks
	response := performAccountRequest(service.Routes(), http.MethodPost, "/v1/me/subtitle-translations/cues",
		subtitleCueRequestBody(mediaID, subtitleCueInput{StartMS: 1, EndMS: 2, Text: "Hello."}), "token-a")
	if response.Code != http.StatusGatewayTimeout {
		t.Fatalf("slow status=%d body=%s", response.Code, response.Body.String())
	}
}

func TestSubtitleTranslationReportsItsSourceFile(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 5)
	close(runner.release)
	handler := service.Routes()
	created := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations",
		subtitleTranslationRequestBody(mediaID, ozarkSubRipSample), "token-a")
	translation := decodeSubtitleTranslation(t, created)
	if created.Code != http.StatusAccepted || translation.SourceFileID != 2703888 {
		t.Fatalf("created status=%d body=%s", created.Code, created.Body.String())
	}
	deadline := time.Now().Add(5 * time.Second)
	for {
		status := decodeSubtitleTranslation(t, performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations/"+translation.ID, "", "token-a"))
		if status.Status == "complete" {
			if status.SourceFileID != 2703888 {
				t.Fatalf("status source_file_id=%d", status.SourceFileID)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("translation did not complete")
		}
		time.Sleep(10 * time.Millisecond)
	}
	list := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-translations?media_id="+mediaID, "", "token-a")
	if !strings.Contains(list.Body.String(), `"source_file_id":2703888`) {
		t.Fatalf("list=%s", list.Body.String())
	}
}

func TestSubtitleTranslationWorkflowUsesProvidedContextForTheFirstBatch(t *testing.T) {
	input := subtitleTranslationTestInput(60)
	input.Context = []string{"a", "b", "c", "d"}
	batches := subtitleTranslationBatches(input)
	if strings.Join(batches[0].Context, "|") != "b|c|d" || strings.Join(batches[1].Context, "|") != "line 48|line 49|line 50" {
		t.Fatalf("contexts=%q / %q", batches[0].Context, batches[1].Context)
	}
}

func TestSubtitleTranslationDisplaysPreviouslySavedStyling(t *testing.T) {
	s, runner, mediaID := subtitleTranslationTestService(t, 1)
	close(runner.release)
	cfg := s.subtitleTranslations
	for _, tc := range []struct{ track, stored, want string }{
		{"old", "{\\an8}<i>می\u200cروم</i>\u200e، ۱۲:۳۰", "می\u200cروم، ۱۲:۳۰"},
		{"plain", "A &amp; B", "A &amp; B"},
	} {
		source := "Fixture"
		_, err := s.store.db.ExecContext(t.Context(), `INSERT INTO subtitle_translation_cues
			(media_id,track_key,target_language,translator,start_ms,end_ms,source_sha256,source_language,source_text,text,requested_by,created_at)
			VALUES(?,?,?,?,1,2,?,?,?,?,?,?)`, mediaID, tc.track, "fa", cfg.translator, subtitleCueSourceSHA(source), "en", source, tc.stored, "reader", time.Now().UnixMilli())
		if err != nil {
			t.Fatal(err)
		}
		p, err := cfg.prepareCues(subtitleCueTranslationRequest{MediaID: mediaID, Track: &subtitleCueTrack{Key: tc.track, Language: "en"}, TargetLanguage: "fa", Cues: []subtitleCueInput{{1, 2, source}}})
		if err != nil {
			t.Fatal(err)
		}
		res, err := cfg.translateCues(t.Context(), "reader", p)
		if err != nil || res[0].Text != tc.want || runner.starts != 0 {
			t.Fatalf("cue %v starts=%d err=%v", res, runner.starts, err)
		}
		timing := "1\n00:00:00,001 --> 00:00:00,002\n"
		if got := displaySavedSubRip(timing + tc.stored + "\n\n"); got != timing+tc.want+"\n\n" {
			t.Errorf("file %q", got)
		}
	}
}
