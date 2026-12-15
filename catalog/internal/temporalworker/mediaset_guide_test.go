package temporalworker

import (
	"context"
	"fmt"
	"maps"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// Fixtures adapted from Mediaset's public allListingFeedEpg v2.0 feed for 2026-12-11 (Europe/Rome).
const mediasetR4Day11Excerpt = `{
  "service": "allListingFeedEpg",
  "isOk": true,
  "response": {
    "startIndex": 1,
    "itemsPerPage": 1,
    "entryCount": 1,
    "entries": [{
      "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/ChannelSchedule/67881511958",
      "guid": "R4",
      "stations": {
        "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/67880488448": {
          "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/67880488448",
          "guid": "R4_STATION",
          "callSign": "R4",
          "title": "Rete 4",
          "mediasetstation$channelType": "TV",
          "mediasetstation$channelPool": [],
          "mediasetstation$eventBased": false,
          "mediasetstation$pageUrl": "//mediasetplay.mediaset.it/rete4"
        }
      },
      "listings": [
        {
          "startTime": 1796934720000,
          "endTime": 1796947020000,
          "mediasetlisting$epgTitle": "Dritto e rovescio",
          "mediasetlisting$epgChannelPool": "",
          "program": {"title": "Dritto e rovescio  '26/'27, 15", "mediasetprogram$brandTitle": "Dritto e rovescio"}
        },
        {
          "startTime": 1796979000000,
          "endTime": 1796982840000,
          "mediasetlisting$epgTitle": "Tempesta d'amore - PrimaTv",
          "mediasetlisting$epgChannelPool": "",
          "program": {"title": "Venerdì 11 dicembre", "mediasetprogram$brandTitle": "Tempesta d'amore"}
        },
        {
          "startTime": 1796983200000,
          "endTime": 1796985000000,
          "mediasetlisting$epgTitle": "Pooled Opt-Out",
          "mediasetlisting$epgChannelPool": "north"
        },
        {
          "startTime": 1796986800000,
          "endTime": 1796987880000,
          "mediasetlisting$epgTitle": "",
          "mediasetlisting$epgChannelPool": "",
          "program": {"title": "Edizione 12:00", "mediasetprogram$brandTitle": "TG4"}
        },
        {
          "startTime": 1796986800000,
          "endTime": 1796987880000,
          "mediasetlisting$epgTitle": "Tg4",
          "mediasetlisting$epgChannelPool": "",
          "program": {"title": "Tg4", "mediasetprogram$brandTitle": "TG4"}
        },
        {
          "startTime": 1797000000000,
          "endTime": 1796999000000,
          "mediasetlisting$epgTitle": "Reversed Window"
        },
        {
          "startTime": 1797000000000,
          "endTime": 1797090000000,
          "mediasetlisting$epgTitle": "Over 24h Window"
        },
        {
          "startTime": 1797021120000,
          "endTime": 1797033360000,
          "mediasetlisting$epgTitle": "Quarto grado",
          "mediasetlisting$epgChannelPool": "",
          "program": {"title": "Quarto grado", "mediasetprogram$brandTitle": "Quarto Grado"}
        },
        {
          "startTime": 1797033360000,
          "endTime": 1797037740000,
          "mediasetlisting$epgTitle": "",
          "mediasetlisting$epgChannelPool": "",
          "program": {"title": "Uno bianca", "mediasetprogram$brandTitle": ""}
        }
      ]
    }]
  }
}`

const mediasetTSDay11Excerpt = `{
  "service": "allListingFeedEpg",
  "isOk": true,
  "response": {
    "startIndex": 1,
    "itemsPerPage": 1,
    "entryCount": 1,
    "entries": [{
      "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/ChannelSchedule/255869992275",
      "guid": "TS",
      "stations": {
        "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/255869992263": {
          "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/255869992263",
          "guid": "TS_STATION",
          "callSign": "TS",
          "title": "27 Twentyseven",
          "mediasetstation$channelType": "TV",
          "mediasetstation$channelPool": [],
          "mediasetstation$eventBased": false,
          "mediasetstation$pageUrl": "//mediasetplay.mediaset.it/"
        }
      },
      "listings": [
        {
          "startTime": 1796938740000,
          "endTime": 1796945100000,
          "mediasetlisting$epgTitle": "A casa con i suoi",
          "program": {"title": "A casa con i suoi"}
        },
        {
          "startTime": 1796965200000,
          "endTime": 1796966280000,
          "mediasetlisting$epgTitle": "Camera Cafe'",
          "program": {"title": "Episodio 18", "mediasetprogram$brandTitle": "Camera Cafè 5"}
        },
        {
          "startTime": 1797019560000,
          "endTime": 1797027060000,
          "mediasetlisting$epgTitle": "Funny Money - Come fare i soldi senza lavorare",
          "program": {"title": "Funny Money - Come fare i soldi senza lavorare"}
        },
        {
          "startTime": 1797027060000,
          "endTime": 1797032520000,
          "mediasetlisting$epgTitle": "Live PL: Spurs v Arsenal",
          "program": {"title": "Piccola peste"}
        },
        {
          "startTime": 1797032520000,
          "endTime": 1797035820000,
          "mediasetlisting$epgTitle": "",
          "program": {"title": "Episodio 1", "mediasetprogram$brandTitle": "Super Car"}
        }
      ]
    }]
  }
}`

const mediasetR4Day10Excerpt = `{
  "service": "allListingFeedEpg",
  "isOk": true,
  "response": {
    "entryCount": 1,
    "entries": [{
      "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/ChannelSchedule/67881511958",
      "guid": "R4",
      "stations": {
        "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/67880488448": {
          "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/67880488448",
          "guid": "R4_STATION",
          "callSign": "R4",
          "title": "Rete 4",
          "mediasetstation$channelType": "TV",
          "mediasetstation$channelPool": [],
          "mediasetstation$eventBased": false,
          "mediasetstation$pageUrl": "//mediasetplay.mediaset.it/rete4"
        }
      },
      "listings": [
        {"startTime": 1796892600000, "endTime": 1796896440000, "mediasetlisting$epgTitle": "Tempesta d'amore"},
        {"startTime": 1796934720000, "endTime": 1796947020000, "mediasetlisting$epgTitle": "Dritto e rovescio (precedente)"}
      ]
    }]
  }
}`

const mediasetTSDay10Excerpt = `{
  "service": "allListingFeedEpg",
  "isOk": true,
  "response": {
    "entryCount": 1,
    "entries": [{
      "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/ChannelSchedule/255869992275",
      "guid": "TS",
      "stations": {
        "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/255869992263": {
          "id": "http://data.entertainment.tv.theplatform.eu/entertainment/data/Station/255869992263",
          "guid": "TS_STATION",
          "callSign": "TS",
          "title": "27 Twentyseven",
          "mediasetstation$channelType": "TV",
          "mediasetstation$channelPool": [],
          "mediasetstation$eventBased": false,
          "mediasetstation$pageUrl": "//mediasetplay.mediaset.it/"
        }
      },
      "listings": [
        {"startTime": 1796878800000, "endTime": 1796879880000, "mediasetlisting$epgTitle": "Camera Cafe'"},
        {"startTime": 1796938740000, "endTime": 1796945100000, "mediasetlisting$epgTitle": "A casa con i suoi"}
      ]
    }]
  }
}`

func rome(t *testing.T) *time.Location {
	t.Helper()
	loc, err := time.LoadLocation("Europe/Rome")
	if err != nil {
		t.Fatal(err)
	}
	return loc
}

func TestParseMediasetGuidePreservesWindowsGapsAndTitles(t *testing.T) {
	loc := rome(t)
	start := time.Date(2026, 12, 11, 0, 0, 0, 0, loc)
	end := time.Date(2026, 12, 12, 0, 0, 0, 0, loc)

	r4Rows, err := parseMediasetGuide([]byte(mediasetR4Day11Excerpt), "R4", "Rete 4", start, end)
	if err != nil {
		t.Fatal(err)
	}
	if len(r4Rows) != 5 {
		t.Fatalf("R4 rows = %d: %+v", len(r4Rows), r4Rows)
	}
	if r4Rows[1].Title != "Tempesta d'amore - PrimaTv" ||
		!r4Rows[1].StartAt.Equal(time.Date(2026, 12, 11, 8, 50, 0, 0, time.UTC)) ||
		!r4Rows[1].EndAt.Equal(time.Date(2026, 12, 11, 9, 54, 0, 0, time.UTC)) ||
		!r4Rows[2].StartAt.Equal(time.Date(2026, 12, 11, 11, 0, 0, 0, time.UTC)) ||
		r4Rows[2].Title != "Tg4" {
		t.Fatalf("R4 gap or deduplication altered: %+v", r4Rows)
	}
	if r4Rows[3].Title != "Quarto grado" ||
		!r4Rows[3].StartAt.Equal(time.Date(2026, 12, 11, 20, 32, 0, 0, time.UTC)) ||
		!r4Rows[3].EndAt.Equal(time.Date(2026, 12, 11, 23, 56, 0, 0, time.UTC)) ||
		r4Rows[4].Title != "Uno bianca" {
		t.Fatalf("R4 cross-midnight or fallback title wrong: %+v", r4Rows[3:])
	}

	tsRows, err := parseMediasetGuide([]byte(mediasetTSDay11Excerpt), "TS", "Mediaset Twentyseven", start, end)
	if err != nil {
		t.Fatal(err)
	}
	if len(tsRows) != 5 {
		t.Fatalf("TS rows = %d: %+v", len(tsRows), tsRows)
	}
	if tsRows[1].Title != "Camera Cafe'" ||
		tsRows[2].Title != "Funny Money - Come fare i soldi senza lavorare" ||
		tsRows[3].Title != "Live PL: Spurs v Arsenal" ||
		tsRows[4].Title != "Super Car" {
		t.Fatalf("TS titles wrong: %+v", tsRows)
	}
	for _, row := range append(r4Rows, tsRows...) {
		if row.Live || row.Competition != "" {
			t.Fatalf("unexpected sports metadata on Mediaset row: %+v", row)
		}
		if row.StartAt.Location() != time.UTC || row.EndAt.Location() != time.UTC {
			t.Fatalf("row times not in UTC: %+v", row)
		}
	}
}

func TestParseMediasetGuideHandlesDSTTransitions(t *testing.T) {
	loc := rome(t)
	station := `"id":"http://example.invalid/cs/1","guid":"R4","stations":{"http://example.invalid/st/1":{"id":"http://example.invalid/st/1","guid":"R4_STATION","callSign":"R4","title":"Rete 4","mediasetstation$channelType":"TV","mediasetstation$channelPool":[],"mediasetstation$eventBased":false}}`

	fallPayload := fmt.Sprintf(`{"service":"allListingFeedEpg","isOk":true,"response":{"entryCount":1,"entries":[{%s,"listings":[
		{"startTime":1792888200000,"endTime":1792890000000,"mediasetlisting$epgTitle":"Notte A"},
		{"startTime":1792891800000,"endTime":1792893600000,"mediasetlisting$epgTitle":"Notte B"},
		{"startTime":1792956600000,"endTime":1792960200000,"mediasetlisting$epgTitle":"Prima serata"}
	]}]}}`, station)
	fallRows, err := parseMediasetGuide([]byte(fallPayload), "R4", "Rete 4",
		time.Date(2026, 10, 25, 0, 0, 0, 0, loc), time.Date(2026, 10, 26, 0, 0, 0, 0, loc))
	if err != nil || len(fallRows) != 3 {
		t.Fatalf("autumn DST rows = %+v, err = %v", fallRows, err)
	}
	if !fallRows[0].StartAt.Equal(time.Date(2026, 10, 25, 0, 30, 0, 0, time.UTC)) ||
		!fallRows[1].StartAt.Equal(time.Date(2026, 10, 25, 1, 30, 0, 0, time.UTC)) {
		t.Fatalf("autumn DST instants wrong: %+v", fallRows)
	}

	springPayload := fmt.Sprintf(`{"service":"allListingFeedEpg","isOk":true,"response":{"entryCount":1,"entries":[{%s,"listings":[
		{"startTime":1774744200000,"endTime":1774747800000,"mediasetlisting$epgTitle":"Notte"},
		{"startTime":1774809000000,"endTime":1774812600000,"mediasetlisting$epgTitle":"Sera"}
	]}]}}`, station)
	springRows, err := parseMediasetGuide([]byte(springPayload), "R4", "Rete 4",
		time.Date(2026, 3, 29, 0, 0, 0, 0, loc), time.Date(2026, 3, 30, 0, 0, 0, 0, loc))
	if err != nil || len(springRows) != 2 || springRows[0].EndAt.Sub(springRows[0].StartAt) != time.Hour {
		t.Fatalf("spring DST rows = %+v, err = %v", springRows, err)
	}
}

func TestParseMediasetGuideRejectsInvalidStationEditionAndDate(t *testing.T) {
	loc := rome(t)
	start := time.Date(2026, 12, 11, 0, 0, 0, 0, loc)
	end := time.Date(2026, 12, 12, 0, 0, 0, 0, loc)

	for name, tc := range map[string]struct {
		payload  string
		callSign string
		channel  string
		start    time.Time
		end      time.Time
	}{
		"invalid json":            {"{bad", "R4", "Rete 4", start, end},
		"invalid callSign":        {mediasetR4Day11Excerpt, "r4", "Rete 4", start, end},
		"empty channel":           {mediasetR4Day11Excerpt, "R4", " ", start, end},
		"inverted window":         {mediasetR4Day11Excerpt, "R4", "Rete 4", end, start},
		"isOk false":              {strings.Replace(mediasetR4Day11Excerpt, `"isOk": true`, `"isOk": false`, 1), "R4", "Rete 4", start, end},
		"error object":            {strings.Replace(mediasetR4Day11Excerpt, `"isOk": true,`, `"isOk": true, "error": {"code":"AG015"},`, 1), "R4", "Rete 4", start, end},
		"wrong service":           {strings.Replace(mediasetR4Day11Excerpt, "allListingFeedEpg", "otherService", 1), "R4", "Rete 4", start, end},
		"wrong entryCount":        {strings.Replace(mediasetR4Day11Excerpt, `"entryCount": 1`, `"entryCount": 2`, 1), "R4", "Rete 4", start, end},
		"wrong station requested": {mediasetR4Day11Excerpt, "TS", "Mediaset Twentyseven", start, end},
		"mismatched station guid": {strings.Replace(mediasetR4Day11Excerpt, "R4_STATION", "C5_STATION", 1), "R4", "Rete 4", start, end},
		"mismatched station key":  {strings.Replace(mediasetR4Day11Excerpt, `Station/67880488448": {`, `Station/999": {`, 1), "R4", "Rete 4", start, end},
		"empty station title":     {strings.Replace(mediasetR4Day11Excerpt, `"title": "Rete 4"`, `"title": ""`, 1), "R4", "Rete 4", start, end},
		"radio station":           {strings.Replace(mediasetR4Day11Excerpt, `"TV"`, `"RADIO"`, 1), "R4", "Rete 4", start, end},
		"event-based station":     {strings.Replace(mediasetR4Day11Excerpt, `"mediasetstation$eventBased": false`, `"mediasetstation$eventBased": true`, 1), "R4", "Rete 4", start, end},
		"pooled station":          {strings.Replace(mediasetR4Day11Excerpt, `"mediasetstation$channelPool": []`, `"mediasetstation$channelPool": ["north"]`, 1), "R4", "Rete 4", start, end},
		"international edition":   {strings.Replace(mediasetR4Day11Excerpt, "//mediasetplay.mediaset.it/rete4", "//mediasetplay.mediaset.it/mediaset-international", 1), "R4", "Rete 4", start, end},
		"previous day payload":    {mediasetR4Day10Excerpt, "R4", "Rete 4", start, end},
		"next day window":         {mediasetR4Day11Excerpt, "R4", "Rete 4", end, end.AddDate(0, 0, 1)},
		"previous day window":     {mediasetR4Day11Excerpt, "R4", "Rete 4", start.AddDate(0, 0, -1), start},
		"half-day only": {
			`{"service":"allListingFeedEpg","isOk":true,"response":{"entryCount":1,"entries":[{"id":"cs/1","guid":"R4","stations":{"st/1":{"id":"st/1","guid":"R4_STATION","callSign":"R4","title":"Rete 4","mediasetstation$channelType":"TV"}},"listings":[{"startTime":1796979000000,"endTime":1796982840000,"mediasetlisting$epgTitle":"Morning only"}]}]}}`,
			"R4", "Rete 4", start, end,
		},
	} {
		if _, err := parseMediasetGuide([]byte(tc.payload), tc.callSign, tc.channel, tc.start, tc.end); err == nil {
			t.Errorf("%s: unexpectedly accepted", name)
		}
	}
}

func TestSyncSportsGuideMediasetMergesOverlapAndKeepsSnapshotOnPartialFailure(t *testing.T) {
	var failTS atomic.Bool
	var requests []string
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Accept") != "application/json" {
			http.Error(w, "requires JSON", http.StatusNotAcceptable)
			return
		}
		window := r.URL.Query().Get("byListingTime")
		callSign := r.URL.Query().Get("byCallSign")
		requests = append(requests, callSign+"@"+window)
		switch window + "|" + callSign {
		case "1796857200000~1796943600000|R4":
			fmt.Fprint(w, mediasetR4Day10Excerpt)
		case "1796857200000~1796943600000|TS":
			fmt.Fprint(w, mediasetTSDay10Excerpt)
		case "1796943600000~1797030000000|R4":
			fmt.Fprint(w, mediasetR4Day11Excerpt)
		case "1796943600000~1797030000000|TS":
			if failTS.Load() {
				http.Error(w, "upstream error", http.StatusBadGateway)
				return
			}
			fmt.Fprint(w, mediasetTSDay11Excerpt)
		default:
			fmt.Fprint(w, `{"service":"allListingFeedEpg","isOk":false,"error":{"code":"AG000","message":"empty feed or missing entries"}}`)
		}
	}))
	defer server.Close()

	activities := sportsGuideTestDB(t)
	activities.HTTPClient = server.Client()
	activities.Now = func() time.Time { return time.Date(2026, 12, 11, 9, 30, 0, 0, time.UTC) }
	activities.SportsGuideSources = map[string]SportsGuideSourceConfig{
		"mediaset-it": {
			Name:     "mediaset-it",
			Kind:     SportsGuideKindMediaset,
			Fallback: true,
			URL:      server.URL + "/allListingFeedEpg/v2.0?byListingTime={date}",
			Days:     2,
			Regions:  []string{"IT"},
			Services: map[string]string{"R4": "Rete 4", "TS": "Mediaset Twentyseven"},
			location: rome(t),
		},
	}

	ctx := context.Background()
	if err := activities.SyncSportsGuide(ctx, SportsGuideInput{Source: "mediaset-it"}); err != nil {
		t.Fatal(err)
	}
	wantRequests := []string{
		"R4@1796857200000~1796943600000",
		"TS@1796857200000~1796943600000",
		"R4@1796943600000~1797030000000",
		"TS@1796943600000~1797030000000",
		"R4@1797030000000~1797116400000", // day+1 stops after R4 fails
	}
	if strings.Join(requests, ",") != strings.Join(wantRequests, ",") {
		t.Fatalf("requests = %v, want %v", requests, wantRequests)
	}

	rows, err := activities.DB.Query(`SELECT channel_name, start_at, end_at, title, competition, live, fallback, regions FROM sports_guide_programmes WHERE source='mediaset-it'`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	titles := make(map[string]string)
	for rows.Next() {
		var ch, title, comp, regions string
		var startMS, endMS int64
		var live, fallback bool
		if err := rows.Scan(&ch, &startMS, &endMS, &title, &comp, &live, &fallback, &regions); err != nil {
			t.Fatal(err)
		}
		if live || comp != "" || !fallback || regions != "IT" || endMS <= startMS {
			t.Fatalf("unexpected row metadata: ch=%q start=%d end=%d title=%q comp=%q live=%v fallback=%v regions=%q", ch, startMS, endMS, title, comp, live, fallback, regions)
		}
		titles[fmt.Sprintf("%s|%d", ch, startMS)] = title
	}
	// 2 unique yesterday + 10 unique today (2 midnight overlaps replaced by today).
	if len(titles) != 12 {
		t.Fatalf("stored rows = %d, want 12 (%v)", len(titles), titles)
	}
	if got := titles["Rete 4|1796934720000"]; got != "Dritto e rovescio" {
		t.Fatalf("later day did not win on midnight overlap: got %q", got)
	}

	failTS.Store(true)
	if err := activities.SyncSportsGuide(ctx, SportsGuideInput{Source: "mediaset-it"}); err == nil {
		t.Fatal("partial today failure must fail the activity")
	}
	var kept int
	if err := activities.DB.QueryRow(`SELECT count(*) FROM sports_guide_programmes WHERE source='mediaset-it'`).Scan(&kept); err != nil || kept != 12 {
		t.Fatalf("previous snapshot not preserved: kept=%d err=%v", kept, err)
	}
}

func TestMediasetConfigValidation(t *testing.T) {
	base := Config{
		DatabaseURLFile: "/x", HTTPRequestTimeout: 30 * time.Second,
		Temporal: TemporalConfig{HostPort: "h:1", Namespace: "n", TaskQueue: "q"},
		Sources:  []SourceConfig{{Name: "bbc", Broadcaster: "BBC", URL: "https://www.bbc.com/x"}},
	}
	const validURL = "https://api-ott-prod-fe.mediaset.net/PROD/play/feed/allListingFeedEpg/v2.0?byListingTime={date}"
	for name, sources := range map[string][]SportsGuideSourceConfig{
		"non-fallback": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: false, URL: validURL, Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4"}},
		},
		"missing services": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: true, URL: validURL, Regions: []string{"IT"}},
		},
		"embedded byCallSign": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: true, URL: validURL + "&byCallSign=R4", Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4"}},
		},
		"date outside byListingTime": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: true, URL: "https://api-ott-prod-fe.mediaset.net/epg/{date}", Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4"}},
		},
		"url fragment": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: true, URL: validURL + "#frag", Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4"}},
		},
		"lowercase call sign": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: true, URL: validURL, Regions: []string{"IT"}, Services: map[string]string{"r4": "Rete 4"}},
		},
		"short call sign": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: true, URL: validURL, Regions: []string{"IT"}, Services: map[string]string{"R": "Rete 4"}},
		},
		"duplicate channel name": {
			{Name: "mediaset-it", Kind: "mediaset", Fallback: true, URL: validURL, Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4", "TS": "rete 4"}},
		},
		"duplicate call sign same host": {
			{Name: "mediaset-a", Kind: "mediaset", Fallback: true, URL: validURL, Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4"}},
			{Name: "mediaset-b", Kind: "mediaset", Fallback: true, URL: validURL, Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4 Copy"}},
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
		{Name: "ms-a", Kind: "mediaset", Fallback: true, URL: "https://a.example/epg?byListingTime={date}", Timezone: "Europe/Rome", Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4"}},
		{Name: "ms-b", Kind: "mediaset", Fallback: true, URL: "https://b.example/epg?byListingTime={date}", Timezone: "Europe/Rome", Regions: []string{"IT"}, Services: map[string]string{"R4": "Rete 4 Mirror"}},
	}
	if err := distinct.Validate(); err != nil {
		t.Fatalf("distinct hosts rejected: %v", err)
	}
}

func TestFixtureConfigItalianMediasetFallbackSource(t *testing.T) {
	byName := make(map[string]SportsGuideSourceConfig)
	for _, source := range fixtureWorkerConfig(t).SportsGuideSources {
		byName[source.Name] = source
	}
	for name, services := range map[string]map[string]string{
		"mediaset-it":        {"R4": "Rete 4", "TS": "Mediaset Twentyseven"},
		"mediaset-it-cinema": {"LB": "Canale 20", "B6": "Cine 34"},
	} {
		source := byName[name]
		if source.Kind != SportsGuideKindMediaset || !source.Fallback ||
			source.Timezone != "Europe/Rome" || source.Days != 3 ||
			strings.Join(source.Regions, ",") != "IT" || !maps.Equal(source.Services, services) ||
			source.URL != "https://api-ott-prod-fe.mediaset.net/PROD/play/feed/allListingFeedEpg/v2.0?byListingTime={date}" {
			t.Errorf("%s = %#v, want domestic Mediaset fallback for %v", name, source, services)
		}
	}
}
