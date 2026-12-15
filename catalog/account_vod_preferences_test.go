package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"testing"
	"time"
)

func TestVODPreferencesPerViewerAcrossSources(t *testing.T) {
	a := versionMovie("a", "EN - Harbor Light (2019)", 2019, nil)
	b := versionMovie("b", "Harbor Light", 2019, nil)
	remake := versionMovie("c", "Harbor Light", 2024, nil)
	store := newVersionFixture(t, []Media{a, b, remake})
	ctx := t.Context()
	viewer := searchTestScope(t, store, "alpha")
	peer := searchTestScope(t, store, "beta")
	second, err := store.CreateViewerProfile(ctx, viewer.Subject, "Second", false)
	if err != nil {
		t.Fatal(err)
	}
	sibling, err := store.ensureViewerScope(ctx, viewer.Subject, second)
	if err != nil {
		t.Fatal(err)
	}
	at := time.Now().Add(-time.Hour).UTC().Truncate(time.Millisecond)
	put := func(id, language, event string, at time.Time, want bool) {
		t.Helper()
		got, err := store.putVODAudio(ctx, viewer, id, vodAudioChoice{Language: language, Channels: 6, Description: true, EventID: event, ChangedAt: at})
		if err != nil || got != want {
			t.Fatalf("save %s = %v, %v", event, got, err)
		}
	}
	put(a.ID, "AR_EG", "arabic", at, true)
	put(a.ID, "AR_EG", "arabic", at, false)
	put(a.ID, "en", "older", at.Add(-time.Minute), false)
	put(b.ID, "en", "behind", at.Add(-time.Minute), true)
	rate := func(id string, rating InteractionEventType, at time.Time) {
		t.Helper()
		_, err := store.AccountRecordInteractionBatch(ctx, viewer, InteractionBatchRequest{Events: []InteractionEvent{
			interactionEvent("event-"+string(rating), rating, id, at),
		}})
		if err != nil {
			t.Fatal(err)
		}
	}
	rate(a.ID, InteractionLovedIt, at)
	read := func(scope AccountScope, id string) vodPreferences {
		t.Helper()
		out, err := store.readVODPreferences(ctx, scope, id, false)
		if err != nil {
			t.Fatal(err)
		}
		return out
	}
	got := read(viewer, b.ID)
	if got.Audio == nil || got.Audio.Language != "ar-eg" || got.Audio.Channels != 6 || !got.Audio.Description || got.Rating != InteractionLovedIt || got.RatedAt == nil || !got.RatedAt.Equal(at) {
		t.Fatalf("shared %+v audio=%+v", got, got.Audio)
	}
	for _, other := range []vodPreferences{read(viewer, remake.ID), read(peer, b.ID), read(sibling, a.ID)} {
		if other.Audio != nil || other.Rating != "" {
			t.Fatalf("leaked preferences %+v", other)
		}
	}
	put(b.ID, "fr", "french", at.Add(time.Second), true)
	rate(b.ID, InteractionClearRating, at.Add(time.Second))
	rate(a.ID, InteractionLikedIt, at.Add(-time.Minute))
	got = read(viewer, a.ID)
	if got.Audio == nil || got.Audio.Language != "fr" || got.Rating != InteractionClearRating {
		t.Fatalf("newest choice %+v", got)
	}
	reused := versionMovie("b", "New Identity", 2023, nil)
	publishVersionFixture(t, store, 1, []Media{a, reused})
	if read(viewer, reused.ID).Audio != nil {
		t.Fatal("recycled ID retained a different title's audio")
	}
}

func TestVODPreferencesEpisodeAndSeries(t *testing.T) {
	a, b := versionMedia("a", "Light", 2011, nil), versionMedia("b", "Light", 2011, nil)
	store := newVersionFixture(t, []Media{a, b})
	ctx := t.Context()
	viewer := searchTestScope(t, store, "alpha")
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	at := time.Now().Add(-time.Hour).UTC().Truncate(time.Millisecond)
	_, err := store.putVODAudio(ctx, viewer, ea[0].ID, vodAudioChoice{Language: "en", Commentary: true, EventID: "audio", ChangedAt: at})
	if err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{ea[0].ID, a.ID} {
		_, _, err = store.PutAccountSubtitlePreference(ctx, viewer, id, SubtitlePreferencePutRequest{
			Selection: SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{TrackID: "avplay:text:4", Language: "ar"}}, DelayMS: 3850, ChangedAt: at, EventID: "caption-" + id})
		if err != nil {
			t.Fatal(err)
		}
	}
	for i, ep := range eb {
		got, err := store.readVODPreferences(ctx, viewer, ep.ID, false)
		if err != nil || got.Audio == nil || got.Audio.Language != "en" || !got.Audio.Commentary || got.SeriesSubtitle == nil ||
			got.SeriesSubtitle.Selection.Embedded.Language != "ar" || got.SeriesSubtitle.DelayMS != 0 {
			t.Fatalf("episode %d %+v err=%v", i, got, err)
		}
		if i == 0 && (got.Subtitle == nil || got.Subtitle.Selection.Embedded.TrackID != "" || got.Subtitle.DelayMS != 0) || i == 1 && got.Subtitle != nil {
			t.Fatalf("episode %d leaked subtitle track %+v", i, got.Subtitle)
		}
	}
}

func TestVODPreferencesHTTP(t *testing.T) {
	a := versionMovie("a", "Light", 2019, nil)
	store := newVersionFixture(t, []Media{a})
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"a": {Subject: "owner"}})
	handler := service.Routes()
	path := "/v1/me/vod-preferences/" + a.ID
	now := time.Now().UTC().Add(-time.Minute)
	body := fmt.Sprintf(`{"language":"ar","channels":2,"changed_at":%q,"event_id":"a"}`, now.Format(time.RFC3339Nano))
	request := func(method, path, data, token string, status int) string {
		t.Helper()
		r := performAccountRequest(handler, method, path, data, token)
		assertPrivateNoStore(t, r)
		if r.Code != status {
			t.Fatalf("%s %s got %d %s", method, path, r.Code, r.Body.String())
		}
		return r.Body.String()
	}
	request(http.MethodGet, path, "", "", 401)
	request(http.MethodGet, path+"?profile_id=bad", "", "a", 400)
	request(http.MethodPut, path+"/audio", body, "a", 200)
	for _, invalid := range []string{
		`{"index":2}`, body[:len(body)-1] + `,"url":"anything"}`, body[:len(body)-1] + `,"profile_id":"bad"}`,
		`{"language":"und","changed_at":"2025-01-01T00:00:00Z","event_id":"b"}`,
		`{"language":"qaa-raw","changed_at":"2025-01-01T00:00:00Z","event_id":"private"}`,
		`{"language":"mis","changed_at":"2025-01-01T00:00:00Z","event_id":"unknown"}`,
		`{"language":"off","changed_at":"2025-01-01T00:00:00Z","event_id":"off"}`,
		`{"language":"ar","channels":300,"changed_at":"2025-01-01T00:00:00Z","event_id":"c"}`,
	} {
		request(http.MethodPut, path+"/audio", invalid, "a", 400)
	}
	request(http.MethodGet, "/v1/me/vod-preferences/invalid", "", "a", 404)
	var result vodPreferences
	if err := json.Unmarshal([]byte(request(http.MethodGet, path, "", "a", 200)), &result); err != nil || result.Audio == nil || result.Audio.Language != "ar" {
		t.Fatalf("%+v %v", result, err)
	}
	var partial vodPreferences
	if err := json.Unmarshal([]byte(request(http.MethodGet, path+"?fields=rating", "", "a", 200)), &partial); err != nil || partial.Audio != nil {
		t.Fatalf("rating-only %+v %v", partial, err)
	}
}

func TestVODPreferencesReadCostAndCanonicalRating(t *testing.T) {
	f := newSnapshotFixture(t)
	ctx := t.Context()
	var movies []Media
	for i := 0; i < 127; i++ {
		movies = append(movies, snapshotMovie(fmt.Sprintf("copy%d", i), "Light", "Drama", 2019, 8, f.now))
	}
	movies = append(movies, snapshotMovie("solo", "Solo", "Drama", 2020, 6, f.now))
	f.publishMedia(t, movies)
	offer := f.index(t, "copy0", CatalogOfferingIndexInput{})
	viewer := searchTestScope(t, f.store, "owner")
	_, err := f.store.AccountRecordInteractionBatch(ctx, viewer, InteractionBatchRequest{Events: []InteractionEvent{
		interactionEvent("love", InteractionLovedIt, offer.MediaID, time.Now().UTC().Add(-time.Minute)),
	}})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = f.store.putVODAudio(ctx, viewer, offer.MediaID, vodAudioChoice{Language: "ar", Channels: 2, ChangedAt: f.now, EventID: "ar"}); err != nil {
		t.Fatal(err)
	}
	for _, remote := range []string{"solo", "copy64"} {
		q := &countedProgressReads{sqlQueryer: f.store.db}
		id := stableMediaID(f.provider.ID, ContentMovie, remote)
		prefs, err := (vodPreferences{MediaID: id}).load(ctx, q, viewer, false)
		if err != nil {
			t.Fatal(err)
		}
		if remote == "copy64" && (prefs.Rating != InteractionLovedIt || prefs.Audio == nil || prefs.Audio.Language != "ar") {
			t.Fatalf("missing shared choices %+v", prefs)
		}
		if remote == "solo" && (prefs.Rating != "" || prefs.Audio != nil) {
			t.Fatalf("incorrectly shared %+v", prefs)
		}
		t.Logf("%s used %d SQL reads", remote, q.count)
		if q.count > 8 {
			t.Fatalf("%s used %d SQL reads", remote, q.count)
		}
	}
}
