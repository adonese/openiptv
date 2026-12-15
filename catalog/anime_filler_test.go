package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/mock"
	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/api/serviceerror"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/mocks"
	"gopkg.in/yaml.v3"

	"openiptv/server/iptv-catalog/internal/myanimelist"
)

// Rebuild the offline parser cases with python3 testdata/anime_filler/generate.py.
func animeFixture(t *testing.T, name string) []byte {
	t.Helper()
	data, err := os.ReadFile(filepath.Join("testdata", "anime_filler", name))
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func TestAnimeFillerParsesFribbMapping(t *testing.T) {
	mappings, err := parseFribbAnimeList(animeFixture(t, "fribb-anime-list.json"))
	if err != nil {
		t.Fatal(err)
	}
	byMAL := make(map[int64]animeMapping)
	for _, mapping := range mappings {
		byMAL[mapping.MALID] = mapping
	}
	if onePiece := byMAL[21]; onePiece.TMDBID != 37854 || onePiece.TMDBSeason != nil || onePiece.Type != "TV" {
		t.Fatalf("One Piece mapping = %#v", onePiece)
	}
	if bleach := byMAL[269]; bleach.TMDBID != 30984 || bleach.TMDBSeason == nil || *bleach.TMDBSeason != 1 {
		t.Fatalf("Bleach mapping = %#v", bleach)
	}
	if part := byMAL[53998]; part.TMDBSeason == nil || *part.TMDBSeason != 2 || part.TMDBOffset != 13 {
		t.Fatalf("Bleach TYBW part 2 mapping = %#v", part)
	}
	for _, mapping := range mappings {
		if mapping.Type == "MOVIE" || mapping.MALID <= 0 || mapping.TMDBID <= 0 {
			t.Fatalf("unexpected mapping kept: %#v", mapping)
		}
	}
	if _, err := parseFribbAnimeList([]byte(`[{"mal_id": 1, "themoviedb_id": {"movie": [5]}}]`)); err == nil {
		t.Fatal("a list without TMDB shows must not replace the mapping")
	}
}

func TestAnimeFillerParsesAnimeFillerListAndMatchesTitles(t *testing.T) {
	shows := parseAnimeFillerShows(animeFixture(t, "afl-shows-index.html"))
	if len(shows) != 372 {
		t.Fatalf("shows = %d", len(shows))
	}
	cases := []struct {
		titles []string
		slug   string
	}{
		// "One Pace (One Piece)" names One Piece only in parentheses.
		{[]string{"One Piece", "OP", "One Piece"}, "one-piece"},
		{[]string{"Shingeki no Kyojin", "Attack on Titan"}, "attack-titan"},
		{[]string{"Hunter x Hunter"}, "hunter-x-hunter-1999"},
		{[]string{"Hunter x Hunter (2011)"}, "hunter-x-hunter"},
		{[]string{"Naruto: Shippuuden", "Naruto Shippuden"}, "naruto-shippuden"},
		{[]string{"Bleach: Sennen Kessen-hen"}, "bleach-thousand-year-blood-war"},
		{[]string{"Meitantei Conan", "Case Closed", "Detective Conan"}, "detective-conan"},
		{[]string{"Some Unknown Show"}, ""},
	}
	for _, test := range cases {
		slug, ok := matchAnimeFillerShow(shows, test.titles)
		if slug != test.slug || ok != (test.slug != "") {
			t.Errorf("match %q = %q %t, want %q", test.titles, slug, ok, test.slug)
		}
	}
	// Two shows with the same name are a miss, never a guess.
	duplicate := append(append([]animeFillerShow(nil), shows...), animeFillerShow{Slug: "one-piece-copy", Name: "ONE PIECE"})
	if slug, ok := matchAnimeFillerShow(duplicate, []string{"One Piece"}); ok {
		t.Fatalf("ambiguous title matched %q", slug)
	}

	episodes := parseAnimeFillerEpisodes(animeFixture(t, "afl-one-piece.html"))
	if len(episodes) != 110 {
		t.Fatalf("AnimeFillerList episodes = %d", len(episodes))
	}
	kinds := make(map[int]animeSourceEpisode)
	counts := make(map[string]int)
	for _, episode := range episodes {
		kinds[episode.Number] = episode
		counts[episode.Kind]++
	}
	if kinds[1].Kind != AnimeFillerCanon || kinds[1].Aired != "1999-10-20" || kinds[45].Kind != AnimeFillerMixed ||
		kinds[50].Kind != AnimeFillerAnimeCanon || kinds[54].Kind != AnimeFillerFiller || kinds[102].Kind != AnimeFillerFiller {
		t.Fatalf("AnimeFillerList kinds = %#v %#v %#v %#v", kinds[1], kinds[45], kinds[50], kinds[54])
	}
	if counts[AnimeFillerFiller] != 10 || counts[AnimeFillerMixed] != 7 || counts[AnimeFillerAnimeCanon] != 3 {
		t.Fatalf("AnimeFillerList counts = %#v", counts)
	}
}

func TestAnimeFillerParsesMyAnimeListPagesAndJikan(t *testing.T) {
	first, titles := myanimelist.ParseHTMLEpisodePage(animeFixture(t, "mal-one-piece-episode-p1.html"))
	second, _ := myanimelist.ParseHTMLEpisodePage(animeFixture(t, "mal-one-piece-episode-offset100.html"))
	if len(first) != 100 || len(second) != 20 {
		t.Fatalf("MyAnimeList rows = %d, %d", len(first), len(second))
	}
	merged := myanimelist.MergeEpisodes(first, second)
	byNumber := make(map[int]animeSourceEpisode)
	fillers := 0
	for _, episode := range merged {
		byNumber[episode.Number] = episode
		if episode.Kind == AnimeFillerFiller {
			fillers++
		}
	}
	if byNumber[1].Kind != AnimeFillerCanon || byNumber[1].Aired != "1999-10-20" ||
		byNumber[50].Kind != AnimeFillerFiller || byNumber[102].Kind != AnimeFillerFiller || len(merged) != 120 {
		t.Fatalf("MyAnimeList episodes = %#v %#v %#v", byNumber[1], byNumber[50], byNumber[102])
	}
	if fillers != 12 { // 50, 51, 54-60, 98, 99, 102
		t.Fatalf("MyAnimeList fillers in 1-120 = %d", fillers)
	}
	if !reflect.DeepEqual(titles, []string{"One Piece", "OP"}) {
		t.Fatalf("MyAnimeList titles = %q", titles)
	}

	jikanTitles, err := myanimelist.ParseJikanTitles(animeFixture(t, "jikan-anime-21.json"))
	if err != nil || !reflect.DeepEqual(jikanTitles, []string{"One Piece", "OP"}) {
		t.Fatalf("Jikan titles = %q err=%v", jikanTitles, err)
	}
	page, next, err := myanimelist.ParseJikanEpisodePage(animeFixture(t, "jikan-21-episodes-p1.json"))
	if err != nil || !next || len(page) != 19 || page[0].Number != 44 || page[0].Aired != "2000-10-11" ||
		page[10].Number != 54 || page[10].Kind != AnimeFillerFiller {
		t.Fatalf("Jikan page = %#v next=%t err=%v", page, next, err)
	}
	recap, _, err := myanimelist.ParseJikanEpisodePage([]byte(`{"pagination":{"has_next_page":false},"data":[
		{"mal_id":5,"aired":"2001-01-01T00:00:00+09:00","filler":true,"recap":true},
		{"mal_id":0,"aired":null,"filler":false,"recap":false}]}`))
	if err != nil || len(recap) != 1 || recap[0].Kind != AnimeFillerRecap || recap[0].Aired != "2001-01-01" {
		t.Fatalf("Jikan recap = %#v err=%v", recap, err)
	}
}

func TestAnimeFillerAniSkipKeepsOnlyMatchingEpisodeLengths(t *testing.T) {
	intervals, err := parseAniSkip(animeFixture(t, "aniskip-21-300.json"))
	if err != nil || len(intervals) != 2 {
		t.Fatalf("AniSkip intervals = %#v err=%v", intervals, err)
	}
	if intervals[0].Type != MediaSegmentIntro || intervals[0].StartMS != 14_913 || intervals[0].EndMS != 161_003 ||
		intervals[1].Type != MediaSegmentRecap || intervals[1].EpisodeLengthMS != 1_437_333 {
		t.Fatalf("AniSkip intervals = %#v", intervals)
	}
	if segments := aniSkipSegments(intervals, 1_420_000); len(segments) != 2 {
		t.Fatalf("segments within 3%% = %#v", segments)
	}
	// 1400s is 1.4% shorter than 1420s but 2.9% longer than 1360s; 1437s is
	// 5.7% longer, so only the opening survives.
	if segments := aniSkipSegments(intervals, 1_360_000); len(segments) != 1 || segments[0].Type != MediaSegmentIntro {
		t.Fatalf("segments for a shorter file = %#v", segments)
	}
	if segments := aniSkipSegments(intervals, 0); len(segments) != 2 {
		t.Fatalf("segments with unknown duration = %#v", segments)
	}
	if missing, err := parseAniSkip([]byte(`{"found":false,"results":[]}`)); err != nil || missing != nil {
		t.Fatalf("missing AniSkip result = %#v err=%v", missing, err)
	}
	mixed, _ := parseAniSkip([]byte(`{"found":true,"results":[{"interval":{"startTime":1,"endTime":90},"skipType":"mixed-op","episodeLength":1400}]}`))
	if len(mixed) != 0 {
		t.Fatalf("mixed-op kept: %#v", mixed)
	}
}

func TestAnimeFillerAgreementRule(t *testing.T) {
	both := []string{AnimeSourceAnimeFillerList, AnimeSourceMyAnimeList}
	cases := []struct {
		afl, mal  string
		kind      string
		skippable bool
		sources   []string
	}{
		{AnimeFillerFiller, AnimeFillerFiller, AnimeFillerFiller, true, both},
		{AnimeFillerFiller, AnimeFillerRecap, AnimeFillerRecap, true, both},
		{AnimeFillerRecap, AnimeFillerRecap, AnimeFillerRecap, true, both},
		{AnimeFillerMixed, AnimeFillerFiller, AnimeFillerMixed, false, both},
		{AnimeFillerAnimeCanon, AnimeFillerFiller, AnimeFillerAnimeCanon, false, both},
		{AnimeFillerCanon, AnimeFillerCanon, AnimeFillerCanon, false, both},
		{AnimeFillerCanon, AnimeFillerFiller, AnimeFillerCanon, false, both},
		{AnimeFillerFiller, AnimeFillerCanon, AnimeFillerFiller, false, both},
		{AnimeFillerCanon, AnimeFillerRecap, AnimeFillerCanon, false, both},
		{AnimeFillerFiller, "", AnimeFillerFiller, false, []string{AnimeSourceAnimeFillerList}},
		{"", AnimeFillerFiller, AnimeFillerFiller, false, []string{AnimeSourceMyAnimeList}},
		{"", AnimeFillerRecap, AnimeFillerRecap, false, []string{AnimeSourceMyAnimeList}},
	}
	for _, test := range cases {
		kind, skippable, sources, ok := combineAnimeFillerKinds(test.afl, test.mal)
		if !ok || kind != test.kind || skippable != test.skippable || !reflect.DeepEqual(sources, test.sources) {
			t.Errorf("combine(%q, %q) = %q %t %q", test.afl, test.mal, kind, skippable, sources)
		}
	}
	if _, _, _, ok := combineAnimeFillerKinds("", ""); ok {
		t.Fatal("no source produced a label")
	}
}

func animeSeason(number int, first int, count int, airDate func(episode int) string) *tmdbSeasonCache {
	season := &tmdbSeasonCache{SeasonNumber: number, Status: tmdbCacheFound}
	for episode := first; episode < first+count; episode++ {
		season.Episodes = append(season.Episodes, tmdbEpisodeCache{EpisodeNumber: episode, AirDate: airDate(episode)})
	}
	return season
}

func weeklyAirDate(start string) func(int) string {
	base, _ := time.Parse("2006-01-02", start)
	return func(number int) string { return base.AddDate(0, 0, 7*(number-1)).Format("2006-01-02") }
}

func TestAnimeFillerNumbersTMDBSeasonsForEachKindOfMapping(t *testing.T) {
	none := func(int) string { return "" }
	seasonTwo := 2
	whole := []animeMapping{{MALID: 21, TMDBID: 1, Type: "TV"}}
	// One Piece style: TMDB numbers season 2 from 62.
	absolute := map[int]*tmdbSeasonCache{2: animeSeason(2, 62, 16, none)}
	numbers, reason := animeSeasonNumbers(whole, 2, absolute, nil)
	if reason != "" || numbers[62] != (animeNumber{MALID: 21, Number: 62}) || len(numbers) != 16 {
		t.Fatalf("absolute numbers = %#v %q", numbers, reason)
	}
	// Restarting seasons add the earlier seasons' lengths.
	relative := map[int]*tmdbSeasonCache{1: animeSeason(1, 1, 26, none), 2: animeSeason(2, 1, 24, none)}
	numbers, _ = animeSeasonNumbers(whole, 2, relative, nil)
	if numbers[1] != (animeNumber{MALID: 21, Number: 27}) || numbers[24].Number != 50 {
		t.Fatalf("relative numbers = %#v", numbers)
	}
	// Without season 1 cached the summary supplies its length; without either
	// the season is not numbered.
	partial := map[int]*tmdbSeasonCache{2: animeSeason(2, 1, 24, none)}
	numbers, _ = animeSeasonNumbers(whole, 2, partial, []tmdbSeasonSummary{{SeasonNumber: 1, EpisodeCount: 26}})
	if numbers[1].Number != 27 {
		t.Fatalf("summary numbers = %#v", numbers)
	}
	if numbers, reason = animeSeasonNumbers(whole, 2, partial, nil); numbers != nil || reason == "" {
		t.Fatalf("unknown offsets numbered = %#v", numbers)
	}
	// Bleach TYBW: MyAnimeList splits TMDB season 2 into cours.
	scoped := []animeMapping{
		{MALID: 41467, TMDBSeason: &seasonTwo, Type: "TV"},
		{MALID: 53998, TMDBSeason: &seasonTwo, TMDBOffset: 13, Type: "TV"},
		{MALID: 269, TMDBSeason: new(int), Type: "TV"},
	}
	*scoped[2].TMDBSeason = 1
	numbers, _ = animeSeasonNumbers(scoped, 2, map[int]*tmdbSeasonCache{2: animeSeason(2, 1, 26, none)}, nil)
	if numbers[13] != (animeNumber{MALID: 41467, Number: 13}) || numbers[14] != (animeNumber{MALID: 53998, Number: 1}) {
		t.Fatalf("scoped numbers = %#v", numbers)
	}
	// Two whole-show TV entries for one TMDB show are ambiguous.
	ambiguous := append(append([]animeMapping(nil), whole...), animeMapping{MALID: 22, TMDBID: 1, Type: "TV"})
	if numbers, _ := animeSeasonNumbers(ambiguous, 2, absolute, nil); numbers != nil {
		t.Fatalf("ambiguous entries numbered = %#v", numbers)
	}
}

func TestAnimeFillerLabelsOnlySeasonsWhoseAirDatesAgree(t *testing.T) {
	dates := weeklyAirDate("2010-01-01")
	seasons := map[int]*tmdbSeasonCache{
		1: animeSeason(1, 1, 10, dates),
		// Season 2 is shifted by one episode against the sources: every date is a week off.
		2: animeSeason(2, 11, 10, func(number int) string { return dates(number + 1) }),
		3: animeSeason(3, 21, 2, dates),
	}
	whole := []animeMapping{{MALID: 7, TMDBID: 1, Type: "TV"}}
	numbering := map[int]map[int]animeNumber{}
	for season := 1; season <= 3; season++ {
		numbering[season], _ = animeSeasonNumbers(whole, season, seasons, nil)
	}
	rows := func(kind func(int) string) map[int]animeSourceEpisode {
		result := make(map[int]animeSourceEpisode)
		for number := 1; number <= 22; number++ {
			result[number] = animeSourceEpisode{Number: number, Kind: kind(number), Aired: dates(number)}
		}
		return result
	}
	filler := func(number int) string {
		if number%5 == 0 {
			return AnimeFillerFiller
		}
		return AnimeFillerCanon
	}
	sources := map[int64]*animeEntrySources{7: {mal: rows(filler), afl: rows(filler)}}
	var links []animeEpisodeLink
	for season, cache := range seasons {
		for index, episode := range cache.Episodes {
			links = append(links, animeEpisodeLink{
				EpisodeID: fmt.Sprintf("s%de%d", season, index+1), SeasonNumber: season, EpisodeNumber: index + 1,
				TMDBSeason: season, TMDBEpisode: episode.EpisodeNumber,
			})
		}
	}
	resolution := resolveAnimeLabels(links, numbering, seasons, sources)
	labelled := make(map[string]animeEpisodeLabel)
	for _, label := range resolution.Labels {
		labelled[label.EpisodeID] = label
	}
	if len(labelled) != 10 {
		t.Fatalf("labels = %#v reasons=%q", resolution.Labels, resolution.Reasons)
	}
	if label := labelled["s1e5"]; label.Kind != AnimeFillerFiller || !label.Skippable || label.AbsoluteNumber != 5 {
		t.Fatalf("season 1 filler = %#v", label)
	}
	if _, found := labelled["s2e1"]; found {
		t.Fatal("a shifted season was labelled")
	}
	if _, found := labelled["s3e1"]; found {
		t.Fatal("a season with only two comparable dates was labelled")
	}
	if !strings.Contains(strings.Join(resolution.Reasons, ";"), "season 2 MAL 7 myanimelist: 0 of 10") {
		t.Fatalf("reasons = %q", resolution.Reasons)
	}
	// One agreeing source alone is shown but never skippable.
	sources[7].afl = nil
	resolution = resolveAnimeLabels(links, numbering, seasons, sources)
	for _, label := range resolution.Labels {
		if label.Skippable || !reflect.DeepEqual(label.Sources, []string{AnimeSourceMyAnimeList}) {
			t.Fatalf("single-source label = %#v", label)
		}
	}
}

type memoryMyAnimeListRunner struct {
	result myanimelist.Result
	err    error
	calls  []string
}

func (r *memoryMyAnimeListRunner) Fetch(_ context.Context, id string, _ myanimelist.Input) (myanimelist.Result, error) {
	r.calls = append(r.calls, id)
	return r.result, r.err
}

func (*memoryMyAnimeListRunner) Close() {}

// animeSourceServer serves the sources fetched by the catalog.
type animeSourceServer struct {
	mal    memoryMyAnimeListRunner
	mu     sync.Mutex
	calls  []string
	server *httptest.Server
	fail   map[string]int
}

func newAnimeSourceServer(t *testing.T) *animeSourceServer {
	source := &animeSourceServer{fail: make(map[string]int)}
	files := map[string]string{
		"/fribb.json":               "fribb-anime-list.json",
		"/afl/shows":                "afl-shows-index.html",
		"/afl/shows/one-piece":      "afl-one-piece.html",
		"/aniskip/skip-times/21/54": "aniskip-21-300.json",
		"/aniskip/skip-times/21/55": "aniskip-21-300.json",
	}
	source.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		key := r.URL.Path
		source.mu.Lock()
		source.calls = append(source.calls, key)
		status := source.fail[key]
		source.mu.Unlock()
		if r.Header.Get("User-Agent") != animeFillerUserAgent {
			t.Errorf("request %s sent User-Agent %q", key, r.Header.Get("User-Agent"))
		}
		if strings.HasPrefix(key, "/aniskip/") && (r.URL.Query().Get("episodeLength") != "0" ||
			len(r.URL.Query()["types[]"]) != 3) {
			t.Errorf("AniSkip query = %s", r.URL.RawQuery)
		}
		if status != 0 {
			w.WriteHeader(status)
			return
		}
		name, found := files[key]
		if !found {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write(animeFixture(t, name))
	}))
	t.Cleanup(source.server.Close)
	return source
}

func (s *animeSourceServer) count(prefix string) int {
	s.mu.Lock()
	defer s.mu.Unlock()
	count := 0
	for _, call := range s.calls {
		if strings.HasPrefix(call, prefix) {
			count++
		}
	}
	return count
}

func newTestAnimePipeline(t *testing.T, store *Store, source *animeSourceServer, mutate ...func(*AnimeFillerConfig)) *AnimeFillerPipeline {
	t.Helper()
	config := AnimeFillerConfig{
		Enabled: true, MyAnimeListSource: MyAnimeListSourceJikan, AniSkip: true,
		RefreshInterval: 7 * 24 * time.Hour, RequestTimeout: 5 * time.Second,
	}
	for _, change := range mutate {
		change(&config)
	}
	pipeline, err := NewAnimeFillerPipeline(store, config)
	if err != nil || pipeline == nil {
		t.Fatalf("pipeline = %v err=%v", pipeline, err)
	}
	pipeline.malRunner.Close()
	pipeline.malRunner = &source.mal
	episodes, titles := myanimelist.ParseHTMLEpisodePage(animeFixture(t, "mal-one-piece-episode-p1.html"))
	source.mal.result = myanimelist.Result{Source: config.MyAnimeListSource, Episodes: episodes, Titles: titles, Pages: 2}
	base := source.server.URL
	pipeline.endpoints = animeFillerEndpoints{
		Fribb: base + "/fribb.json", AnimeFillerList: base + "/afl",
		AniSkip: base + "/aniskip",
	}
	for name := range animeSourceRequestSpacing {
		pipeline.gates[name] = &requestGate{}
	}
	return pipeline
}

// newAnimeCatalog builds a One Piece copy whose provider season 2 restarts at
// 1 and is linked to TMDB's absolutely numbered episodes 44-62, plus provider
// season 3 linked to TMDB episodes 63-65 whose TMDB air dates are a week off.
func newAnimeCatalog(t *testing.T) (*Store, Media, []Episode) {
	t.Helper()
	var specs []episodeMetadataEpisodeSpec
	for number := 1; number <= 19; number++ {
		duration := int64(1_420_000)
		if number == 12 {
			duration = 1_300_000
		}
		specs = append(specs, episodeMetadataEpisodeSpec{season: 2, number: number, name: fmt.Sprintf("Episode %d", number), durationMS: &duration})
	}
	for number := 1; number <= 3; number++ {
		specs = append(specs, episodeMetadataEpisodeSpec{season: 3, number: number, name: fmt.Sprintf("Episode %d", number)})
	}
	specs = append(specs, episodeMetadataEpisodeSpec{season: 4, number: 1, name: "Unlinked"})
	store, series, episodes := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "one-piece", name: "One Piece", tmdbID: "37854", episodes: specs,
	})
	aired := make(map[int]string)
	for _, row := range parseAnimeFillerEpisodes(animeFixture(t, "afl-one-piece.html")) {
		aired[row.Number] = row.Aired
	}
	now := time.Now().UTC()
	seasonCache := func(number, first, last int, shiftDays int) {
		cache := tmdbSeasonCache{
			TMDBID: 37854, SeasonNumber: number, Language: "en-US", Status: tmdbCacheFound,
			FetchedAt: now, ExpiresAt: now.Add(time.Hour),
		}
		for episode := first; episode <= last; episode++ {
			date, _ := time.Parse("2006-01-02", aired[episode])
			cache.Episodes = append(cache.Episodes, tmdbEpisodeCache{
				EpisodeNumber: episode, Name: fmt.Sprintf("TMDB %d", episode),
				AirDate: date.AddDate(0, 0, shiftDays).Format("2006-01-02"),
			})
		}
		if err := store.storeTMDBSeasonCache(t.Context(), cache); err != nil {
			t.Fatal(err)
		}
	}
	seasonCache(2, 44, 62, 0)
	seasonCache(3, 63, 70, 7)
	var links []episodeTMDBLink
	var seasonTwo, seasonThree []string
	for _, episode := range episodes[0] {
		link := episodeTMDBLink{
			EpisodeID: episode.ID, SeriesID: series[0].ID, SeasonNumber: episode.SeasonNumber,
			EpisodeNumber: episode.EpisodeNumber, TMDBID: 37854, Method: episodeMatchAbsolute,
			Confidence: 0.75, PreferredLanguage: "en-US", EpisodeSetSHA256: strings.Repeat("a", 64),
		}
		switch episode.SeasonNumber {
		case 2:
			link.TMDBSeason, link.TMDBEpisode = 2, 43+episode.EpisodeNumber
			seasonTwo = append(seasonTwo, episode.ID)
		case 3:
			link.TMDBSeason, link.TMDBEpisode = 3, 62+episode.EpisodeNumber
			seasonThree = append(seasonThree, episode.ID)
		default:
			continue
		}
		links = append(links, link)
	}
	if err := store.replaceEpisodeTMDBLinks(t.Context(), series[0].ID, 2, seasonTwo, links[:19], now); err != nil {
		t.Fatal(err)
	}
	if err := store.replaceEpisodeTMDBLinks(t.Context(), series[0].ID, 3, seasonThree, links[19:], now); err != nil {
		t.Fatal(err)
	}
	return store, series[0], episodes[0]
}

func runAnimeJobs(t *testing.T, store *Store, pipeline *AnimeFillerPipeline) []*WorkflowFailure {
	t.Helper()
	handlers := make(map[string]WorkflowHandler)
	for _, handler := range pipeline.Handlers() {
		handlers[handler.JobType()] = handler
	}
	var failures []*WorkflowFailure
	for range 20 {
		job, err := store.ClaimWorkflowJob(t.Context(), "test", []string{AnimeFillerWorkflowSource}, time.Minute, time.Now())
		if err != nil {
			t.Fatal(err)
		}
		if job == nil {
			return failures
		}
		failure := handlers[job.JobType].HandleWorkflowJob(t.Context(), *job)
		if failure == nil {
			if err := store.CompleteWorkflowJob(t.Context(), job.ID, job.LeaseOwner, job.LeaseToken, time.Now()); err != nil {
				t.Fatal(err)
			}
			continue
		}
		failures = append(failures, failure)
		failure.RetryAfter = 0
		failure.Deferred = false
		failure.Permanent = true
		if _, err := store.FailWorkflowJob(t.Context(), job.ID, job.LeaseOwner, job.LeaseToken, *failure, time.Now()); err != nil {
			t.Fatal(err)
		}
	}
	t.Fatal("anime jobs did not drain")
	return nil
}

func TestAnimeFillerPipelineLabelsCrossCheckedEpisodesAndAddsAniSkipSegments(t *testing.T) {
	store, series, episodes := newAnimeCatalog(t)
	source := newAnimeSourceServer(t)
	pipeline := newTestAnimePipeline(t, store, source)

	// Before the mapping exists, populating a series queues the sweep.
	if err := pipeline.EnqueueSeries(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	if failures := runAnimeJobs(t, store, pipeline); len(failures) != 0 {
		t.Fatalf("failures = %#v", failures)
	}
	if source.count("/fribb.json") != 1 || source.count("/afl/shows/one-piece") != 1 ||
		len(source.mal.calls) != 1 || source.count("/afl/shows") != 2 {
		t.Fatalf("source calls = %q", source.calls)
	}

	attached := append([]Episode(nil), episodes...)
	if err := store.AttachAnimeFillerLabels(t.Context(), attached); err != nil {
		t.Fatal(err)
	}
	byNumber := make(map[string]*EpisodeFiller)
	skippable := 0
	for _, episode := range attached {
		byNumber[fmt.Sprintf("S%dE%d", episode.SeasonNumber, episode.EpisodeNumber)] = episode.Filler
		if episode.Filler != nil && episode.Filler.Skippable {
			skippable++
		}
	}
	both := []string{AnimeSourceAnimeFillerList, AnimeSourceMyAnimeList}
	expect := map[string]EpisodeFiller{
		"S2E1":  {Kind: AnimeFillerCanon, Number: 44, Sources: both},
		"S2E2":  {Kind: AnimeFillerMixed, Number: 45, Sources: both},
		"S2E7":  {Kind: AnimeFillerAnimeCanon, Number: 50, Sources: both}, // MAL says filler
		"S2E11": {Kind: AnimeFillerFiller, Skippable: true, Number: 54, Sources: both},
		"S2E18": {Kind: AnimeFillerMixed, Number: 61, Sources: both},
	}
	for key, want := range expect {
		if got := byNumber[key]; got == nil || !reflect.DeepEqual(*got, want) {
			t.Errorf("%s filler = %#v, want %#v", key, got, want)
		}
	}
	if skippable != 7 {
		t.Fatalf("skippable episodes = %d", skippable)
	}
	for _, key := range []string{"S3E1", "S3E2", "S3E3", "S4E1"} {
		if byNumber[key] != nil {
			t.Fatalf("%s has a label from unvalidated numbering: %#v", key, byNumber[key])
		}
	}
	var status, reason string
	var labelled, skippableCount int
	if err := store.db.QueryRow(`
		SELECT status, reason, labelled_episodes, skippable_episodes FROM anime_series_status WHERE series_id=?
	`, series.ID).Scan(&status, &reason, &labelled, &skippableCount); err != nil {
		t.Fatal(err)
	}
	if status != animeSeriesLabelled || labelled != 19 || skippableCount != 7 || !strings.Contains(reason, "season 3") {
		t.Fatalf("status = %s %d %d %q", status, labelled, skippableCount, reason)
	}

	// AniSkip ran for every MyAnimeList-confirmed episode; 54 and 55 have
	// results, and episode 55's provider file is 8% shorter.
	if source.count("/aniskip/") != 19 {
		t.Fatalf("AniSkip calls = %d", source.count("/aniskip/"))
	}
	if err := store.AttachMediaSegments(t.Context(), attached); err != nil {
		t.Fatal(err)
	}
	segmentsByNumber := make(map[int][]MediaSegment)
	for _, episode := range attached {
		if episode.SeasonNumber == 2 {
			segmentsByNumber[43+episode.EpisodeNumber] = episode.Segments
		}
	}
	fiftyFour := segmentsByNumber[54]
	if len(fiftyFour) != 2 || fiftyFour[0].Type != MediaSegmentIntro || fiftyFour[0].Source != MediaSegmentSourceAniSkip ||
		fiftyFour[0].StartMS != 14_913 || fiftyFour[1].Type != MediaSegmentRecap || fiftyFour[0].Attribution != "AniSkip" {
		t.Fatalf("episode 54 segments = %#v", fiftyFour)
	}
	if len(segmentsByNumber[55]) != 0 || len(segmentsByNumber[44]) != 0 {
		t.Fatalf("segments for 55/44 = %#v %#v", segmentsByNumber[55], segmentsByNumber[44])
	}
	// SkipDB outranks AniSkip for the same type.
	target := episodes[10]
	if err := store.ReplaceMediaSegments(t.Context(), mediaSegmentIdentity{
		MediaID: target.ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID,
	}, MediaSegmentSourceSkipDB, []MediaSegment{{Type: MediaSegmentIntro, StartMS: 20_000, EndMS: 110_000}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	segments, err := store.MediaSegments(t.Context(), target.ID)
	if err != nil || len(segments) != 2 || segments[0].Source != MediaSegmentSourceSkipDB ||
		segments[1].Source != MediaSegmentSourceAniSkip {
		t.Fatalf("segment priority = %#v err=%v", segments, err)
	}

	// A second population within the refresh interval fetches nothing new.
	calls := len(source.calls)
	if err := pipeline.EnqueueSeries(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE workflow_jobs SET run_after=0 WHERE state='PENDING'`); err != nil {
		t.Fatal(err)
	}
	if failures := runAnimeJobs(t, store, pipeline); len(failures) != 0 || len(source.calls) != calls || len(source.mal.calls) != 1 {
		t.Fatalf("rerun failures=%#v calls=%q", failures, source.calls[calls:])
	}

	// If TMDB's dates stop agreeing (for example after TMDB renumbers), the
	// series loses every label and its AniSkip segments on the next run.
	if _, err := store.db.Exec(`UPDATE tmdb_tv_episodes SET air_date='1990-01-01' WHERE tmdb_id=37854`); err != nil {
		t.Fatal(err)
	}
	if failure := pipeline.processSeries(t.Context(), WorkflowJob{CreatedAt: time.Now()}, series.ID); failure != nil {
		t.Fatalf("rerun failure = %#v", failure)
	}
	if err := store.AttachAnimeFillerLabels(t.Context(), attached); err != nil {
		t.Fatal(err)
	}
	for _, episode := range attached {
		if episode.Filler != nil {
			t.Fatalf("label kept after validation failed: %#v", episode.Filler)
		}
	}
	if err := store.db.QueryRow(`SELECT status FROM anime_series_status WHERE series_id=?`, series.ID).Scan(&status); err != nil ||
		status != animeSeriesUnvalidated {
		t.Fatalf("status = %q err=%v", status, err)
	}
	segments, err = store.MediaSegments(t.Context(), target.ID)
	if err != nil || len(segments) != 1 || segments[0].Source != MediaSegmentSourceSkipDB {
		t.Fatalf("segments after validation failed = %#v err=%v", segments, err)
	}
}

func TestAnimeFillerServesLabelsOnEpisodeRoutesAndFeedItems(t *testing.T) {
	store, series, episodes := newAnimeCatalog(t)
	pipeline := newTestAnimePipeline(t, store, newAnimeSourceServer(t), func(config *AnimeFillerConfig) {
		config.AniSkip = false
	})
	if err := pipeline.EnqueueRefresh(t.Context()); err != nil {
		t.Fatal(err)
	}
	if failures := runAnimeJobs(t, store, pipeline); len(failures) != 0 {
		t.Fatalf("failures = %#v", failures)
	}
	service := NewService(Config{ReadToken: "read-token"}, store)
	defer service.Close()
	get := func(target string, into any) {
		t.Helper()
		recorder := httptest.NewRecorder()
		service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, target, ""))
		if recorder.Code != http.StatusOK {
			t.Fatalf("GET %s = %d %s", target, recorder.Code, recorder.Body.String())
		}
		if err := json.Unmarshal(recorder.Body.Bytes(), into); err != nil {
			t.Fatal(err)
		}
	}
	var list struct {
		Items []map[string]json.RawMessage `json:"items"`
	}
	get("/v1/media/"+series.ID+"/episodes", &list)
	fillers := map[string]string{}
	for _, item := range list.Items {
		var season, number int
		_ = json.Unmarshal(item["season_number"], &season)
		_ = json.Unmarshal(item["episode_number"], &number)
		if raw, found := item["filler"]; found {
			fillers[fmt.Sprintf("S%dE%d", season, number)] = string(raw)
		}
	}
	if fillers["S2E11"] != `{"kind":"FILLER","skippable":true,"number":54,"sources":["animefillerlist","myanimelist"]}` {
		t.Fatalf("episode list filler = %q", fillers["S2E11"])
	}
	if _, found := fillers["S3E1"]; found || len(fillers) != 19 {
		t.Fatalf("labelled episodes = %d %q", len(fillers), fillers)
	}
	var single map[string]json.RawMessage
	get("/v1/media/"+series.ID+"/episodes/"+episodes[6].ID, &single)
	if string(single["filler"]) != `{"kind":"ANIME_CANON","skippable":false,"number":50,"sources":["animefillerlist","myanimelist"]}` {
		t.Fatalf("single episode filler = %s", single["filler"])
	}

	episode := episodes[10]
	sections := []FeedSection{{Items: []FeedItem{{Episode: &episode}, {}}}}
	if err := attachFeedAnimeFiller(t.Context(), store.db, sections); err != nil {
		t.Fatal(err)
	}
	if filler := sections[0].Items[0].Episode.Filler; filler == nil || filler.Kind != AnimeFillerFiller || !filler.Skippable {
		t.Fatalf("feed episode filler = %#v", filler)
	}
	// A provider renumbering hides the label until it is resolved again.
	episode = episodes[10]
	episode.EpisodeNumber = 99
	if err := attachFeedAnimeFiller(t.Context(), store.db, sections); err != nil || episode.Filler != nil {
		t.Fatalf("renumbered episode filler = %#v err=%v", episode.Filler, err)
	}
}

func TestAnimeFillerSourceOutagesDeferWithoutSpendingAttempts(t *testing.T) {
	store, series, episodes := newAnimeCatalog(t)
	source := newAnimeSourceServer(t)
	pipeline := newTestAnimePipeline(t, store, source, func(config *AnimeFillerConfig) {
		config.AniSkip = false
		config.MyAnimeListSource = MyAnimeListSourceHTML
	})
	source.fail["/afl/shows/one-piece"] = http.StatusServiceUnavailable
	if err := pipeline.EnqueueRefresh(t.Context()); err != nil {
		t.Fatal(err)
	}
	handlers := make(map[string]WorkflowHandler)
	for _, handler := range pipeline.Handlers() {
		handlers[handler.JobType()] = handler
	}
	run := func() *WorkflowFailure {
		t.Helper()
		job, err := store.ClaimWorkflowJob(t.Context(), "test", []string{AnimeFillerWorkflowSource}, time.Minute, time.Now())
		if err != nil || job == nil {
			t.Fatalf("claim = %#v err=%v", job, err)
		}
		failure := handlers[job.JobType].HandleWorkflowJob(t.Context(), *job)
		if failure == nil {
			if err := store.CompleteWorkflowJob(t.Context(), job.ID, job.LeaseOwner, job.LeaseToken, time.Now()); err != nil {
				t.Fatal(err)
			}
		}
		return failure
	}
	if failure := run(); failure != nil { // the sweep
		t.Fatalf("refresh failure = %#v", failure)
	}
	failure := run()
	if failure == nil || !failure.Deferred || failure.Category != "SOURCE_PAUSED" || failure.RetryAfter < animeSourcePause {
		t.Fatalf("outage failure = %#v", failure)
	}
	// MyAnimeList's pages were read (and kept) before AnimeFillerList failed.
	if len(source.mal.calls) != 1 {
		t.Fatalf("source calls = %q", source.calls)
	}
	// While paused no request reaches the source.
	before := source.count("/afl/")
	attempt := pipeline.newAttempt(t.Context(), WorkflowJob{CreatedAt: time.Now()}, 5)
	if _, failure := attempt.ensureAnimeFillerShow("one-piece"); failure == nil || !failure.Deferred || source.count("/afl/") != before {
		t.Fatalf("paused fetch = %#v calls=%d", failure, source.count("/afl/")-before)
	}
	// After waiting three days the series resolves from MyAnimeList alone:
	// labels are shown, none is skippable.
	if failure := pipeline.processSeries(t.Context(), WorkflowJob{CreatedAt: time.Now().Add(-4 * 24 * time.Hour)}, series.ID); failure != nil {
		t.Fatalf("stale job failure = %#v", failure)
	}
	if len(source.mal.calls) != 1 {
		t.Fatalf("cached MyAnimeList pages were fetched again: %q", source.calls)
	}
	attached := append([]Episode(nil), episodes...)
	if err := store.AttachAnimeFillerLabels(t.Context(), attached); err != nil {
		t.Fatal(err)
	}
	labelled := 0
	for _, episode := range attached {
		if episode.Filler == nil {
			continue
		}
		labelled++
		if episode.Filler.Skippable || !reflect.DeepEqual(episode.Filler.Sources, []string{AnimeSourceMyAnimeList}) {
			t.Fatalf("single-source label = %#v", episode.Filler)
		}
	}
	if labelled != 19 || attached[10].Filler == nil || attached[10].Filler.Kind != AnimeFillerFiller {
		t.Fatalf("labelled = %d, episode 54 = %#v", labelled, attached[10].Filler)
	}
}

func TestAnimeFillerTemporalOutageDefersAndReusesStaleLedger(t *testing.T) {
	store, _, _ := newAnimeCatalog(t)
	source := newAnimeSourceServer(t)
	p := newTestAnimePipeline(t, store, source)
	now := time.Date(2026, 11, 26, 0, 0, 0, 0, time.UTC)
	p.now = func() time.Time { return now }
	attempt := func() *animeAttempt { return p.newAttempt(t.Context(), WorkflowJob{CreatedAt: now}, 30) }
	var c mocks.Client
	p.malRunner = &temporalMyAnimeListRunner{client: &c, queue: "external-sites"}
	expectStart := func() *mock.Call {
		id := fmt.Sprintf("anime-mal-21-%d-jikan", p.refreshEpoch())
		opts := mock.MatchedBy(func(o client.StartWorkflowOptions) bool {
			return o.ID == id && o.TaskQueue == "external-sites" &&
				o.WorkflowIDConflictPolicy == enumspb.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING &&
				o.WorkflowIDReusePolicy == enumspb.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY
		})
		return c.On("ExecuteWorkflow", mock.Anything, opts, myanimelist.FetchWorkflow,
			myanimelist.Input{MALID: 21, Source: myanimelist.Jikan, RequestTimeout: p.config.RequestTimeout}).Once()
	}
	expectStart().Return(nil, serviceerror.NewUnavailable("offline"))
	for range 2 { // The second call observes the shared pause.
		_, _, failure := attempt().ensureMyAnimeList(21)
		if failure == nil || !failure.Deferred || failure.RetryAfter != time.Minute {
			t.Fatalf("Temporal outage = %#v", failure)
		}
	}
	if ledger, err := store.animeSourceFetch(t.Context(), AnimeSourceMyAnimeList, "21"); err != nil || ledger != nil {
		t.Fatalf("outage wrote ledger = %#v, err=%v", ledger, err)
	}
	now = now.Add(time.Minute)
	var run mocks.WorkflowRun
	run.On("Get", mock.Anything, mock.Anything).Once().Run(func(args mock.Arguments) {
		*args.Get(1).(*myanimelist.Result) = source.mal.result
	}).Return(nil)
	expectStart().Return(&run, nil)
	fresh, titles, failure := attempt().ensureMyAnimeList(21)
	if failure != nil || fresh[54].Kind != AnimeFillerFiller || len(titles) == 0 {
		t.Fatalf("after recovery: episodes=%d titles=%v failure=%v", len(fresh), titles, failure)
	}
	now = now.Add(7 * 24 * time.Hour)
	expectStart().Return(nil, serviceerror.NewUnavailable("offline"))
	stale, cachedTitles, failure := attempt().ensureMyAnimeList(21)
	if failure != nil || !reflect.DeepEqual(stale, fresh) || !reflect.DeepEqual(cachedTitles, titles) {
		t.Fatalf("stale result: episodes=%d titles=%v failure=%v", len(stale), cachedTitles, failure)
	}
	if ledger, err := store.animeSourceFetch(t.Context(), AnimeSourceMyAnimeList, "21"); err != nil || ledger == nil || !ledger.ExpiresAt.Equal(now) {
		t.Fatalf("stale ledger = %#v, err=%v", ledger, err)
	}
	c.AssertExpectations(t)
	run.AssertExpectations(t)
}

func TestAnimeFillerConfigValidation(t *testing.T) {
	valid := AnimeFillerConfig{
		Enabled: true, MyAnimeListSource: MyAnimeListSourceJikan, RefreshInterval: 7 * 24 * time.Hour,
		RequestTimeout: 30 * time.Second,
	}
	if err := validateAnimeFillerConfig(valid); err != nil {
		t.Fatal(err)
	}
	for _, mutate := range []func(*AnimeFillerConfig){
		func(c *AnimeFillerConfig) { c.MyAnimeListSource = "scrape" },
		func(c *AnimeFillerConfig) { c.RefreshInterval = time.Hour },
		func(c *AnimeFillerConfig) { c.RequestTimeout = time.Second },
	} {
		config := valid
		mutate(&config)
		if err := validateAnimeFillerConfig(config); err == nil {
			t.Errorf("invalid config accepted: %#v", config)
		}
	}
	if err := validateAnimeFillerConfig(AnimeFillerConfig{}); err != nil {
		t.Fatalf("disabled config rejected: %v", err)
	}
}

func TestOpenAPIDocumentsEpisodeFillerAndAniSkip(t *testing.T) {
	var document struct {
		Components struct {
			Schemas map[string]struct {
				Required   []string                  `yaml:"required"`
				Properties map[string]map[string]any `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatal(err)
	}
	schemas := document.Components.Schemas
	if _, found := schemas["Episode"].Properties["filler"]; !found {
		t.Fatal("Episode schema is missing filler")
	}
	filler := schemas["EpisodeFiller"]
	if !reflect.DeepEqual(filler.Required, []string{"kind", "skippable", "number", "sources"}) ||
		!reflect.DeepEqual(filler.Properties["kind"]["enum"], []any{"CANON", "MIXED", "FILLER", "RECAP", "ANIME_CANON"}) {
		t.Fatalf("EpisodeFiller schema = %#v", filler)
	}
	if !reflect.DeepEqual(schemas["MediaSegment"].Properties["source"]["enum"], []any{"skipdb", "intro_skipper", "aniskip"}) {
		t.Fatalf("MediaSegment sources = %#v", schemas["MediaSegment"].Properties["source"]["enum"])
	}
}
