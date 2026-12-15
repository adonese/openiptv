package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strings"
	"sync/atomic"
	"time"
)

const (
	telegramAPIBaseURL = "https://api.telegram.org"
	telegramQueueSize  = 16
	telegramCloseWait  = 500 * time.Millisecond
)

type serviceIncident struct {
	Category       string
	Operation      string
	Route          string
	Action         string
	Kind           string
	HTTPStatus     int
	UpstreamStatus int
	Duration       time.Duration
	Fingerprint    string
	TargetHash     string
	Detail         string
	OccurredAt     time.Time
}

func makeUpstreamIncident(operation, target string, err error, now time.Time) serviceIncident {
	details := upstreamFailureDetails(err)
	fingerprintInput := strings.Join([]string{
		"upstream",
		strings.TrimSpace(operation),
		strings.TrimSpace(details.Action),
		strings.TrimSpace(details.Kind),
		fmt.Sprintf("%d", details.StatusCode),
	}, "\x00")
	return serviceIncident{
		Category:       "upstream",
		Operation:      strings.TrimSpace(operation),
		Action:         strings.TrimSpace(details.Action),
		Kind:           strings.TrimSpace(details.Kind),
		UpstreamStatus: details.StatusCode,
		Fingerprint:    shortHash(fingerprintInput),
		TargetHash:     shortHash(strings.TrimSpace(target)),
		OccurredAt:     now.UTC().Truncate(time.Second),
	}
}

func makeStorageIncident(operation, route string, status int, duration time.Duration, err error, now time.Time) serviceIncident {
	kind := storageFailureKind(err)
	fingerprintInput := strings.Join([]string{
		"storage",
		strings.TrimSpace(operation),
		kind,
		fmt.Sprintf("%d", status),
	}, "\x00")
	return serviceIncident{
		Category:    "storage",
		Operation:   strings.TrimSpace(operation),
		Route:       strings.TrimSpace(route),
		Kind:        kind,
		HTTPStatus:  status,
		Duration:    duration.Round(time.Millisecond),
		Fingerprint: shortHash(fingerprintInput),
		OccurredAt:  now.UTC().Truncate(time.Second),
	}
}

func shortHash(value string) string {
	if value == "" {
		return ""
	}
	sum := sha256.Sum256([]byte(value))
	return hex.EncodeToString(sum[:6])
}

// IncidentReporter writes every actionable failure to the service log.
// Telegram delivery is optional and deliberately asynchronous so provider or
// storage outages cannot add latency to API responses.
type IncidentReporter struct {
	telegram *telegramAlerter
}

func NewIncidentReporter(cfg TelegramAlertConfig) *IncidentReporter {
	cfg = telegramAlertConfigWithDefaults(cfg)
	reporter := &IncidentReporter{}
	if !cfg.Enabled {
		return reporter
	}
	sender := &telegramSender{
		apiBaseURL: telegramAPIBaseURL,
		botToken:   cfg.BotToken,
		chatID:     cfg.ChatID,
		client: &http.Client{
			Timeout: cfg.RequestTimeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
	reporter.telegram = newTelegramAlerter(cfg, sender, time.Now)
	return reporter
}

func (r *IncidentReporter) ReportUpstream(operation, target string, err error) {
	if err == nil {
		return
	}
	incident := makeUpstreamIncident(operation, target, err, time.Now())
	log.Printf(
		"event=upstream_failure operation=%q action=%q kind=%q upstream_status=%d incident=%q target_hash=%q error=%q",
		incident.Operation,
		incident.Action,
		incident.Kind,
		incident.UpstreamStatus,
		incident.Fingerprint,
		incident.TargetHash,
		redactError(err),
	)
	if r == nil || r.telegram == nil || incident.Kind == upstreamFailureCanceled {
		return
	}
	r.telegram.Notify(incident)
}

// ReportSubscription alerts on the provider's own subscription state. The
// caller limits repetition; detail must not contain credentials.
func (r *IncidentReporter) ReportSubscription(kind, detail string) {
	incident := serviceIncident{
		Category: "subscription", Operation: "provider_account", Kind: kind, Detail: detail,
		Fingerprint: shortHash("subscription\x00" + kind), OccurredAt: time.Now().UTC().Truncate(time.Second),
	}
	log.Printf("event=subscription_alert kind=%q incident=%q detail=%q", kind, incident.Fingerprint, detail)
	if r == nil || r.telegram == nil {
		return
	}
	r.telegram.Notify(incident)
}

// ReportBackground uses the same bounded queue, dedupe window and global
// minimum interval as upstream alerts. Callers supply only aggregate labels
// and counts, never workflow inputs or dependency error messages.
func (r *IncidentReporter) ReportBackground(kind, detail string) {
	incident := serviceIncident{
		Category: "background", Operation: "maintenance", Kind: kind, Detail: detail,
		Fingerprint: shortHash("background\x00" + kind), OccurredAt: time.Now().UTC().Truncate(time.Second),
	}
	log.Printf("event=background_alert kind=%q incident=%q detail=%q", kind, incident.Fingerprint, detail)
	if r != nil && r.telegram != nil {
		r.telegram.Notify(incident)
	}
}

func (r *IncidentReporter) ReportStorageContention(operation, route string, status int, duration time.Duration, err error) {
	if err == nil || !isTransientStorageError(err) {
		return
	}
	incident := makeStorageIncident(operation, route, status, duration, err, time.Now())
	log.Printf(
		"event=storage_contention operation=%q route=%q kind=%q status=%d duration=%q incident=%q error=%q",
		incident.Operation,
		incident.Route,
		incident.Kind,
		incident.HTTPStatus,
		incident.Duration.String(),
		incident.Fingerprint,
		redactError(err),
	)
	if r == nil || r.telegram == nil {
		return
	}
	r.telegram.Notify(incident)
}

func (r *IncidentReporter) Close() {
	if r != nil && r.telegram != nil {
		r.telegram.Close()
	}
}

type telegramMessageSender interface {
	Send(context.Context, string) error
}

type telegramSender struct {
	apiBaseURL string
	botToken   string
	chatID     string
	client     *http.Client
}

func (s *telegramSender) Send(ctx context.Context, message string) error {
	payload, err := json.Marshal(struct {
		ChatID                string `json:"chat_id"`
		Text                  string `json:"text"`
		DisableWebPagePreview bool   `json:"disable_web_page_preview"`
	}{
		ChatID:                s.chatID,
		Text:                  message,
		DisableWebPagePreview: true,
	})
	if err != nil {
		return errors.New("telegram payload encoding failed")
	}
	defer clear(payload)

	endpoint := strings.TrimRight(s.apiBaseURL, "/") + "/bot" + s.botToken + "/sendMessage"
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(payload))
	if err != nil {
		return errors.New("telegram request construction failed")
	}
	request.Header.Set("Content-Type", "application/json")
	response, err := s.client.Do(request)
	if err != nil {
		return fmt.Errorf("telegram transport failed: %s", classifyUpstreamTransportError(err))
	}
	defer response.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return fmt.Errorf("telegram HTTP %d", response.StatusCode)
	}
	return nil
}

type telegramAlertState struct {
	lastSent   time.Time
	suppressed int
	pending    *telegramPendingAlert
}

type telegramPendingAlert struct {
	incident   serviceIncident
	suppressed int
	due        time.Time
	sequence   uint64
}

type telegramTimerFactory func(time.Duration) (<-chan time.Time, func())

type telegramAlerter struct {
	cfg           TelegramAlertConfig
	sender        telegramMessageSender
	now           func() time.Time
	newTimer      telegramTimerFactory
	notifications chan serviceIncident
	workerContext context.Context
	cancelWorker  context.CancelFunc
	done          chan struct{}
	closed        atomic.Bool
}

func newTelegramAlerter(cfg TelegramAlertConfig, sender telegramMessageSender, now func() time.Time) *telegramAlerter {
	return newTelegramAlerterWithTimer(cfg, sender, now, realTelegramTimer)
}

func newTelegramAlerterWithTimer(
	cfg TelegramAlertConfig,
	sender telegramMessageSender,
	now func() time.Time,
	newTimer telegramTimerFactory,
) *telegramAlerter {
	cfg = telegramAlertConfigWithDefaults(cfg)
	workerContext, cancelWorker := context.WithCancel(context.Background())
	alerter := &telegramAlerter{
		cfg:           cfg,
		sender:        sender,
		now:           now,
		newTimer:      newTimer,
		notifications: make(chan serviceIncident, telegramQueueSize),
		workerContext: workerContext,
		cancelWorker:  cancelWorker,
		done:          make(chan struct{}),
	}
	go alerter.run()
	return alerter
}

func (a *telegramAlerter) Notify(incident serviceIncident) {
	if a == nil || a.closed.Load() {
		return
	}
	select {
	case a.notifications <- incident:
	default:
		log.Printf("event=telegram_alert_dropped reason=%q incident=%q", "delivery_queue_full", incident.Fingerprint)
	}
}

func (a *telegramAlerter) run() {
	defer close(a.done)
	states := make(map[string]*telegramAlertState)
	pending := make([]*telegramPendingAlert, 0, telegramQueueSize)
	var lastAttempt time.Time
	var sequence uint64

	for {
		now := a.now().UTC()
		candidate, due := nextTelegramPending(pending, lastAttempt, a.cfg.MinimumInterval)
		if candidate != nil && !due.After(now) {
			lastAttempt = now
			ctx, cancel := context.WithTimeout(a.workerContext, a.cfg.RequestTimeout)
			err := a.sender.Send(ctx, formatTelegramIncident(candidate.incident, candidate.suppressed))
			cancel()
			completedAt := a.now().UTC()
			state := states[candidate.incident.Fingerprint]
			if err != nil {
				sequence++
				candidate.sequence = sequence
				candidate.due = completedAt.Add(a.cfg.MinimumInterval)
				log.Printf(
					"event=telegram_alert_delivery_failed incident=%q error=%q",
					candidate.incident.Fingerprint,
					redactTelegramAlertError(err, a.cfg),
				)
				continue
			}
			state.lastSent = completedAt
			state.pending = nil
			pending = removeTelegramPending(pending, candidate)
			continue
		}

		var timer <-chan time.Time
		stopTimer := func() {}
		if candidate != nil {
			wait := due.Sub(now)
			if wait < 0 {
				wait = 0
			}
			timer, stopTimer = a.newTimer(wait)
		}
		select {
		case <-a.workerContext.Done():
			stopTimer()
			return
		case incident := <-a.notifications:
			stopTimer()
			state := states[incident.Fingerprint]
			if state == nil {
				state = &telegramAlertState{}
				states[incident.Fingerprint] = state
			}
			now = a.now().UTC()
			if state.pending != nil {
				state.pending.incident = incident
				state.pending.suppressed++
				continue
			}
			if !state.lastSent.IsZero() && now.Sub(state.lastSent) < a.cfg.DedupeWindow {
				state.suppressed++
				continue
			}
			if len(pending) >= telegramQueueSize {
				log.Printf(
					"event=telegram_alert_dropped reason=%q incident=%q",
					"pending_queue_full",
					incident.Fingerprint,
				)
				continue
			}
			sequence++
			item := &telegramPendingAlert{
				incident:   incident,
				suppressed: state.suppressed,
				due:        now,
				sequence:   sequence,
			}
			state.suppressed = 0
			state.pending = item
			pending = append(pending, item)
		case <-timer:
			stopTimer()
		}
	}
}

func nextTelegramPending(
	pending []*telegramPendingAlert,
	lastAttempt time.Time,
	minimumInterval time.Duration,
) (*telegramPendingAlert, time.Time) {
	var selected *telegramPendingAlert
	var selectedDue time.Time
	globalDue := lastAttempt.Add(minimumInterval)
	for _, item := range pending {
		due := item.due
		if due.Before(globalDue) {
			due = globalDue
		}
		if selected == nil || due.Before(selectedDue) || (due.Equal(selectedDue) && item.sequence < selected.sequence) {
			selected = item
			selectedDue = due
		}
	}
	return selected, selectedDue
}

func removeTelegramPending(pending []*telegramPendingAlert, target *telegramPendingAlert) []*telegramPendingAlert {
	for index, item := range pending {
		if item == target {
			copy(pending[index:], pending[index+1:])
			pending[len(pending)-1] = nil
			return pending[:len(pending)-1]
		}
	}
	return pending
}

func realTelegramTimer(wait time.Duration) (<-chan time.Time, func()) {
	timer := time.NewTimer(wait)
	return timer.C, func() {
		if !timer.Stop() {
			select {
			case <-timer.C:
			default:
			}
		}
	}
}

func redactTelegramAlertError(err error, cfg TelegramAlertConfig) string {
	message := redactError(err)
	for _, secret := range []string{cfg.BotToken, cfg.ChatID} {
		if secret != "" {
			message = strings.ReplaceAll(message, secret, "<redacted>")
		}
	}
	return message
}

func (a *telegramAlerter) Close() {
	if a == nil {
		return
	}
	if a.closed.CompareAndSwap(false, true) {
		a.cancelWorker()
	}
	timer := time.NewTimer(telegramCloseWait)
	defer timer.Stop()
	select {
	case <-a.done:
	case <-timer.C:
		log.Printf("event=telegram_alert_shutdown_timeout wait=%q", telegramCloseWait.String())
	}
}

func formatTelegramIncident(incident serviceIncident, suppressed int) string {
	var message strings.Builder
	message.WriteString("OpenIPTV service incident\ncategory: ")
	message.WriteString(incident.Category)
	message.WriteString("\noperation: ")
	message.WriteString(incident.Operation)
	if incident.Route != "" {
		message.WriteString("\nroute: ")
		message.WriteString(incident.Route)
	}
	if incident.Action != "" {
		message.WriteString("\naction: ")
		message.WriteString(incident.Action)
	}
	message.WriteString("\nkind: ")
	message.WriteString(incident.Kind)
	if incident.Detail != "" {
		message.WriteString("\n")
		message.WriteString(incident.Detail)
	}
	if incident.HTTPStatus != 0 {
		message.WriteString("\nhttp_status: ")
		message.WriteString(fmt.Sprintf("%d", incident.HTTPStatus))
	}
	if incident.UpstreamStatus != 0 {
		message.WriteString("\nupstream_status: ")
		message.WriteString(fmt.Sprintf("%d", incident.UpstreamStatus))
	}
	if incident.Duration > 0 {
		message.WriteString("\nduration: ")
		message.WriteString(incident.Duration.String())
	}
	message.WriteString("\nincident: ")
	message.WriteString(incident.Fingerprint)
	message.WriteString("\ntime_utc: ")
	message.WriteString(incident.OccurredAt.UTC().Format(time.RFC3339))
	if suppressed > 0 {
		message.WriteString("\nrepeats_suppressed: ")
		message.WriteString(fmt.Sprintf("%d", suppressed))
	}
	return message.String()
}
