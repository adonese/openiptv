package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"log"
	"net/http"
	"regexp"
	"strings"
	"time"
)

// Built-in (embedded) subtitle tracks have no file to send: the player reads
// each line from the stream shortly before showing it. It sends those lines
// here in small batches while the viewer watches. Every translated line is
// saved per media, track and language, so later reads need no model call.

const (
	maximumSubtitleCueBatch        = 60
	maximumSubtitleCueRequestBytes = 256 << 10
	maximumSavedSubtitleCues       = 6000
	maximumSubtitleCueTimeMS       = 48 * 3600 * 1000
	subtitleCueDailyLimitPerRun    = 750 // daily cue limit = daily_limit runs × cues per episode
)

// subtitleCueTranslationWaitBudget bounds one synchronous batch; a variable
// so tests can shorten it.
var subtitleCueTranslationWaitBudget = 75 * time.Second

var subtitleTrackKeyPattern = regexp.MustCompile(`^[A-Za-z0-9._:|-]{1,200}$`)

type subtitleCueTranslationRequest struct {
	MediaID        string                           `json:"media_id"`
	Track          *subtitleCueTrack                `json:"track"`
	TargetLanguage string                           `json:"target_language"`
	Context        *subtitleTranslationContextInput `json:"context"`
	Previous       []string                         `json:"previous"`
	Cues           []subtitleCueInput               `json:"cues"`
}

type subtitleCueTrack struct {
	Key      string `json:"key"`
	Language string `json:"language"`
	Label    string `json:"label"`
}

type subtitleCueInput struct {
	StartMS int64  `json:"start_ms"`
	EndMS   int64  `json:"end_ms"`
	Text    string `json:"text"`
}

type SubtitleTranslatedCue struct {
	StartMS    int64  `json:"start_ms"`
	EndMS      int64  `json:"end_ms"`
	SourceText string `json:"source_text"`
	Text       string `json:"text"`
}

type subtitleCueTranslationResponse struct {
	Label string                  `json:"label"`
	Cues  []SubtitleTranslatedCue `json:"cues"`
}

// normalizeSubtitleCueText removes carriage returns, trailing spaces and
// blank lines, so the same line read twice has the same identity.
func normalizeSubtitleCueText(text string) string {
	lines := strings.Split(strings.ReplaceAll(text, "\r", ""), "\n")
	kept := lines[:0]
	for _, line := range lines {
		if line = strings.TrimRight(line, " \t"); strings.TrimSpace(line) != "" {
			kept = append(kept, line)
		}
	}
	return strings.Join(kept, "\n")
}

type subtitleCueKey struct {
	startMS, endMS int64
	sourceSHA      string
}

func subtitleCueSourceSHA(text string) string {
	digest := sha256.Sum256([]byte(text))
	return hex.EncodeToString(digest[:])
}

type savedSubtitleCue struct {
	SubtitleTranslatedCue
	sourceSHA      string
	sourceLanguage string
}

// SubtitleTranslationCues reads the saved translated lines of one embedded
// track in time order.
func readSubtitleTranslationCues(ctx context.Context, q sqlQueryer, mediaID, trackKey, target, translator string, requested []SubtitleTranslatedCue) ([]savedSubtitleCue, error) {
	query := `SELECT start_ms, end_ms, source_sha256, source_language, source_text, text FROM subtitle_translation_cues
		WHERE media_id=? AND track_key=? AND target_language=? AND translator=?`
	args := []any{mediaID, trackKey, target, translator}
	if requested != nil {
		// A replay late in a long track must find its exact keys even beyond
		// the first 6,000 lines returned by the bulk GET.
		const tuple = "(CAST(? AS BIGINT), CAST(? AS BIGINT), CAST(? AS TEXT))"
		query += " AND (start_ms,end_ms,source_sha256) IN (VALUES " + strings.TrimSuffix(strings.Repeat(tuple+",", len(requested)), ",") + ")"
		for _, cue := range requested {
			args = append(args, cue.StartMS, cue.EndMS, subtitleCueSourceSHA(cue.SourceText))
		}
	}
	query += " ORDER BY start_ms, end_ms, source_sha256 LIMIT ?"
	args = append(args, maximumSavedSubtitleCues)
	rows, err := q.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []savedSubtitleCue
	for rows.Next() {
		var cue savedSubtitleCue
		if err := rows.Scan(&cue.StartMS, &cue.EndMS, &cue.sourceSHA, &cue.sourceLanguage, &cue.SourceText, &cue.Text); err != nil {
			return nil, err
		}
		cue.Text = displaySavedSubtitleText(cue.Text)
		out = append(out, cue)
	}
	return out, rows.Err()
}

type subtitleCueTranslationRow struct {
	mediaID, trackKey, target, translator, sourceLanguage, requestedBy string
	cue                                                                SubtitleTranslatedCue
}

func saveSubtitleTranslationCues(ctx context.Context, tx *sql.Tx, rows []subtitleCueTranslationRow, now time.Time) error {
	for _, row := range rows {
		if _, err := tx.ExecContext(ctx, `
				INSERT INTO subtitle_translation_cues(media_id, track_key, target_language, translator, start_ms, end_ms,
					source_sha256, source_language, source_text, text, requested_by, created_at)
				VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT(media_id, track_key, target_language, translator, start_ms, end_ms, source_sha256) DO NOTHING`,
			row.mediaID, row.trackKey, row.target, row.translator, row.cue.StartMS, row.cue.EndMS,
			subtitleCueSourceSHA(row.cue.SourceText), row.sourceLanguage, row.cue.SourceText, row.cue.Text,
			row.requestedBy, now.UnixMilli()); err != nil {
			return err
		}
	}
	return nil
}

type preparedSubtitleCueTranslation struct {
	mediaID, trackKey, sourceLanguage, target string
	cues                                      []SubtitleTranslatedCue // SourceText set; Text empty until translated
	input                                     subtitleTranslationWorkflowInput
}

func (s *subtitleTranslationService) prepareCues(request subtitleCueTranslationRequest) (preparedSubtitleCueTranslation, error) {
	invalid := func(format string, args ...any) (preparedSubtitleCueTranslation, error) {
		return preparedSubtitleCueTranslation{}, fmt.Errorf("%w: "+format, append([]any{ErrInvalidSubtitleTranslation}, args...)...)
	}
	mediaID := strings.TrimSpace(request.MediaID)
	if mediaID == "" || len(mediaID) > 512 || strings.Contains(mediaID, "/") {
		return invalid("media_id is required")
	}
	if request.Track == nil || !subtitleTrackKeyPattern.MatchString(request.Track.Key) || len(request.Track.Label) > 256 {
		return invalid("track.key is required")
	}
	sourceLanguage := normalizeSubtitleLanguage(request.Track.Language)
	if err := validateSubtitleLanguage("track.language", sourceLanguage, false); err != nil {
		return invalid("track.language must be a language tag")
	}
	target, ok := normalizeSubtitleTranslationTarget(request.TargetLanguage)
	if !ok {
		return preparedSubtitleCueTranslation{}, fmt.Errorf("%w: target_language is not supported", ErrUnsupportedSubtitleTranslation)
	}
	if primarySubtitleTag(sourceLanguage) == primarySubtitleTag(target) {
		return preparedSubtitleCueTranslation{}, fmt.Errorf("%w: the subtitle is already in that language", ErrUnsupportedSubtitleTranslation)
	}
	if len(request.Cues) == 0 {
		return invalid("cues are required")
	}
	if len(request.Cues) > maximumSubtitleCueBatch || len(request.Previous) > 5 {
		return preparedSubtitleCueTranslation{}, ErrSubtitleTranslationTooLarge
	}
	prepared := preparedSubtitleCueTranslation{
		mediaID: mediaID, trackKey: request.Track.Key, sourceLanguage: sourceLanguage, target: target,
		input: subtitleTranslationWorkflowInput{
			Version: s.translator, SourceLanguage: sourceLanguage, TargetLanguage: target, BatchTimeout: s.cfg.BatchTimeout,
		},
	}
	if request.Context != nil {
		title := strings.TrimSpace(request.Context.Title)
		if len(title) > 200 || request.Context.Season < 0 || request.Context.Season > 10000 ||
			request.Context.Episode < 0 || request.Context.Episode > 100000 {
			return invalid("context is invalid")
		}
		prepared.input.Title, prepared.input.Season, prepared.input.Episode = title, request.Context.Season, request.Context.Episode
	}
	for _, line := range request.Previous {
		if line = plainSubtitleText(line); line != "" && len(line) <= maximumSubtitleTranslationCueTextLength {
			prepared.input.Context = append(prepared.input.Context, line)
		}
	}
	for index, cue := range request.Cues {
		if cue.StartMS < 0 || cue.EndMS < cue.StartMS || cue.EndMS > maximumSubtitleCueTimeMS {
			return invalid("cue %d has invalid timing", index+1)
		}
		text := normalizeSubtitleCueText(cue.Text)
		if plainSubtitleText(text) == "" {
			continue
		}
		if len(text) > maximumSubtitleTranslationCueTextLength {
			return preparedSubtitleCueTranslation{}, fmt.Errorf("%w: cue %d is longer than %d bytes",
				ErrUnsupportedSubtitleTranslation, index+1, maximumSubtitleTranslationCueTextLength)
		}
		prepared.cues = append(prepared.cues, SubtitleTranslatedCue{StartMS: cue.StartMS, EndMS: cue.EndMS, SourceText: text})
	}
	return prepared, nil
}

var errSubtitleTranslationTimedOut = errors.New("subtitle translation took too long")

func (cue SubtitleTranslatedCue) key() subtitleCueKey {
	return subtitleCueKey{cue.StartMS, cue.EndMS, subtitleCueSourceSHA(cue.SourceText)}
}

func (p preparedSubtitleCueTranslation) lookup(ctx context.Context, q sqlQueryer, translator string) (map[subtitleCueKey]string, []SubtitleTranslatedCue, error) {
	saved, err := readSubtitleTranslationCues(ctx, q, p.mediaID, p.trackKey, p.target, translator, p.cues)
	if err != nil {
		return nil, nil, err
	}
	known := make(map[subtitleCueKey]string, len(saved))
	for _, cue := range saved {
		known[subtitleCueKey{cue.StartMS, cue.EndMS, cue.sourceSHA}] = cue.Text
	}
	var missing []SubtitleTranslatedCue
	queued := make(map[subtitleCueKey]bool)
	for _, cue := range p.cues {
		key := cue.key()
		if _, ok := known[key]; !ok && !queued[key] {
			queued[key] = true
			missing = append(missing, cue)
		}
	}
	return known, missing, nil
}

// A cached answer uses a short read. On a miss, a bounded transaction owns
// both the account budget and the shared track until the worker result is
// saved. A cancelled request or a worker failure releases both reservations.
func (s *subtitleTranslationService) translateCues(ctx context.Context, subject string, prepared preparedSubtitleCueTranslation) ([]SubtitleTranslatedCue, error) {
	if len(prepared.cues) == 0 {
		return []SubtitleTranslatedCue{}, nil
	}
	ctx, cancel := context.WithTimeout(ctx, subtitleCueTranslationWaitBudget)
	defer cancel()
	known, missing, err := prepared.lookup(ctx, s.store.db, s.translator)
	if err != nil {
		return nil, err
	}
	if len(missing) > 0 {
		select {
		case s.cueSlots <- struct{}{}:
			defer func() { <-s.cueSlots }()
		case <-ctx.Done():
			return nil, errSubtitleTranslationTimedOut
		}
		err = withSQLTransaction(ctx, s.store.db, func(tx *sql.Tx) error {
			if err := s.store.lockSubtitleTranslation(ctx, tx, "subtitle-cue-account:"+subject); err != nil {
				return err
			}
			track := fmt.Sprintf("subtitle-cue-track:%q/%q/%q/%q", prepared.mediaID, prepared.trackKey, prepared.target, s.translator)
			if err := s.store.lockSubtitleTranslation(ctx, tx, track); err != nil {
				return err
			}
			known, missing, err = prepared.lookup(ctx, tx, s.translator)
			if err != nil || len(missing) == 0 {
				return err
			}
			if err := checkSubtitleAllowance(ctx, tx, subject, s.now().UTC(), s.cueLimit, len(missing), true); err != nil {
				return err
			}
			return s.translateMissingCues(ctx, tx, subject, prepared, missing, known)
		})
		if ctx.Err() != nil {
			return nil, errSubtitleTranslationTimedOut
		}
		if err != nil {
			return nil, err
		}
	}
	out := make([]SubtitleTranslatedCue, 0, len(prepared.cues))
	for _, cue := range prepared.cues {
		cue.Text = known[cue.key()]
		out = append(out, cue)
	}
	return out, nil
}

func (s *subtitleTranslationService) translateMissingCues(ctx context.Context, tx *sql.Tx, subject string, prepared preparedSubtitleCueTranslation, missing []SubtitleTranslatedCue, known map[subtitleCueKey]string) error {
	input := prepared.input
	for index, cue := range missing {
		input.Cues = append(input.Cues, subtitleTranslationSourceCue{
			ID: index + 1, StartMS: cue.StartMS, EndMS: cue.EndMS, Text: plainSubtitleText(cue.SourceText),
		})
	}
	nonce := make([]byte, 8)
	_, _ = rand.Read(nonce)
	workflowID := "subtitle-cues-" + hex.EncodeToString(nonce)

	started := s.now()
	if err := s.runner.Start(ctx, workflowID, input); err != nil && !errors.Is(err, errSubtitleTranslationStartUnconfirmed) {
		return errSubtitleTranslationUnavailable
	}
	translated, err := s.runner.Wait(ctx, workflowID)
	if err != nil {
		if ctx.Err() != nil {
			return errSubtitleTranslationTimedOut
		}
		log.Printf("event=subtitle_cue_translation_failed media_id=%s cues=%d error=%v", prepared.mediaID, len(missing), redactError(err))
		return errSubtitleTranslationUnavailable
	}
	if len(translated) != len(missing) {
		return errSubtitleTranslationUnavailable
	}
	rows := make([]subtitleCueTranslationRow, 0, len(missing))
	for index, cue := range missing {
		cue.Text = translatedSubtitleText(translated[index].Text)
		if cue.Text == "" || len(cue.Text) > 9000 || cue.StartMS != translated[index].StartMS || cue.EndMS != translated[index].EndMS {
			return errSubtitleTranslationUnavailable
		}
		known[cue.key()] = cue.Text
		rows = append(rows, subtitleCueTranslationRow{
			mediaID: prepared.mediaID, trackKey: prepared.trackKey, target: prepared.target, translator: s.translator,
			sourceLanguage: prepared.sourceLanguage, requestedBy: subject, cue: cue,
		})
	}
	if err := saveSubtitleTranslationCues(ctx, tx, rows, s.now()); err != nil {
		return err
	}
	log.Printf("event=subtitle_cue_translation media_id=%s track=%s target=%s cues=%d saved=%d duration_ms=%d",
		prepared.mediaID, prepared.trackKey, prepared.target, len(prepared.cues), len(missing), s.now().Sub(started).Milliseconds())
	return nil
}

func (s *Service) accountSubtitleTranslationCuesPost(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleTranslationsAvailable(w) {
		return
	}
	var request subtitleCueTranslationRequest
	r.Body = http.MaxBytesReader(w, r.Body, maximumSubtitleCueRequestBytes)
	if err := decodeStrictJSONWithLimit(r, &request, maximumSubtitleCueRequestBytes); err != nil {
		if strings.Contains(err.Error(), "too large") {
			writeErrorMessage(w, http.StatusRequestEntityTooLarge, "the request is too large")
			return
		}
		writeErrorMessage(w, http.StatusBadRequest, redactError(err))
		return
	}
	prepared, err := s.subtitleTranslations.prepareCues(request)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	cues, err := s.subtitleTranslations.translateCues(r.Context(), scope.Subject, prepared)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, subtitleCueTranslationResponse{
		Label: subtitleTranslationLabel(prepared.sourceLanguage, prepared.target), Cues: cues,
	})
}

func (s *Service) accountSubtitleTranslationCuesGet(w http.ResponseWriter, r *http.Request) {
	if _, ok := accountScopeFromRequest(r); !ok {
		writeBearerUnauthorized(w)
		return
	}
	if !s.subtitleTranslationsAvailable(w) {
		return
	}
	query := r.URL.Query()
	mediaID := strings.TrimSpace(query.Get("media_id"))
	trackKey := query.Get("track_key")
	target, ok := normalizeSubtitleTranslationTarget(query.Get("target_language"))
	if mediaID == "" || len(mediaID) > 512 || strings.Contains(mediaID, "/") || !subtitleTrackKeyPattern.MatchString(trackKey) || !ok {
		writeErrorMessage(w, http.StatusBadRequest, "media_id, track_key and a supported target_language are required")
		return
	}
	saved, err := readSubtitleTranslationCues(r.Context(), s.store.db, mediaID, trackKey, target, s.subtitleTranslations.translator, nil)
	if err != nil {
		writeSubtitleTranslationError(w, err)
		return
	}
	response := subtitleCueTranslationResponse{Cues: make([]SubtitleTranslatedCue, 0, len(saved))}
	for _, cue := range saved {
		response.Cues = append(response.Cues, cue.SubtitleTranslatedCue)
	}
	if len(saved) > 0 {
		response.Label = subtitleTranslationLabel(saved[0].sourceLanguage, target)
	} else {
		response.Label = subtitleLanguageName(target) + " · translated"
	}
	writeJSON(w, http.StatusOK, response)
}
