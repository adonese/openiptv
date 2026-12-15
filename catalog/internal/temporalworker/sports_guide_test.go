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

	"github.com/stretchr/testify/mock"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/testsuite"
)

// An excerpt of bein.com's EPG fragment (2026-11-07), keeping its markup.
const beinGuideExcerpt = `<script>currenthour='17'</script>
<div class='row no-gutter' id=channels_1>
<div class='col-xs-3'><div class=channelx><div class=centered>
	<a href='https://beinconnect.app/beINSPORTS1' target=_blank><img  style=height:auto align=center    src='https://assets.bein.com/mena/sites/3/2015/06/beIN_SPORTS1_DIGITAL_Mono.png'></a>
</div></div></div>
<div class='col-xs-8'><div id='slider_1' class=slider><ul id='ul_slider_1'>
	<li live='1' id='slider_1_item1' data-start='0' category='English Premier League' class=item_normal>		<div class=onecontent>
		<p class=title>Everton vs Coventry City  -  English Premier League 2026/2027 </p>
		<p class=format>English Premier League</p>		</div>
<div class=timer><div class='progress' data-start='2026-11-06 22:45:00' data-end='2026-11-07 01:30:00'></div>
<p class=time>22:45&nbsp;-&nbsp;01:30</p><div class=live><img src='https://assets.bein.com/live.jpg'></div></div>	</li>
	<li live='0' id='slider_1_item2' category='French League - Ligue 1' class=item_normal>		<div class=onecontent>
		<p class=title>Ligue 1 Show  -  2026/2027</p>
		<p class=format>French League - Ligue 1</p>		</div>
<div class=timer><div class='progress' data-start='2026-11-07 01:30:00' data-end='2026-11-07 02:00:00'></div></div>	</li>
</ul></div></div></div>
<div class='row no-gutter' id=channels_4>
<div class='col-xs-3'><a href='https://beinconnect.app/beINSPORT4' target=_blank><img src='https://assets.bein.com/beIN_SPORTS4_DIGITAL_Mono.png'></a></div>
<div class='col-xs-8'><div id='slider_4' class=slider><ul id='ul_slider_4'>
	<li live='1' category='French Ligue 1' class=item_normal><p class=title>Toulouse vs Strasbourg  -  French Ligue 1</p>
<div class=timer><div class='progress' data-start='2026-11-06 22:35:00' data-end='2026-11-07 00:45:00'></div></div>	</li>
</ul></div></div></div>
<div class='row no-gutter' id=channels_12>
<div class='col-xs-3'><a href='https://beinconnect.app/beINSPORTS1EN' target=_blank><img src='https://assets.bein.com/beIN_SPORTS1_ENGLISH_Digital_Mono.png'></a></div>
<div class='col-xs-8'><div id='slider_12' class=slider><ul id='ul_slider_12'>
	<li live='1' category='English Premier League' class=item_normal><p class=title>Everton vs Coventry City  -  English Premier League 2026/2027</p>
<div class=timer><div class='progress' data-start='2026-11-06 22:30:00' data-end='2026-11-07 01:30:00'></div></div>	</li>
</ul></div></div></div>
<div class='row no-gutter' id=channels_16>
<div class='col-xs-3'><div class=centered><img  style=height:auto align=center    src='https://assets.bein.com/mena/sites/3/2015/06/4k_DIGITAL_Mono.png'></div></div>
<div class='col-xs-8'><div id='slider_16' class=slider><ul id='ul_slider_16'>
	<li live='1' category='English Premier League' class=item_normal><p class=title>Leeds United vs Tottenham Hotspur  -  English Premier League 2026/2027</p>
<div class=timer><div class='progress' data-start='2026-11-07 15:00:00' data-end='2026-11-07 17:58:00'></div></div>	</li>
</ul></div></div></div>
<div class='row no-gutter' id=channels_17>
<div class='col-xs-3'><a href='https://beinconnect.app/beINSPORTSXTRA1'><img src='https://assets.bein.com/beIN_SPORTS_XTRA1_Digital_Mono.png'></a></div>
<div class='col-xs-8'><div id='slider_17' class=slider><ul id='ul_slider_17'>
	<li live='0' category='Sports General' class=item_normal><p class=title>Beach Wrestling &amp; Judo  -  2026 Youth Olympic Games – Dakar</p>
<div class=timer><div class='progress' data-start='2026-11-07 13:30:00' data-end='2026-11-07 15:00:00'></div></div>	</li>
</ul></div></div></div>
<div class='row no-gutter' id=channels_32>
<div class='col-xs-3'><div class=centered><img src='https://assets.bein.com/mena/sites/3/2020/06/2023_Alkass_1.png'></div></div>
<div class='col-xs-8'><div id='slider_32' class=slider><ul id='ul_slider_32'>
	<li live='0' category='Entertainment' class=item_normal><p class=title>Speed</p>
<div class=timer><div class='progress' data-start='2026-11-06 23:30:00' data-end='2026-11-07 05:15:00'></div></div>	</li>
	<li live='0' category='Entertainment' class=item_normal><p class=title>No window</p></li>
</ul></div></div></div>
<div class='row no-gutter' id=channels_99>
<div class='col-xs-3'><img src='https://assets.bein.com/unknown_brand.png'></div>
<div class='col-xs-8'><ul><li live='1' category='x'><p class=title>Unknown channel</p>
<div class=timer><div class='progress' data-start='2026-11-07 10:00:00' data-end='2026-11-07 11:00:00'></div></div></li></ul></div></div>
<div class='row no-gutter' style='height:15px' id='ruler_channels_99'></div>`

func qatar(t *testing.T) *time.Location {
	t.Helper()
	location, err := time.LoadLocation("Asia/Qatar")
	if err != nil {
		t.Fatal(err)
	}
	return location
}

func TestParseBeinGuidePageReadsChannelsLiveFlagsAndQatarTimes(t *testing.T) {
	programmes, err := ParseBeinGuidePage([]byte(beinGuideExcerpt), qatar(t))
	if err != nil {
		t.Fatal(err)
	}
	got := make(map[string]SportsGuideProgramme)
	for _, programme := range programmes {
		got[programme.ChannelName+"|"+programme.Title] = programme
	}
	if len(programmes) != 7 {
		t.Fatalf("programmes = %d: %#v", len(programmes), programmes)
	}
	everton := got["beIN SPORTS 1|Everton vs Coventry City - English Premier League 2026/2027"]
	if !everton.Live || everton.Competition != "English Premier League" ||
		!everton.StartAt.Equal(time.Date(2026, 11, 6, 19, 45, 0, 0, time.UTC)) ||
		!everton.EndAt.Equal(time.Date(2026, 11, 6, 22, 30, 0, 0, time.UTC)) {
		t.Fatalf("Everton = %#v", everton)
	}
	if show := got["beIN SPORTS 1|Ligue 1 Show - 2026/2027"]; show.Live || show.Competition != "French League - Ligue 1" {
		t.Fatalf("show = %#v", show)
	}
	for _, key := range []string{
		"beIN SPORTS 4|Toulouse vs Strasbourg - French Ligue 1",
		"beIN SPORTS 1 English|Everton vs Coventry City - English Premier League 2026/2027",
		"beIN SPORTS 4K|Leeds United vs Tottenham Hotspur - English Premier League 2026/2027",
		"beIN SPORTS XTRA 1|Beach Wrestling & Judo - 2026 Youth Olympic Games – Dakar",
		"Alkass 1|Speed",
	} {
		if _, found := got[key]; !found {
			t.Errorf("missing %q in %v", key, got)
		}
	}
	for key := range got {
		if strings.Contains(key, "Unknown channel") || strings.Contains(key, "No window") {
			t.Errorf("unexpected programme %q", key)
		}
	}
}

func TestParseBeinGuidePageRejectsAPageWithoutProgrammes(t *testing.T) {
	if _, err := ParseBeinGuidePage([]byte("<html>maintenance</html>"), time.UTC); err == nil {
		t.Fatal("empty page parsed")
	}
}

func TestBeinChannelNames(t *testing.T) {
	for _, test := range []struct{ link, logo, want string }{
		{"https://beinconnect.app/beINSPORTS9", "", "beIN SPORTS 9"},
		{"https://beinconnect.app/beINSPORT4", "", "beIN SPORTS 4"},
		{"https://beinconnect.app/beINSPORTS2FR", "", "beIN SPORTS 2 French"},
		{"https://beinconnect.app/beINSPORTSMAX3", "", "beIN SPORTS MAX 3"},
		{"https://beinconnect.app/beINSPORTSNews", "", "beIN SPORTS News"},
		{"https://beinconnect.app/beINSPORTS", "", "beIN SPORTS FTA"},
		{"", "https://assets.bein.com/2023_Alkass_7.png", "Alkass 7"},
	} {
		if got, ok := beinChannelName(test.link, test.logo); !ok || got != test.want {
			t.Errorf("beinChannelName(%q, %q) = %q, %v", test.link, test.logo, got, ok)
		}
	}
}

func sportsGuideTestDB(t *testing.T) *Activities {
	t.Helper()
	db := workerTestDB(t)
	t.Cleanup(func() { _ = db.Close() })
	if _, err := db.Exec(`
		CREATE TABLE sports_guide_programmes(
			source TEXT NOT NULL, channel_name TEXT NOT NULL, regions TEXT NOT NULL DEFAULT '',
			start_at INTEGER NOT NULL, end_at INTEGER NOT NULL, title TEXT NOT NULL,
			competition TEXT NOT NULL DEFAULT '', live BOOLEAN NOT NULL DEFAULT FALSE,
			fallback BOOLEAN NOT NULL DEFAULT FALSE,
			observed_at INTEGER NOT NULL, PRIMARY KEY(source, channel_name, start_at)
		)`); err != nil {
		t.Fatal(err)
	}
	return &Activities{DB: db}
}

func TestSyncSportsGuideReplacesTheSnapshotAndKeepsItWhenTodayFails(t *testing.T) {
	var failToday atomic.Bool
	requests := make(chan string, 16)
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		day := r.URL.Query().Get("cdate")
		requests <- day
		switch {
		case day == "2026-11-07" && failToday.Load():
			http.Error(w, "down", http.StatusBadGateway)
		case day == "2026-11-09":
			http.NotFound(w, r) // a later day may be unpublished
		default:
			fmt.Fprint(w, beinGuideExcerpt)
		}
	}))
	defer server.Close()
	activities := sportsGuideTestDB(t)
	activities.HTTPClient = server.Client()
	activities.Now = func() time.Time { return time.Date(2026, 11, 7, 14, 0, 0, 0, time.UTC) }
	source := SportsGuideSourceConfig{
		Name: "bein-mena", Kind: SportsGuideKindBein, URL: server.URL + "/epg?cdate={date}",
		Days: 3, Regions: []string{"AR", "4K"}, location: qatar(t),
	}
	activities.SportsGuideSources = map[string]SportsGuideSourceConfig{"bein-mena": source}
	ctx := context.Background()
	if err := activities.SyncSportsGuide(ctx, SportsGuideInput{Source: "bein-mena"}); err != nil {
		t.Fatal(err)
	}
	close(requests)
	var days []string
	for day := range requests {
		days = append(days, day)
	}
	if strings.Join(days, ",") != "2026-11-06,2026-11-07,2026-11-08,2026-11-09" {
		t.Fatalf("days = %v", days)
	}
	var count, live int
	var regions string
	if err := activities.DB.QueryRow(`SELECT count(*), sum(CASE WHEN live THEN 1 ELSE 0 END), max(regions) FROM sports_guide_programmes WHERE source='bein-mena'`).Scan(&count, &live, &regions); err != nil {
		t.Fatal(err)
	}
	if count != 7 || live != 4 || regions != "AR,4K" {
		t.Fatalf("stored count=%d live=%d regions=%q", count, live, regions)
	}

	failToday.Store(true)
	if err := activities.SyncSportsGuide(ctx, SportsGuideInput{Source: "bein-mena"}); err == nil {
		t.Fatal("a failed today page must fail the activity")
	}
	if err := activities.DB.QueryRow(`SELECT count(*) FROM sports_guide_programmes`).Scan(&count); err != nil || count != 7 {
		t.Fatalf("previous snapshot was not kept: count=%d err=%v", count, err)
	}
	if err := activities.SyncSportsGuide(ctx, SportsGuideInput{Source: "unknown"}); err == nil {
		t.Fatal("unknown source accepted")
	}
}

func TestSportsGuideWorkflowRunsNamedSourceActivity(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	environment := suite.NewTestWorkflowEnvironment()
	environment.RegisterActivityWithOptions(
		func(context.Context, SportsGuideInput) error { return nil },
		activity.RegisterOptions{Name: SportsGuideActivityName},
	)
	input := SportsGuideInput{Source: "bein-mena"}
	environment.OnActivity(SportsGuideActivityName, mock.Anything, input).Return(fmt.Errorf("temporary")).Once()
	environment.OnActivity(SportsGuideActivityName, mock.Anything, input).Return(nil).Once()
	environment.ExecuteWorkflow(SportsGuideWorkflow, input)
	if err := environment.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	environment.AssertExpectations(t)
}

func TestFixtureConfigReadsTheBeinMenaGuide(t *testing.T) {
	cfg := fixtureWorkerConfig(t)
	if cfg.SportsGuideCron != "20 * * * *" || len(cfg.SportsGuideSources) == 0 {
		t.Fatalf("sports guide config = %q count=%d", cfg.SportsGuideCron, len(cfg.SportsGuideSources))
	}
	source := cfg.SportsGuideSources[0]
	if source.Name != "bein-mena" || source.Kind != SportsGuideKindBein || source.Fallback || source.Days != 3 ||
		strings.Join(source.Regions, ",") != "AR,4K" || source.location == nil ||
		source.location.String() != "Asia/Qatar" || !strings.Contains(source.URL, "cdate={date}") {
		t.Fatalf("source = %#v", source)
	}
}

func TestFixtureConfigNonSportsSourcesMatchExactServicesAndMarkets(t *testing.T) {
	cfg := fixtureWorkerConfig(t)
	byName := make(map[string]SportsGuideSourceConfig, len(cfg.SportsGuideSources))
	fallbackCount := 0
	for _, s := range cfg.SportsGuideSources {
		byName[s.Name] = s
		if s.Fallback {
			fallbackCount++
		}
		if s.Kind == "sky-uk" && len(s.Services) > 0 {
			last := s.URL[strings.LastIndex(s.URL, "/")+1:]
			ids := strings.Split(last, ",")
			if len(ids) != len(s.Services) {
				t.Fatalf("%s URL ids %v != services %v", s.Name, ids, s.Services)
			}
			for _, id := range ids {
				if s.Services[id] == "" {
					t.Fatalf("%s URL id %q missing from services %v", s.Name, id, s.Services)
				}
			}
		}
	}
	wantSources := map[string]struct {
		kind, tz, region string
		count            int
	}{
		"tv2000-it":                    {tv2000Kind, "Europe/Rome", "IT", 0},
		"mediaset-it":                  {SportsGuideKindMediaset, "Europe/Rome", "IT", 2},
		"mediaset-it-cinema":           {SportsGuideKindMediaset, "Europe/Rome", "IT", 2},
		"sky-uk-bbc-radio":             {"sky-uk", "Europe/London", "UK", 9},
		"sky-uk-bbc-tv":                {"sky-uk", "Europe/London", "UK", 8},
		"sky-uk-news":                  {"sky-uk", "Europe/London", "UK", 3},
		"sky-uk-entertainment":         {"sky-uk", "Europe/London", "UK", 4},
		"sky-uk-cinema":                {"sky-uk", "Europe/London", "UK", 3},
		"sky-uk-factual-kids":          {"sky-uk", "Europe/London", "UK", 2},
		"sky-uk-factual-plus-one":      {"sky-uk", "Europe/London", "UK", 4},
		"sky-uk-religion":              {"sky-uk", "Europe/London", "UK", 3},
		"sky-uk-lifestyle-music":       {"sky-uk", "Europe/London", "UK", 2},
		"movistar-la-1":                {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-la-2":                {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-24-horas":            {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-clan":                {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-national-geographic": {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-dmax":                {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-warner-tv":           {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-tcm":                 {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-boing":               {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-nickelodeon":         {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-mtv":                 {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-mezzo":               {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-mezzo-live":          {"movistar", "Europe/Madrid", "ES", 0},
		"movistar-bbc-food":            {"movistar", "Europe/Madrid", "ES", 0},
		"ard-de-public":                {"ard", "Europe/Berlin", "DE", 5},
	}
	if fallbackCount != len(wantSources) {
		t.Fatalf("fallback source count = %d, want %d", fallbackCount, len(wantSources))
	}
	for name, want := range wantSources {
		s, ok := byName[name]
		if !ok || !s.Fallback || s.Kind != want.kind || s.Timezone != want.tz ||
			strings.Join(s.Regions, ",") != want.region || len(s.Services) != want.count {
			t.Errorf("%s = %#v, want %+v", name, s, want)
		}
	}
	if s := byName["movistar-dmax"]; s.Channel != "DMAX" || s.URL != "https://www.movistarplus.es/programacion-tv/dcrmax/{date}" || s.Days != 3 {
		t.Errorf("unexpected DMAX source: %+v", s)
	}
	if s := byName["movistar-warner-tv"]; s.Channel != "Warner TV" || s.URL != "https://www.movistarplus.es/programacion-tv/tnt/{date}" || s.Days != 3 {
		t.Errorf("unexpected Warner TV source: %+v", s)
	}
	if s := byName["sky-uk-cinema"]; s.URL != "https://awk.epgsky.com/hawk/linear/schedule/{date}/4033,4018,4062" || s.Days != 3 {
		t.Errorf("unexpected Sky Cinema source: %+v", s)
	}
	if s := byName["sky-uk-factual-plus-one"]; s.URL != "https://awk.epgsky.com/hawk/linear/schedule/{date}/3760,5245,5452,3592" || s.Days != 3 {
		t.Errorf("unexpected Sky factual +1 source: %+v", s)
	}
	for _, sportsName := range []string{"bein-mena", "sky-uk", "tnt-uk", "movistar-laliga", "movistar-dazn-laliga", "movistar-laliga-hdr"} {
		if s, ok := byName[sportsName]; !ok || s.Fallback {
			t.Errorf("sports source %s = %#v (ok=%v)", sportsName, s, ok)
		}
	}
}

func TestSportsGuideConfigRejectsUnsafeSources(t *testing.T) {
	base := Config{
		DatabaseURLFile: "/x", HTTPRequestTimeout: 30 * time.Second,
		Temporal: TemporalConfig{HostPort: "h:1", Namespace: "n", TaskQueue: "q"},
		Sources:  []SourceConfig{{Name: "bbc", Broadcaster: "BBC", URL: "https://www.bbc.com/x"}},
	}
	for name, source := range map[string]SportsGuideSourceConfig{
		"http":      {Name: "a", Kind: "bein", URL: "http://x.example/{date}", Regions: []string{"AR"}},
		"no date":   {Name: "a", Kind: "bein", URL: "https://x.example/", Regions: []string{"AR"}},
		"kind":      {Name: "a", Kind: "rss", URL: "https://x.example/{date}", Regions: []string{"AR"}},
		"regions":   {Name: "a", Kind: "bein", URL: "https://x.example/{date}"},
		"region":    {Name: "a", Kind: "bein", URL: "https://x.example/{date}", Regions: []string{"A R"}},
		"days":      {Name: "a", Kind: "bein", URL: "https://x.example/{date}", Regions: []string{"AR"}, Days: 9},
		"timezone":  {Name: "a", Kind: "bein", URL: "https://x.example/{date}", Regions: []string{"AR"}, Timezone: "Mars/Base"},
		"user info": {Name: "a", Kind: "bein", URL: "https://u:p@x.example/{date}", Regions: []string{"AR"}},
	} {
		cfg := base
		cfg.SportsGuideSources = []SportsGuideSourceConfig{source}
		if err := cfg.Validate(); err == nil {
			t.Errorf("%s: accepted %#v", name, source)
		}
	}
}

func TestMovistarListingsCrossMidnightAndVerifyTheirEdition(t *testing.T) {
	loc, err := time.LoadLocation("Europe/Madrid")
	if err != nil {
		t.Fatal(err)
	}
	day := time.Date(2026, 12, 6, 0, 0, 0, 0, loc)
	row := func(title, clock string) string {
		return fmt.Sprintf(`<li class="title">%s</li></ul></li><li class="time">%s</li>`, title, clock)
	}
	html := `<script type="application/ld+json">{"@type":"ItemList","name":"Programación de M+ LALIGA","url":"https://www.movistarplus.es/programacion-tv/mliga/2026-12-06"}</script>` +
		row("LALIGA EA SPORTS (T26/27): Athletic Club - Real Madrid", "21:00") + row("Postpartido", "23:00") + row("Resumen", "00:16")
	got, err := parseMovistarGuide([]byte(html), day, "M+ LALIGA")
	if err != nil || len(got) != 3 {
		t.Fatalf("listings %v: %v", got, err)
	}
	if p := got[0]; p.Title != "Athletic Club vs Real Madrid" || p.Live || p.Competition != "LALIGA EA SPORTS" ||
		p.StartAt.Hour() != 20 || p.EndAt.Hour() != 22 {
		t.Fatalf("match = %#v", p)
	}
	if got[2].StartAt.In(loc).Day() != 7 || !got[1].EndAt.Equal(got[2].StartAt) || !got[2].EndAt.IsZero() {
		t.Fatal(got)
	}
	for _, channel := range []string{"DAZN LALIGA", "M+ LALIGA HDR"} {
		if _, err := parseMovistarGuide([]byte(html), day, channel); err == nil {
			t.Fatal("accepted the wrong feed", channel)
		}
	}
	if _, err := parseMovistarGuide([]byte(html), day.AddDate(0, 0, 1), "M+ LALIGA"); err == nil {
		t.Fatal("accepted the wrong day")
	}
}

func TestMovistarWarnerTVStitchesDatedListings(t *testing.T) {
	// Split the published overnight sequence at 04:10 to exercise the daily page boundary.
	pages := map[string]string{
		"2026-12-14": `<li class="title">Alcatraz (T1): Ep.10 Clarence Montgomery</li></ul></li><li class="time">23:40</li>
			<li class="title"> Redención</li></ul></li><li class="time">00:30</li>`,
		"2026-12-15": `<li class="title"> Redención</li></ul></li><li class="time">04:10</li>
			<li class="title"> Ghost Rider: Espíritu de venganza</li></ul></li><li class="time">05:40</li>`,
	}
	const metadata = `<script type="application/ld+json">{"@type":"ItemList","name":"Programación de %s","url":"https://www.movistarplus.es/programacion-tv/tnt/%s"}</script>`
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		date := strings.TrimPrefix(r.URL.Path, "/tnt/")
		if rows, ok := pages[date]; ok {
			fmt.Fprintf(w, metadata, "Warner TV", date)
			fmt.Fprint(w, rows)
			return
		}
		http.NotFound(w, r)
	}))
	defer server.Close()
	madrid, err := time.LoadLocation("Europe/Madrid")
	if err != nil {
		t.Fatal(err)
	}
	day := time.Date(2026, 12, 14, 0, 0, 0, 0, madrid)
	source := SportsGuideSourceConfig{Kind: "movistar", Fallback: true, Channel: "Warner TV", location: madrid, URL: server.URL + "/tnt/{date}", Days: 2}
	rows, err := fetchSportsGuide(t.Context(), server.Client(), source, day)
	if err != nil || len(rows) != 3 {
		t.Fatalf("listings = %+v, err = %v", rows, err)
	}
	for i, want := range []struct{ title, start, end string }{
		{"Alcatraz (T1): Ep.10 Clarence Montgomery", "2026-12-14T22:40:00Z", "2026-12-14T23:30:00Z"},
		{"Redención", "2026-12-14T23:30:00Z", "2026-12-15T03:10:00Z"},
		{"Redención", "2026-12-15T03:10:00Z", "2026-12-15T04:40:00Z"},
	} {
		row := rows[i]
		if row.ChannelName != source.Channel || row.Title != want.title || row.StartAt.Format(time.RFC3339) != want.start || row.EndAt.Format(time.RFC3339) != want.end {
			t.Errorf("listing %d = %+v, want %+v on %s", i, row, want, source.Channel)
		}
	}
	wrongEdition := fmt.Sprintf(metadata, "TNT", "2026-12-14") + pages["2026-12-14"]
	if _, err := parseMovistarListings([]byte(wrongEdition), day, source.Channel, false); err == nil {
		t.Fatal("accepted TNT metadata for Warner TV")
	}
}

func TestSkyGuideKeepsLiveGamesDistinctFromHighlights(t *testing.T) {
	const data = `{"date":"20261206","schedule":[
		{"sid":"4002","events":[{"st":1796572800,"d":12600,"t":"Live PL: Spurs v Arsenal"}]},
		{"sid":"4010","events":[{"st":1796598000,"d":1800,"t":"PL: Spurs v Arsenal Highlights"}]},
		{"sid":"1289","events":[{"st":1796569800,"d":7500,"t":"Live LALIGA: Athletic Club v Real Madrid"}]},
		{"sid":"1290","events":[{"st":1796571000,"d":900,"t":"LALIGA Match Highlights: Valencia v Osasuna"}]}]}`
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Accept") != "application/json" {
			http.Error(w, "requires JSON", http.StatusNotAcceptable)
			return
		}
		if r.URL.Path != "/20261206" {
			http.NotFound(w, r)
			return
		}
		fmt.Fprint(w, data)
	}))
	defer server.Close()
	rows, err := fetchSportsGuide(t.Context(), server.Client(), SportsGuideSourceConfig{Kind: "sky-uk", URL: server.URL + "/{date}", Days: 1}, time.Date(2026, 12, 6, 16, 0, 0, 0, time.UTC))
	if err != nil || len(rows) != 4 {
		t.Fatalf("got %v, %v", rows, err)
	}
	byChannel := make(map[string]SportsGuideProgramme)
	for _, row := range rows {
		byChannel[row.ChannelName] = row
	}
	sky, premier := byChannel["Sky Sports Main Event"], byChannel["Premier Sports 1"]
	if sky.Title != "Spurs v Arsenal" || !sky.Live || !premier.Live || premier.Competition != "LALIGA EA SPORTS" ||
		premier.EndAt.Sub(premier.StartAt) != 125*time.Minute || byChannel["Premier Sports 2"].Live || byChannel["Sky Sports Premier League"].Live {
		t.Fatalf("unexpected listings: %+v", rows)
	}
	if _, err := parseSkySportsGuide([]byte(data), "20261207", nil); err == nil {
		t.Fatal("accepted a different day's listings")
	}
	if _, err := parseSkySportsGuide([]byte(strings.Replace(data, "1289", "9999", 1)), "20261206", nil); err == nil {
		t.Fatal("accepted an incomplete UK lineup")
	}
}

func TestTNTGuideUsesTheScheduledEdition(t *testing.T) {
	cfg := fixtureWorkerConfig(t)
	var source SportsGuideSourceConfig
	for _, s := range cfg.SportsGuideSources {
		if s.Name == "tnt-uk" {
			source = s
		}
	}
	const payload = `{"date":"20261208","schedule":[
		{"sid":"3625","events":[{"st":1796756400,"d":9000,"t":"Live UCL: Aston Villa v PSG"}]},
		{"sid":"3627","events":[{"st":1796756400,"d":9000,"t":"Live UCL: Man United v RB Leipzig"}]},
		{"sid":"3629","events":[{"st":1796756400,"d":9000,"t":"Live: UCL Goals Show Xtra"}]},
		{"sid":"4040","events":[{"st":1796756400,"d":9000,"t":"UCL: Celtic v Barcelona"}]}]}`
	rows, err := parseSkySportsGuide([]byte(payload), "20261208", source.Services)
	if err != nil || len(rows) != 4 || rows[0].ChannelName != "TNT Sports 1" || rows[1].ChannelName != "TNT Sports 2" ||
		rows[0].Competition != "UEFA Champions League" || !rows[0].Live || !rows[1].Live || rows[2].Live || rows[3].Live {
		t.Fatalf("TNT schedule: %+v, %v", rows, err)
	}
}

func TestSkyUKFallbackDatedSchedules(t *testing.T) {
	byName := make(map[string]SportsGuideSourceConfig)
	for _, source := range fixtureWorkerConfig(t).SportsGuideSources {
		byName[source.Name] = source
	}
	type listing struct {
		title, start string
		minutes      int
	}
	// One airing per service from Sky's dated responses, with UTC start times.
	for _, tc := range []struct {
		source, date, payload string
		want                  map[string]listing
	}{
		{
			source: "sky-uk-religion",
			payload: `{"date":"20261208","schedule":[
			{"sid":"3105","events":[{"st":1796734800,"d":1800,"t":"Andrew's Classics"}]},
			{"sid":"5541","events":[{"st":1796734800,"d":1800,"t":"Reflections"}]},
			{"sid":"3392","events":[{"st":1796734800,"d":7200,"t":"FWC Music"}]}]}`,
			date: "20261208",
			want: map[string]listing{
				"GOD Channel": {"Andrew's Classics", "13:00", 30},
				"Daystar":     {"Reflections", "13:00", 30},
				"Son Life":    {"FWC Music", "13:00", 120},
			},
		},
		{
			source: "sky-uk-lifestyle-music",
			payload: `{"date":"20261209","schedule":[
			{"sid":"1169","events":[{"st":1796814000,"d":7200,"t":"Storage4Crafts Craft Room..."}]},
			{"sid":"3831","events":[{"st":1796814000,"d":1800,"t":"Judge Judy"}]}]}`,
			date: "20261209",
			want: map[string]listing{
				"Hobby Maker": {"Storage4Crafts Craft Room...", "11:00", 120},
				"MTV":         {"Judge Judy", "11:00", 30},
			},
		},
		{
			source: "sky-uk-cinema",
			payload: `{"date":"20261211","schedule":[
			{"sid":"4033","events":[{"st":1796991900,"d":6600,"t":"Sing"}]},
			{"sid":"4018","events":[{"st":1796986500,"d":7200,"t":"The BFG"}]},
			{"sid":"4062","events":[{"st":1796988900,"d":7500,"t":"Mr. & Mrs. Smith"}]}]}`,
			date: "20261211",
			want: map[string]listing{
				"Sky Cinema Animation": {"Sing", "12:25", 110},
				"Sky Cinema Family":    {"The BFG", "10:55", 120},
				"Sky Cinema Thriller":  {"Mr. & Mrs. Smith", "11:35", 125},
			},
		},
		{
			source: "sky-uk-factual-plus-one",
			payload: `{"date":"20261213","schedule":[
			{"sid":"3760","events":[{"st":1797159600,"d":3600,"t":"Concorde: The Final Flight"}]},
			{"sid":"5245","events":[{"st":1797161400,"d":1800,"t":"Shed And Buried"}]},
			{"sid":"5452","events":[{"st":1797156000,"d":3600,"t":"Broken Trust"}]},
			{"sid":"3592","events":[{"st":1797157800,"d":5400,"t":"The Great British Bake Off: The Great Christmas Bake Off"}]}]}`,
			date: "20261213",
			want: map[string]listing{
				"Discovery History +1":       {"Concorde: The Final Flight", "11:00", 60},
				"Discovery Turbo +1":         {"Shed And Buried", "11:30", 30},
				"Investigation Discovery +1": {"Broken Trust", "10:00", 60},
				"Food Network +1":            {"The Great British Bake Off: The Great Christmas Bake Off", "10:30", 90},
			},
		},
	} {
		t.Run(tc.source, func(t *testing.T) {
			source := byName[tc.source]
			rows, err := parseSkyGuide([]byte(tc.payload), tc.date, source.Services, !source.Fallback)
			if err != nil || len(rows) != len(tc.want) {
				t.Fatalf("parsed %d listings, want %d: %v", len(rows), len(tc.want), err)
			}
			for _, row := range rows {
				want := tc.want[row.ChannelName]
				if row.Title != want.title || row.StartAt.UTC().Format("20060102 15:04:05") != tc.date+" "+want.start+":00" ||
					row.EndAt.Sub(row.StartAt) != time.Duration(want.minutes)*time.Minute || row.Live || row.Competition != "" {
					t.Errorf("parsed %+v, want %+v on %s", row, want, tc.date)
				}
			}
		})
	}
}

func TestSportsGuideConfigRejectsDuplicateAndUnsafeFallbackSources(t *testing.T) {
	base := Config{
		DatabaseURLFile: "/x", HTTPRequestTimeout: 30 * time.Second,
		Temporal: TemporalConfig{HostPort: "h:1", Namespace: "n", TaskQueue: "q"},
		Sources:  []SourceConfig{{Name: "bbc", Broadcaster: "BBC", URL: "https://www.bbc.com/x"}},
	}
	for name, sources := range map[string][]SportsGuideSourceConfig{
		"fallback bein": {
			{Name: "a", Kind: "bein", Fallback: true, URL: "https://x.example/{date}", Regions: []string{"AR"}},
		},
		"fallback sky without services": {
			{Name: "a", Kind: "sky-uk", Fallback: true, URL: "https://awk.epgsky.com/{date}/3020", Regions: []string{"UK"}},
		},
		"duplicate channel in sky services": {
			{Name: "a", Kind: "sky-uk", Fallback: true, URL: "https://awk.epgsky.com/{date}/4066,2201", Regions: []string{"UK"},
				Services: map[string]string{"4066": "Sky Witness", "2201": "sky witness"}},
		},
		"duplicate sid on same publisher host": {
			{Name: "a", Kind: "sky-uk", URL: "https://awk.epgsky.com/{date}/4002,4010,1289,1290", Regions: []string{"UK"}},
			{Name: "b", Kind: "sky-uk", Fallback: true, URL: "https://awk.epgsky.com/{date}/4002", Regions: []string{"UK"},
				Services: map[string]string{"4002": "Duplicate"}},
		},
		"services on movistar": {
			{Name: "a", Kind: "movistar", Fallback: true, Channel: "TCM", URL: "https://www.movistarplus.es/{date}", Regions: []string{"ES"},
				Services: map[string]string{"1": "TCM"}},
		},
	} {
		cfg := base
		cfg.SportsGuideSources = sources
		if err := cfg.Validate(); err == nil {
			t.Errorf("%s: accepted %#v", name, sources)
		}
	}
	// Distinct publisher hosts keep independent service ID spaces.
	distinct := base
	distinct.SportsGuideSources = []SportsGuideSourceConfig{
		{Name: "pub-a", Kind: "sky-uk", Fallback: true, URL: "https://a.example/{date}/1023", Regions: []string{"UK"},
			Services: map[string]string{"1023": "Al Jazeera English"}},
		{Name: "pub-b", Kind: "sky-uk", Fallback: true, URL: "https://b.example/{date}/1023", Regions: []string{"IE"},
			Services: map[string]string{"1023": "Publisher B Channel"}},
	}
	if err := distinct.Validate(); err != nil {
		t.Fatalf("distinct publisher hosts rejected: %v", err)
	}
}

func TestFallbackGuidesKeepTitlesIntactAndOutOfSportsInference(t *testing.T) {
	const skyPayload = `{"date":"20261207","schedule":[
		{"sid":"3020","events":[{"st":1796623200,"d":3600,"t":"Live House of Commons"},{"st":1796626800,"d":3600,"t":"Scottish Parliament - Prison Service Culture Report"}]},
		{"sid":"6534","events":[{"st":1796623200,"d":7200,"t":"Live PL: Spurs v Arsenal"},{"st":1796630400,"d":3600,"t":"Sherlock Holmes - The Master Blackmailer"}]}]}`
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/20261207" {
			http.NotFound(w, r)
			return
		}
		fmt.Fprint(w, skyPayload)
	}))
	defer server.Close()
	activities := sportsGuideTestDB(t)
	activities.HTTPClient = server.Client()
	activities.Now = func() time.Time { return time.Date(2026, 12, 7, 10, 0, 0, 0, time.UTC) }
	london, err := time.LoadLocation("Europe/London")
	if err != nil {
		t.Fatal(err)
	}
	activities.SportsGuideSources = map[string]SportsGuideSourceConfig{
		"sky-uk-sample": {
			Name: "sky-uk-sample", Kind: "sky-uk", Fallback: true, URL: server.URL + "/{date}",
			Days: 1, Regions: []string{"UK"}, location: london,
			Services: map[string]string{"3020": "BBC Parliament", "6534": "ITV 4"},
		},
	}
	if err := activities.SyncSportsGuide(t.Context(), SportsGuideInput{Source: "sky-uk-sample"}); err != nil {
		t.Fatal(err)
	}
	rows, err := activities.DB.Query(`SELECT channel_name, title, competition, live, fallback FROM sports_guide_programmes WHERE source='sky-uk-sample' ORDER BY channel_name, start_at`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var got []string
	for rows.Next() {
		var ch, title, comp string
		var live, fallback bool
		if err := rows.Scan(&ch, &title, &comp, &live, &fallback); err != nil {
			t.Fatal(err)
		}
		if live || comp != "" || !fallback {
			t.Fatalf("unexpected sports metadata on fallback row: ch=%q title=%q comp=%q live=%v fallback=%v", ch, title, comp, live, fallback)
		}
		got = append(got, ch+"|"+title)
	}
	want := []string{
		"BBC Parliament|Live House of Commons",
		"BBC Parliament|Scottish Parliament - Prison Service Culture Report",
		"ITV 4|Live PL: Spurs v Arsenal",
		"ITV 4|Sherlock Holmes - The Master Blackmailer",
	}
	if strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Fatalf("stored rows =\n%s\nwant\n%s", strings.Join(got, "\n"), strings.Join(want, "\n"))
	}
	if _, err := parseSkyGuide([]byte(skyPayload), "20261207", nil, false); err == nil {
		t.Fatal("fallback Sky parse accepted empty services")
	}

	madrid, err := time.LoadLocation("Europe/Madrid")
	if err != nil {
		t.Fatal(err)
	}
	day := time.Date(2026, 12, 7, 0, 0, 0, 0, madrid)
	movHTML := `<script type="application/ld+json">{"@type":"ItemList","name":"Programación de LA 1","url":"https://www.movistarplus.es/programacion-tv/tve/2026-12-07"}</script>` +
		`<li class="title">LALIGA EA SPORTS (T26/27): Athletic Club - Real Madrid</li></ul></li><li class="time">21:00</li>` +
		`<li class="title">Telediario 2 - Edición especial</li></ul></li><li class="time">23:00</li>`
	movRows, err := parseMovistarListings([]byte(movHTML), day, "La 1", false)
	if err != nil || len(movRows) != 2 {
		t.Fatalf("movistar fallback = %+v, %v", movRows, err)
	}
	if movRows[0].Title != "LALIGA EA SPORTS (T26/27): Athletic Club - Real Madrid" || movRows[0].Competition != "" || movRows[0].Live {
		t.Fatalf("movistar fallback rewrote sports title: %+v", movRows[0])
	}
}

func TestConfiguredFallbackGuideSourcesLive(t *testing.T) {
	if os.Getenv("OPENIPTV_LIVE_GUIDE_TEST") != "1" {
		t.Skip("live public broadcaster guide test is opt-in")
	}
	client := &http.Client{Timeout: 30 * time.Second}
	now := time.Now().UTC()
	for _, source := range fixtureWorkerConfig(t).SportsGuideSources {
		if !source.Fallback {
			continue
		}
		t.Run(source.Name, func(t *testing.T) {
			rows, err := fetchSportsGuide(t.Context(), client, source, now)
			if err != nil {
				t.Fatal(err)
			}
			if len(rows) == 0 {
				t.Fatal("source returned no programmes")
			}
			channels := make(map[string]int)
			for _, row := range rows {
				if row.Live || row.Competition != "" {
					t.Fatalf("fallback row carried sports metadata: %+v", row)
				}
				if !row.EndAt.After(row.StartAt) {
					t.Fatalf("invalid window: %+v", row)
				}
				channels[row.ChannelName]++
			}
			t.Logf("parsed %d programmes across %v", len(rows), channels)
		})
	}
}
