package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Production, 2026-11-05: 446 unrelated live channels (276 with catch-up)
// carried the guide id "TS", whose guide is hourly "TimeShift NN" blocks.
// Clients merge channels by guide id, so they collapsed into one.
func TestCatalogPublishClearsGuideIDsSharedByImplausiblyManyChannels(t *testing.T) {
	upstream := newProviderTestUpstream(t)
	store, err := openSQLiteTestStore(t.TempDir()+"/catalog.db", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	cfg := Config{
		ProviderName: "shared-guide", UpstreamBaseURL: upstream.server.URL, ReadToken: "read-token",
		UpstreamUsername: "provider-user", UpstreamPassword: "provider-secret",
	}
	provider, err := store.EnsureProvider(t.Context(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	var items []Media
	add := func(prefix string, count int, guideID string) {
		for index := range count {
			remoteID := prefix + strconv.Itoa(index)
			items = append(items, Media{
				ID: stableMediaID(provider.ID, ContentLive, remoteID), RemoteID: remoteID, Type: ContentLive,
				CategoryRemoteID: "live", Name: "Channel " + remoteID, EPGChannelID: guideID,
				StreamURL:  "http://media.invalid/live/" + remoteID + ".ts",
				HasCatchup: index%2 == 0, CatchupDays: 3 * ((index + 1) % 2),
			})
		}
	}
	add("ts", maximumLiveChannelsPerGuideID+1, "TS")
	add("busy", maximumLiveChannelsPerGuideID, "busy.uk")
	add("sport", 3, "sport1.uk")
	if _, err := store.ReplaceCatalog(t.Context(), provider, 1, []Category{
		{RemoteID: "live", Name: "Live", Type: ContentLive},
	}, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	var catchup Media
	for _, item := range items {
		stored, err := store.MediaByID(t.Context(), item.ID)
		if err != nil || stored == nil {
			t.Fatalf("load %s = %#v, %v", item.ID, stored, err)
		}
		want := item.EPGChannelID
		if want == "TS" {
			want = ""
		}
		if stored.EPGChannelID != want || stored.HasCatchup != item.HasCatchup || stored.CatchupDays != item.CatchupDays {
			t.Fatalf("%s guide id=%q catch-up=%v/%d, want %q %v/%d", item.RemoteID, stored.EPGChannelID,
				stored.HasCatchup, stored.CatchupDays, want, item.HasCatchup, item.CatchupDays)
		}
		if item.EPGChannelID == "TS" && item.HasCatchup && catchup.ID == "" {
			catchup = *stored
		}
	}

	// Catch-up is addressed by stream id and still works without a guide id.
	service := NewService(cfg, store)
	t.Cleanup(service.Close)
	now := time.Now().UTC().Truncate(time.Minute)
	query := url.Values{"start": {now.Add(-2 * time.Hour).Format(time.RFC3339)}, "end": {now.Add(-time.Hour).Format(time.RFC3339)}}
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+catchup.ID+"/catchup?"+query.Encode(), ""))
	var playback CatchupPlayback
	if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &playback) != nil ||
		!strings.HasSuffix(playback.StreamURL, "/"+catchup.RemoteID+".ts") {
		t.Fatalf("catch-up without a guide id = %d %s", recorder.Code, recorder.Body.String())
	}
}

func TestPlaceholderProgrammesNeverNameWhatIsOn(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	now := time.Now().UTC()
	hour := now.Truncate(time.Hour)
	block := func(offset int) (string, time.Time, time.Time) {
		start := hour.Add(time.Duration(offset) * time.Hour)
		return "TimeShift " + start.Format("15"), start, start.Add(time.Hour)
	}
	var programmes []string
	var listings []map[string]any
	for offset := -3; offset <= 2; offset++ {
		title, start, end := block(offset)
		programmes = append(programmes,
			xmltvProgramme("news.uk", title, start, end), xmltvProgramme("sport1.uk", title, start, end))
		listings = append(listings, map[string]any{
			"title": title, "start_timestamp": strconv.FormatInt(start.Unix(), 10),
			"stop_timestamp": strconv.FormatInt(end.Unix(), 10), "has_archive": 1,
		})
	}
	upcoming := hour.Add(3 * time.Hour)
	programmes = append(programmes, xmltvProgramme("sport1.uk", "Slavia - Arsenal", upcoming, upcoming.Add(2*time.Hour)))
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(programmes...))
	fixture.upstream.mu.Lock()
	fixture.upstream.listings = listings
	fixture.upstream.mu.Unlock()
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	pastHours := func() []string {
		var titles []string
		for offset := -3; offset <= -1; offset++ {
			title, _, _ := block(offset)
			titles = append(titles, title)
		}
		return titles
	}

	// Without an archive the blocks offer nothing at all.
	_, programs := readEPGPrograms(t, fixture.service, fixture.plain.ID, "?source=simple&limit=500")
	if len(programs) != 0 {
		t.Fatalf("plain channel programs = %v", epgTitles(programs))
	}
	// A catch-up channel keeps its ended hours to replay, from the guide at
	// once and from its own listing afterwards, but never the current block.
	want := strings.Join(append(pastHours(), "Slavia - Arsenal"), ",")
	recorder, programs := readEPGPrograms(t, fixture.service, fixture.catchup.ID, "?source=simple&limit=500")
	if recorder.Header().Get(epgCacheHeader) != "guide" || strings.Join(epgTitles(programs), ",") != want {
		t.Fatalf("catch-up guide = %q %v, want %s", recorder.Header().Get(epgCacheHeader), epgTitles(programs), want)
	}
	for _, program := range programs[:3] {
		if !program.HasArchive || program.NowPlaying {
			t.Fatalf("replay hour flags = %#v", program)
		}
	}
	deadline := time.Now().Add(5 * time.Second)
	for fixture.service.epgPrograms.get(simpleEPGKey(fixture.catchup), time.Now()) == nil {
		if time.Now().After(deadline) {
			t.Fatal("catch-up listing was not fetched")
		}
		time.Sleep(10 * time.Millisecond)
	}
	recorder, programs = readEPGPrograms(t, fixture.service, fixture.catchup.ID, "?source=simple&limit=500")
	if recorder.Header().Get(epgCacheHeader) != guideCacheHeaderValue || strings.Join(epgTitles(programs), ",") != want {
		t.Fatalf("catch-up listing = %q %v", recorder.Header().Get(epgCacheHeader), epgTitles(programs))
	}
}

func TestServedProgramRecognizesOnlyPlaceholderBlocks(t *testing.T) {
	now := time.Date(2026, 11, 5, 14, 30, 0, 0, time.UTC)
	catchup := Media{Type: ContentLive, HasCatchup: true, CatchupDays: 2}
	at := func(hours float64) *time.Time {
		value := now.Add(time.Duration(hours * float64(time.Hour)))
		return &value
	}
	for _, test := range []struct {
		title      string
		media      Media
		start, end *time.Time
		want       bool
	}{
		{"TimeShift 14", catchup, at(-0.5), at(0.5), false},
		{"timeshift 13", catchup, at(-1.5), at(-0.5), true},
		{"Time Shift 07", Media{Type: ContentLive}, at(-7.5), at(-6.5), false},
		{"TIMESHIFT13", catchup, at(-49), at(-48), false},
		{"TimeShift 15", catchup, nil, nil, false},
		{"TimeShift: The Movie", Media{Type: ContentLive}, at(-0.5), at(0.5), true},
		{"Timeshift 14 - Special", Media{Type: ContentLive}, at(-0.5), at(0.5), true},
		{"Evening News", Media{Type: ContentLive}, nil, nil, true},
	} {
		if got := servedProgram(test.media, test.title, test.start, test.end, now); got != test.want {
			t.Errorf("servedProgram(%q, catch-up=%v) = %v, want %v", test.title, test.media.HasCatchup, got, test.want)
		}
	}
}
