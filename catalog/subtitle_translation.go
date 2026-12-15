package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// Subtitle translation turns a subtitle file the player already has (usually
// an OpenSubtitles download in one language) into another language with a
// language model. The catalog parses and stores; the recommendation worker
// holds the model credential and translates batches of cues through Temporal.

const (
	subtitleTranslationPromptVersion        = "subtitle-v1"
	subtitleTranslationBatchSize            = 50
	subtitleTranslationContextCues          = 3
	subtitleTranslationConcurrency          = 6
	maximumSubtitleTranslationRequestBytes  = 2 << 20
	maximumSubtitleTranslationSourceBytes   = 600 << 10
	maximumSubtitleTranslationCues          = 4000
	maximumSubtitleTranslationCueTextLength = 1000
	subtitleTranslationWorkflowTimeout      = 30 * time.Minute
)

var (
	ErrSubtitleTranslationNotFound    = errors.New("subtitle translation not found")
	ErrInvalidSubtitleTranslation     = errors.New("invalid subtitle translation request")
	ErrUnsupportedSubtitleTranslation = errors.New("unsupported subtitle translation")
	ErrSubtitleTranslationTooLarge    = errors.New("subtitle file is too large to translate")
)

// subtitleTranslationLanguages are the target languages a viewer can ask for,
// keyed by the tag the app sends. The names are what the model and labels see.
var subtitleTranslationLanguages = map[string]string{
	"ar": "Arabic", "en": "English", "fr": "French", "es": "Spanish", "de": "German",
	"it": "Italian", "pt": "Portuguese", "tr": "Turkish", "fa": "Persian", "ru": "Russian",
	"nl": "Dutch", "hi": "Hindi", "ur": "Urdu", "id": "Indonesian", "zh-cn": "Simplified Chinese",
	"ja": "Japanese", "ko": "Korean",
}

// subtitleCue is one timed SubRip entry. Text keeps its line breaks.
type subtitleCue struct {
	StartMS int64  `json:"start_ms"`
	EndMS   int64  `json:"end_ms"`
	Text    string `json:"text"`
}

var (
	subRipTimingPattern = regexp.MustCompile(
		`^\s*(\d{1,3}):(\d{1,2}):(\d{1,2})[,.](\d{1,3})\s*-->\s*(\d{1,3}):(\d{1,2}):(\d{1,2})[,.](\d{1,3})(?:[ \t]+.*)?$`)
	subRipIndexPattern = regexp.MustCompile(`^\s*\d+\s*$`)
	subRipClockStart   = regexp.MustCompile(`^\s*\d{1,3}:\d{1,2}:\d{1,2}.*-->`)
)

// parseSubRip reads a SubRip file leniently: optional indexes, CRLF or LF,
// a byte-order mark, comma or dot milliseconds, and blank lines inside a cue.
// Cues without text and OpenSubtitles advertisements are dropped.
func parseSubRip(content string) ([]subtitleCue, error) {
	if !utf8.ValidString(content) {
		return nil, fmt.Errorf("%w: subtitle text must be UTF-8", ErrInvalidSubtitleTranslation)
	}
	content = strings.TrimPrefix(content, "\ufeff")
	content = strings.ReplaceAll(content, "\r\n", "\n")
	content = strings.ReplaceAll(content, "\r", "\n")
	lines := strings.Split(content, "\n")
	var cues []subtitleCue
	var current *subtitleCue
	var pending []string
	finish := func(nextCue bool) {
		if current == nil {
			return
		}
		// Before another cue, a number after a blank line is that cue's index.
		if n := len(pending); nextCue && n > 1 && subRipIndexPattern.MatchString(pending[n-1]) &&
			strings.TrimSpace(pending[n-2]) == "" {
			pending = pending[:n-1]
		}
		text := make([]string, 0, len(pending))
		for _, line := range pending {
			if line = strings.TrimRight(line, " \t"); strings.TrimSpace(line) != "" {
				text = append(text, line)
			}
		}
		current.Text = strings.Join(text, "\n")
		if current.Text != "" && !isSubtitleAdvertisement(current.Text) {
			cues = append(cues, *current)
		}
		current, pending = nil, nil
	}
	for _, line := range lines {
		if start, end, ok := parseSubRipTiming(line); ok {
			finish(true)
			current = &subtitleCue{StartMS: start, EndMS: end}
			continue
		}
		if subRipClockStart.MatchString(line) {
			return nil, fmt.Errorf("%w: a subtitle has an invalid start or end time", ErrUnsupportedSubtitleTranslation)
		}
		if current != nil {
			pending = append(pending, line)
		}
	}
	finish(false)
	if len(cues) == 0 {
		return nil, fmt.Errorf("%w: the subtitle has no timed text", ErrUnsupportedSubtitleTranslation)
	}
	return cues, nil
}

func prepareSubRipTranslationCues(cues []subtitleCue) ([]subtitleTranslationSourceCue, error) {
	source := make([]subtitleTranslationSourceCue, 0, len(cues))
	for index, cue := range cues {
		text := plainSubtitleText(cue.Text)
		if text == "" {
			continue
		}
		if len(text) > maximumSubtitleTranslationCueTextLength {
			return nil, fmt.Errorf("%w: cue %d is longer than %d bytes",
				ErrUnsupportedSubtitleTranslation, index+1, maximumSubtitleTranslationCueTextLength)
		}
		source = append(source, subtitleTranslationSourceCue{
			ID: index + 1, StartMS: cue.StartMS, EndMS: cue.EndMS, Text: text,
		})
	}
	if len(source) == 0 {
		return nil, fmt.Errorf("%w: the subtitle has no timed text", ErrUnsupportedSubtitleTranslation)
	}
	return source, nil
}

func parseSubRipTiming(line string) (int64, int64, bool) {
	match := subRipTimingPattern.FindStringSubmatch(line)
	if match == nil {
		return 0, 0, false
	}
	value := func(parts []string) int64 {
		hours, _ := strconv.ParseInt(parts[0], 10, 64)
		minutes, _ := strconv.ParseInt(parts[1], 10, 64)
		seconds, _ := strconv.ParseInt(parts[2], 10, 64)
		millis := parts[3]
		for len(millis) < 3 {
			millis += "0"
		}
		ms, _ := strconv.ParseInt(millis, 10, 64)
		if minutes > 59 || seconds > 59 {
			return -1
		}
		return ((hours*60+minutes)*60+seconds)*1000 + ms
	}
	start, end := value(match[1:5]), value(match[5:9])
	return start, end, start >= 0 && end >= start
}

func isSubtitleAdvertisement(text string) bool {
	lower := strings.ToLower(text)
	return strings.Contains(lower, "opensubtitles") || strings.Contains(lower, "osdb.link")
}

func formatSubRip(cues []subtitleCue) string {
	var out strings.Builder
	for index, cue := range cues {
		fmt.Fprintf(&out, "%d\n%s --> %s\n%s\n\n", index+1, formatSubRipTime(cue.StartMS), formatSubRipTime(cue.EndMS), cue.Text)
	}
	return out.String()
}

func formatSubRipTime(ms int64) string {
	if ms < 0 {
		ms = 0
	}
	return fmt.Sprintf("%02d:%02d:%02d,%03d", ms/3_600_000, ms/60_000%60, ms/1000%60, ms%1000)
}

func subtitleSourceFingerprint(cues []subtitleCue) string {
	digest := sha256.New()
	for _, cue := range cues {
		fmt.Fprintf(digest, "%d\t%d\t%d\t%s\n", cue.StartMS, cue.EndMS, len(cue.Text), cue.Text)
	}
	return hex.EncodeToString(digest.Sum(nil))
}

func subtitleTranslatorVersion(model, effort string) string {
	return "openai-" + model + "-" + recommendationReasoningEffort(effort) + "-" + subtitleTranslationPromptVersion
}

// subtitleTranslationID addresses a translation by content, so equal sources
// share one saved translation per language and translator.
func subtitleTranslationID(sourceSHA256, targetLanguage, translator string) string {
	digest := sha256.Sum256([]byte("subtitle-translation\x00" + sourceSHA256 + "\x00" + targetLanguage + "\x00" + translator))
	return hex.EncodeToString(digest[:16])
}

var subtitleTranslationIDPattern = regexp.MustCompile(`^[0-9a-f]{32}$`)

// normalizeSubtitleTranslationTarget maps a requested tag to a supported
// target: regional Arabic or Chinese tags fold to the one variant offered.
func normalizeSubtitleTranslationTarget(value string) (string, bool) {
	tag := normalizeSubtitleLanguage(value)
	if _, ok := subtitleTranslationLanguages[tag]; ok {
		return tag, true
	}
	primary := primarySubtitleTag(tag)
	if primary == "zh" {
		return "zh-cn", true
	}
	if _, ok := subtitleTranslationLanguages[primary]; ok && primary != "" {
		return primary, true
	}
	return "", false
}

func primarySubtitleTag(tag string) string {
	return knownTrackLanguage(tag)
}

func subtitleLanguageName(tag string) string {
	if tag == "und" || tag == "" {
		return "Unknown language"
	}
	if name, ok := subtitleTranslationLanguages[tag]; ok {
		return name
	}
	if target, ok := normalizeSubtitleTranslationTarget(tag); ok {
		return subtitleTranslationLanguages[target]
	}
	return tag
}

func subtitleTranslationLabel(sourceLanguage, targetLanguage string) string {
	return subtitleLanguageName(targetLanguage) + " · translated from " + subtitleLanguageName(sourceLanguage)
}

func subtitleTranslationBatchCount(cues int) int {
	return (cues + subtitleTranslationBatchSize - 1) / subtitleTranslationBatchSize
}

type subtitleTranslationRow struct {
	ID             string
	SourceSHA256   string
	SourceLanguage string
	TargetLanguage string
	Translator     string
	Status         string
	CueCount       int
	TotalBatches   int
	Error          string
	Attempt        int
	// SourceFileID is the OpenSubtitles file of the media link a list read
	// came through, or 0.
	SourceFileID int64
	CreatedAt    time.Time
	StartedAt    time.Time
	CompletedAt  *time.Time
}

const (
	subtitleTranslationRunning  = "running"
	subtitleTranslationComplete = "complete"
	subtitleTranslationFailed   = "failed"
)

const subtitleTranslationColumns = `id, source_sha256, source_language, target_language, translator, status,
	cue_count, total_batches, error, attempt, created_at, started_at, completed_at`

func scanSubtitleTranslation(scanner interface{ Scan(...any) error }) (subtitleTranslationRow, error) {
	var row subtitleTranslationRow
	var createdAt, startedAt int64
	var completedAt sql.NullInt64
	if err := scanner.Scan(&row.ID, &row.SourceSHA256, &row.SourceLanguage, &row.TargetLanguage, &row.Translator,
		&row.Status, &row.CueCount, &row.TotalBatches, &row.Error, &row.Attempt, &createdAt, &startedAt, &completedAt); err != nil {
		return subtitleTranslationRow{}, err
	}
	row.CreatedAt, row.StartedAt = time.UnixMilli(createdAt).UTC(), time.UnixMilli(startedAt).UTC()
	if completedAt.Valid {
		value := time.UnixMilli(completedAt.Int64).UTC()
		row.CompletedAt = &value
	}
	return row, nil
}

func (s *Store) SubtitleTranslation(ctx context.Context, id string) (subtitleTranslationRow, error) {
	row, err := scanSubtitleTranslation(s.db.QueryRowContext(ctx,
		`SELECT `+subtitleTranslationColumns+` FROM subtitle_translations WHERE id=?`, id))
	if errors.Is(err, sql.ErrNoRows) {
		return subtitleTranslationRow{}, ErrSubtitleTranslationNotFound
	}
	return row, err
}

// SubtitleTranslationContent returns a complete translation's SubRip file.
func (s *Store) SubtitleTranslationContent(ctx context.Context, id string) (string, error) {
	var content sql.NullString
	err := s.db.QueryRowContext(ctx,
		`SELECT content FROM subtitle_translations WHERE id=? AND status='complete'`, id).Scan(&content)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && !content.Valid) {
		return "", ErrSubtitleTranslationNotFound
	}
	if err != nil {
		return "", err
	}
	return displaySavedSubRip(content.String), nil
}

// BeginSubtitleTranslation records a new run, or restarts a failed one as
// the next attempt, and charges the run to subject. It returns the attempt
// and whether this call started it; a running or complete translation is
// left alone so concurrent requests share one run.
func (s *Store) BeginSubtitleTranslation(ctx context.Context, prepared preparedSubtitleTranslation, subject string, dailyLimit int, startedAt time.Time) (int, bool, error) {
	row := prepared.row
	now := startedAt.UnixMilli()
	attempt, started := 0, false
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if err := s.lockSubtitleTranslation(ctx, tx, "subtitle-file-account:"+subject); err != nil {
			return err
		}
		result, err := tx.ExecContext(ctx, `
			INSERT INTO subtitle_translations(id, source_sha256, source_language, target_language, translator, status,
				cue_count, total_batches, content, error, attempt, created_at, started_at, updated_at, completed_at)
			VALUES(?, ?, ?, ?, ?, 'running', ?, ?, NULL, '', 1, ?, ?, ?, NULL)
			ON CONFLICT(id) DO UPDATE SET status='running', error='', attempt=subtitle_translations.attempt+1,
				started_at=excluded.started_at, updated_at=excluded.updated_at
			WHERE subtitle_translations.status='failed'`,
			row.ID, row.SourceSHA256, row.SourceLanguage, row.TargetLanguage, row.Translator,
			row.CueCount, row.TotalBatches, now, now, now)
		if err != nil {
			return err
		}
		affected, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if err := tx.QueryRowContext(ctx, `SELECT attempt FROM subtitle_translations WHERE id=?`, row.ID).Scan(&attempt); err != nil {
			return err
		}
		if started = affected == 1; started {
			if err := checkSubtitleAllowance(ctx, tx, subject, startedAt, dailyLimit, 1, false); err != nil {
				return err
			}
			if _, err = tx.ExecContext(ctx, `
				INSERT INTO subtitle_translation_runs(translation_id, attempt, requested_by, started_at) VALUES(?, ?, ?, ?)`,
				row.ID, attempt, subject, now); err != nil {
				return err
			}
		}
		_, err = tx.ExecContext(ctx, `
			INSERT INTO subtitle_translation_media(media_id, translation_id, source_label, source_file_id, created_at)
			VALUES(?, ?, ?, ?, ?)
			ON CONFLICT(media_id, translation_id) DO UPDATE SET source_file_id=excluded.source_file_id
			WHERE subtitle_translation_media.source_file_id=0 AND excluded.source_file_id>0`,
			prepared.mediaID, row.ID, prepared.sourceLabel, prepared.sourceFileID, now)
		return err
	})
	return attempt, started, err
}

// CompleteSubtitleTranslation saves an attempt's file unless a later attempt
// has replaced it.
func (s *Store) CompleteSubtitleTranslation(ctx context.Context, id string, attempt int, content string, now time.Time) error {
	_, err := s.db.ExecContext(ctx, `
		UPDATE subtitle_translations SET status='complete', content=?, error='', completed_at=?, updated_at=?
		WHERE id=? AND attempt=? AND status='running'`, content, now.UnixMilli(), now.UnixMilli(), id, attempt)
	return err
}

func (s *Store) FailSubtitleTranslation(ctx context.Context, id string, attempt int, message string, now time.Time) error {
	if len(message) > 512 {
		message = message[:512]
	}
	_, err := s.db.ExecContext(ctx, `
		UPDATE subtitle_translations SET status='failed', error=?, updated_at=?
		WHERE id=? AND attempt=? AND status='running'`, message, now.UnixMilli(), id, attempt)
	return err
}

// SubtitleTranslationSourceFileID is the OpenSubtitles file a translation was
// most recently requested from, or 0.
func (s *Store) SubtitleTranslationSourceFileID(ctx context.Context, translationID string) (int64, error) {
	var fileID int64
	err := s.db.QueryRowContext(ctx, `
		SELECT source_file_id FROM subtitle_translation_media
		WHERE translation_id=? ORDER BY source_file_id>0 DESC, created_at DESC LIMIT 1`, translationID).Scan(&fileID)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, nil
	}
	return fileID, err
}

// SubtitleTranslationsForMedia lists the complete translations saved for a
// movie or episode, newest first, optionally in one target language.
func (s *Store) SubtitleTranslationsForMedia(ctx context.Context, mediaID, targetLanguage string, limit int) ([]subtitleTranslationRow, error) {
	query := `SELECT ` + prefixedSubtitleTranslationColumns("t") + `, m.source_file_id
		FROM subtitle_translation_media m JOIN subtitle_translations t ON t.id=m.translation_id
		WHERE m.media_id=? AND t.status='complete'`
	args := []any{mediaID}
	if targetLanguage != "" {
		query += ` AND t.target_language=?`
		args = append(args, targetLanguage)
	}
	query += ` ORDER BY t.completed_at DESC, t.id LIMIT ?`
	args = append(args, limit)
	rows, err := s.db.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []subtitleTranslationRow
	for rows.Next() {
		var fileID int64
		row, err := scanSubtitleTranslation(scannerWithTail{rows, &fileID})
		if err != nil {
			return nil, err
		}
		row.SourceFileID = fileID
		out = append(out, row)
	}
	return out, rows.Err()
}

func prefixedSubtitleTranslationColumns(alias string) string {
	columns := strings.Split(subtitleTranslationColumns, ",")
	for index, column := range columns {
		columns[index] = alias + "." + strings.TrimSpace(column)
	}
	return strings.Join(columns, ", ")
}

// scannerWithTail scans the translation columns followed by extra columns.
type scannerWithTail struct {
	rows interface{ Scan(...any) error }
	tail *int64
}

func (s scannerWithTail) Scan(dest ...any) error { return s.rows.Scan(append(dest, s.tail)...) }
