package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"
)

const (
	liveOffAirChannel   = "1:live:1697287"
	liveOffAirStaleID   = "1:live:2001"
	liveOffAirMovieID   = "1:movie:m1"
	liveOffAirStream    = "http://provider.example/live/user/private-pass/1697287.ts"
	liveOffAirPlacebo   = "http://192.0.2.5/video/black.ts"
	liveOffAirEdgeLive  = "http://edge.example:8080/live/user/private-pass/1697287.ts?token=private-token"
	liveOffAirHLSStream = "http://provider.example/live/user/private-pass/1697287.m3u8"
)

func newLiveOffAirFixture(t *testing.T) *Store {
	t.Helper()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	ctx := context.Background()
	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName: "off-air-test", UpstreamBaseURL: "http://provider.example",
		UpstreamUsername: "user", UpstreamPassword: "private-pass",
	})
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{RemoteID: "events", Name: "EVENTS", Type: ContentLive, SortOrder: 1},
		{RemoteID: "films", Name: "FILMS", Type: ContentMovie, SortOrder: 2},
	}
	one, two := 1, 2
	items := []Media{
		{ID: liveOffAirChannel, RemoteID: "1697287", Type: ContentLive, CategoryRemoteID: "events",
			Name: "Event (EVENT ONLY)", StreamURL: liveOffAirStream, ChannelNumber: &one},
		{ID: liveOffAirStaleID, RemoteID: "2001", Type: ContentLive, CategoryRemoteID: "events",
			Name: "Sports 4K", StreamURL: "http://provider.example/live/user/private-pass/2001.ts", ChannelNumber: &two},
		{ID: liveOffAirMovieID, RemoteID: "m1", Type: ContentMovie, CategoryRemoteID: "films",
			Name: "Film", StreamURL: "http://provider.example/movie/user/private-pass/m1.mkv"},
	}
	if _, err := store.ReplaceCatalog(ctx, provider, 1, categories, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	return store
}

// liveObservation is an older client's report of the placeholder redirect.
func liveObservation(sequence int, observedAt time.Time) StreamObservation {
	o := streamObservationFixture(observedAt)
	o.EventID = fmt.Sprintf("00000000-0000-0000-0001-%012d", sequence)
	o.MediaID, o.ContentType, o.PlaybackKind = liveOffAirChannel, "LIVE", "preview"
	o.StreamURL, o.RequestURL, o.ResolvedURL = liveOffAirStream, liveOffAirStream, liveOffAirPlacebo
	o.Outcome, o.ErrorCode, o.HTTPStatus, o.BytesRead = "completed", "", 200, 188000
	return o
}

func explicitOffAir(o StreamObservation) StreamObservation {
	o.Outcome, o.ErrorCode, o.BytesRead = "error", "OFF_AIR", 0
	return o
}

func onAir(o StreamObservation) StreamObservation {
	o.ResolvedURL, o.Outcome, o.HTTPStatus = liveOffAirEdgeLive, "partial", 200
	return o
}

func TestClassifyLiveAir(t *testing.T) {
	now := time.Now().UTC()
	base := liveObservation(1, now)
	for name, test := range map[string]struct {
		mutate func(*StreamObservation)
		want   liveAirSignal
	}{
		"placeholder redirect":         {func(o *StreamObservation) {}, liveAirOff},
		"placeholder redirect partial": {func(o *StreamObservation) { o.Outcome, o.HTTPStatus = "partial", 206 }, liveAirOff},
		"explicit OFF_AIR":             {func(o *StreamObservation) { *o = explicitOffAir(*o) }, liveAirOff},
		"explicit OFF_AIR on HLS": {func(o *StreamObservation) {
			*o = explicitOffAir(*o)
			o.StreamURL, o.RequestURL = liveOffAirHLSStream, liveOffAirHLSStream
		}, liveAirOff},
		"real live redirect": {func(o *StreamObservation) { *o = onAir(*o) }, liveAirOn},
		"redirect naming the stream id": {func(o *StreamObservation) {
			o.ResolvedURL, o.Outcome = "http://edge.example/hls/1697287/stream.ts", "partial"
		}, liveAirOn},
		"HLS request ignored": {func(o *StreamObservation) {
			o.StreamURL, o.RequestURL = liveOffAirHLSStream, liveOffAirHLSStream
		}, liveAirUnknown},
		"unredirected request": {func(o *StreamObservation) { o.ResolvedURL, o.Outcome = "", "partial" }, liveAirOn},
		"resolved equals request": {func(o *StreamObservation) {
			o.ResolvedURL, o.Outcome = o.RequestURL, "completed"
		}, liveAirOn},
		"unredirected error": {func(o *StreamObservation) {
			o.ResolvedURL, o.Outcome, o.ErrorCode, o.BytesRead = "", "error", "TIMEOUT", 0
		}, liveAirUnknown},
		"live without bytes": {func(o *StreamObservation) { *o = onAir(*o); o.BytesRead = 0 }, liveAirUnknown},
		"cancelled live":     {func(o *StreamObservation) { *o = onAir(*o); o.Outcome = "cancelled" }, liveAirUnknown},
		"not a live observation": {func(o *StreamObservation) {
			o.ContentType = "MOVIE"
		}, liveAirUnknown},
		"request without stream id": {func(o *StreamObservation) {
			o.RequestURL = "http://provider.example/live/user/private-pass/"
		}, liveAirUnknown},
	} {
		t.Run(name, func(t *testing.T) {
			o := base
			test.mutate(&o)
			if !o.validate(now) {
				t.Fatalf("fixture is not a valid observation: %+v", o)
			}
			if got := classifyLiveAir(o); got != test.want {
				t.Fatalf("classifyLiveAir = %d, want %d", got, test.want)
			}
		})
	}
}

func TestStreamObservationAcceptsOffAirOnlyAsError(t *testing.T) {
	now := time.Now().UTC()
	o := explicitOffAir(liveObservation(1, now))
	if !o.validate(now) {
		t.Fatal("OFF_AIR error rejected")
	}
	o.Outcome = "completed"
	if o.validate(now) {
		t.Fatal("OFF_AIR accepted without an error outcome")
	}
}

func liveOffAirMark(t *testing.T, store *Store, mediaID string) (int64, bool) {
	t.Helper()
	var at int64
	err := store.db.QueryRow(`SELECT off_air_at FROM live_off_air WHERE media_id=?`, mediaID).Scan(&at)
	if err != nil {
		var count int
		if countErr := store.db.QueryRow(`SELECT COUNT(*) FROM live_off_air WHERE media_id=?`, mediaID).Scan(&count); countErr != nil || count != 0 {
			t.Fatalf("read mark: %v (count=%d, %v)", err, count, countErr)
		}
		return 0, false
	}
	return at, true
}

func TestLiveOffAirMarksRefreshesAndClearsOnlyWhenNewer(t *testing.T) {
	store := newLiveOffAirFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "observer-a")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	sequence := 0
	record := func(o StreamObservation) {
		t.Helper()
		if _, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{o}}, now); err != nil {
			t.Fatal(err)
		}
	}
	next := func(at time.Time) StreamObservation {
		sequence++
		return liveObservation(sequence, at)
	}
	expect := func(step string, want time.Time, marked bool) {
		t.Helper()
		at, found := liveOffAirMark(t, store, liveOffAirChannel)
		if found != marked || (marked && at != want.UnixMilli()) {
			t.Fatalf("%s: mark=%d found=%v, want %d marked=%v", step, at, found, want.UnixMilli(), marked)
		}
	}

	first := next(now.Add(-10 * time.Minute))
	record(first)
	expect("mark", now.Add(-10*time.Minute), true)

	record(next(now.Add(-20 * time.Minute)))
	expect("older placeholder", now.Add(-10*time.Minute), true)

	record(explicitOffAir(next(now.Add(-5 * time.Minute))))
	expect("refresh", now.Add(-5*time.Minute), true)

	record(onAir(next(now.Add(-8 * time.Minute))))
	expect("older live read does not clear", now.Add(-5*time.Minute), true)

	// A batch whose live read is older than its own placeholder keeps the mark.
	if _, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{
		onAir(next(now.Add(-4 * time.Minute))), next(now.Add(-3 * time.Minute)),
	}}, now); err != nil {
		t.Fatal(err)
	}
	expect("same batch, placeholder newer", now.Add(-3*time.Minute), true)

	record(onAir(next(now.Add(-time.Minute))))
	expect("newer live read clears", time.Time{}, false)

	// A replayed event was applied when first accepted and is not re-applied.
	record(first)
	expect("replay", time.Time{}, false)

	// A client clock running ahead cannot start a mark in the future.
	record(next(now.Add(5 * time.Minute)))
	expect("future placeholder", now, true)
}

func TestLiveOffAirIgnoresOtherStreamsAndNeverFailsIngest(t *testing.T) {
	store := newLiveOffAirFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "observer-a")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	// A managed account's provider reuses the root media ID for its own stream.
	otherProvider := liveObservation(1, now)
	otherProvider.StreamURL = "http://other-provider.example/live/u/p/1697287.ts"
	otherProvider.RequestURL = otherProvider.StreamURL
	// The same ID on another stream of this provider.
	otherStream := liveObservation(2, now)
	otherStream.StreamURL = "http://provider.example/live/user/private-pass/555.ts"
	otherStream.RequestURL = otherStream.StreamURL
	movie := liveObservation(3, now)
	movie.MediaID = liveOffAirMovieID
	movie.StreamURL = "http://provider.example/movie/user/private-pass/m1.mkv"
	movie.RequestURL = movie.StreamURL
	unknown := liveObservation(4, now)
	unknown.MediaID = "1:live:missing"
	if _, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{
		otherProvider, otherStream, movie, unknown,
	}}, now); err != nil {
		t.Fatal(err)
	}
	var marks int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM live_off_air`).Scan(&marks); err != nil || marks != 0 {
		t.Fatalf("marks=%d err=%v, want none", marks, err)
	}

	// Another account of the same provider (other credentials, default port)
	// observes the same provider stream.
	sameStream := liveObservation(5, now)
	sameStream.StreamURL = "http://PROVIDER.example:80/live/other-user/other-pass/1697287.ts"
	sameStream.RequestURL = sameStream.StreamURL
	if _, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{sameStream}}, now); err != nil {
		t.Fatal(err)
	}
	if _, found := liveOffAirMark(t, store, liveOffAirChannel); !found {
		t.Fatal("same provider stream was not marked")
	}

	if _, err := store.db.Exec(`DROP TABLE live_off_air`); err != nil {
		t.Fatal(err)
	}
	ids, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{liveObservation(6, now)}}, now)
	if err != nil || len(ids) != 1 {
		t.Fatalf("ingest failed with the mark unavailable: ids=%v err=%v", ids, err)
	}
	var count int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM stream_observations`).Scan(&count); err != nil || count != 6 {
		t.Fatalf("observations=%d err=%v, want 6", count, err)
	}
}

func TestLiveOffAirExposedOnlyWhileFresh(t *testing.T) {
	store := newLiveOffAirFixture(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Millisecond)
	if liveOffAirFreshness != 30*time.Minute {
		t.Fatalf("freshness=%v, want 30m", liveOffAirFreshness)
	}
	fresh := now.Add(-29 * time.Minute)
	for id, at := range map[string]time.Time{
		liveOffAirChannel: fresh,
		liveOffAirStaleID: now.Add(-31 * time.Minute),
		liveOffAirMovieID: now,
	} {
		if _, err := store.db.Exec(`INSERT INTO live_off_air(media_id, off_air_at, updated_at) VALUES(?, ?, ?)`,
			id, at.UnixMilli(), now.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	check := func(path string, items []Media) {
		t.Helper()
		if len(items) == 0 {
			t.Fatalf("%s: no media", path)
		}
		for _, item := range items {
			marked := item.Health.OffAirAt != nil
			if want := item.ID == liveOffAirChannel; marked != want {
				t.Fatalf("%s: %s off_air_at=%v, want marked=%v", path, item.ID, item.Health.OffAirAt, want)
			}
			if marked && !item.Health.OffAirAt.Equal(fresh) {
				t.Fatalf("%s: off_air_at=%v, want %v", path, item.Health.OffAirAt, fresh)
			}
		}
	}

	all, _, _, err := store.ListMedia(ctx, ListMediaOptions{Limit: 10, IncludeLocked: true})
	if err != nil {
		t.Fatal(err)
	}
	check("list", all)
	if len(all) != 3 {
		t.Fatalf("list=%v", mediaIDs(all))
	}
	for name, options := range map[string]ListMediaOptions{
		"snapshot": {Type: ContentLive, Limit: 10, IncludeLocked: true},
		"sample":   {Type: ContentLive, PerCategory: 5, IncludeLocked: true},
		"category": {Type: ContentLive, CategoryID: "events", Limit: 10, IncludeLocked: true},
	} {
		snapshot, err := store.ReadCatalogSnapshot(ctx, CatalogSnapshotOptions{
			CategoryType: ContentLive, CategoryIncludeLocked: true, Media: options,
		})
		if err != nil {
			t.Fatal(err)
		}
		check(name, snapshot.Media)
	}
	detail, err := store.MediaByID(ctx, liveOffAirChannel)
	if err != nil || detail == nil {
		t.Fatalf("detail=%v err=%v", detail, err)
	}
	check("detail", []Media{*detail})
	favorite, err := currentMediaByID(ctx, store.db, liveOffAirStaleID)
	if err != nil || favorite == nil {
		t.Fatalf("current=%v err=%v", favorite, err)
	}
	check("current", []Media{*favorite})
	hydrated, err := loadCurrentSnapshotMedia(ctx, store.db, []string{liveOffAirChannel, liveOffAirStaleID, liveOffAirMovieID})
	if err != nil {
		t.Fatal(err)
	}
	rows := make([]Media, 0, len(hydrated))
	for _, item := range hydrated {
		rows = append(rows, item)
	}
	check("recommendation hydration", rows)

	// The wire field is health.off_air_at, an RFC 3339 timestamp like checked_at.
	service := NewService(Config{ReadToken: "read-token"}, store)
	for _, path := range []string{"/v1/media?type=LIVE", "/v1/catalog?type=LIVE", "/v1/media/" + liveOffAirChannel} {
		request := httptest.NewRequest(http.MethodGet, path, nil)
		request.Header.Set("Authorization", "Bearer read-token")
		response := httptest.NewRecorder()
		service.Routes().ServeHTTP(response, request)
		if response.Code != http.StatusOK {
			t.Fatalf("%s: %d %s", path, response.Code, response.Body.String())
		}
		var body struct {
			Items []map[string]any `json:"items"`
			Media struct {
				Items []map[string]any `json:"items"`
			} `json:"media"`
			ID     string         `json:"id"`
			Health map[string]any `json:"health"`
		}
		if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
			t.Fatal(err)
		}
		items := append(body.Items, body.Media.Items...)
		if body.ID != "" {
			items = append(items, map[string]any{"id": body.ID, "health": body.Health})
		}
		found := false
		for _, item := range items {
			health, _ := item["health"].(map[string]any)
			raw, marked := health["off_air_at"]
			if item["id"] != liveOffAirChannel {
				if marked {
					t.Fatalf("%s: %v carries off_air_at", path, item["id"])
				}
				continue
			}
			found = true
			text, _ := raw.(string)
			parsed, err := time.Parse(time.RFC3339, text)
			if err != nil || !parsed.Equal(fresh) {
				t.Fatalf("%s: off_air_at=%v (%v), want %s", path, raw, err, fresh.Format(time.RFC3339Nano))
			}
		}
		if !found {
			t.Fatalf("%s: off-air channel missing from %s", path, response.Body.String())
		}
	}
}
