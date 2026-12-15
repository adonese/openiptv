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
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

type recordingTelegramSender struct {
	messages chan string
}

type fakeTelegramClock struct {
	mu        sync.Mutex
	now       time.Time
	timers    map[*fakeTelegramTimer]struct{}
	scheduled chan struct{}
}

type fakeTelegramTimer struct {
	due     time.Time
	channel chan time.Time
	stopped bool
}

func newFakeTelegramClock(now time.Time) *fakeTelegramClock {
	return &fakeTelegramClock{
		now: now, timers: make(map[*fakeTelegramTimer]struct{}), scheduled: make(chan struct{}, 16),
	}
}

func (c *fakeTelegramClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeTelegramClock) NewTimer(wait time.Duration) (<-chan time.Time, func()) {
	c.mu.Lock()
	timer := &fakeTelegramTimer{due: c.now.Add(wait), channel: make(chan time.Time, 1)}
	c.timers[timer] = struct{}{}
	c.mu.Unlock()
	select {
	case c.scheduled <- struct{}{}:
	default:
	}
	return timer.channel, func() {
		c.mu.Lock()
		timer.stopped = true
		delete(c.timers, timer)
		c.mu.Unlock()
	}
}

func (c *fakeTelegramClock) Advance(duration time.Duration) {
	c.mu.Lock()
	c.now = c.now.Add(duration)
	now := c.now
	due := make([]*fakeTelegramTimer, 0, len(c.timers))
	for timer := range c.timers {
		if !timer.stopped && !timer.due.After(now) {
			timer.stopped = true
			delete(c.timers, timer)
			due = append(due, timer)
		}
	}
	c.mu.Unlock()
	for _, timer := range due {
		timer.channel <- now
	}
}

func (c *fakeTelegramClock) WaitForTimer(t *testing.T) {
	t.Helper()
	select {
	case <-c.scheduled:
	case <-time.After(time.Second):
		t.Fatal("timed out waiting for Telegram retry/defer timer")
	}
}

type testPostgresContentionError struct {
	state string
}

func (e testPostgresContentionError) Error() string {
	return fmt.Sprintf("postgres failure (%s)", e.state)
}
func (e testPostgresContentionError) SQLState() string { return e.state }

func (s *recordingTelegramSender) Send(_ context.Context, message string) error {
	s.messages <- message
	return nil
}

func TestTelegramAlerterDeduplicatesAndSummarizesRepeats(t *testing.T) {
	clock := newFakeTelegramClock(time.Date(2026, 8, 16, 9, 0, 0, 0, time.UTC))
	sender := &recordingTelegramSender{messages: make(chan string, 4)}
	alerter := newTelegramAlerterWithTimer(TelegramAlertConfig{
		DedupeWindow:    15 * time.Minute,
		MinimumInterval: time.Minute,
		RequestTimeout:  time.Second,
	}, sender, clock.Now, clock.NewTimer)
	t.Cleanup(alerter.Close)

	incident := makeUpstreamIncident("epg_programs", "1:live:100", &UpstreamError{
		Action: "get_short_epg", Kind: upstreamFailureTimeout, Err: context.DeadlineExceeded,
	}, clock.Now())
	alerter.Notify(incident)
	first := receiveTelegramMessage(t, sender.messages)
	if !strings.Contains(first, "operation: epg_programs") ||
		!strings.Contains(first, "kind: timeout") || strings.Contains(first, "repeats_suppressed") {
		t.Fatalf("first Telegram message = %q", first)
	}

	alerter.Notify(incident)
	assertNoTelegramMessage(t, sender.messages)
	clock.Advance(15*time.Minute + time.Second)
	incident.OccurredAt = clock.Now()
	alerter.Notify(incident)
	second := receiveTelegramMessage(t, sender.messages)
	if !strings.Contains(second, "repeats_suppressed: 1") {
		t.Fatalf("summary Telegram message = %q", second)
	}
}

func TestTelegramAlerterGloballyRateLimitsDifferentFailures(t *testing.T) {
	clock := newFakeTelegramClock(time.Date(2026, 8, 16, 9, 0, 0, 0, time.UTC))
	sender := &recordingTelegramSender{messages: make(chan string, 4)}
	alerter := newTelegramAlerterWithTimer(TelegramAlertConfig{
		DedupeWindow:    15 * time.Minute,
		MinimumInterval: time.Minute,
		RequestTimeout:  time.Second,
	}, sender, clock.Now, clock.NewTimer)
	t.Cleanup(alerter.Close)

	first := makeUpstreamIncident("epg_programs", "", &UpstreamError{
		Action: "get_short_epg", Kind: upstreamFailureTimeout,
	}, clock.Now())
	second := makeUpstreamIncident("series_episodes", "", &UpstreamError{
		Action: "get_series_info", Kind: upstreamFailureHTTPStatus, StatusCode: http.StatusBadGateway,
	}, clock.Now())
	alerter.Notify(first)
	_ = receiveTelegramMessage(t, sender.messages)
	alerter.Notify(second)
	clock.WaitForTimer(t)
	assertNoTelegramMessage(t, sender.messages)
	clock.Advance(time.Minute)
	message := receiveTelegramMessage(t, sender.messages)
	if !strings.Contains(message, "upstream_status: 502") || strings.Contains(message, "repeats_suppressed") {
		t.Fatalf("rate-limited Telegram message = %q", message)
	}
}

type failOnceTelegramSender struct {
	mu       sync.Mutex
	attempts chan string
	failed   bool
}

func (s *failOnceTelegramSender) Send(_ context.Context, message string) error {
	s.attempts <- message
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.failed {
		s.failed = true
		return errors.New("temporary Telegram failure")
	}
	return nil
}

func TestTelegramAlerterRetriesFailedDeliveryWithoutAnotherOccurrence(t *testing.T) {
	clock := newFakeTelegramClock(time.Date(2026, 8, 16, 9, 0, 0, 0, time.UTC))
	sender := &failOnceTelegramSender{attempts: make(chan string, 2)}
	alerter := newTelegramAlerterWithTimer(TelegramAlertConfig{
		DedupeWindow: 15 * time.Minute, MinimumInterval: time.Minute, RequestTimeout: time.Second,
	}, sender, clock.Now, clock.NewTimer)
	t.Cleanup(alerter.Close)

	incident := makeUpstreamIncident("series_episodes", "", &UpstreamError{
		Action: "get_series_info", Kind: upstreamFailureTimeout,
	}, clock.Now())
	alerter.Notify(incident)
	firstAttempt := receiveTelegramMessage(t, sender.attempts)
	clock.WaitForTimer(t)
	clock.Advance(time.Minute)
	secondAttempt := receiveTelegramMessage(t, sender.attempts)
	if firstAttempt != secondAttempt {
		t.Fatalf("retry message changed:\nfirst=%q\nsecond=%q", firstAttempt, secondAttempt)
	}
}

func TestTelegramAlerterCapsUniquePendingIncidentsAndStillCoalescesRepeats(t *testing.T) {
	previousWriter := log.Writer()
	previousFlags := log.Flags()
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})

	clock := newFakeTelegramClock(time.Date(2026, 8, 16, 9, 0, 0, 0, time.UTC))
	sender := &recordingTelegramSender{messages: make(chan string, telegramQueueSize+2)}
	alerter := newTelegramAlerterWithTimer(TelegramAlertConfig{
		DedupeWindow: 15 * time.Minute, MinimumInterval: time.Minute, RequestTimeout: time.Second,
	}, sender, clock.Now, clock.NewTimer)
	t.Cleanup(alerter.Close)

	initial := makeUpstreamIncident("initial", "", &UpstreamError{
		Action: "get_series_info", Kind: upstreamFailureTimeout,
	}, clock.Now())
	alerter.Notify(initial)
	_ = receiveTelegramMessage(t, sender.messages)

	var firstPending serviceIncident
	for index := 0; index < telegramQueueSize; index++ {
		incident := makeUpstreamIncident(fmt.Sprintf("pending-%02d", index), "", &UpstreamError{
			Action: "get_series_info", Kind: upstreamFailureTimeout,
		}, clock.Now())
		if index == 0 {
			firstPending = incident
		}
		alerter.Notify(incident)
		clock.WaitForTimer(t)
	}
	alerter.Notify(firstPending)
	clock.WaitForTimer(t)
	if strings.Contains(output.String(), "pending_queue_full") {
		t.Fatalf("same-fingerprint repeat was not coalesced: %s", output.String())
	}

	overflow := makeUpstreamIncident("pending-overflow", "", &UpstreamError{
		Action: "get_series_info", Kind: upstreamFailureTimeout,
	}, clock.Now())
	alerter.Notify(overflow)
	clock.WaitForTimer(t)
	message := output.String()
	if !strings.Contains(message, `reason="pending_queue_full"`) || !strings.Contains(message, overflow.Fingerprint) {
		t.Fatalf("pending overflow log = %s", message)
	}
}

type blockingTelegramSender struct {
	started chan struct{}
	release chan struct{}
}

func (s *blockingTelegramSender) Send(context.Context, string) error {
	close(s.started)
	<-s.release
	return nil
}

func TestTelegramAlerterCloseCancelsWithoutDrainingBlockedQueue(t *testing.T) {
	sender := &blockingTelegramSender{started: make(chan struct{}), release: make(chan struct{})}
	alerter := newTelegramAlerter(TelegramAlertConfig{
		DedupeWindow: 15 * time.Minute, MinimumInterval: time.Minute, RequestTimeout: 30 * time.Second,
	}, sender, time.Now)
	alerter.Notify(makeUpstreamIncident("epg_programs", "", &UpstreamError{
		Action: "get_short_epg", Kind: upstreamFailureTimeout,
	}, time.Now()))
	select {
	case <-sender.started:
	case <-time.After(time.Second):
		t.Fatal("Telegram sender did not start")
	}
	started := time.Now()
	alerter.Close()
	if elapsed := time.Since(started); elapsed > telegramCloseWait+250*time.Millisecond {
		t.Fatalf("Close blocked for %s", elapsed)
	}
	close(sender.release)
	select {
	case <-alerter.done:
	case <-time.After(time.Second):
		t.Fatal("Telegram worker did not exit after blocked sender was released")
	}
}

func TestIncidentReporterLogsStructuredRedactedFailure(t *testing.T) {
	previousWriter := log.Writer()
	previousFlags := log.Flags()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)

	reporter := NewIncidentReporter(TelegramAlertConfig{})
	reporter.ReportUpstream("series_episodes", "1:series:407", &UpstreamError{
		Action: "get_series_info",
		Kind:   upstreamFailureTimeout,
		Err:    errors.New(`Get "http://provider.invalid/player_api.php?username=private-user&password=private-pass": timeout`),
	})
	message := output.String()
	for _, field := range []string{
		`event=upstream_failure`, `operation="series_episodes"`, `action="get_series_info"`,
		`kind="timeout"`, `incident="`, `target_hash="`,
	} {
		if !strings.Contains(message, field) {
			t.Fatalf("structured log missing %q: %s", field, message)
		}
	}
	for _, secret := range []string{"private-user", "private-pass", "1:series:407"} {
		if strings.Contains(message, secret) {
			t.Fatalf("structured log leaked %q: %s", secret, message)
		}
	}
}

func TestRequestLoggingSurfacesAndAlertsSQLiteContention(t *testing.T) {
	previousWriter := log.Writer()
	previousFlags := log.Flags()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)

	sender := &recordingTelegramSender{messages: make(chan string, 2)}
	alerter := newTelegramAlerter(TelegramAlertConfig{
		DedupeWindow: 15 * time.Minute, MinimumInterval: time.Minute, RequestTimeout: time.Second,
	}, sender, time.Now)
	reporter := &IncidentReporter{telegram: alerter}
	t.Cleanup(reporter.Close)

	handler := logRequests(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		writeError(w, http.StatusInternalServerError, testPostgresContentionError{state: "55P03"})
	}), reporter)
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, httptest.NewRequest(http.MethodPut, "/v1/progress/1:episode:99", nil))
	if recorder.Code != http.StatusServiceUnavailable || recorder.Header().Get("Retry-After") != "1" {
		t.Fatalf("response status = %d", recorder.Code)
	}
	structured := output.String()
	for _, field := range []string{
		`event=storage_contention`, `operation="PUT /v1/progress/{media_id}"`,
		`route="/v1/progress/{media_id}"`, `kind="postgres_lock_timeout"`, `status=503`, `duration="`,
	} {
		if !strings.Contains(structured, field) {
			t.Fatalf("storage log missing %q: %s", field, structured)
		}
	}
	message := receiveTelegramMessage(t, sender.messages)
	for _, field := range []string{
		"category: storage", "operation: PUT /v1/progress/{media_id}",
		"route: /v1/progress/{media_id}", "kind: postgres_lock_timeout", "http_status: 503",
	} {
		if !strings.Contains(message, field) {
			t.Fatalf("storage Telegram message missing %q: %q", field, message)
		}
	}
}

func TestProgressContentionIsRetryableAndPostgresKindsStayDistinct(t *testing.T) {
	for _, test := range []struct {
		state string
		want  string
	}{
		{state: "40001", want: "postgres_serialization_failure"},
		{state: "40P01", want: "postgres_deadlock"},
		{state: "55P03", want: "postgres_lock_timeout"},
	} {
		err := testPostgresContentionError{state: test.state}
		if got := storageFailureKind(err); got != test.want {
			t.Fatalf("storageFailureKind(%s) = %q, want %q", test.state, got, test.want)
		}
	}
	recorder := httptest.NewRecorder()
	writeProgressError(recorder, testPostgresContentionError{state: "55P03"})
	if recorder.Code != http.StatusServiceUnavailable || recorder.Header().Get("Retry-After") != "1" ||
		!strings.Contains(recorder.Body.String(), "temporarily unavailable") {
		t.Fatalf("progress contention response = %d headers=%v body=%s", recorder.Code, recorder.Header(), recorder.Body.String())
	}
}

func TestWriteUpstreamErrorReturnsSafeMachineReadableDetails(t *testing.T) {
	recorder := httptest.NewRecorder()
	err := &UpstreamError{
		Action:     "get_short_epg",
		Kind:       upstreamFailureHTTPStatus,
		StatusCode: http.StatusServiceUnavailable,
		Err:        errors.New("private provider response"),
	}
	writeUpstreamError(recorder, "epg_programs", err)
	if recorder.Code != http.StatusBadGateway {
		t.Fatalf("status = %d", recorder.Code)
	}
	var response map[string]any
	if decodeErr := json.NewDecoder(recorder.Body).Decode(&response); decodeErr != nil {
		t.Fatal(decodeErr)
	}
	if response["code"] != "upstream_http_status" || response["upstream_action"] != "get_short_epg" ||
		response["upstream_status"] != float64(http.StatusServiceUnavailable) || response["incident"] == "" {
		t.Fatalf("upstream response = %#v", response)
	}
	if strings.Contains(recorder.Body.String(), "private provider response") {
		t.Fatalf("upstream response leaked cause: %s", recorder.Body.String())
	}
}

func TestTelegramSenderNeverReturnsTokenOrChatID(t *testing.T) {
	const token = "123456:private-bot-token"
	const chatID = "-100private-chat"
	sender := &telegramSender{
		apiBaseURL: "https://api.telegram.invalid",
		botToken:   token,
		chatID:     chatID,
		client: &http.Client{Transport: roundTripperFunc(func(request *http.Request) (*http.Response, error) {
			return nil, fmt.Errorf("request to %s for %s failed", request.URL.String(), chatID)
		})},
	}
	err := sender.Send(context.Background(), "test")
	if err == nil {
		t.Fatal("Telegram transport returned no error")
	}
	for _, secret := range []string{token, chatID} {
		if strings.Contains(err.Error(), secret) {
			t.Fatalf("Telegram error leaked %q: %v", secret, err)
		}
	}
	if got := redactTelegramAlertError(errors.New("delivery "+token+" "+chatID), TelegramAlertConfig{
		BotToken: token, ChatID: chatID,
	}); strings.Contains(got, token) || strings.Contains(got, chatID) {
		t.Fatalf("Telegram log redaction failed: %q", got)
	}
}

func TestTelegramSenderPostsJSONWithoutResponseBodyLeak(t *testing.T) {
	const token = "123456:test-token"
	const chatID = "-100123456"
	var mu sync.Mutex
	var gotPath string
	var gotPayload map[string]any
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		gotPath = r.URL.Path
		_ = json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&gotPayload)
		http.Error(w, "private Telegram diagnostic", http.StatusUnauthorized)
	}))
	defer server.Close()
	sender := &telegramSender{
		apiBaseURL: server.URL,
		botToken:   token,
		chatID:     chatID,
		client:     server.Client(),
	}
	err := sender.Send(context.Background(), "provider unavailable")
	if err == nil || err.Error() != "telegram HTTP 401" {
		t.Fatalf("Telegram error = %v", err)
	}
	mu.Lock()
	defer mu.Unlock()
	if gotPath != "/bot"+token+"/sendMessage" || gotPayload["chat_id"] != chatID ||
		gotPayload["text"] != "provider unavailable" || gotPayload["disable_web_page_preview"] != true {
		t.Fatalf("Telegram request path=%q payload=%#v", gotPath, gotPayload)
	}
}

func receiveTelegramMessage(t *testing.T, messages <-chan string) string {
	t.Helper()
	select {
	case message := <-messages:
		return message
	case <-time.After(time.Second):
		t.Fatal("timed out waiting for Telegram message")
		return ""
	}
}

func assertNoTelegramMessage(t *testing.T, messages <-chan string) {
	t.Helper()
	select {
	case message := <-messages:
		t.Fatalf("unexpected Telegram message: %q", message)
	case <-time.After(25 * time.Millisecond):
	}
}
