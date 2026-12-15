package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

// subtitleTranslationService runs translations for the account API. One
// goroutine per running translation waits for its workflow and saves the
// result; after a restart the next status read reattaches to it.
type subtitleTranslationService struct {
	cfg        SubtitleTranslationConfig
	translator string
	store      *Store
	runner     subtitleTranslationRunner
	now        func() time.Time

	// Keep database connections available for playback while embedded translation waits on a worker.
	cueSlots chan struct{}
	// cueLimit caps embedded-track lines translated per account per day.
	cueLimit int
	mu       sync.Mutex
	waiting  map[string]struct{}
	ctx      context.Context
	cancel   context.CancelFunc
	group    sync.WaitGroup
}

func newSubtitleTranslationService(cfg SubtitleTranslationConfig, store *Store, runner subtitleTranslationRunner) *subtitleTranslationService {
	ctx, cancel := context.WithCancel(context.Background())
	slots := 1
	if _, postgres := store.db.Driver().(postgresRebindingDriver); postgres {
		slots = 2
	}
	return &subtitleTranslationService{cueSlots: make(chan struct{}, slots),
		cfg: cfg, translator: subtitleTranslatorVersion(cfg.Model, cfg.ReasoningEffort),
		store: store, runner: runner, now: time.Now, cueLimit: cfg.DailyLimit * subtitleCueDailyLimitPerRun,
		waiting: make(map[string]struct{}), ctx: ctx, cancel: cancel,
	}
}

func (s *subtitleTranslationService) Close() {
	if s == nil {
		return
	}
	s.mu.Lock()
	s.cancel()
	s.mu.Unlock()
	s.group.Wait()
	s.runner.Close()
}

type SubtitleTranslationResource struct {
	ID                string     `json:"id"`
	Status            string     `json:"status"`
	SourceLanguage    string     `json:"source_language"`
	TargetLanguage    string     `json:"target_language"`
	CueCount          int        `json:"cue_count"`
	TranslatedBatches int        `json:"translated_batches"`
	ProgressKnown     bool       `json:"progress_known"`
	TotalBatches      int        `json:"total_batches"`
	Label             string     `json:"label"`
	CreatedAt         time.Time  `json:"created_at"`
	CompletedAt       *time.Time `json:"completed_at,omitempty"`
	Error             string     `json:"error,omitempty"`
	// SourceFileID is the OpenSubtitles file the translation was made from, or 0.
	SourceFileID int64 `json:"source_file_id"`
}

type subtitleTranslationResponse struct {
	Translation SubtitleTranslationResource `json:"translation"`
}

func subtitleTranslationResource(row subtitleTranslationRow, translatedBatches int) SubtitleTranslationResource {
	resource := SubtitleTranslationResource{
		ID: row.ID, Status: row.Status, SourceLanguage: row.SourceLanguage, TargetLanguage: row.TargetLanguage,
		CueCount: row.CueCount, TotalBatches: row.TotalBatches,
		Label:     subtitleTranslationLabel(row.SourceLanguage, row.TargetLanguage),
		CreatedAt: row.CreatedAt, CompletedAt: row.CompletedAt, SourceFileID: row.SourceFileID,
	}
	switch row.Status {
	case subtitleTranslationComplete:
		resource.ProgressKnown = true
		resource.TranslatedBatches = row.TotalBatches
	case subtitleTranslationRunning:
		resource.ProgressKnown = translatedBatches >= 0
		resource.TranslatedBatches = min(max(translatedBatches, 0), row.TotalBatches)
	case subtitleTranslationFailed:
		resource.Error = row.Error
	}
	return resource
}

type subtitleTranslationRequest struct {
	MediaID        string                           `json:"media_id"`
	TargetLanguage string                           `json:"target_language"`
	Source         *subtitleTranslationSourceInput  `json:"source"`
	Context        *subtitleTranslationContextInput `json:"context"`
}

type subtitleTranslationSourceInput struct {
	Language   string `json:"language"`
	SubtitleID string `json:"subtitle_id"`
	FileID     int64  `json:"file_id"`
	Label      string `json:"label"`
	Format     string `json:"format"`
	Content    string `json:"content"`
}

type subtitleTranslationContextInput struct {
	Title   string `json:"title"`
	Season  int    `json:"season"`
	Episode int    `json:"episode"`
}

// preparedSubtitleTranslation is a validated request with its parsed cues.
type preparedSubtitleTranslation struct {
	mediaID      string
	sourceLabel  string
	sourceFileID int64
	row          subtitleTranslationRow
	input        subtitleTranslationWorkflowInput
}

func (s *subtitleTranslationService) prepare(request subtitleTranslationRequest) (preparedSubtitleTranslation, error) {
	invalid := func(format string, args ...any) (preparedSubtitleTranslation, error) {
		return preparedSubtitleTranslation{}, fmt.Errorf("%w: "+format, append([]any{ErrInvalidSubtitleTranslation}, args...)...)
	}
	mediaID := strings.TrimSpace(request.MediaID)
	if mediaID == "" || len(mediaID) > 512 || strings.Contains(mediaID, "/") {
		return invalid("media_id is required")
	}
	if request.Source == nil {
		return invalid("source is required")
	}
	source := *request.Source
	if format := strings.ToLower(strings.TrimPrefix(strings.TrimSpace(source.Format), ".")); format != "srt" {
		return preparedSubtitleTranslation{}, fmt.Errorf("%w: only SubRip (srt) subtitles can be translated", ErrUnsupportedSubtitleTranslation)
	}
	sourceLanguage := normalizeSubtitleLanguage(source.Language)
	if err := validateSubtitleLanguage("source.language", sourceLanguage, false); err != nil {
		return invalid("source.language must be a language tag")
	}
	target, ok := normalizeSubtitleTranslationTarget(request.TargetLanguage)
	if !ok {
		return preparedSubtitleTranslation{}, fmt.Errorf("%w: target_language is not supported", ErrUnsupportedSubtitleTranslation)
	}
	if primarySubtitleTag(sourceLanguage) == primarySubtitleTag(target) {
		return preparedSubtitleTranslation{}, fmt.Errorf("%w: the subtitle is already in that language", ErrUnsupportedSubtitleTranslation)
	}
	if len(source.Label) > 256 || len(source.SubtitleID) > 128 || source.FileID < 0 {
		return invalid("source metadata is invalid")
	}
	if len(source.Content) > maximumSubtitleTranslationSourceBytes {
		return preparedSubtitleTranslation{}, ErrSubtitleTranslationTooLarge
	}
	cues, err := parseSubRip(source.Content)
	if err != nil {
		return preparedSubtitleTranslation{}, err
	}
	if len(cues) > maximumSubtitleTranslationCues {
		return preparedSubtitleTranslation{}, ErrSubtitleTranslationTooLarge
	}
	input := subtitleTranslationWorkflowInput{
		Version: s.translator, SourceLanguage: sourceLanguage, TargetLanguage: target,
		BatchTimeout: s.cfg.BatchTimeout,
	}
	if request.Context != nil {
		title := strings.TrimSpace(request.Context.Title)
		if len(title) > 200 || request.Context.Season < 0 || request.Context.Season > 10000 ||
			request.Context.Episode < 0 || request.Context.Episode > 100000 {
			return invalid("context is invalid")
		}
		input.Title, input.Season, input.Episode = title, request.Context.Season, request.Context.Episode
	}
	input.Cues, err = prepareSubRipTranslationCues(cues)
	if err != nil {
		return preparedSubtitleTranslation{}, err
	}
	sourceSHA := subtitleSourceFingerprint(cues)
	return preparedSubtitleTranslation{
		mediaID: mediaID, sourceLabel: strings.TrimSpace(source.Label), sourceFileID: source.FileID,
		row: subtitleTranslationRow{
			ID: subtitleTranslationID(sourceSHA, target, s.translator), SourceSHA256: sourceSHA,
			SourceLanguage: sourceLanguage, TargetLanguage: target, Translator: s.translator,
			CueCount: len(input.Cues), TotalBatches: subtitleTranslationBatchCount(len(input.Cues)),
		},
		input: input,
	}, nil
}

// request returns the saved or running translation for a prepared request,
// starting a new run when there is none or the last one failed.
func (s *subtitleTranslationService) request(ctx context.Context, subject string, prepared preparedSubtitleTranslation) (subtitleTranslationRow, error) {
	begin := prepared.row
	attempt, startedHere, err := s.store.BeginSubtitleTranslation(ctx, prepared, subject, s.cfg.DailyLimit, s.now().UTC())
	if err != nil {
		return subtitleTranslationRow{}, err
	}
	begin.Attempt = attempt
	if startedHere {
		startCtx, cancel := context.WithTimeout(s.ctx, 15*time.Second)
		err := s.runner.Start(startCtx, subtitleTranslationWorkflowID(begin.ID, begin.Attempt), prepared.input)
		cancel()
		if errors.Is(err, errSubtitleTranslationStartUnconfirmed) {
			log.Printf("event=subtitle_translation_start_unconfirmed id=%s attempt=%d", begin.ID, begin.Attempt)
		} else if err != nil {
			_ = s.store.FailSubtitleTranslation(context.WithoutCancel(ctx), begin.ID, begin.Attempt,
				"Translation is unavailable right now. Try again later.", s.now())
			return subtitleTranslationRow{}, errSubtitleTranslationUnavailable
		} else {
			log.Printf("event=subtitle_translation_started id=%s attempt=%d media_id=%s source=%s target=%s cues=%d batches=%d",
				begin.ID, begin.Attempt, prepared.mediaID, begin.SourceLanguage, begin.TargetLanguage, begin.CueCount, begin.TotalBatches)
		}
	}
	row, err := s.store.SubtitleTranslation(ctx, begin.ID)
	if err != nil {
		return subtitleTranslationRow{}, err
	}
	if row.Status == subtitleTranslationRunning {
		s.follow(row.ID, row.Attempt)
	}
	return row, nil
}

var errSubtitleTranslationUnavailable = errors.New("subtitle translation is unavailable")
var errSubtitleTranslationStartUnconfirmed = errors.New("subtitle translation start was not acknowledged")

// errSubtitleTranslationNotStarted means no workflow exists for the id yet.
var errSubtitleTranslationNotStarted = errors.New("subtitle translation workflow not found")

var subtitleTranslationNotStartedRetry = 2 * time.Second

// follow waits for one attempt's workflow, once per process, and saves its
// outcome on that attempt only.
func (s *subtitleTranslationService) follow(id string, attempt int) {
	workflowID := subtitleTranslationWorkflowID(id, attempt)
	s.mu.Lock()
	if _, ok := s.waiting[workflowID]; ok || s.ctx.Err() != nil {
		s.mu.Unlock()
		return
	}
	s.waiting[workflowID] = struct{}{}
	s.group.Add(1)
	s.mu.Unlock()
	go func() {
		defer s.group.Done()
		defer func() {
			s.mu.Lock()
			delete(s.waiting, workflowID)
			s.mu.Unlock()
		}()
		started := s.now()
		ctx, cancel := context.WithTimeout(s.ctx, subtitleTranslationWorkflowTimeout+5*time.Minute)
		defer cancel()
		cues, err := s.runner.Wait(ctx, workflowID)
		// A request that joined a run can follow it a moment before the
		// starting request has created its workflow.
		for attempt := 0; errors.Is(err, errSubtitleTranslationNotStarted) && attempt < 10 && ctx.Err() == nil; attempt++ {
			select {
			case <-time.After(subtitleTranslationNotStartedRetry):
			case <-ctx.Done():
			}
			cues, err = s.runner.Wait(ctx, workflowID)
		}
		if s.ctx.Err() != nil || errors.Is(err, errSubtitleTranslationUnavailable) {
			return // Another status read can follow the same durable attempt.
		}
		saveCtx, saveCancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer saveCancel()
		if err == nil {
			err = s.complete(saveCtx, id, attempt, cues)
			if err != nil && !errors.Is(err, errInvalidTranslationResult) {
				log.Printf("event=subtitle_translation_save_failed id=%s error=%v", id, redactError(err))
				return // The workflow result can be saved on the next status read.
			}
		}
		if err != nil {
			log.Printf("event=subtitle_translation_failed id=%s attempt=%d duration_ms=%d error=%v",
				id, attempt, s.now().Sub(started).Milliseconds(), redactError(err))
			if failErr := s.store.FailSubtitleTranslation(saveCtx, id, attempt, "The translation could not be finished. Try again.", s.now()); failErr != nil {
				log.Printf("event=subtitle_translation_save_failed id=%s error=%v", id, redactError(failErr))
			}
			return
		}
		log.Printf("event=subtitle_translation_complete id=%s attempt=%d duration_ms=%d", id, attempt, s.now().Sub(started).Milliseconds())
	}()
}

var errInvalidTranslationResult = errors.New("invalid translation result")

func (s *subtitleTranslationService) complete(ctx context.Context, id string, attempt int, cues []subtitleCue) error {
	row, err := s.store.SubtitleTranslation(ctx, id)
	if err != nil {
		return err
	}
	if len(cues) != row.CueCount {
		return fmt.Errorf("%w: got %d cues for %d", errInvalidTranslationResult, len(cues), row.CueCount)
	}
	for i := range cues {
		cues[i].Text = translatedSubtitleText(cues[i].Text)
		if cues[i].Text == "" {
			return fmt.Errorf("%w: empty cue", errInvalidTranslationResult)
		}
	}
	return s.store.CompleteSubtitleTranslation(ctx, id, attempt, formatSubRip(cues), s.now())
}

func (s *subtitleTranslationService) progress(ctx context.Context, row subtitleTranslationRow) int {
	if row.Status != subtitleTranslationRunning {
		return 0
	}
	s.follow(row.ID, row.Attempt)
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	progress, err := s.runner.Progress(ctx, subtitleTranslationWorkflowID(row.ID, row.Attempt))
	if err != nil {
		return -1
	}
	return progress.Done
}

func (s *Service) subtitleTranslationsAvailable(w http.ResponseWriter) bool {
	if s.subtitleTranslations == nil {
		writeErrorMessage(w, http.StatusServiceUnavailable, "subtitle translation is not available")
		return false
	}
	return true
}

func (s *Service) accountSubtitleTranslationCreate(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleTranslationsAvailable(w) {
		return
	}
	var request subtitleTranslationRequest
	r.Body = http.MaxBytesReader(w, r.Body, maximumSubtitleTranslationRequestBytes)
	if err := decodeStrictJSONWithLimit(r, &request, maximumSubtitleTranslationRequestBytes); err != nil {
		if strings.Contains(err.Error(), "too large") {
			writeErrorMessage(w, http.StatusRequestEntityTooLarge, "The subtitle request is too large.")
			return
		}
		writeErrorMessage(w, http.StatusBadRequest, redactError(err))
		return
	}
	prepared, err := s.subtitleTranslations.prepare(request)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	row, err := s.subtitleTranslations.request(r.Context(), scope.Subject, prepared)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	status := http.StatusAccepted
	if row.Status == subtitleTranslationComplete {
		status = http.StatusOK
	}
	row.SourceFileID = prepared.sourceFileID
	writeJSON(w, status, subtitleTranslationResponse{
		Translation: subtitleTranslationResource(row, s.subtitleTranslations.progress(r.Context(), row)),
	})
}

func (s *Service) accountSubtitleTranslationGet(w http.ResponseWriter, r *http.Request) {
	if _, ok := accountScopeFromRequest(r); !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleTranslationsAvailable(w) {
		return
	}
	id := r.PathValue("id")
	if !subtitleTranslationIDPattern.MatchString(id) {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	row, err := s.store.SubtitleTranslation(r.Context(), id)
	if err == nil {
		row.SourceFileID, err = s.store.SubtitleTranslationSourceFileID(r.Context(), id)
	}
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, subtitleTranslationResponse{
		Translation: subtitleTranslationResource(row, s.subtitleTranslations.progress(r.Context(), row)),
	})
}

func (s *Service) accountSubtitleTranslationContent(w http.ResponseWriter, r *http.Request) {
	if _, ok := accountScopeFromRequest(r); !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleTranslationsAvailable(w) {
		return
	}
	id := r.PathValue("id")
	if !subtitleTranslationIDPattern.MatchString(id) {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	row, err := s.store.SubtitleTranslation(r.Context(), id)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	if row.Status != subtitleTranslationComplete {
		writeErrorMessage(w, http.StatusConflict, "the translation is not complete")
		return
	}
	content, err := s.store.SubtitleTranslationContent(r.Context(), id)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	w.Header().Set("Content-Type", "application/x-subrip; charset=utf-8")
	w.Header().Set("Content-Length", strconv.Itoa(len(content)))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(content))
}

func (s *Service) accountSubtitleTranslationList(w http.ResponseWriter, r *http.Request) {
	if _, ok := accountScopeFromRequest(r); !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleTranslationsAvailable(w) {
		return
	}
	mediaID := strings.TrimSpace(r.URL.Query().Get("media_id"))
	if mediaID == "" || len(mediaID) > 512 || strings.Contains(mediaID, "/") {
		writeErrorMessage(w, http.StatusBadRequest, "media_id is required")
		return
	}
	target := ""
	if raw := r.URL.Query().Get("target_language"); raw != "" {
		normalized, ok := normalizeSubtitleTranslationTarget(raw)
		if !ok {
			writeErrorMessage(w, http.StatusBadRequest, "target_language is not supported")
			return
		}
		target = normalized
	}
	rows, err := s.store.SubtitleTranslationsForMedia(r.Context(), mediaID, target, 20)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	items := make([]SubtitleTranslationResource, 0, len(rows))
	for _, row := range rows {
		items = append(items, subtitleTranslationResource(row, 0))
	}
	writeJSON(w, http.StatusOK, ListResponse[SubtitleTranslationResource]{Items: items})
}

func writeSubtitleTranslationError(w http.ResponseWriter, err error) {
	var quota *subtitleQuotaError
	switch {
	case errors.Is(err, ErrSubtitleTranslationNotFound):
		writeErrorMessage(w, http.StatusNotFound, "not found")
	case errors.Is(err, ErrSubtitleTranslationTooLarge):
		writeErrorMessage(w, http.StatusRequestEntityTooLarge, err.Error())
	case errors.Is(err, ErrUnsupportedSubtitleTranslation):
		writeErrorMessage(w, http.StatusUnprocessableEntity, err.Error())
	case errors.Is(err, ErrInvalidSubtitleTranslation):
		writeErrorMessage(w, http.StatusBadRequest, err.Error())
	case errors.As(err, &quota):
		w.Header().Set("Retry-After", strconv.FormatInt(quota.seconds, 10))
		writeJSON(w, http.StatusTooManyRequests, struct {
			apiErrorResponse
			RetryAt time.Time `json:"retry_at"`
		}{apiErrorResponse{Error: "Daily translation limit reached. Try again after " + quota.retryAt.Format("15:04:05 UTC on 2 Jan") + ".", Code: errorCodeForStatus(http.StatusTooManyRequests)}, quota.retryAt})
	case errors.Is(err, errSubtitleTranslationTimedOut):
		writeErrorMessage(w, http.StatusGatewayTimeout, "the translation took too long; try again")
	case errors.Is(err, errSubtitleTranslationUnavailable):
		w.Header().Set("Retry-After", "30")
		writeErrorMessage(w, http.StatusServiceUnavailable, "subtitle translation is not available right now")
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}
