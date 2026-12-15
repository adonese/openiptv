package main

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"time"
)

// Track numbers only identify a stream inside one container. Sync just the
// properties that another player can safely match against its own tracks.
type vodAudioChoice struct {
	Language    string    `json:"language"`
	Channels    int       `json:"channels"`
	Commentary  bool      `json:"commentary"`
	Description bool      `json:"description"`
	ChangedAt   time.Time `json:"changed_at"`
	EventID     string    `json:"event_id"`
}

type vodPreferences struct {
	MediaID        string                     `json:"media_id"`
	Audio          *vodAudioChoice            `json:"audio,omitempty"`
	Subtitle       *AccountSubtitlePreference `json:"subtitle,omitempty"`
	SeriesSubtitle *AccountSubtitlePreference `json:"series_subtitle,omitempty"`
	Rating         InteractionEventType       `json:"rating,omitempty"`
	RatedAt        *time.Time                 `json:"rated_at,omitempty"`
}

var errInvalidAudioChoice = errors.New("an audio language, valid channel count, change time and event ID are required")
var trackPrimaryTag = regexp.MustCompile("^[a-z]{2,3}$")

// A label can identify a track inside one file without identifying a
// language on another source. Keep these in sync with the web track picker.
func shareableTrackLanguage(language string) bool {
	primary, _, _ := strings.Cut(language, "-")
	switch primary {
	case "und", "zxx", "mul", "mis", "qaa", "off":
		return false
	}
	return trackPrimaryTag.MatchString(primary) && validateSubtitleLanguage("language", language, false) == nil
}

func (choice *vodAudioChoice) normalize() error {
	choice.Language = normalizeSubtitleLanguage(choice.Language)
	choice.EventID = strings.TrimSpace(choice.EventID)
	if !shareableTrackLanguage(choice.Language) ||
		choice.Channels < 0 || choice.Channels > 32 || choice.ChangedAt.IsZero() ||
		validateBoundedSubtitleText("event_id", choice.EventID, maxProgressEventIDLength, false) != nil {
		return errInvalidAudioChoice
	}
	choice.ChangedAt = choice.ChangedAt.UTC().Truncate(time.Millisecond)
	if now := time.Now().UTC(); choice.ChangedAt.After(now.Add(maximumFuturePlayedAtSkew)) {
		choice.ChangedAt = now.Truncate(time.Millisecond)
	}
	return nil
}

func vodIdentities(ctx context.Context, q sqlQueryer, id string) (item, root contentIdentity, err error) {
	item, err = contentIdentityByID(ctx, q, id)
	if err != nil {
		return
	}
	root = item
	switch item.MediaType {
	case ContentMovie, ContentSeries:
	case MediaTypeEpisode:
		root, err = contentIdentityByID(ctx, q, item.ParentSeriesID)
		if err == nil && !immutableIdentityEqual(item.asWork(), root) {
			err = ErrProgressTargetNotFound
		}
	default:
		err = ErrUnsupportedProgressType
	}
	return
}

// Only write the selected source. The reader resolves copies against the
// current catalog in one snapshot, including copies added after this write.
func (s *Store) putVODAudio(ctx context.Context, scope AccountScope, id string, choice vodAudioChoice) (bool, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return false, err
	}
	if err := choice.normalize(); err != nil {
		return false, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if _, err := s.resolveProgressTarget(ctx, id, true); err != nil {
		return false, err
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return false, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead})
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	_, root, err := vodIdentities(ctx, tx, id)
	if err != nil {
		return false, err
	}
	result, err := tx.ExecContext(ctx, `
		INSERT INTO account_vod_audio(subject_id,profile_id,media_id,identity_key,
			language,channels,commentary,description,changed_at,event_id)
		VALUES(?,?,?,?,?,?,?,?,?,?)
		ON CONFLICT(subject_id,profile_id,media_id) DO UPDATE SET
			identity_key=excluded.identity_key, language=excluded.language, channels=excluded.channels,
			commentary=excluded.commentary, description=excluded.description,
			changed_at=excluded.changed_at, event_id=excluded.event_id
		WHERE excluded.identity_key<>account_vod_audio.identity_key
		   OR excluded.changed_at>account_vod_audio.changed_at
		   OR (excluded.changed_at=account_vod_audio.changed_at AND excluded.event_id>account_vod_audio.event_id)`,
		scope.Subject, scope.ProfileID, root.MediaID, progressIdentityKey(root),
		choice.Language, choice.Channels, boolInt(choice.Commentary), boolInt(choice.Description), choice.ChangedAt.UnixMilli(), choice.EventID)
	if err != nil {
		return false, err
	}
	changed, err := sqlResultChanged(result)
	if err != nil {
		return false, err
	}
	return changed, tx.Commit()
}

func (s *Store) readVODPreferences(ctx context.Context, scope AccountScope, id string, ratingOnly bool) (vodPreferences, error) {
	out := vodPreferences{MediaID: id}
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return out, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if err := s.ensureContentIdentities(ctx); err != nil {
		return out, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return out, err
	}
	defer tx.Rollback()
	return out.load(ctx, tx, scope, ratingOnly)
}

func (out vodPreferences) load(ctx context.Context, tx sqlQueryer, scope AccountScope, ratingOnly bool) (vodPreferences, error) {
	ctx = withProgressIdentityReads(ctx, &scope)
	progressIdentityReads(ctx).continuation = newContinuationReadCache(&scope)
	item, root, err := vodIdentities(ctx, tx, out.MediaID)
	if err != nil {
		return out, err
	}
	aliases, err := progressAliasesForIdentity(ctx, tx, root)
	if err != nil {
		return out, err
	}
	if len(aliases) == 0 {
		return out, ErrProgressTargetNotFound
	}
	ids := make([]any, len(aliases))
	for i, alias := range aliases {
		ids[i] = alias.MediaID
	}
	if err := out.readRating(ctx, tx, scope, ids); err != nil || ratingOnly {
		return out, err
	}
	out.Audio, err = readVODAudio(ctx, tx, scope, root, ids)
	if err != nil {
		return out, err
	}
	out.Subtitle, err = vodSubtitles(ctx, tx, scope, item)
	if err == nil && item.MediaType == MediaTypeEpisode {
		out.SeriesSubtitle, err = vodSubtitles(ctx, tx, scope, root)
	}
	return out, err
}

// Pre-index ratings can be keyed by media. Keep clear_rating in this order
// so that an older rating on another copy cannot reappear after a clear.
func (p *vodPreferences) readRating(ctx context.Context, q sqlQueryer, scope AccountScope, ids []any) error {
	in := placeholders(len(ids))
	args := append([]any{scope.StorageProfileID}, ids...)
	args = append(args, scope.StorageProfileID, defaultProviderID)
	args = append(args, ids...)
	var at int64
	err := q.QueryRowContext(ctx, `
		SELECT rating,event_at FROM (
			SELECT rating,event_at,source_event_id FROM recommendation_ratings
			WHERE profile_id=? AND subject_type='MEDIA' AND subject_id IN (`+in+`)
			UNION ALL
			SELECT rating,event_at,source_event_id FROM recommendation_ratings
			WHERE profile_id=? AND subject_type='WORK' AND subject_id IN (
				SELECT idx.work_id FROM recommendation_catalog_index_state idx
				WHERE idx.provider_id=? AND idx.media_id IN (`+in+`) AND `+acceptedTitleWork+`
			)
		) ratings ORDER BY event_at DESC,source_event_id DESC LIMIT 1`, args...).Scan(&p.Rating, &at)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err == nil {
		stamp := time.UnixMilli(at).UTC()
		p.RatedAt = &stamp
	}
	return err
}

func readVODAudio(ctx context.Context, q sqlQueryer, scope AccountScope, root contentIdentity, ids []any) (*vodAudioChoice, error) {
	// The root lookup already loaded this candidate set into the request cache.
	candidates, err := exactWorkCandidates(ctx, q, root)
	if err != nil {
		return nil, err
	}
	identities := make(map[string]contentIdentity, len(candidates))
	for _, candidate := range candidates {
		identities[candidate.MediaID] = candidate
	}
	args := append([]any{scope.Subject, scope.ProfileID}, ids...)
	rows, err := q.QueryContext(ctx, `
		SELECT media_id,identity_key,language,channels,commentary,description,changed_at,event_id
		FROM account_vod_audio WHERE subject_id=? AND profile_id=? AND media_id IN (`+placeholders(len(ids))+`)
		ORDER BY changed_at DESC,event_id DESC`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id, key string
		var choice vodAudioChoice
		var at int64
		if err := rows.Scan(&id, &key, &choice.Language, &choice.Channels, &choice.Commentary, &choice.Description, &at, &choice.EventID); err != nil {
			return nil, err
		}
		if identity, ok := identities[id]; ok && progressIdentityKey(identity) == key && shareableTrackLanguage(choice.Language) {
			choice.ChangedAt = time.UnixMilli(at).UTC()
			return &choice, nil
		}
	}
	return nil, rows.Err()
}

func vodSubtitles(ctx context.Context, q sqlQueryer, scope AccountScope, item contentIdentity) (*AccountSubtitlePreference, error) {
	pref, err := accountSubtitlePreferenceByID(ctx, q, scope, item.MediaID)
	if errors.Is(err, ErrSubtitlePreferenceNotFound) {
		aliases, lookupErr := progressAliasesForIdentity(ctx, q, item)
		if lookupErr != nil {
			return nil, lookupErr
		}
		pref, err = inheritedSubtitles(ctx, q, scope, item, aliases)
		if errors.Is(err, ErrSubtitlePreferenceNotFound) {
			return nil, nil
		}
	}
	if err != nil {
		return nil, err
	}
	return &pref, nil
}

func (s *Service) vodPreferencesGet(w http.ResponseWriter, r *http.Request) {
	scope, _ := accountScopeFromRequest(r)
	id, ok := subtitlePreferencePathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	result, err := s.store.readVODPreferences(r.Context(), scope, id, r.URL.Query().Get("fields") == "rating")
	if err != nil {
		writeVODError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, result)
}

func (s *Service) vodAudioPut(w http.ResponseWriter, r *http.Request) {
	scope, _ := accountScopeFromRequest(r)
	id, ok := subtitlePreferencePathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	var choice vodAudioChoice
	if err := decodeStrictJSONWithLimit(r, &choice, 2048); err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	applied, err := s.store.putVODAudio(r.Context(), scope, id, choice)
	if err != nil {
		writeVODError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"applied": applied})
}

func writeVODError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errInvalidAudioChoice):
		writeError(w, http.StatusBadRequest, err)
	case errors.Is(err, sql.ErrNoRows), errors.Is(err, ErrProgressTargetNotFound), errors.Is(err, ErrUnsupportedProgressType):
		writeErrorMessage(w, http.StatusNotFound, "video not found")
	default:
		writeErrorMessage(w, http.StatusServiceUnavailable, "playback preferences are temporarily unavailable")
	}
}
