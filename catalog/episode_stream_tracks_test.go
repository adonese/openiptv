package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

func TestStreamProbeTracksReachTheEpisodeAndFollowItsStream(t *testing.T) {
	store, service, _, series := newTechnicalInfoCatalog(t, "http://example.invalid")
	episodes := []Episode{{
		ID:         stableMediaID(series.ProviderID, "EPISODE", "slow-horses-s5e3"),
		ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID,
		SeasonNumber: 5, EpisodeNumber: 3, Name: "Tall Tales",
		StreamURL: "https://media.example.test/s5e3.mkv",
	}}
	if err := store.CacheEpisodes(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, err := store.RequestSeriesStreamProbes(t.Context(), []Media{series}, streamProbeDetailsPriority, now); err != nil {
		t.Fatal(err)
	}
	jobs, err := store.ClaimStreamProbeJobs(t.Context(), "worker-one", 1, 5*time.Minute, now)
	if err != nil || len(jobs) != 1 {
		t.Fatalf("jobs=%#v err=%v", jobs, err)
	}
	tracks := []probecontract.ProbeTrack{
		{Index: 1, Kind: "audio", Codec: "eac3", Language: "eng", Default: true},
		{Index: 10, Kind: "subtitle", Codec: "subrip", Language: "eng", Title: "Forced", Default: true, Forced: true},
		{Index: 11, Kind: "subtitle", Codec: "subrip", Language: "eng"},
		{Index: 12, Kind: "subtitle", Codec: "subrip", Language: "eng", Title: "SDH", HearingImpaired: true},
		{Index: 13, Kind: "subtitle", Codec: "subrip", Language: "ara"},
	}
	// The worker posts the result as JSON through the probe API's strict decoder.
	body, _ := json.Marshal(probecontract.CompletionRequest{EpisodeID: jobs[0].EpisodeID, LeaseToken: jobs[0].LeaseToken,
		Result: &probecontract.ProbeResult{Width: 3840, Height: 1920, Tracks: tracks}})
	var request probecontract.CompletionRequest
	if err := json.NewDecoder(strings.NewReader(string(body))).Decode(&request); err != nil {
		t.Fatal(err)
	}
	if err := store.CompleteStreamProbeJob(t.Context(), request, now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	episode, err := store.EpisodeByID(t.Context(), episodes[0].ID)
	if err != nil || episode == nil || episode.StreamTracks == nil {
		t.Fatalf("episode=%#v err=%v", episode, err)
	}
	if got := episode.StreamTracks; got.Source != "FFPROBE" || len(got.Tracks) != 5 || got.Tracks[1].ProbeTrack != tracks[1] || got.Tracks[3].ProbeTrack != tracks[3] || got.Tracks[0].CodecLabel != "Dolby Digital Plus" {
		t.Fatalf("stream tracks=%#v", got)
	}
	encoded, _ := json.Marshal(episode)
	if !strings.Contains(string(encoded), `"stream_tracks":{"source":"FFPROBE"`) ||
		!strings.Contains(string(encoded), `{"index":10,"kind":"subtitle","codec":"subrip","language":"eng","title":"Forced","default":true,"forced":true,"codec_label":"SubRip"}`) {
		t.Fatalf("episode JSON=%s", encoded)
	}
	// Lists stay small: a season of 53-track files would add hundreds of KB.
	listed, err := episodesForSeries(t.Context(), store.db, series.ID, series.ProviderID)
	if err != nil || len(listed) != 1 || listed[0].StreamTracks != nil {
		t.Fatalf("series episodes=%#v err=%v", listed, err)
	}
	// One episode's tracks, for the player.
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+episodes[0].ID+"/tracks", ""))
	if response.Code != http.StatusOK || !strings.Contains(response.Body.String(), `"media_id":"`+episodes[0].ID+`"`) ||
		!strings.Contains(response.Body.String(), `"title":"SDH","hearing_impaired":true`) {
		t.Fatalf("tracks route = %d %s", response.Code, response.Body.String())
	}
	missing := httptest.NewRecorder()
	service.Routes().ServeHTTP(missing, authenticatedRequest(http.MethodGet, "/v1/media/1:episode:none/tracks", ""))
	if missing.Code != http.StatusNotFound {
		t.Fatalf("unknown episode = %d", missing.Code)
	}

	// The provider's next series-info refresh keeps them while the stream is the same.
	if err := store.CacheEpisodes(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	if kept, _ := store.EpisodeByID(t.Context(), episodes[0].ID); kept == nil || kept.StreamTracks == nil {
		t.Fatalf("same stream lost its tracks: %#v", kept)
	}
	// A different file under the same episode: the old list must not name its tracks.
	episodes[0].StreamURL = "https://media.example.test/s5e3-repack.mkv"
	if err := store.CacheEpisodes(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	if replaced, _ := store.EpisodeByID(t.Context(), episodes[0].ID); replaced == nil || replaced.StreamTracks != nil {
		t.Fatalf("replaced stream kept old tracks: %#v", replaced)
	}
	unknown := httptest.NewRecorder()
	service.Routes().ServeHTTP(unknown, authenticatedRequest(http.MethodGet, "/v1/media/"+episodes[0].ID+"/tracks", ""))
	if unknown.Code != http.StatusOK || strings.Contains(unknown.Body.String(), "stream_tracks") {
		t.Fatalf("unprobed stream = %d %s", unknown.Code, unknown.Body.String())
	}
}

func TestStoredStreamTracksExpireAndRejectForeignSources(t *testing.T) {
	observed := time.Date(2026, 11, 1, 0, 0, 0, 0, time.UTC)
	raw, ok := episodeStreamTracksJSON(&probecontract.ProbeResult{Tracks: []probecontract.ProbeTrack{{Index: 3, Kind: "subtitle", Language: "eng"}}}, observed).(string)
	if !ok {
		t.Fatal("no JSON for a real list")
	}
	if parseEpisodeStreamTracks(raw, observed.Add(29*24*time.Hour)) == nil {
		t.Fatal("a 29-day-old probe is current")
	}
	if parseEpisodeStreamTracks(raw, observed.Add(31*24*time.Hour)) != nil {
		t.Fatal("a 31-day-old probe expired")
	}
	if parseEpisodeStreamTracks(strings.Replace(raw, "FFPROBE", "CLIENT", 1), observed) != nil {
		t.Fatal("only probe results are served")
	}
	if episodeStreamTracksJSON(&probecontract.ProbeResult{}, observed) != nil || parseEpisodeStreamTracks("{broken", observed) != nil {
		t.Fatal("empty and broken lists are absent")
	}
}

func TestEpisodeAudioTimingRoundTrip(t *testing.T) {
	now := time.Now()
	source := &probecontract.ProbeResult{
		Tracks: []probecontract.ProbeTrack{{Index: 1, Kind: "audio", Codec: "aac"}},
		SpeechTiming: &probecontract.SpeechTiming{TrackIndex: 1, DurationMS: 420000,
			Spans: []probecontract.SpeechTimingSpan{{191010, 192600}, {350010, 351050}}},
	}
	raw := episodeStreamTracksJSON(source, now).(string)
	got := parseEpisodeStreamTracks(raw, now)
	if got.SpeechTiming == nil || got.SpeechTiming.TrackIndex != 1 || got.SpeechTiming.Spans[1] != source.SpeechTiming.Spans[1] {
		t.Fatalf("lost the probed audio reference: %+v", got)
	}
	if parseEpisodeStreamTracks(raw, now.Add(streamProbeFreshFor)) != nil {
		t.Fatal("an expired timing reference was served")
	}
	source.SpeechTiming.TrackIndex = 2
	got = parseEpisodeStreamTracks(episodeStreamTracksJSON(source, now).(string), now)
	if len(got.Tracks) != 1 || got.SpeechTiming != nil {
		t.Fatal("a mismatched audio reference must be dropped without losing track names")
	}
}

func TestEpisodeCodecLabelsPreserveStreamFacts(t *testing.T) {
	now := time.Now()
	for _, tc := range []struct{ codec, label string }{
		{"eac3", "Dolby Digital Plus"}, {"ac3", "Dolby Digital"}, {"truehd", "Dolby TrueHD"},
		{"aac", "AAC"}, {"dts", "DTS"}, {"hdmv_pgs_subtitle", "PGS"}, {"unlisted_codec", ""}, {"", ""},
	} {
		track := probecontract.ProbeTrack{Index: 4, Kind: "audio", Codec: tc.codec, Language: "und"}
		if tc.codec == "hdmv_pgs_subtitle" {
			track.Kind = "subtitle"
		}
		raw := episodeStreamTracksJSON(&probecontract.ProbeResult{Tracks: []probecontract.ProbeTrack{track}}, now).(string)
		got := parseEpisodeStreamTracks(raw, now).Tracks[0]
		if got.ProbeTrack != track || got.CodecLabel != tc.label || strings.Contains(raw, "codec_label") {
			t.Errorf("%s: %+v stored %s", tc.codec, got, raw)
		}
	}
}
