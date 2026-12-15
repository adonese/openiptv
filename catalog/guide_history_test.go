package main

import (
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"
)

// guideTitles lists one channel key's programmes in a guide generation and
// fails when two of them overlap.
func guideTitles(t *testing.T, store *Store, generation int64, key string) string {
	t.Helper()
	programmes, err := store.GuidePrograms(t.Context(), defaultProviderID, generation, key)
	if err != nil {
		t.Fatal(err)
	}
	titles := make([]string, 0, len(programmes))
	for index, programme := range programmes {
		if index > 0 && programme.StartAt.Before(programmes[index-1].EndAt) {
			t.Fatalf("%s overlaps %s on %s", programme.Title, programmes[index-1].Title, key)
		}
		titles = append(titles, programme.Title)
	}
	return strings.Join(titles, ",")
}

func TestGuideImportKeepsArchivedProgrammesTheFeedNoLongerLists(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	now := time.Now().UTC().Truncate(time.Minute)
	at := func(hours float64) time.Time { return now.Add(time.Duration(hours * float64(time.Hour))) }
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("sport1.uk", "Before The Archive", at(-74), at(-73)),
		xmltvProgramme("sport1.uk", "Two Days Ago", at(-48), at(-47)),
		xmltvProgramme("sport1.uk", "Runs Into The Feed", at(-26), at(-24.5)),
		xmltvProgramme("sport1.uk", "Superseded", at(-25), at(-24)),
		xmltvProgramme("sport1.uk", "Dropped By The Feed", at(-20), at(-19)),
		xmltvProgramme("news.uk", "Old News", at(-48), at(-47)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	// The next feed reaches only about a day back.
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("sport1.uk", "Morning Show", at(-25), at(-23)),
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", at(-0.5), at(1.5)),
		xmltvProgramme("news.uk", "News Now", at(-1), at(1)),
	))
	second, err := fixture.service.RefreshGuide(t.Context(), "test")
	if err != nil || second.Generation != 2 || second.Programmes != 3 {
		t.Fatalf("second import = %#v, %v", second, err)
	}
	// The catch-up channel keeps what its archive holds from before the feed.
	// Inside the feed's range the feed alone counts, so nothing is filled in
	// there or overlaps its first programme.
	if got := guideTitles(t, fixture.service.store, 2, "sport1.uk"); got != "Two Days Ago,Morning Show,Slavia - Arsenal" {
		t.Fatalf("catch-up key = %s", got)
	}
	if got := guideTitles(t, fixture.service.store, 2, "news.uk"); got != "News Now" {
		t.Fatalf("key without catch-up = %s", got)
	}
	var rows int
	if err := fixture.service.store.db.QueryRow(`SELECT COUNT(*) FROM epg_guide_programmes`).Scan(&rows); err != nil || rows != 4 {
		t.Fatalf("rows after the second import = %d, %v", rows, err)
	}
	// History carries on from import to import.
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", at(-0.5), at(1.5)),
		xmltvProgramme("news.uk", "News Now", at(-1), at(1)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	if got := guideTitles(t, fixture.service.store, 3, "sport1.uk"); got != "Two Days Ago,Morning Show,Slavia - Arsenal" {
		t.Fatalf("catch-up key after a third import = %s", got)
	}
}

func TestGuideHistoryFollowsTheDeepestArchiveUpToAWeek(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	// A second, 10-day offer of the 3-day channel.
	if _, err := fixture.service.store.db.Exec(`UPDATE media SET epg_channel_id='sport1.uk', has_catchup=1, catchup_days=10 WHERE id=?`,
		fixture.plain.ID); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Minute)
	at := func(hours float64) time.Time { return now.Add(time.Duration(hours * float64(time.Hour))) }
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("sport1.uk", "Over A Week Ago", at(-169), at(-168)),
		xmltvProgramme("sport1.uk", "Five Days Ago", at(-120), at(-119)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", at(-0.5), at(1.5)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	if got := guideTitles(t, fixture.service.store, 2, "sport1.uk"); got != "Five Days Ago,Slavia - Arsenal" {
		t.Fatalf("shared key = %s", got)
	}
	// Each offer marks only what its own archive holds.
	for _, test := range []struct {
		media   Media
		archive bool
	}{{fixture.plain, true}, {fixture.catchup, false}} {
		_, programs := readEPGPrograms(t, fixture.service, test.media.ID, "?source=simple&limit=500")
		if len(programs) != 2 || programs[0].Title != "Five Days Ago" || programs[0].HasArchive != test.archive {
			t.Fatalf("%s programs = %#v", test.media.Name, programs)
		}
	}
}

func TestProgramsServeArchivedGuideHistory(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	now := time.Now().UTC().Truncate(time.Minute)
	at := func(hours float64) time.Time { return now.Add(time.Duration(hours * float64(time.Hour))) }
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("sport1.uk", "Two Days Ago", at(-48), at(-47)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("sport1.uk", "Morning Show", at(-25), at(-23)),
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", at(-0.5), at(1.5)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	// The listing reaches back less far than the guide's history.
	listed := func(title string, start, end time.Time) map[string]any {
		return map[string]any{
			"title": title, "start_timestamp": strconv.FormatInt(start.Unix(), 10),
			"stop_timestamp": strconv.FormatInt(end.Unix(), 10), "has_archive": 1,
		}
	}
	fixture.upstream.mu.Lock()
	fixture.upstream.listings = []map[string]any{
		listed("Listed Morning Show", at(-25), at(-23)), listed("Listed Slavia - Arsenal", at(-0.5), at(1.5)),
	}
	fixture.upstream.mu.Unlock()

	recorder, programs := readEPGPrograms(t, fixture.service, fixture.catchup.ID, "?source=simple&limit=500")
	if recorder.Header().Get(epgCacheHeader) != "guide" ||
		strings.Join(epgTitles(programs), ",") != "Two Days Ago,Morning Show,Slavia - Arsenal" {
		t.Fatalf("catch-up guide = %q %v", recorder.Header().Get(epgCacheHeader), epgTitles(programs))
	}
	if !programs[0].HasArchive || programs[0].NowPlaying || !programs[0].StartAt.Equal(at(-48)) {
		t.Fatalf("archived history = %#v", programs[0])
	}
	// A short limit still keeps what is on now and next before history.
	_, short := readEPGPrograms(t, fixture.service, fixture.catchup.ID, "?source=simple&limit=1")
	if strings.Join(epgTitles(short), ",") != "Slavia - Arsenal" {
		t.Fatalf("limited programs = %v", epgTitles(short))
	}
	// Once the listing is cached, the guide's older history leads it.
	deadline := time.Now().Add(5 * time.Second)
	for fixture.service.epgPrograms.get(simpleEPGKey(fixture.catchup), time.Now()) == nil {
		if time.Now().After(deadline) {
			t.Fatal("catch-up listing was not fetched")
		}
		time.Sleep(10 * time.Millisecond)
	}
	recorder, programs = readEPGPrograms(t, fixture.service, fixture.catchup.ID, "?source=simple&limit=500")
	if recorder.Header().Get(epgCacheHeader) != "hit" ||
		strings.Join(epgTitles(programs), ",") != "Two Days Ago,Listed Morning Show,Listed Slavia - Arsenal" || !programs[0].HasArchive {
		t.Fatalf("catch-up listing = %q %v", recorder.Header().Get(epgCacheHeader), epgTitles(programs))
	}
}
