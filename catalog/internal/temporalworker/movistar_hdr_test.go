package temporalworker

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// On 9 December Movistar published exactly these three unlinked cards and three
// JSON-LD list items for its event channel. No card described a programme.
func movistarBlankHDRPage(date string) string {
	page := fmt.Sprintf(`<script type="application/ld+json">{"@type":"ItemList","name":"Programación de M+ LALIGA HDR","url":"https://www.movistarplus.es/programacion-tv/mliguh/%s","itemListElement":[{},{},{}]}</script>`, date)
	for _, clock := range []string{"00:00", "12:00", "00:00"} {
		page += fmt.Sprintf(`<div id="ele-" class="container_box"><div class="box"><ul><li class="program"><ul><li class="title">M+ LALIGA HDR</li></ul></li><li class="time">%s</li></ul></div></div>`, clock)
	}
	return page
}

func TestMovistarHDRVerifiedEmptyWindow(t *testing.T) {
	now := time.Date(2026, 12, 9, 9, 0, 0, 0, time.UTC)
	for _, tc := range []struct {
		name    string
		change  func(string) string
		status  int
		invalid bool
	}{
		{name: "published off-air day"},
		{name: "adjacent day failed", status: http.StatusBadGateway, invalid: true},
		{name: "wrong date", change: func(s string) string { return strings.ReplaceAll(s, "2026-12-09", "2026-12-08") }, invalid: true},
		{name: "linked programme", change: func(s string) string { return strings.Replace(s, `id="ele-"`, `id="ele-4093482"`, 1) }, invalid: true},
		{name: "more declared programmes", change: func(s string) string { return strings.Replace(s, "[{},{},{}]", "[{},{},{},{}]", 1) }, invalid: true},
		{name: "missing cards", change: func(s string) string { return strings.Replace(s, `class="title"`, `class="changed"`, 1) }, invalid: true},
		{name: "wrong edition", change: func(s string) string { return strings.ReplaceAll(s, "M+ LALIGA HDR", "M+ LALIGA") }, invalid: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				date := strings.TrimPrefix(r.URL.Path, "/")
				if date == "2026-12-10" && tc.status != 0 {
					w.WriteHeader(tc.status)
					return
				}
				page := movistarBlankHDRPage(date)
				if date == "2026-12-09" && tc.change != nil {
					page = tc.change(page)
				}
				fmt.Fprint(w, page)
			}))
			defer server.Close()
			source := SportsGuideSourceConfig{Kind: "movistar", Channel: movistarHDRChannel, Days: 3, URL: server.URL + "/{date}"}
			rows, err := fetchSportsGuide(t.Context(), server.Client(), source, now)
			if (err != nil) != tc.invalid || len(rows) != 0 {
				t.Fatalf("returned %d programmes and error %v", len(rows), err)
			}
		})
	}
}

func TestMovistarHDRClearsOnlyConfirmedEmptyDates(t *testing.T) {
	activities := sportsGuideTestDB(t)
	location, err := time.LoadLocation("Europe/Madrid")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 9, 4, 30, 0, 0, location)
	activities.Now = func() time.Time { return now }
	var fail atomic.Bool
	fail.Store(true)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if fail.Load() && strings.HasSuffix(r.URL.Path, "2026-12-10") {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		fmt.Fprint(w, movistarBlankHDRPage(strings.TrimPrefix(r.URL.Path, "/")))
	}))
	defer server.Close()
	source := SportsGuideSourceConfig{Name: "movistar-laliga-hdr", Kind: "movistar", Channel: movistarHDRChannel, Days: 3, URL: server.URL + "/{date}", Regions: []string{"ES"}, location: location}
	activities.SportsGuideSources = map[string]SportsGuideSourceConfig{source.Name: source}
	activities.HTTPClient = server.Client()
	seed := []SportsGuideProgramme{}
	for _, day := range []int{7, 8, 9, 11, 12} {
		start := time.Date(2026, 12, day, 12, 0, 0, 0, location)
		seed = append(seed, SportsGuideProgramme{ChannelName: source.Channel, Title: "Previous listing", StartAt: start, EndAt: start.Add(time.Hour)})
	}
	if err := replaceSportsGuide(t.Context(), activities.DB, source, seed, now); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		fail  bool
		count int
	}{{true, 5}, {false, 2}, {false, 2}} {
		fail.Store(tc.fail)
		err := activities.SyncSportsGuide(t.Context(), SportsGuideInput{Source: source.Name})
		if (err != nil) != tc.fail {
			t.Fatalf("failed day %v, got %v", tc.fail, err)
		}
		var count int
		if err := activities.DB.QueryRow("SELECT COUNT(*) FROM sports_guide_programmes WHERE source=$1", source.Name).Scan(&count); err != nil || count != tc.count {
			t.Fatalf("persisted %d rows, want %d: %v", count, tc.count, err)
		}
	}
}
