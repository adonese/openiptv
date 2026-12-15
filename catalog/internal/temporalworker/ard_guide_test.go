package temporalworker

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

const ardGuideDay08Excerpt = `{
  "links": {
    "self": {
      "type": "application/vnd.ard.page+json",
      "title": "EPG Grid",
      "href": "https://programm-api.ard.de/program/api/program?day=2026-12-08"
    }
  },
  "channels": [
    {
      "id": "ndr",
      "publicationService": {"name": "NDR"},
      "localChannelList": [
        {"id": "ndrnds", "name": "NDR Niedersachsen", "localDefault": true},
        {"id": "ndrhh", "name": "NDR Hamburg"}
      ],
      "timeSlots": [[
        {
          "type": "epg",
          "title": "Hamburg Journal",
          "broadcastedOn": "2026-12-08T19:30:00+01:00",
          "broadcastEnd": "2026-12-08T20:00:00+01:00",
          "channel": {"id": "ndrhh", "name": "NDR Hamburg"}
        }
      ]]
    },
    {
      "id": "radiobremen",
      "publicationService": {"name": "Radio Bremen"},
      "timeSlots": [
        [
          {
            "type": "epg",
            "title": "DAS! Rote Sofa",
            "broadcastedOn": "2026-12-08T05:15:00+01:00",
            "broadcastEnd": "2026-12-08T06:00:00+01:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          },
          {
            "type": "promo",
            "title": "Mediathek Highlight",
            "broadcastedOn": "2026-12-08T06:00:00+01:00",
            "broadcastEnd": "2026-12-08T06:15:00+01:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          },
          {
            "type": "epg",
            "title": "Foreign Opt-Out",
            "broadcastedOn": "2026-12-08T18:00:00+01:00",
            "broadcastEnd": "2026-12-08T18:15:00+01:00",
            "channel": {"id": "ndrhh", "name": "NDR Hamburg"}
          },
          {
            "type": "epg",
            "title": "Missing Offset",
            "broadcastedOn": "2026-12-08T12:00:00",
            "broadcastEnd": "2026-12-08T12:30:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          },
          {
            "type": "epg",
            "title": "Invalid Window",
            "broadcastedOn": "2026-12-08T13:00:00+01:00",
            "broadcastEnd": "2026-12-08T12:30:00+01:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          },
          {
            "type": "epg",
            "title": "Too Long Window",
            "broadcastedOn": "2026-12-08T13:00:00+01:00",
            "broadcastEnd": "2026-12-09T14:00:00+01:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          }
        ],
        [
          {
            "type": "epg",
            "title": "Seelöwe & Co. - tierisch beliebt",
            "broadcastedOn": "2026-12-08T17:10:00+01:00",
            "broadcastEnd": "2026-12-08T18:00:00+01:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          },
          {
            "type": "epg",
            "title": "buten un binnen | regionalmagazin",
            "broadcastedOn": "2026-12-08T19:30:00+01:00",
            "broadcastEnd": "2026-12-08T19:58:00+01:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          }
        ],
        [
          {
            "type": "epg",
            "title": "Helge Schneider - The Klimperclown",
            "broadcastedOn": "2026-12-09T00:00:00+01:00",
            "broadcastEnd": "2026-12-09T01:20:00+01:00",
            "channel": {"id": "radiobremen", "name": "Radio Bremen"}
          }
        ]
      ]
    },
    {
      "id": "arte",
      "publicationService": {"name": "ARTE"},
      "timeSlots": [
        [
          {
            "type": "epg",
            "title": "Live PL: Spurs v Arsenal",
            "broadcastedOn": "2026-12-08T08:30:00+01:00",
            "broadcastEnd": "2026-12-08T09:55:00+01:00",
            "channel": {"id": "arte", "name": "ARTE"}
          }
        ],
        [
          {
            "type": "epg",
            "title": "Solidarität",
            "broadcastedOn": "2026-12-08T23:40:00+01:00",
            "broadcastEnd": "2026-12-09T01:10:00+01:00",
            "channel": {"id": "arte", "name": "ARTE"}
          }
        ]
      ]
    },
    {
      "id": "3sat",
      "publicationService": {"name": "3sat"},
      "timeSlots": [
        [
          {
            "type": "epg",
            "title": "St. Moritz - ein Wintermärchen (1/3)",
            "broadcastedOn": "2026-12-08T13:40:00+01:00",
            "broadcastEnd": "2026-12-08T14:25:00+01:00",
            "channel": {"id": "3sat", "name": "3sat"}
          }
        ],
        [
          {
            "type": "epg",
            "title": "St. Moritz - ein Wintermärchen (1/3)",
            "broadcastedOn": "2026-12-08T13:40:00+01:00",
            "broadcastEnd": "2026-12-08T14:25:00+01:00",
            "channel": {"id": "3sat", "name": "3sat"}
          }
        ]
      ]
    }
  ]
}`

const ardGuideDay07Excerpt = `{
  "links": {"self": {"href": "https://programm-api.ard.de/program/api/program?day=2026-12-07"}},
  "channels": [
    {
      "id": "radiobremen",
      "publicationService": {"name": "Radio Bremen"},
      "timeSlots": [[
        {
          "type": "epg",
          "title": "NDR Kultur - Das Journal extra",
          "broadcastedOn": "2026-12-08T00:35:00+01:00",
          "broadcastEnd": "2026-12-08T02:00:00+01:00",
          "channel": {"id": "radiobremen"}
        },
        {
          "type": "epg",
          "title": "DAS! Rote Sofa (alt)",
          "broadcastedOn": "2026-12-08T05:15:00+01:00",
          "broadcastEnd": "2026-12-08T06:00:00+01:00",
          "channel": {"id": "radiobremen"}
        }
      ]]
    },
    {
      "id": "arte",
      "publicationService": {"name": "ARTE"},
      "timeSlots": [[
        {
          "type": "epg",
          "title": "28 Minuten",
          "broadcastedOn": "2026-12-08T03:40:00+01:00",
          "broadcastEnd": "2026-12-08T05:00:00+01:00",
          "channel": {"id": "arte"}
        }
      ]]
    },
    {
      "id": "3sat",
      "publicationService": {"name": "3sat"},
      "timeSlots": [[
        {
          "type": "epg",
          "title": "Amerikas Flüsse (3/5)",
          "broadcastedOn": "2026-12-08T05:05:00+01:00",
          "broadcastEnd": "2026-12-08T05:50:00+01:00",
          "channel": {"id": "3sat"}
        }
      ]]
    }
  ]
}`

func berlin(t *testing.T) *time.Location {
	t.Helper()
	loc, err := time.LoadLocation("Europe/Berlin")
	if err != nil {
		t.Fatal(err)
	}
	return loc
}

func TestParseARDGuideCrossesMidnightDeduplicatesSlotsAndPreservesTitles(t *testing.T) {
	services := map[string]string{
		"radiobremen": "Radio Bremen",
		"arte":        "ARTE",
		"3sat":        "3sat",
	}
	rows, err := parseARDGuide([]byte(ardGuideDay08Excerpt), "2026-12-08", services)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 7 {
		t.Fatalf("rows = %d: %+v", len(rows), rows)
	}
	byKey := make(map[string]SportsGuideProgramme, len(rows))
	for _, row := range rows {
		if row.Live || row.Competition != "" {
			t.Fatalf("unexpected sports metadata on ARD row: %+v", row)
		}
		if row.StartAt.Location() != time.UTC || row.EndAt.Location() != time.UTC {
			t.Fatalf("row times not normalized to UTC: %+v", row)
		}
		byKey[row.ChannelName+"|"+row.Title] = row
	}
	crossMidnight, ok := byKey["ARTE|Solidarität"]
	if !ok ||
		!crossMidnight.StartAt.Equal(time.Date(2026, 12, 8, 22, 40, 0, 0, time.UTC)) ||
		!crossMidnight.EndAt.Equal(time.Date(2026, 12, 9, 0, 10, 0, 0, time.UTC)) {
		t.Fatalf("cross-midnight ARTE = %+v (ok=%v)", crossMidnight, ok)
	}
	for _, want := range []string{
		"Radio Bremen|DAS! Rote Sofa",
		"Radio Bremen|Seelöwe & Co. - tierisch beliebt",
		"Radio Bremen|buten un binnen | regionalmagazin",
		"Radio Bremen|Helge Schneider - The Klimperclown",
		"ARTE|Live PL: Spurs v Arsenal",
		"3sat|St. Moritz - ein Wintermärchen (1/3)",
	} {
		if _, found := byKey[want]; !found {
			t.Errorf("missing %q in %+v", want, byKey)
		}
	}
	rbAfterMidnight := byKey["Radio Bremen|Helge Schneider - The Klimperclown"]
	if !rbAfterMidnight.StartAt.Equal(time.Date(2026, 12, 8, 23, 0, 0, 0, time.UTC)) ||
		!rbAfterMidnight.EndAt.Equal(time.Date(2026, 12, 9, 0, 20, 0, 0, time.UTC)) {
		t.Fatalf("after-midnight Radio Bremen = %+v", rbAfterMidnight)
	}
}

func TestParseARDGuideHandlesAutumnDSTFold(t *testing.T) {
	const dstPayload = `{
	  "links": {"self": {"href": "https://programm-api.ard.de/program/api/program?day=2026-10-24"}},
	  "channels": [{
	    "id": "alpha",
	    "publicationService": {"name": "ARD alpha"},
	    "timeSlots": [[
	      {"type":"epg","title":"Space Night A","broadcastedOn":"2026-10-25T02:30:00+02:00","broadcastEnd":"2026-10-25T03:00:00+02:00","channel":{"id":"alpha"}},
	      {"type":"epg","title":"Space Night B","broadcastedOn":"2026-10-25T02:30:00+01:00","broadcastEnd":"2026-10-25T03:00:00+01:00","channel":{"id":"alpha"}}
	    ]]
	  }]
	}`
	rows, err := parseARDGuide([]byte(dstPayload), "2026-10-24", map[string]string{"alpha": "ARD-alpha"})
	if err != nil || len(rows) != 2 {
		t.Fatalf("DST rows = %+v, err=%v", rows, err)
	}
	if !rows[0].StartAt.Equal(time.Date(2026, 10, 25, 0, 30, 0, 0, time.UTC)) ||
		!rows[1].StartAt.Equal(time.Date(2026, 10, 25, 1, 30, 0, 0, time.UTC)) {
		t.Fatalf("DST UTC instants wrong: %+v", rows)
	}
}

func TestParseARDGuideRejectsWrongDateMultiEditionAndIncompleteLineup(t *testing.T) {
	validServices := map[string]string{"radiobremen": "Radio Bremen", "arte": "ARTE", "3sat": "3sat"}
	if _, err := parseARDGuide([]byte(ardGuideDay08Excerpt), "2026-12-08", nil); err == nil {
		t.Fatal("accepted empty services")
	}
	if _, err := parseARDGuide([]byte(ardGuideDay08Excerpt), "2026-12-09", validServices); err == nil {
		t.Fatal("accepted wrong schedule date")
	}
	if _, err := parseARDGuide([]byte(strings.Replace(ardGuideDay08Excerpt, "day=2026-12-08", "day=2026-12-08&day=2026-12-09", 1)), "2026-12-08", validServices); err == nil {
		t.Fatal("accepted duplicate day query parameter")
	}
	if _, err := parseARDGuide([]byte(strings.Replace(ardGuideDay08Excerpt, "day=2026-12-08", "foo=bar", 1)), "2026-12-08", validServices); err == nil {
		t.Fatal("accepted missing day query parameter")
	}
	if _, err := parseARDGuide([]byte(ardGuideDay08Excerpt), "2026-12-08", map[string]string{"radiobremen": "Radio Bremen", "phoenix": "phoenix"}); err == nil {
		t.Fatal("accepted incomplete lineup")
	}
	if _, err := parseARDGuide([]byte(ardGuideDay08Excerpt), "2026-12-08", map[string]string{"ndr": "NDR"}); err == nil {
		t.Fatal("accepted multi-edition parent channel")
	}
	const dupBlock = `{"links":{"self":{"href":"https://programm-api.ard.de/program/api/program?day=2026-12-08"}},"channels":[
		{"id":"arte","publicationService":{"name":"ARTE"},"timeSlots":[[{"type":"epg","title":"A","broadcastedOn":"2026-12-08T08:00:00+01:00","broadcastEnd":"2026-12-08T09:00:00+01:00","channel":{"id":"arte"}}]]},
		{"id":"arte","publicationService":{"name":"ARTE"},"timeSlots":[[{"type":"epg","title":"B","broadcastedOn":"2026-12-08T09:00:00+01:00","broadcastEnd":"2026-12-08T10:00:00+01:00","channel":{"id":"arte"}}]]}
	]}`
	if _, err := parseARDGuide([]byte(dupBlock), "2026-12-08", map[string]string{"arte": "ARTE"}); err == nil {
		t.Fatal("accepted duplicate channel block")
	}
	const missingPub = `{"links":{"self":{"href":"https://programm-api.ard.de/program/api/program?day=2026-12-08"}},"channels":[
		{"id":"arte","publicationService":{"name":""},"timeSlots":[[{"type":"epg","title":"A","broadcastedOn":"2026-12-08T08:00:00+01:00","broadcastEnd":"2026-12-08T09:00:00+01:00","channel":{"id":"arte"}}]]}
	]}`
	if _, err := parseARDGuide([]byte(missingPub), "2026-12-08", map[string]string{"arte": "ARTE"}); err == nil {
		t.Fatal("accepted channel missing publicationService metadata")
	}
	if _, err := parseARDGuide([]byte("{bad"), "2026-12-08", validServices); err == nil {
		t.Fatal("accepted invalid JSON")
	}
}

func TestSyncSportsGuideARDStitchesAcrossBroadcastDayAndKeepsSnapshotOnFailure(t *testing.T) {
	var failToday atomic.Bool
	var requested []string
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Accept") != "application/json" {
			http.Error(w, "requires JSON", http.StatusNotAcceptable)
			return
		}
		day := r.URL.Query().Get("day")
		requested = append(requested, day)
		switch {
		case day == "2026-12-07":
			fmt.Fprint(w, ardGuideDay07Excerpt)
		case day == "2026-12-08" && failToday.Load():
			http.Error(w, "upstream down", http.StatusBadGateway)
		case day == "2026-12-08":
			fmt.Fprint(w, ardGuideDay08Excerpt)
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()

	activities := sportsGuideTestDB(t)
	activities.HTTPClient = server.Client()
	// 01:00 CET on 2026-12-08 (midnight UTC) sits inside yesterday's ARD broadcast day.
	activities.Now = func() time.Time { return time.Date(2026, 12, 8, 0, 0, 0, 0, time.UTC) }
	activities.SportsGuideSources = map[string]SportsGuideSourceConfig{
		"ard-de-public": {
			Name:     "ard-de-public",
			Kind:     SportsGuideKindARD,
			Fallback: true,
			URL:      server.URL + "/program?day={date}",
			Days:     3,
			Regions:  []string{"DE"},
			Services: map[string]string{"radiobremen": "Radio Bremen", "arte": "ARTE", "3sat": "3sat"},
			location: berlin(t),
		},
	}
	ctx := context.Background()
	if err := activities.SyncSportsGuide(ctx, SportsGuideInput{Source: "ard-de-public"}); err != nil {
		t.Fatal(err)
	}
	if strings.Join(requested, ",") != "2026-12-07,2026-12-08,2026-12-09,2026-12-10" {
		t.Fatalf("requested days = %v", requested)
	}

	rows, err := activities.DB.Query(`SELECT channel_name, start_at, title, competition, live, fallback, regions FROM sports_guide_programmes WHERE source='ard-de-public' ORDER BY channel_name, start_at`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	titles := make(map[string]string)
	count := 0
	for rows.Next() {
		var ch, title, comp, regions string
		var startMS int64
		var live, fallback bool
		if err := rows.Scan(&ch, &startMS, &title, &comp, &live, &fallback, &regions); err != nil {
			t.Fatal(err)
		}
		if live || comp != "" || !fallback || regions != "DE" {
			t.Fatalf("unexpected metadata: ch=%q title=%q comp=%q live=%v fallback=%v regions=%q", ch, title, comp, live, fallback, regions)
		}
		titles[fmt.Sprintf("%s|%d", ch, startMS/1000)] = title
		count++
	}
	// 3 unique from day 07 + 7 unique from day 08 (05:15 overlap replaced by day 08).
	if count != 10 {
		t.Fatalf("stored count = %d, want 10 (%v)", count, titles)
	}
	overlapKey := fmt.Sprintf("Radio Bremen|%d", time.Date(2026, 12, 8, 4, 15, 0, 0, time.UTC).Unix())
	if got := titles[overlapKey]; got != "DAS! Rote Sofa" {
		t.Fatalf("later page did not win on 05:15 overlap: got %q", got)
	}
	overnightKey := fmt.Sprintf("Radio Bremen|%d", time.Date(2026, 12, 7, 23, 35, 0, 0, time.UTC).Unix())
	if got := titles[overnightKey]; got != "NDR Kultur - Das Journal extra" {
		t.Fatalf("overnight programme from yesterday missing: got %q", got)
	}

	failToday.Store(true)
	if err := activities.SyncSportsGuide(ctx, SportsGuideInput{Source: "ard-de-public"}); err == nil {
		t.Fatal("failed today page must fail activity")
	}
	var kept int
	if err := activities.DB.QueryRow(`SELECT count(*) FROM sports_guide_programmes WHERE source='ard-de-public'`).Scan(&kept); err != nil || kept != 10 {
		t.Fatalf("previous snapshot not kept: kept=%d err=%v", kept, err)
	}
}

func TestARDConfigValidation(t *testing.T) {
	base := Config{
		DatabaseURLFile: "/x", HTTPRequestTimeout: 30 * time.Second,
		Temporal: TemporalConfig{HostPort: "h:1", Namespace: "n", TaskQueue: "q"},
		Sources:  []SourceConfig{{Name: "bbc", Broadcaster: "BBC", URL: "https://www.bbc.com/x"}},
	}
	for name, sources := range map[string][]SportsGuideSourceConfig{
		"non-fallback ard": {
			{Name: "ard-de", Kind: "ard", Fallback: false, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"},
				Services: map[string]string{"arte": "ARTE"}},
		},
		"ard without services": {
			{Name: "ard-de", Kind: "ard", Fallback: true, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"}},
		},
		"uppercase service id": {
			{Name: "ard-de", Kind: "ard", Fallback: true, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"},
				Services: map[string]string{"ARTE": "ARTE"}},
		},
		"hyphen service id": {
			{Name: "ard-de", Kind: "ard", Fallback: true, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"},
				Services: map[string]string{"ard-alpha": "ARD-alpha"}},
		},
		"too short service id": {
			{Name: "ard-de", Kind: "ard", Fallback: true, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"},
				Services: map[string]string{"a": "A"}},
		},
		"duplicate channel name": {
			{Name: "ard-de", Kind: "ard", Fallback: true, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"},
				Services: map[string]string{"arte": "ARTE", "alpha": "arte"}},
		},
		"duplicate service on same host": {
			{Name: "ard-a", Kind: "ard", Fallback: true, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"},
				Services: map[string]string{"arte": "ARTE"}},
			{Name: "ard-b", Kind: "ard", Fallback: true, URL: "https://programm-api.ard.de/program/api/program?day={date}", Regions: []string{"DE"},
				Services: map[string]string{"arte": "ARTE Copy"}},
		},
	} {
		cfg := base
		cfg.SportsGuideSources = sources
		if err := cfg.Validate(); err == nil {
			t.Errorf("%s: accepted %#v", name, sources)
		}
	}
	distinct := base
	distinct.SportsGuideSources = []SportsGuideSourceConfig{
		{Name: "ard-a", Kind: "ard", Fallback: true, URL: "https://a.example/program?day={date}", Timezone: "Europe/Berlin", Regions: []string{"DE"},
			Services: map[string]string{"arte": "ARTE"}},
		{Name: "ard-b", Kind: "ard", Fallback: true, URL: "https://b.example/program?day={date}", Timezone: "Europe/Berlin", Regions: []string{"DE"},
			Services: map[string]string{"arte": "ARTE Mirror"}},
	}
	if err := distinct.Validate(); err != nil {
		t.Fatalf("distinct hosts rejected: %v", err)
	}
}

func TestFixtureConfigGermanFallbackSource(t *testing.T) {
	cfg := fixtureWorkerConfig(t)
	var deSources []SportsGuideSourceConfig
	for _, s := range cfg.SportsGuideSources {
		if strings.Join(s.Regions, ",") == "DE" {
			deSources = append(deSources, s)
		}
	}
	if len(deSources) != 1 {
		t.Fatalf("DE fallback source count = %d, want 1 (%+v)", len(deSources), deSources)
	}
	s := deSources[0]
	if s.Name != "ard-de-public" || s.Kind != SportsGuideKindARD || !s.Fallback ||
		s.Timezone != "Europe/Berlin" || s.Days != 3 ||
		s.URL != "https://programm-api.ard.de/program/api/program?day={date}" {
		t.Fatalf("ard-de-public = %#v", s)
	}
	wantServices := map[string]string{
		"radiobremen": "Radio Bremen",
		"arte":        "ARTE",
		"3sat":        "3sat",
		"alpha":       "ARD-alpha",
		"phoenix":     "phoenix",
	}
	if len(s.Services) != len(wantServices) {
		t.Fatalf("services = %v, want %v", s.Services, wantServices)
	}
	for id, want := range wantServices {
		if got := s.Services[id]; got != want {
			t.Errorf("service %q = %q, want %q", id, got, want)
		}
	}
	if _, hasOne := s.Services["one"]; hasOne {
		t.Fatal("ARD ONE collides with DE: UHD1 under fallbackChannelKey and must remain excluded")
	}
}

func TestARDConfiguredFallbackGuideLive(t *testing.T) {
	if os.Getenv("OPENIPTV_LIVE_GUIDE_TEST") != "1" {
		t.Skip("live public broadcaster guide test is opt-in")
	}
	var source SportsGuideSourceConfig
	found := false
	for _, s := range fixtureWorkerConfig(t).SportsGuideSources {
		if s.Name == "ard-de-public" {
			source, found = s, true
			break
		}
	}
	if !found {
		t.Fatal("ard-de-public not found in deployed config")
	}
	client := &http.Client{Timeout: 30 * time.Second}
	now := time.Now().UTC()
	rows, err := fetchSportsGuide(t.Context(), client, source, now)
	if err != nil {
		t.Fatal(err)
	}
	loc := berlin(t)
	byChannel := make(map[string][]SportsGuideProgramme, len(source.Services))
	for _, row := range rows {
		if row.Live || row.Competition != "" {
			t.Fatalf("fallback row carried sports metadata: %+v", row)
		}
		if !row.EndAt.After(row.StartAt) || row.EndAt.Sub(row.StartAt) > 24*time.Hour {
			t.Fatalf("invalid window: %+v", row)
		}
		byChannel[row.ChannelName] = append(byChannel[row.ChannelName], row)
	}
	for _, channel := range source.Services {
		list := byChannel[channel]
		if len(list) == 0 {
			t.Fatalf("%s returned no programmes", channel)
		}
		var current, next *SportsGuideProgramme
		crossesMidnight := false
		for i := range list {
			p := &list[i]
			if !p.StartAt.After(now) && p.EndAt.After(now) {
				current = p
			} else if next == nil && p.StartAt.After(now) {
				next = p
			}
			if p.StartAt.In(loc).Day() != p.EndAt.Add(-time.Second).In(loc).Day() || p.StartAt.In(loc).Hour() == 0 {
				crossesMidnight = true
			}
		}
		if current == nil || next == nil {
			t.Fatalf("%s missing current (%v) or next (%v) programme at %s", channel, current, next, now.Format(time.RFC3339))
		}
		if !crossesMidnight {
			t.Fatalf("%s missing post-midnight coverage in Europe/Berlin", channel)
		}
		t.Logf("%s (%d rows): NOW %s..%s %q | NEXT %s..%s %q",
			channel, len(list),
			current.StartAt.In(loc).Format(time.RFC3339), current.EndAt.In(loc).Format(time.RFC3339), current.Title,
			next.StartAt.In(loc).Format(time.RFC3339), next.EndAt.In(loc).Format(time.RFC3339), next.Title)
	}
}
