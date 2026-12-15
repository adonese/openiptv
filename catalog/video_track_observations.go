package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"strings"
	"time"

	"golang.org/x/text/language"
)

const (
	videoObservationSourceMedia3        = "MEDIA3_SELECTED_TRACK"
	videoObservationSourceMedia3Episode = "MEDIA3_EPISODE_SELECTED_TRACK"
	videoObservationSourceManifest      = "MEDIA3_MANIFEST"
	videoObservationSourceSingle        = "MEDIA3_SINGLE_RENDITION"
	// videoObservationSourceHeaderRead is a header-only read of one movie or
	// episode copy (Media3 MetadataRetriever): the container's track list,
	// with no frames decoded. On a series row it describes one of its episodes.
	videoObservationSourceHeaderRead = "MEDIA3_HEADER_READ"
	maximumVideoDimension            = 16_384
	videoObservationTTL              = 30 * 24 * time.Hour
	// A measured NF copy listed 43 subtitle tracks, the most in the
	// 2026-11-06 sample.
	maximumObservedTracks      = 64
	maximumTrackLanguageLength = 35
)

var (
	ErrInvalidVideoTrackObservation  = errors.New("invalid video track observation")
	ErrVideoObservationMediaNotFound = errors.New("video observation media not found")
	ErrUnsupportedVideoMediaType     = errors.New("video observations are supported only for live streams, movies, and series")
)

// videoTrackObservationSchemaSQL is the SQLite test/development migration.
// Production PostgreSQL uses migrations/postgres/main/000007_*.
const videoTrackObservationSchemaSQL = `
ALTER TABLE stream_checks ADD COLUMN video_width INTEGER CHECK(video_width BETWEEN 1 AND 16384);
ALTER TABLE stream_checks ADD COLUMN video_height INTEGER CHECK(video_height BETWEEN 1 AND 16384);
ALTER TABLE stream_checks ADD COLUMN video_observed_at INTEGER;
ALTER TABLE stream_checks ADD COLUMN video_source TEXT NOT NULL DEFAULT '';
`

const videoTrackObservationDownSQL = `
ALTER TABLE stream_checks DROP COLUMN video_source;
ALTER TABLE stream_checks DROP COLUMN video_observed_at;
ALTER TABLE stream_checks DROP COLUMN video_height;
ALTER TABLE stream_checks DROP COLUMN video_width;
`

// mediaTrackObservationSchemaSQL is the SQLite test/development migration.
// Production PostgreSQL uses migrations/postgres/main/000032_*. NULL is an
// unknown list and '[]' a list measured to hold no tracks.
const mediaTrackObservationSchemaSQL = `
ALTER TABLE stream_checks ADD COLUMN audio_tracks_json TEXT
	CHECK(audio_tracks_json IS NULL OR (length(audio_tracks_json)<=8192 AND json_valid(audio_tracks_json)
		AND json_type(audio_tracks_json)='array'));
ALTER TABLE stream_checks ADD COLUMN subtitle_tracks_json TEXT
	CHECK(subtitle_tracks_json IS NULL OR (length(subtitle_tracks_json)<=8192 AND json_valid(subtitle_tracks_json)
		AND json_type(subtitle_tracks_json)='array'));
ALTER TABLE stream_checks ADD COLUMN tracks_observed_at INTEGER;
`

const mediaTrackObservationDownSQL = `
ALTER TABLE stream_checks DROP COLUMN tracks_observed_at;
ALTER TABLE stream_checks DROP COLUMN subtitle_tracks_json;
ALTER TABLE stream_checks DROP COLUMN audio_tracks_json;
`

// ObservedAudioTrack is one audio track a playback client read from a copy's
// container. Language is the container's tag, normalized to lower case, and
// empty when the container declared none or something that is not a tag.
type ObservedAudioTrack struct {
	Language string `json:"language,omitempty"`
	Default  bool   `json:"default"`
}

// ObservedSubtitleTrack is one selectable subtitle track a playback client
// read from a copy's container. Subtitles burned into the picture are not
// tracks and never appear here.
type ObservedSubtitleTrack struct {
	Language string `json:"language,omitempty"`
	Default  bool   `json:"default"`
	Forced   bool   `json:"forced"`
}

func (track ObservedAudioTrack) normalized() ObservedAudioTrack {
	track.Language = normalizeTrackLanguage(track.Language)
	return track
}

func (track ObservedSubtitleTrack) normalized() ObservedSubtitleTrack {
	track.Language = normalizeTrackLanguage(track.Language)
	return track
}

// normalizeTrackLanguage keeps a container language tag ("en", "pt-BR",
// "zh_Hant", "und") in lower case with hyphens. Anything else is dropped to
// unknown so one odd label cannot discard a measured track list.
func normalizeTrackLanguage(value string) string {
	value = normalizeSubtitleLanguage(value)
	if value == "" || len(value) > maximumTrackLanguageLength {
		return ""
	}
	if _, err := language.Parse(value); err != nil {
		return ""
	}

	return value
}

// normalizeObservedTracks keeps the nil (unknown) versus empty (measured none)
// distinction and bounds the list.
func normalizeObservedTracks[T interface{ normalized() T }](tracks []T) ([]T, error) {
	if tracks == nil {
		return nil, nil
	}
	if len(tracks) > maximumObservedTracks {
		return nil, ErrInvalidVideoTrackObservation
	}
	normalized := make([]T, len(tracks))
	for index, track := range tracks {
		normalized[index] = track.normalized()
	}
	return normalized, nil
}

// decodeStoredTracks reads a stored list. NULL, or a value that is somehow not
// a list despite the column check, is unknown.
func decodeStoredTracks[T interface{ normalized() T }](raw sql.NullString) []T {
	if !raw.Valid {
		return nil
	}
	tracks := []T{}
	if err := json.Unmarshal([]byte(raw.String), &tracks); err != nil || tracks == nil {
		return nil
	}
	for i := range tracks {
		tracks[i] = tracks[i].normalized()
	}
	return tracks
}

// storedVideoMetadata rebuilds a copy's playback evidence from its
// stream_checks columns. Like the dimensions, track lists expire after
// videoObservationTTL; they are only returned inside a current video
// observation.
func storedVideoMetadata(
	width, height, observedAt sql.NullInt64,
	source string,
	audio, subtitles sql.NullString,
	tracksObservedAt sql.NullInt64,
	now time.Time,
) *VideoMetadata {
	if !width.Valid || !height.Valid || !observedAt.Valid || width.Int64 <= 0 || height.Int64 <= 0 || source == "" {
		return nil
	}
	observed := time.UnixMilli(observedAt.Int64).UTC()
	if now.Sub(observed) > videoObservationTTL {
		return nil
	}
	metadata := &VideoMetadata{Width: int(width.Int64), Height: int(height.Int64), ObservedAt: observed, Source: source}
	if !tracksObservedAt.Valid {
		return metadata
	}
	tracksObserved := time.UnixMilli(tracksObservedAt.Int64).UTC()
	if now.Sub(tracksObserved) > videoObservationTTL {
		return metadata
	}
	metadata.AudioTracks = decodeStoredTracks[ObservedAudioTrack](audio)
	metadata.SubtitleTracks = decodeStoredTracks[ObservedSubtitleTrack](subtitles)
	if metadata.AudioTracks != nil || metadata.SubtitleTracks != nil {
		metadata.TracksObservedAt = &tracksObserved
	}
	return metadata
}

type VideoTrackObservationRequest struct {
	Width     *int                    `json:"width"`
	Height    *int                    `json:"height"`
	Source    string                  `json:"source,omitempty"`
	Audio     []ObservedAudioTrack    `json:"audio,omitzero"`
	Subtitles []ObservedSubtitleTrack `json:"subtitles,omitzero"`
}

type VideoTrackObservationResponse struct {
	MediaID       string        `json:"media_id"`
	VideoMetadata VideoMetadata `json:"video_metadata"`
}

// VideoObservation is one report from a playback client. Source is the
// request's evidence ("" for a selected track). A nil track list is unknown
// and keeps the stored list; an empty one was measured to hold no tracks.
type VideoObservation struct {
	Width     int
	Height    int
	Source    string
	Audio     []ObservedAudioTrack
	Subtitles []ObservedSubtitleTrack
}

func (s *Store) RecordVideoTrackObservation(
	ctx context.Context,
	mediaID string,
	width int,
	height int,
	evidence ...string,
) (VideoMetadata, error) {
	if len(evidence) > 1 {
		return VideoMetadata{}, ErrInvalidVideoTrackObservation
	}
	observation := VideoObservation{Width: width, Height: height}
	if len(evidence) == 1 {
		observation.Source = evidence[0]
	}
	return s.RecordVideoObservation(ctx, mediaID, observation)
}

func (s *Store) RecordVideoObservation(ctx context.Context, mediaID string, observation VideoObservation) (VideoMetadata, error) {
	mediaID = strings.TrimSpace(mediaID)
	width, height := observation.Width, observation.Height
	if mediaID == "" || len(mediaID) > 512 || width < 1 || width > maximumVideoDimension ||
		height < 1 || height > maximumVideoDimension {
		return VideoMetadata{}, ErrInvalidVideoTrackObservation
	}

	source := videoObservationSourceMedia3
	switch observation.Source {
	case "":
	case videoObservationSourceManifest, videoObservationSourceSingle, videoObservationSourceHeaderRead:
		source = observation.Source
	default:
		return VideoMetadata{}, ErrInvalidVideoTrackObservation
	}
	audio, err := normalizeObservedTracks(observation.Audio)
	if err != nil {
		return VideoMetadata{}, err
	}
	subtitles, err := normalizeObservedTracks(observation.Subtitles)
	if err != nil {
		return VideoMetadata{}, err
	}

	var mediaType string
	var providerID int64
	err = s.db.QueryRowContext(ctx, `
		SELECT m.type, m.provider_id
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		WHERE m.id=? AND m.generation=p.generation
	`, mediaID).Scan(&mediaType, &providerID)
	if errors.Is(err, sql.ErrNoRows) {
		return VideoMetadata{}, ErrVideoObservationMediaNotFound
	}
	if err != nil {
		return VideoMetadata{}, err
	}
	if !catalogProviderVisible(ctx, providerID) {
		return VideoMetadata{}, ErrVideoObservationMediaNotFound
	}

	switch mediaType {
	case ContentLive, ContentMovie:
	case ContentSeries:
		switch source {
		case videoObservationSourceMedia3:
			source = videoObservationSourceMedia3Episode
		case videoObservationSourceHeaderRead:
		default:
			return VideoMetadata{}, ErrUnsupportedVideoMediaType
		}
	default:
		return VideoMetadata{}, ErrUnsupportedVideoMediaType
	}

	observedAt := time.Now().UTC().Truncate(time.Millisecond)
	cutoff := observedAt.Add(-videoObservationTTL).UnixMilli()
	s.checkMu.Lock()
	defer s.checkMu.Unlock()
	// A selected low rendition cannot erase the currently advertised source ceiling.
	// Only a new manifest observation (or expiry) can replace that claim.
	// Track lists in the same report are still stored.
	writeDimensions := true
	if source != videoObservationSourceManifest {
		var manifestRows int
		err := s.db.QueryRowContext(ctx, `
            SELECT COUNT(*) FROM stream_checks
            WHERE media_id=? AND video_source=? AND video_observed_at>=?
        `, mediaID, videoObservationSourceManifest, cutoff).Scan(&manifestRows)
		if err != nil {
			return VideoMetadata{}, err
		}
		writeDimensions = manifestRows == 0
	}

	columns := []string{"media_id", "status"}
	values := []any{mediaID, "unknown"}
	updates := []string{}
	var updateValues []any
	set := func(column string, value any) {
		columns = append(columns, column)
		values = append(values, value)
		updates = append(updates, column+"=excluded."+column)
	}
	if writeDimensions {
		set("video_width", width)
		set("video_height", height)
		set("video_observed_at", observedAt.UnixMilli())
		set("video_source", source)
	}
	if audio != nil || subtitles != nil {
		// One timestamp covers both lists, so a list this report omits is
		// kept only while it is still current; an expired one is not revived.
		for _, list := range []struct {
			column string
			tracks any
			known  bool
		}{
			{column: "audio_tracks_json", tracks: audio, known: audio != nil},
			{column: "subtitle_tracks_json", tracks: subtitles, known: subtitles != nil},
		} {
			if !list.known {
				updates = append(updates, list.column+"=CASE WHEN stream_checks.tracks_observed_at>=? THEN stream_checks."+list.column+" END")
				updateValues = append(updateValues, cutoff)
				continue
			}
			encoded, err := json.Marshal(list.tracks)
			if err != nil {
				return VideoMetadata{}, err
			}
			set(list.column, string(encoded))
		}
		set("tracks_observed_at", observedAt.UnixMilli())
	}
	if len(updates) > 0 {
		_, err = s.db.ExecContext(ctx, `
			INSERT INTO stream_checks(`+strings.Join(columns, ", ")+`)
			VALUES(?`+strings.Repeat(", ?", len(columns)-1)+`)
			ON CONFLICT(media_id) DO UPDATE SET `+strings.Join(updates, ", "),
			append(values, updateValues...)...)
		if err != nil {
			return VideoMetadata{}, err
		}
	}

	var storedWidth, storedHeight, storedObservedAt, storedTracksObservedAt sql.NullInt64
	var storedSource string
	var storedAudio, storedSubtitles sql.NullString
	err = s.db.QueryRowContext(ctx, `
		SELECT video_width, video_height, video_observed_at, COALESCE(video_source, ''),
			audio_tracks_json, subtitle_tracks_json, tracks_observed_at
		FROM stream_checks WHERE media_id=?
	`, mediaID).Scan(&storedWidth, &storedHeight, &storedObservedAt, &storedSource,
		&storedAudio, &storedSubtitles, &storedTracksObservedAt)
	if err != nil {
		return VideoMetadata{}, err
	}
	metadata := storedVideoMetadata(storedWidth, storedHeight, storedObservedAt, storedSource,
		storedAudio, storedSubtitles, storedTracksObservedAt, observedAt)
	if metadata == nil {
		return VideoMetadata{}, errors.New("video observation was not stored")
	}
	return *metadata, nil
}

func (s *Service) accountVideoTrackObservationPut(w http.ResponseWriter, r *http.Request) {
	if _, ok := accountScopeFromRequest(r); !ok {
		writeBearerUnauthorized(w)
		return
	}
	s.videoTrackObservationPut(w, r)
}

func (s *Service) catalogVideoTrackObservationPut(w http.ResponseWriter, r *http.Request) {
	s.videoTrackObservationPut(w, r)
}

func (s *Service) videoTrackObservationPut(w http.ResponseWriter, r *http.Request) {
	mediaID := strings.TrimSpace(r.PathValue("media_id"))
	if mediaID == "" || strings.ContainsAny(mediaID, `/\\`) {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	var request VideoTrackObservationRequest
	if err := decodeStrictJSON(r, &request); err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	if request.Width == nil || request.Height == nil {
		writeErrorMessage(w, http.StatusBadRequest, "width and height are required")
		return
	}
	metadata, err := s.store.RecordVideoObservation(r.Context(), mediaID, VideoObservation{
		Width: *request.Width, Height: *request.Height, Source: request.Source,
		Audio: request.Audio, Subtitles: request.Subtitles,
	})
	if err != nil {
		if errors.Is(err, ErrInvalidVideoTrackObservation) || errors.Is(err, ErrUnsupportedVideoMediaType) {
			log.Printf("event=video_observation_rejected media_id=%q source=%q width=%d height=%d error=%q",
				mediaID, request.Source, *request.Width, *request.Height, redactError(err))
		}
		switch {
		case errors.Is(err, ErrInvalidVideoTrackObservation):
			writeError(w, http.StatusBadRequest, err)
		case errors.Is(err, ErrVideoObservationMediaNotFound):
			writeErrorMessage(w, http.StatusNotFound, "not found")
		case errors.Is(err, ErrUnsupportedVideoMediaType):
			writeError(w, http.StatusUnprocessableEntity, err)
		default:
			writeError(w, http.StatusServiceUnavailable, err)
		}
		return
	}
	writeJSON(w, http.StatusOK, VideoTrackObservationResponse{
		MediaID: mediaID, VideoMetadata: metadata,
	})
}
