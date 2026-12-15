package main

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestVideoTrackObservationUsesSelectedTrackDimensionsOnly(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)

	// A provider-owned title can look authoritative, but it is never resolution evidence.
	if _, err := store.db.Exec(`UPDATE media SET name='4K UHD MAX - Example' WHERE id=?`, movie.ID); err != nil {
		t.Fatal(err)
	}
	before, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || before == nil {
		t.Fatalf("media before observation=%+v err=%v", before, err)
	}
	if before.VideoMetadata != nil {
		t.Fatalf("title-only media exposed video metadata: %+v", before.VideoMetadata)
	}

	observed, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 3840, 2160)
	if err != nil {
		t.Fatal(err)
	}
	if observed.Width != 3840 || observed.Height != 2160 || observed.Source != videoObservationSourceMedia3 {
		t.Fatalf("observation=%+v", observed)
	}
	after, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || after == nil || after.VideoMetadata == nil {
		t.Fatalf("media after observation=%+v err=%v", after, err)
	}
	if !reflect.DeepEqual(*after.VideoMetadata, observed) {
		t.Fatalf("stored video metadata=%+v want=%+v", *after.VideoMetadata, observed)
	}

	seriesObservation, err := store.RecordVideoTrackObservation(t.Context(), series.ID, 1920, 1080)
	if err != nil || seriesObservation.Source != videoObservationSourceMedia3Episode {
		t.Fatalf("series observation=%+v err=%v", seriesObservation, err)
	}
	if _, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 0, 2160); !errors.Is(err, ErrInvalidVideoTrackObservation) {
		t.Fatalf("invalid dimensions error=%v", err)
	}
	if _, err := store.RecordVideoTrackObservation(t.Context(), "missing", 1920, 1080); !errors.Is(err, ErrVideoObservationMediaNotFound) {
		t.Fatalf("missing media error=%v", err)
	}
}

func TestExpiredVideoTrackObservationIsNotAdvertised(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	if _, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 1920, 1080); err != nil {
		t.Fatal(err)
	}
	stale := time.Now().UTC().Add(-videoObservationTTL - time.Hour).UnixMilli()
	if _, err := store.db.Exec(`UPDATE stream_checks SET video_observed_at=? WHERE media_id=?`, stale, movie.ID); err != nil {
		t.Fatal(err)
	}
	media, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || media == nil {
		t.Fatalf("media=%+v err=%v", media, err)
	}
	if media.VideoMetadata != nil {
		t.Fatalf("expired metadata was advertised: %+v", media.VideoMetadata)
	}
}

func TestVideoTrackObservationAPIContract(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{ReadUsername: "reader", ReadPassword: "read-secret"}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "video-observer"}})
	handler := service.Routes()
	target := "/v1/me/video-observations/" + movie.ID

	unauthorized := performAccountRequest(handler, http.MethodPut, target, `{"width":1920,"height":1080}`, "")
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized status=%d body=%s", unauthorized.Code, unauthorized.Body.String())
	}
	assertPrivateNoStore(t, unauthorized)

	unknownField := performAccountRequest(handler, http.MethodPut, target, `{"width":1920,"height":1080,"title":"4K"}`, "token-a")
	if unknownField.Code != http.StatusBadRequest {
		t.Fatalf("unknown field status=%d body=%s", unknownField.Code, unknownField.Body.String())
	}

	put := performAccountRequest(handler, http.MethodPut, target, `{"width":1920,"height":1080}`, "token-a")
	if put.Code != http.StatusOK || !strings.Contains(put.Body.String(), `"width":1920`) ||
		!strings.Contains(put.Body.String(), `"source":"MEDIA3_SELECTED_TRACK"`) {
		t.Fatalf("PUT status=%d body=%s", put.Code, put.Body.String())
	}
	assertPrivateNoStore(t, put)

	invalid := performAccountRequest(handler, http.MethodPut, target, `{"width":0,"height":1080}`, "token-a")
	if invalid.Code != http.StatusBadRequest {
		t.Fatalf("invalid status=%d body=%s", invalid.Code, invalid.Body.String())
	}
	missing := performAccountRequest(handler, http.MethodPut, "/v1/me/video-observations/missing", `{"width":1920,"height":1080}`, "token-a")
	if missing.Code != http.StatusNotFound {
		t.Fatalf("missing status=%d body=%s", missing.Code, missing.Body.String())
	}

	legacyRequest, err := http.NewRequest(http.MethodPut, "/v1/video-observations/"+movie.ID,
		strings.NewReader(`{"width":1280,"height":720}`))
	if err != nil {
		t.Fatal(err)
	}
	legacyRequest.SetBasicAuth("reader", "read-secret")
	legacyResponse := httptest.NewRecorder()
	handler.ServeHTTP(legacyResponse, legacyRequest)
	if legacyResponse.Code != http.StatusOK || !strings.Contains(legacyResponse.Body.String(), `"width":1280`) {
		t.Fatalf("legacy PUT status=%d body=%s", legacyResponse.Code, legacyResponse.Body.String())
	}
	assertPrivateNoStore(t, legacyResponse)
}

func TestManifestQualitySurvivesLowPlaybackAndRefreshesWithoutProbing(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	manifest, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 3840, 2160, videoObservationSourceManifest)
	if err != nil {
		t.Fatal(err)
	}
	selected, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 640, 360)
	if err != nil || !reflect.DeepEqual(selected, manifest) {
		t.Fatalf("selected=%+v manifest=%+v err=%v", selected, manifest, err)
	}
	media, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || media.VideoMetadata == nil || !reflect.DeepEqual(*media.VideoMetadata, manifest) {
		t.Fatalf("media=%+v err=%v", media, err)
	}
	if media.Health.Status != "unknown" {
		t.Fatalf("metadata changed health: %+v", media.Health)
	}
	refreshed, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 1920, 1080, videoObservationSourceManifest)
	if err != nil || refreshed.Height != 1080 {
		t.Fatalf("refresh=%+v err=%v", refreshed, err)
	}
	stale := time.Now().Add(-videoObservationTTL - time.Hour).UnixMilli()
	if _, err := store.db.Exec(`UPDATE stream_checks SET video_observed_at=? WHERE media_id=?`, stale, movie.ID); err != nil {
		t.Fatal(err)
	}
	single, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 640, 360, videoObservationSourceSingle)
	if err != nil || single.Height != 360 || single.Source != videoObservationSourceSingle {
		t.Fatalf("single=%+v err=%v", single, err)
	}
}

func TestVideoTrackObservationSourceAPIContract(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "video-observer"}})
	handler := service.Routes()
	target := "/v1/me/video-observations/" + movie.ID
	for _, source := range []string{"MEDIA3_MANIFEST", "MEDIA3_SINGLE_RENDITION"} {
		response := performAccountRequest(handler, http.MethodPut, target, `{"width":3840,"height":2160,"source":"`+source+`"}`, "token-a")
		if response.Code != http.StatusOK {
			t.Fatalf("source %s status=%d body=%s", source, response.Code, response.Body.String())
		}
	}
	invalid := performAccountRequest(handler, http.MethodPut, target, `{"width":3840,"height":2160,"source":"PROVIDER_TITLE"}`, "token-a")
	if invalid.Code != http.StatusBadRequest {
		t.Fatalf("invalid source status=%d", invalid.Code)
	}
	previousWriter, previousFlags := log.Writer(), log.Flags()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)
	parent := performAccountRequest(handler, http.MethodPut, "/v1/me/video-observations/"+series.ID, `{"width":3840,"height":2160,"source":"MEDIA3_MANIFEST"}`, "token-a")
	if parent.Code != http.StatusUnprocessableEntity {
		t.Fatalf("series status=%d", parent.Code)
	}
	if want := `event=video_observation_rejected media_id="` + series.ID + `" source="MEDIA3_MANIFEST" width=3840 height=2160`; !strings.Contains(output.String(), want) {
		t.Fatalf("rejection log %q lacks %q", output.String(), want)
	}
}

func TestHeaderReadStoresMeasuredTrackLists(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	service := NewService(Config{ReadUsername: "reader", ReadPassword: "read-secret"}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "track-observer"}})
	handler := service.Routes()
	target := "/v1/me/video-observations/" + movie.ID
	put := func(body string) (int, map[string]any) {
		t.Helper()
		response := performAccountRequest(handler, http.MethodPut, target, body, "token-a")
		var decoded struct {
			VideoMetadata map[string]any `json:"video_metadata"`
		}
		if response.Code == http.StatusOK {
			if err := json.Unmarshal(response.Body.Bytes(), &decoded); err != nil {
				t.Fatal(err)
			}
		}
		return response.Code, decoded.VideoMetadata
	}

	// The contract example, plus labels the server has to normalize or drop.
	code, metadata := put(`{"width":3840,"height":1600,"source":"MEDIA3_HEADER_READ",
		"audio":[{"language":"EN","default":true},{"language":"pt_BR","default":false}],
		"subtitles":[{"language":"ar","default":true,"forced":false},{"language":"Arabic Subs","default":false,"forced":true},{"default":false,"forced":false}]}`)
	if code != http.StatusOK {
		t.Fatalf("header read status=%d", code)
	}
	wantAudio := []any{map[string]any{"language": "en", "default": true}, map[string]any{"language": "pt-br", "default": false}}
	wantSubtitles := []any{
		map[string]any{"language": "ar", "default": true, "forced": false},
		map[string]any{"default": false, "forced": true},
		map[string]any{"default": false, "forced": false},
	}
	if metadata["source"] != "MEDIA3_HEADER_READ" || metadata["width"] != float64(3840) ||
		!reflect.DeepEqual(metadata["audio_tracks"], wantAudio) || !reflect.DeepEqual(metadata["subtitle_tracks"], wantSubtitles) ||
		metadata["tracks_observed_at"] == nil {
		t.Fatalf("header read metadata=%v", metadata)
	}
	stored, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || stored.VideoMetadata == nil || len(stored.VideoMetadata.SubtitleTracks) != 3 ||
		stored.VideoMetadata.AudioTracks[0] != (ObservedAudioTrack{Language: "en", Default: true}) ||
		!mediaHasSelectableSubtitles(*stored) {
		t.Fatalf("stored media=%+v err=%v", stored, err)
	}

	// Omitted lists are unknown and keep what was measured.
	code, metadata = put(`{"width":1920,"height":800}`)
	if code != http.StatusOK || metadata["source"] != "MEDIA3_SELECTED_TRACK" ||
		!reflect.DeepEqual(metadata["audio_tracks"], wantAudio) || !reflect.DeepEqual(metadata["subtitle_tracks"], wantSubtitles) {
		t.Fatalf("video-only status=%d metadata=%v", code, metadata)
	}
	// An empty list was measured to hold none and is returned as [].
	code, metadata = put(`{"width":1920,"height":800,"source":"MEDIA3_HEADER_READ","subtitles":[]}`)
	if code != http.StatusOK || !reflect.DeepEqual(metadata["subtitle_tracks"], []any{}) ||
		!reflect.DeepEqual(metadata["audio_tracks"], wantAudio) {
		t.Fatalf("empty subtitles status=%d metadata=%v", code, metadata)
	}
	stored, err = store.MediaByID(t.Context(), movie.ID)
	if err != nil || stored.VideoMetadata.SubtitleTracks == nil || mediaHasSelectableSubtitles(*stored) {
		t.Fatalf("measured-empty subtitles=%+v err=%v", stored.VideoMetadata, err)
	}
	body, err := json.Marshal(stored)
	if err != nil || !strings.Contains(string(body), `"subtitle_tracks":[]`) {
		t.Fatalf("Media JSON lost the measured-empty list: %s err=%v", body, err)
	}

	tooMany := make([]string, maximumObservedTracks+1)
	for index := range tooMany {
		tooMany[index] = `{"language":"en","default":false,"forced":false}`
	}
	for name, body := range map[string]string{
		"too many tracks":        `{"width":1920,"height":800,"subtitles":[` + strings.Join(tooMany, ",") + `]}`,
		"unknown track field":    `{"width":1920,"height":800,"audio":[{"language":"en","default":true,"codec":"aac"}]}`,
		"forced on audio":        `{"width":1920,"height":800,"audio":[{"language":"en","default":true,"forced":false}]}`,
		"language is not a text": `{"width":1920,"height":800,"audio":[{"language":5,"default":true}]}`,
		"tracks without size":    `{"source":"MEDIA3_HEADER_READ","subtitles":[]}`,
	} {
		if code, _ := put(body); code != http.StatusBadRequest {
			t.Errorf("%s status=%d", name, code)
		}
	}
	atLimit := `{"width":1920,"height":800,"subtitles":[` + strings.Join(tooMany[1:], ",") + `]}`
	if code, metadata := put(atLimit); code != http.StatusOK || len(metadata["subtitle_tracks"].([]any)) != maximumObservedTracks {
		t.Fatalf("64 tracks status=%d", code)
	}

	// The catalog-authenticated twin accepts the same fields.
	request, err := http.NewRequest(http.MethodPut, "/v1/video-observations/"+movie.ID,
		strings.NewReader(`{"width":1920,"height":800,"source":"MEDIA3_HEADER_READ","audio":[],"subtitles":[{"language":"nl","default":false,"forced":false}]}`))
	if err != nil {
		t.Fatal(err)
	}
	request.SetBasicAuth("reader", "read-secret")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusOK || !strings.Contains(response.Body.String(), `"audio_tracks":[]`) ||
		!strings.Contains(response.Body.String(), `"subtitle_tracks":[{"language":"nl","default":false,"forced":false}]`) {
		t.Fatalf("catalog PUT status=%d body=%s", response.Code, response.Body.String())
	}

	// A header read of an episode is stored on its series row.
	episode := performAccountRequest(handler, http.MethodPut, "/v1/me/video-observations/"+series.ID,
		`{"width":1920,"height":1080,"source":"MEDIA3_HEADER_READ","subtitles":[{"language":"en","default":false,"forced":false}]}`, "token-a")
	if episode.Code != http.StatusOK || !strings.Contains(episode.Body.String(), `"source":"MEDIA3_HEADER_READ"`) {
		t.Fatalf("series header read status=%d body=%s", episode.Code, episode.Body.String())
	}
}

func TestTrackListsExpireLikeVideoObservations(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	observation := VideoObservation{Width: 1920, Height: 800, Source: videoObservationSourceHeaderRead,
		Audio:     []ObservedAudioTrack{{Language: "en", Default: true}},
		Subtitles: []ObservedSubtitleTrack{{Language: "ar", Default: true}}}
	if _, err := store.RecordVideoObservation(t.Context(), movie.ID, observation); err != nil {
		t.Fatal(err)
	}
	stale := time.Now().UTC().Add(-videoObservationTTL - time.Hour).UnixMilli()
	if _, err := store.db.Exec(`UPDATE stream_checks SET tracks_observed_at=? WHERE media_id=?`, stale, movie.ID); err != nil {
		t.Fatal(err)
	}
	media, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || media.VideoMetadata == nil || media.VideoMetadata.Width != 1920 ||
		media.VideoMetadata.AudioTracks != nil || media.VideoMetadata.SubtitleTracks != nil || media.VideoMetadata.TracksObservedAt != nil {
		t.Fatalf("expired tracks were advertised: %+v err=%v", media.VideoMetadata, err)
	}
	if body, _ := json.Marshal(media.VideoMetadata); strings.Contains(string(body), "tracks") {
		t.Fatalf("unknown tracks are not omitted: %s", body)
	}
	// A later report of one list must not revive the other, expired list.
	refreshed, err := store.RecordVideoObservation(t.Context(), movie.ID, VideoObservation{
		Width: 1920, Height: 800, Source: videoObservationSourceHeaderRead, Audio: []ObservedAudioTrack{}})
	if err != nil || refreshed.AudioTracks == nil || len(refreshed.AudioTracks) != 0 || refreshed.SubtitleTracks != nil ||
		refreshed.TracksObservedAt == nil {
		t.Fatalf("refreshed=%+v err=%v", refreshed, err)
	}
	// Expired dimensions take their track lists with them.
	if _, err := store.db.Exec(`UPDATE stream_checks SET video_observed_at=? WHERE media_id=?`, stale, movie.ID); err != nil {
		t.Fatal(err)
	}
	if media, err := store.MediaByID(t.Context(), movie.ID); err != nil || media.VideoMetadata != nil {
		t.Fatalf("expired video observation was advertised: %+v err=%v", media.VideoMetadata, err)
	}
}

func TestManifestCeilingKeepsHeaderReadTracks(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	manifest, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 3840, 2160, videoObservationSourceManifest)
	if err != nil {
		t.Fatal(err)
	}
	headerRead, err := store.RecordVideoObservation(t.Context(), movie.ID, VideoObservation{
		Width: 1280, Height: 720, Source: videoObservationSourceHeaderRead,
		Subtitles: []ObservedSubtitleTrack{{Language: "es"}}})
	if err != nil {
		t.Fatal(err)
	}
	if headerRead.Width != manifest.Width || headerRead.Source != videoObservationSourceManifest ||
		!reflect.DeepEqual(headerRead.SubtitleTracks, []ObservedSubtitleTrack{{Language: "es"}}) {
		t.Fatalf("header read under a manifest ceiling=%+v", headerRead)
	}
	media, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || media.VideoMetadata == nil || !reflect.DeepEqual(*media.VideoMetadata, headerRead) {
		t.Fatalf("media=%+v err=%v", media.VideoMetadata, err)
	}
}

func TestObservedTrackLanguageOnNewAndStoredLists(t *testing.T) {
	for _, tc := range []struct{ raw, want string }{
		{"EN", "en"}, {"pt_BR", "pt-br"}, {"eng", "eng"}, {"und", "und"}, {"", ""},
		{"--", ""}, {"123", ""}, {"English audio", ""}, {"en--US", ""},
	} {
		t.Run(tc.raw, func(t *testing.T) {
			track := ObservedAudioTrack{Language: tc.raw, Default: true}
			if got := track.normalized(); got.Language != tc.want || !got.Default {
				t.Fatal(got)
			}
			raw, _ := json.Marshal([]ObservedAudioTrack{track})
			tracks := decodeStoredTracks[ObservedAudioTrack](sql.NullString{Valid: true, String: string(raw)})
			if len(tracks) != 1 || tracks[0] != track.normalized() {
				t.Fatal(tracks)
			}
		})
	}
}
