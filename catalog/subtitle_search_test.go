package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"reflect"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

type fakeOpenSubtitlesRequest struct {
	Host, Method, Path string
	Query              url.Values
	Header             http.Header
	Body               string
}

// fakeOpenSubtitles answers every host: the test client dials it whatever
// the URL says, so the production host checks run unchanged.
type fakeOpenSubtitles struct {
	mu        sync.Mutex
	requests  []fakeOpenSubtitlesRequest
	handle    func(w http.ResponseWriter, r *http.Request, body string)
	remaining int
	files     map[string][]byte // by file id
}

func (f *fakeOpenSubtitles) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	host, _, err := net.SplitHostPort(r.Host)
	if err != nil {
		host = r.Host
	}
	f.mu.Lock()
	f.requests = append(f.requests, fakeOpenSubtitlesRequest{
		Host: host, Method: r.Method, Path: r.URL.Path, Query: r.URL.Query(), Header: r.Header.Clone(), Body: string(body),
	})
	handle := f.handle
	f.mu.Unlock()
	handle(w, r, string(body))
}

func (f *fakeOpenSubtitles) matching(host, path string) []fakeOpenSubtitlesRequest {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []fakeOpenSubtitlesRequest
	for _, request := range f.requests {
		if (host == "" || request.Host == host) && (path == "" || request.Path == path) {
			out = append(out, request)
		}
	}
	return out
}

func (f *fakeOpenSubtitles) setRemaining(remaining int) {
	f.mu.Lock()
	f.remaining = remaining
	f.mu.Unlock()
}

func (f *fakeOpenSubtitles) setFile(fileID string, payload []byte) {
	f.mu.Lock()
	f.files[fileID] = payload
	f.mu.Unlock()
}

func (f *fakeOpenSubtitles) setHandler(handle func(w http.ResponseWriter, r *http.Request, body string)) {
	f.mu.Lock()
	f.handle = handle
	f.mu.Unlock()
}

// serveDefault behaves like OpenSubtitles for the API key alone.
func (f *fakeOpenSubtitles) serveDefault(w http.ResponseWriter, r *http.Request, body string) {
	switch {
	case r.Host == "api.opensubtitles.com" && r.URL.Path == "/api/v1/subtitles":
		_, _ = io.WriteString(w, openSubtitlesSearchFixtureJSON)
	case r.Host == "api.opensubtitles.com" && r.URL.Path == "/api/v1/download":
		var request struct {
			FileID int64 `json:"file_id"`
		}
		_ = json.Unmarshal([]byte(body), &request)
		f.mu.Lock()
		remaining := f.remaining
		f.mu.Unlock()
		writeFakeJSON(w, map[string]any{
			"link":      fmt.Sprintf("https://dl.opensubtitles.org/download/%d/token/sub.srt", request.FileID),
			"file_name": fmt.Sprintf("sub-%d.srt", request.FileID), "requests": 1, "remaining": remaining,
			"reset_time_utc": time.Now().UTC().Add(2 * time.Hour).Format(time.RFC3339),
		})
	case r.Host != "api.opensubtitles.com" && strings.HasPrefix(r.URL.Path, "/download/"):
		id := strings.Split(strings.TrimPrefix(r.URL.Path, "/download/"), "/")[0]
		f.mu.Lock()
		payload, ok := f.files[id]
		f.mu.Unlock()
		if !ok {
			payload = []byte(subtitleSearchSampleSRT)
		}
		_, _ = w.Write(payload)
	default:
		http.Error(w, "unexpected", http.StatusTeapot)
	}
}

func writeFakeJSON(w http.ResponseWriter, value any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(value)
}

func fakeOpenSubtitlesHTTPClient(t *testing.T, handler http.Handler) *http.Client {
	t.Helper()
	server := httptest.NewUnstartedServer(handler)
	server.Config.ErrorLog = log.New(io.Discard, "", 0) // refused plain-HTTP dials
	server.StartTLS()
	t.Cleanup(server.Close)
	address := server.Listener.Addr().String()
	return &http.Client{Transport: &http.Transport{
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, network, address)
		},
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, // the fake's certificate names no real host
	}}
}

const openSubtitlesSearchFixtureJSON = `{"total_count":4,"data":[
 {"id":"6547983","type":"subtitle","attributes":{"subtitle_id":"6547983","language":"AR","download_count":1234,"new_download_count":10,
  "hearing_impaired":false,"fps":23.976,"ratings":7.5,"from_trusted":true,"ai_translated":false,"machine_translated":"false",
  "release":"Dune.Part.Two.2024.1080p.WEB","feature_details":{"feature_type":"Movie","year":2024,"title":"Dune: Part Two",
  "movie_name":"2024 - Dune: Part Two","imdb_id":15239678,"tmdb_id":693134},
  "files":[{"file_id":7001,"cd_number":1,"file_name":"Dune.Part.Two.ar.srt"},{"file_id":7002,"file_name":"Dune.Part.Two.ar.cd2.srt"}]}},
 {"id":"6547990","attributes":{"language":"en","download_count":"55","hearing_impaired":true,"foreign_parts_only":true,"ratings":0.0,
  "feature_details":{"feature_type":"Episode","year":"2017","movie_name":"Ozark - S01E03","parent_title":"Ozark",
  "season_number":1,"episode_number":3,"imdb_id":"tt5774678"},"files":[{"file_id":7003}]}},
 {"id":"","attributes":{"files":[{"file_id":7004}]}},
 {"id":"6547999","attributes":{"language":"fr","files":[{"file_id":0},{"cd_number":1}]}}
]}`

const subtitleSearchSampleSRT = "1\r\n00:00:01,000 --> 00:00:02,500\r\nHello there.\r\n\r\n" +
	"2\r\n00:00:03,000 --> 00:00:04,000\r\nSubtitles by www.OpenSubtitles.org\r\n\r\n" +
	"3\r\n00:00:05,000 --> 00:00:06,000\r\n<i>General Kenobi.</i>\r\n"

const subtitleSearchSampleServed = "1\n00:00:01,000 --> 00:00:02,500\nHello there.\n\n" +
	"2\n00:00:05,000 --> 00:00:06,000\n<i>General Kenobi.</i>\n\n"

type subtitleSearchFixture struct {
	service                         *Service
	handler                         http.Handler
	fake                            *fakeOpenSubtitles
	movie, plainMovie, series, live Media
	episode, plainEpisode           Episode
}

func newSubtitleSearchFixture(t *testing.T, cfg SubtitleSearchConfig) *subtitleSearchFixture {
	t.Helper()
	ctx := context.Background()
	store, err := openSQLiteTestStore(t.TempDir()+"/catalog.db", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	provider, err := store.EnsureProvider(ctx, Config{
		ListenAddr: ":0", UpstreamBaseURL: "http://example.invalid", UpstreamUsername: "user",
		UpstreamPassword: "pass", ProviderName: "test", SyncInterval: time.Hour,
	})
	if err != nil {
		t.Fatal(err)
	}
	generation, err := store.NextGeneration(ctx, provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	movieDuration, year := int64(9_960_000), 2010
	media := func(kind, remoteID, name, category string) Media {
		return Media{ID: stableMediaID(provider.ID, kind, remoteID), ProviderID: provider.ID, RemoteID: remoteID,
			Type: kind, Name: name, CategoryRemoteID: category}
	}
	movie := media(ContentMovie, "dune-2", "EN - Dune: Part Two (2024)", "movies")
	movie.DurationMS, movie.Metadata = &movieDuration, map[string]string{"imdb_id": "tt15239678", "tmdb_id": "693134"}
	plainMovie := media(ContentMovie, "moon", "Moon Mystery", "movies")
	plainMovie.Year = &year
	series := media(ContentSeries, "ozark", "EN - Ozark (2017)", "series")
	series.Metadata = map[string]string{"imdb_id": "tt5071412", "tmdb_id": "69740"}
	plainSeries := media(ContentSeries, "space", "Space Detectives", "series")
	live := media(ContentLive, "news", "News 24", "live")
	live.StreamURL = "https://stream.invalid/news"
	if _, err := store.ReplaceCatalog(ctx, provider, generation, []Category{
		{ProviderID: provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies"},
		{ProviderID: provider.ID, RemoteID: "series", Type: ContentSeries, Name: "Series"},
		{ProviderID: provider.ID, RemoteID: "live", Type: ContentLive, Name: "Live"},
	}, func(writer *CatalogTx) error {
		for _, item := range []Media{movie, plainMovie, series, plainSeries, live} {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	episodeDuration := int64(3_480_000)
	episode := Episode{ID: stableMediaID(provider.ID, MediaTypeEpisode, "ozark-103"), ProviderID: provider.ID,
		SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: 3, Name: "Kaleidoscope",
		StreamURL: "https://stream.invalid/ozark-103", DurationMS: &episodeDuration}
	plainEpisode := Episode{ID: stableMediaID(provider.ID, MediaTypeEpisode, "space-205"), ProviderID: provider.ID,
		SeriesRemoteID: plainSeries.RemoteID, SeasonNumber: 2, EpisodeNumber: 5, Name: "Signal",
		StreamURL: "https://stream.invalid/space-205"}
	if err := store.CacheEpisodes(ctx, series, []Episode{episode}); err != nil {
		t.Fatal(err)
	}
	if err := store.CacheEpisodes(ctx, plainSeries, []Episode{plainEpisode}); err != nil {
		t.Fatal(err)
	}

	fake := &fakeOpenSubtitles{remaining: 95, files: map[string][]byte{}}
	fake.handle = fake.serveDefault
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "viewer-a"}, "token-b": {Subject: "viewer-b"},
	})
	if cfg.OpenSubtitles.APIKey == "" {
		cfg.OpenSubtitles.APIKey = "fixture-api-key"
	}
	cfg.Enabled = true
	service.subtitleSearch = newSubtitleSearchService(cfg, store, fakeOpenSubtitlesHTTPClient(t, fake))
	// The ids the download tests use, as a search for each title would have
	// offered them (English). Tests of the offer check use other ids.
	var offered []SubtitleSearchItem
	for _, ids := range [][2]int64{{1, 100}, {8000, 8500}} {
		for id := ids[0]; id <= ids[1]; id++ {
			offered = append(offered, SubtitleSearchItem{FileID: id, Language: "en"})
		}
	}
	for _, id := range []string{movie.ID, plainMovie.ID, episode.ID, plainEpisode.ID} {
		service.subtitleSearch.offer(id, offered)
	}
	return &subtitleSearchFixture{
		service: service, handler: service.Routes(), fake: fake,
		movie: movie, plainMovie: plainMovie, series: series, live: live, episode: episode, plainEpisode: plainEpisode,
	}
}

func (f *subtitleSearchFixture) get(t *testing.T, target, token string) *httptest.ResponseRecorder {
	t.Helper()
	return performAccountRequest(f.handler, http.MethodGet, target, "", token)
}

func (f *subtitleSearchFixture) searchPath(mediaID, languages string) string {
	return "/v1/me/subtitle-search?media_id=" + url.QueryEscape(mediaID) + "&languages=" + url.QueryEscape(languages)
}

func (f *subtitleSearchFixture) filePath(fileID int64, mediaID, language string) string {
	return fmt.Sprintf("/v1/me/subtitle-files/%d?media_id=%s&language=%s", fileID, url.QueryEscape(mediaID), language)
}

func decodeJSONMap(t *testing.T, data []byte) map[string]any {
	t.Helper()
	var decoded map[string]any
	if err := json.Unmarshal(data, &decoded); err != nil {
		t.Fatalf("decode %s: %v", data, err)
	}
	return decoded
}

func TestOpenSubtitlesSearchParameters(t *testing.T) {
	season, episode := 1, 3
	for name, tc := range map[string]struct {
		identity  SubtitleSearchIdentity
		languages []string
		want      string
	}{
		"movie with ids": {
			SubtitleSearchIdentity{Type: "movie", Title: "Dune: Part Two", Year: 2024, IMDbID: "tt15239678", TMDBID: 693134},
			[]string{"ar", "en"}, "imdb_id=15239678&languages=ar%2Cen&tmdb_id=693134&type=movie&year=2024",
		},
		"movie without ids": {
			SubtitleSearchIdentity{Type: "movie", Title: " Moon Mystery ", Year: 2010},
			nil, "query=Moon+Mystery&type=movie&year=2010",
		},
		"movie with only an imdb id": {
			SubtitleSearchIdentity{Type: "movie", Title: "Old", IMDbID: "tt0000123"},
			[]string{"en"}, "imdb_id=123&languages=en&type=movie",
		},
		"episode with ids": {
			SubtitleSearchIdentity{Type: "episode", Title: "Ozark", Year: 2017, Season: &season, Episode: &episode,
				IMDbID: "tt5071412", TMDBID: 69740},
			[]string{"ar"}, "episode_number=3&languages=ar&parent_imdb_id=5071412&parent_tmdb_id=69740&season_number=1&type=episode",
		},
		"episode without ids": {
			SubtitleSearchIdentity{Type: "episode", Title: "Space Detectives", Year: 2022, Season: &season, Episode: &episode},
			[]string{"en"}, "episode_number=3&languages=en&query=Space+Detectives&season_number=1&type=episode",
		},
		"languages normalized": {
			SubtitleSearchIdentity{Type: "movie", Title: "X", TMDBID: 1},
			[]string{" AR", "en_US", "pt-BR", "zh-Hant", "ar", "x", "english", ""},
			"languages=ar%2Cen-us%2Cpt-br&tmdb_id=1&type=movie",
		},
	} {
		if got := openSubtitlesSearchParameters(tc.identity, tc.languages).Encode(); got != tc.want {
			t.Errorf("%s:\n got %s\nwant %s", name, got, tc.want)
		}
	}
	many := strings.Split("aa,ab,ac,ad,ae,af,ag,ah,ai,aj,ak,al", ",")
	if got := normalizedSubtitleSearchLanguages(many); got != "aa,ab,ac,ad,ae,af,ag,ah,ai,aj" {
		t.Fatalf("languages were not capped at ten: %s", got)
	}
	long := strings.Repeat("é", 250)
	if got := openSubtitlesSearchParameters(SubtitleSearchIdentity{Type: "movie", Title: long}, nil).Get("query"); got != strings.Repeat("é", 200) {
		t.Fatalf("query was not cut to 200 characters: %d", len([]rune(got)))
	}
}

func TestSubtitleSearchResolvesTheMovieAndParsesItems(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	if response := f.get(t, f.searchPath(f.movie.ID, "ar,en"), ""); response.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous status=%d", response.Code)
	}
	response := f.get(t, f.searchPath(f.movie.ID, "ar,en"), "token-a")
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	assertPrivateNoStore(t, response)
	requests := f.fake.matching("", "")
	if len(requests) != 1 {
		t.Fatalf("upstream requests=%+v", requests)
	}
	request := requests[0]
	wantQuery := url.Values{"imdb_id": {"15239678"}, "tmdb_id": {"693134"}, "type": {"movie"}, "year": {"2024"}, "languages": {"ar,en"}}
	if request.Host != "api.opensubtitles.com" || request.Path != "/api/v1/subtitles" || request.Method != http.MethodGet ||
		!reflect.DeepEqual(request.Query, wantQuery) {
		t.Fatalf("request=%s %s%s %v", request.Method, request.Host, request.Path, request.Query)
	}
	if request.Header.Get("Api-Key") != "fixture-api-key" || request.Header.Get("User-Agent") != "OpenIPTV v1.0" ||
		request.Header.Get("Accept") != "application/json" || request.Header.Get("Authorization") != "" {
		t.Fatalf("headers=%v", request.Header)
	}
	body := decodeJSONMap(t, response.Body.Bytes())
	wantIdentity := map[string]any{"type": "movie", "title": "Dune: Part Two", "year": 2024.0, "imdb_id": "tt15239678",
		"tmdb_id": 693134.0, "runtime_ms": 9_960_000.0}
	if !reflect.DeepEqual(body["identity"], wantIdentity) {
		t.Fatalf("identity=%v", body["identity"])
	}
	items, _ := body["items"].([]any)
	if len(items) != 3 {
		t.Fatalf("items=%v", body["items"])
	}
	wantFirst := map[string]any{
		"id": "6547983:7001", "subtitle_id": "6547983", "file_id": 7001.0, "file_name": "Dune.Part.Two.ar.srt",
		"language": "ar", "release": "Dune.Part.Two.2024.1080p.WEB", "feature_title": "Dune: Part Two",
		"feature_year": 2024.0, "feature_type": "movie", "imdb_id": "tt15239678", "tmdb_id": 693134.0,
		"downloads": 1234.0, "rating": 7.5, "hearing_impaired": false, "trusted": true, "machine_translated": false,
		"ai_translated": false, "hash_match": false, "fps": 23.976,
	}
	if !reflect.DeepEqual(items[0], wantFirst) {
		t.Fatalf("first item=%v", items[0])
	}
	if second := items[1].(map[string]any); second["id"] != "6547983:7002" || second["file_name"] != "Dune.Part.Two.ar.cd2.srt" {
		t.Fatalf("second item=%v", second)
	}
	wantEpisode := map[string]any{
		"id": "6547990:7003", "subtitle_id": "6547990", "file_id": 7003.0, "language": "en",
		"feature_title": "Ozark - S01E03", "parent_title": "Ozark", "feature_year": 2017.0, "season": 1.0, "episode": 3.0,
		"feature_type": "episode", "imdb_id": "tt5774678", "downloads": 55.0, "rating": 0.0,
		"foreign_parts_only": true, "hearing_impaired": true, "trusted": false, "machine_translated": false, "ai_translated": false, "hash_match": false,
	}
	if !reflect.DeepEqual(items[2], wantEpisode) {
		t.Fatalf("episode item=%v", items[2])
	}
}

func TestSubtitleSearchResolvesEpisodesFromTheirSeries(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	f.fake.setHandler(func(w http.ResponseWriter, _ *http.Request, _ string) { _, _ = io.WriteString(w, `{"data":[]}`) })
	response := f.get(t, f.searchPath(f.episode.ID, "ar"), "token-a")
	if response.Code != http.StatusOK || !strings.Contains(response.Body.String(), `"items":[]`) {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	wantIdentity := map[string]any{"type": "episode", "title": "Ozark", "year": 2017.0, "season": 1.0, "episode": 3.0,
		"imdb_id": "tt5071412", "tmdb_id": 69740.0, "runtime_ms": 3_480_000.0}
	if got := decodeJSONMap(t, response.Body.Bytes())["identity"]; !reflect.DeepEqual(got, wantIdentity) {
		t.Fatalf("identity=%v", got)
	}
	wantQuery := url.Values{"parent_imdb_id": {"5071412"}, "parent_tmdb_id": {"69740"}, "season_number": {"1"},
		"episode_number": {"3"}, "type": {"episode"}, "languages": {"ar"}}
	if got := f.fake.matching("", "/api/v1/subtitles"); len(got) != 1 || !reflect.DeepEqual(got[0].Query, wantQuery) {
		t.Fatalf("query=%v", got)
	}

	plain := f.get(t, f.searchPath(f.plainEpisode.ID, "en"), "token-a")
	if plain.Code != http.StatusOK {
		t.Fatalf("plain status=%d body=%s", plain.Code, plain.Body.String())
	}
	got := f.fake.matching("", "/api/v1/subtitles")
	if len(got) != 2 || got[1].Query.Get("query") != "Space Detectives" || got[1].Query.Get("parent_imdb_id") != "" ||
		got[1].Query.Get("season_number") != "2" || got[1].Query.Get("episode_number") != "5" {
		t.Fatalf("plain query=%v", got[len(got)-1].Query)
	}
	movie := f.get(t, f.searchPath(f.plainMovie.ID, "en"), "token-a")
	got = f.fake.matching("", "/api/v1/subtitles")
	if movie.Code != http.StatusOK || got[2].Query.Get("query") != "Moon Mystery" || got[2].Query.Get("year") != "2010" {
		t.Fatalf("plain movie status=%d query=%v", movie.Code, got[2].Query)
	}
}

func TestSubtitleSearchServesRepeatedSearchesFromItsCache(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{SearchCacheTTL: time.Hour})
	clock := time.Now()
	f.service.subtitleSearch.now = func() time.Time { return clock }
	for _, token := range []string{"token-a", "token-b"} {
		if response := f.get(t, f.searchPath(f.movie.ID, "ar,en"), token); response.Code != http.StatusOK {
			t.Fatalf("status=%d", response.Code)
		}
	}
	if got := len(f.fake.matching("", "")); got != 1 {
		t.Fatalf("a cached search went upstream: %d requests", got)
	}
	f.get(t, f.searchPath(f.movie.ID, "en"), "token-a")
	if got := len(f.fake.matching("", "")); got != 2 {
		t.Fatalf("other languages were not searched: %d requests", got)
	}
	clock = clock.Add(time.Hour)
	f.get(t, f.searchPath(f.movie.ID, "ar,en"), "token-a")
	if got := len(f.fake.matching("", "")); got != 3 {
		t.Fatalf("an expired search was served from the cache: %d requests", got)
	}

	cache := newSubtitleSearchCache(time.Hour)
	for index := range maximumSubtitleSearchCacheSize + 1 {
		cache.put(strconv.Itoa(index), nil, clock)
	}
	if _, ok := cache.get("0", clock); ok || cache.order.Len() != maximumSubtitleSearchCacheSize {
		t.Fatalf("cache kept %d entries and the oldest=%t", cache.order.Len(), ok)
	}
}

func TestSubtitleSearchFollowsOnlySameHostHTTPSRedirects(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	f.fake.setHandler(func(w http.ResponseWriter, r *http.Request, _ string) {
		switch {
		case r.Host == "api.opensubtitles.com" && r.URL.Query().Get("canonical") == "":
			query := r.URL.Query()
			query.Set("canonical", "1")
			http.Redirect(w, r, "/api/v1/subtitles?"+query.Encode(), http.StatusMovedPermanently)
		case r.Host == "api.opensubtitles.com":
			_, _ = io.WriteString(w, `{"data":[]}`)
		default:
			http.Error(w, "should not be reached", http.StatusTeapot)
		}
	})
	if response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("same-host redirect status=%d body=%s", response.Code, response.Body.String())
	}
	if got := f.fake.matching("api.opensubtitles.com", ""); len(got) != 2 || got[1].Header.Get("Api-Key") != "fixture-api-key" {
		t.Fatalf("redirect was not followed with the key: %+v", got)
	}

	for name, location := range map[string]string{
		"other host":  "https://evil.example/api/v1/subtitles",
		"plain http":  "http://api.opensubtitles.com/api/v1/subtitles",
		"other port":  "https://api.opensubtitles.com:8443/api/v1/subtitles",
		"credentials": "https://user:pass@api.opensubtitles.com/api/v1/subtitles",
	} {
		f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
		f.fake.setHandler(func(w http.ResponseWriter, r *http.Request, _ string) {
			http.Redirect(w, r, location, http.StatusFound)
		})
		response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a")
		if response.Code != http.StatusServiceUnavailable || response.Header().Get("Retry-After") != "30" {
			t.Fatalf("%s: status=%d retry=%q", name, response.Code, response.Header().Get("Retry-After"))
		}
		if got := f.fake.matching("", ""); len(got) != 1 {
			t.Fatalf("%s: followed an unsafe redirect: %+v", name, got)
		}
	}

	loop := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	loop.fake.setHandler(func(w http.ResponseWriter, r *http.Request, _ string) {
		http.Redirect(w, r, r.URL.Path+"?n="+strconv.Itoa(len(loop.fake.matching("", ""))), http.StatusTemporaryRedirect)
	})
	if response := loop.get(t, loop.searchPath(loop.movie.ID, "en"), "token-a"); response.Code != http.StatusServiceUnavailable {
		t.Fatalf("redirect loop status=%d", response.Code)
	}
	if got := len(loop.fake.matching("", "")); got != maximumOpenSubtitlesRedirects+1 {
		t.Fatalf("redirect loop made %d requests", got)
	}

	// POST is never redirected: the download request carries a body and token.
	client := newOpenSubtitlesClient(OpenSubtitlesConfig{APIKey: "k"}, fakeOpenSubtitlesHTTPClient(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "/api/v1/other", http.StatusTemporaryRedirect)
	})))
	if _, err := client.send(t.Context(), http.MethodPost, openSubtitlesAPIBase+"/download", []byte(`{}`), ""); err == nil ||
		!strings.Contains(err.Error(), "unsafe or repeated API redirect") {
		t.Fatalf("POST redirect error=%v", err)
	}
}

func fakeOpenSubtitlesLogin(f *fakeOpenSubtitles, baseURL string, searches func(token string) int) {
	f.setHandler(func(w http.ResponseWriter, r *http.Request, body string) {
		switch {
		case r.URL.Path == "/api/v1/login":
			var login map[string]string
			_ = json.Unmarshal([]byte(body), &login)
			if r.Host != "api.opensubtitles.com" || login["username"] != "viewer" || login["password"] != "secret password" {
				http.Error(w, "bad login", http.StatusUnauthorized)
				return
			}
			token := fmt.Sprintf("token-%d-abcdefghijklmnop", len(f.matching("", "/api/v1/login")))
			writeFakeJSON(w, map[string]any{"token": token, "base_url": baseURL, "status": 200})
		case r.URL.Path == "/api/v1/subtitles":
			status := searches(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "))
			if status != http.StatusOK {
				http.Error(w, "no", status)
				return
			}
			_, _ = io.WriteString(w, `{"data":[]}`)
		default:
			http.Error(w, "unexpected", http.StatusTeapot)
		}
	})
}

func TestSubtitleSearchLogsInAndRefreshesAnExpiredTokenOnce(t *testing.T) {
	login := OpenSubtitlesConfig{Username: "viewer", Password: "secret password"}
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: login})
	fakeOpenSubtitlesLogin(f.fake, "vip-api.opensubtitles.com", func(token string) int {
		if token == "token-1-abcdefghijklmnop" {
			return http.StatusUnauthorized // expired
		}
		return http.StatusOK
	})
	if response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	if response := f.get(t, f.searchPath(f.movie.ID, "ar"), "token-b"); response.Code != http.StatusOK {
		t.Fatalf("second status=%d", response.Code)
	}
	logins := f.fake.matching("api.opensubtitles.com", "/api/v1/login")
	searches := f.fake.matching("", "/api/v1/subtitles")
	if len(logins) != 2 || len(searches) != 3 {
		t.Fatalf("logins=%d searches=%d", len(logins), len(searches))
	}
	if logins[0].Header.Get("Api-Key") != "fixture-api-key" || logins[0].Header.Get("Authorization") != "" ||
		logins[0].Header.Get("Content-Type") != "application/json" {
		t.Fatalf("login headers=%v", logins[0].Header)
	}
	for index, want := range []string{"Bearer token-1-abcdefghijklmnop", "Bearer token-2-abcdefghijklmnop", "Bearer token-2-abcdefghijklmnop"} {
		if searches[index].Host != "vip-api.opensubtitles.com" || searches[index].Header.Get("Authorization") != want {
			t.Fatalf("search %d went to %s with %q", index, searches[index].Host, searches[index].Header.Get("Authorization"))
		}
	}

	// A token rejected again after a fresh login is not retried a third time,
	// and the viewer is not told its own session failed.
	always := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: login})
	fakeOpenSubtitlesLogin(always.fake, "", func(string) int { return http.StatusUnauthorized })
	response := always.get(t, always.searchPath(always.movie.ID, "en"), "token-a")
	if response.Code != http.StatusServiceUnavailable || response.Header().Get("WWW-Authenticate") != "" {
		t.Fatalf("status=%d headers=%v", response.Code, response.Header())
	}
	if logins, searches := always.fake.matching("", "/api/v1/login"), always.fake.matching("", "/api/v1/subtitles"); len(logins) != 2 || len(searches) != 2 ||
		searches[0].Host != "api.opensubtitles.com" {
		t.Fatalf("logins=%d searches=%d", len(logins), len(searches))
	}
}

func TestSubtitleSearchStopsUsingARejectedLogin(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: OpenSubtitlesConfig{Username: "viewer", Password: "wrong"}})
	fakeOpenSubtitlesLogin(f.fake, "", func(token string) int {
		if token != "" {
			return http.StatusTeapot
		}
		return http.StatusOK
	})
	for _, languages := range []string{"en", "ar", "fr"} {
		if response := f.get(t, f.searchPath(f.movie.ID, languages), "token-a"); response.Code != http.StatusOK {
			t.Fatalf("%s status=%d body=%s", languages, response.Code, response.Body.String())
		}
	}
	if logins := f.fake.matching("", "/api/v1/login"); len(logins) != 1 {
		t.Fatalf("a rejected login was retried %d times", len(logins))
	}
	for _, search := range f.fake.matching("", "/api/v1/subtitles") {
		if search.Header.Get("Authorization") != "" || search.Header.Get("Api-Key") != "fixture-api-key" {
			t.Fatalf("search after a rejected login sent %v", search.Header)
		}
	}
}

func TestSubtitleSearchRefusesALoginOnAnotherHost(t *testing.T) {
	login := OpenSubtitlesConfig{Username: "viewer", Password: "secret password"}
	for _, baseURL := range []string{"evil.example", "https://opensubtitles.com.evil.example", "http://vip-api.opensubtitles.com"} {
		f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: login})
		fakeOpenSubtitlesLogin(f.fake, baseURL, func(string) int { return http.StatusOK })
		// The login counts as failed: searches carry the key alone to the
		// real host, downloads wait for the login, nothing reaches the other host.
		if response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
			t.Fatalf("%s: status=%d", baseURL, response.Code)
		}
		for _, search := range f.fake.matching("", "/api/v1/subtitles") {
			if search.Host != "api.opensubtitles.com" || search.Header.Get("Authorization") != "" {
				t.Fatalf("%s: searched %s with %q", baseURL, search.Host, search.Header.Get("Authorization"))
			}
		}
		if response := f.get(t, f.filePath(5, f.movie.ID, "en"), "token-a"); response.Code != http.StatusServiceUnavailable {
			t.Fatalf("%s: download status=%d", baseURL, response.Code)
		}
		if got := f.fake.matching("", "/api/v1/download"); len(got) != 0 {
			t.Fatalf("%s: downloaded without the login: %d", baseURL, len(got))
		}
	}
	for raw, want := range map[string]string{
		"vip-api.opensubtitles.com": "vip-api.opensubtitles.com", "https://API.OpenSubtitles.com/": "api.opensubtitles.com",
		"opensubtitles.com": "opensubtitles.com",
	} {
		if host, ok := openSubtitlesAPIHost(raw); !ok || host != want {
			t.Fatalf("%s: host=%q ok=%t", raw, host, ok)
		}
	}
}

func TestSubtitleSearchMapsUpstreamFailures(t *testing.T) {
	for _, tc := range []struct {
		status     int
		retryAfter string
		want       int
		wantRetry  string
	}{
		{http.StatusInternalServerError, "", http.StatusServiceUnavailable, "30"},
		{http.StatusBadGateway, "", http.StatusServiceUnavailable, "30"},
		{http.StatusTooManyRequests, "12", http.StatusTooManyRequests, "12"},
		{http.StatusTooManyRequests, "", http.StatusTooManyRequests, "60"},
		{http.StatusForbidden, "", http.StatusTooManyRequests, "3600"},
		{http.StatusNotAcceptable, "120", http.StatusTooManyRequests, "120"},
		{http.StatusUnauthorized, "", http.StatusServiceUnavailable, "3600"},
		{http.StatusNotFound, "", http.StatusNotFound, ""},
	} {
		f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
		f.fake.setHandler(func(w http.ResponseWriter, _ *http.Request, _ string) {
			if tc.retryAfter != "" {
				w.Header().Set("Retry-After", tc.retryAfter)
			}
			http.Error(w, `{"message":"no"}`, tc.status)
		})
		response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a")
		if response.Code != tc.want || response.Header().Get("Retry-After") != tc.wantRetry {
			t.Fatalf("upstream %d: status=%d retry=%q body=%s", tc.status, response.Code, response.Header().Get("Retry-After"), response.Body.String())
		}
		if !strings.Contains(response.Body.String(), `"error":`) {
			t.Fatalf("upstream %d: body=%s", tc.status, response.Body.String())
		}
	}
}

func TestSubtitleSearchValidatesRequestsAndMedia(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	for name, tc := range map[string]struct {
		target string
		want   int
	}{
		"no media":         {"/v1/me/subtitle-search?languages=en", http.StatusBadRequest},
		"repeated media":   {"/v1/me/subtitle-search?media_id=" + f.movie.ID + "&media_id=" + f.movie.ID, http.StatusBadRequest},
		"bad purpose":      {f.searchPath(f.movie.ID, "en") + "&purpose=later", http.StatusBadRequest},
		"unknown media":    {f.searchPath("missing", "en"), http.StatusNotFound},
		"series":           {f.searchPath(f.series.ID, "en"), http.StatusUnprocessableEntity},
		"live channel":     {f.searchPath(f.live.ID, "en"), http.StatusUnprocessableEntity},
		"file id letters":  {"/v1/me/subtitle-files/abc?media_id=" + f.movie.ID + "&language=en", http.StatusBadRequest},
		"file id zero":     {f.filePath(0, f.movie.ID, "en"), http.StatusBadRequest},
		"file id negative": {"/v1/me/subtitle-files/-4?media_id=" + f.movie.ID + "&language=en", http.StatusBadRequest},
		"file id plus":     {"/v1/me/subtitle-files/+4?media_id=" + f.movie.ID + "&language=en", http.StatusBadRequest},
		"file bad lang":    {f.filePath(4, f.movie.ID, "english"), http.StatusBadRequest},
		"file no media":    {"/v1/me/subtitle-files/4?language=en", http.StatusBadRequest},
		"file series":      {f.filePath(4, f.series.ID, "en"), http.StatusUnprocessableEntity},
		"file unknown":     {f.filePath(4, "missing", "en"), http.StatusNotFound},
	} {
		if response := f.get(t, tc.target, "token-a"); response.Code != tc.want {
			t.Errorf("%s: status=%d want %d body=%s", name, response.Code, tc.want, response.Body.String())
		}
	}
	if got := f.fake.matching("", ""); len(got) != 0 {
		t.Fatalf("invalid requests reached OpenSubtitles: %+v", got)
	}
	if response := f.get(t, f.searchPath(f.movie.ID, "en")+"&purpose=prepare", "token-a"); response.Code != http.StatusOK {
		t.Fatalf("prepare search status=%d", response.Code)
	}
	// A listing that names no language: saved as undetermined, whatever a client says.
	f.service.subtitleSearch.offer(f.movie.ID, []SubtitleSearchItem{{FileID: 9004}})
	if response := f.get(t, "/v1/me/subtitle-files/9004?media_id="+f.movie.ID+"&language=ar", "token-a"); response.Code != http.StatusOK {
		t.Fatalf("file without a language status=%d body=%s", response.Code, response.Body.String())
	}
	var language string
	if err := f.service.store.db.QueryRow(`SELECT language FROM subtitle_search_files WHERE file_id=9004`).Scan(&language); err != nil || language != "und" {
		t.Fatalf("saved language=%q err=%v", language, err)
	}
}

func TestSubtitleSearchIsUnavailableWhenDisabled(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token-a": {Subject: "viewer-a"}})
	handler := service.Routes()
	for _, target := range []string{
		"/v1/me/subtitle-search?media_id=" + movie.ID + "&languages=en",
		"/v1/me/subtitle-files/7001?media_id=" + movie.ID + "&language=en",
	} {
		if response := performAccountRequest(handler, http.MethodGet, target, "", ""); response.Code != http.StatusUnauthorized {
			t.Fatalf("%s anonymous status=%d", target, response.Code)
		}
		response := performAccountRequest(handler, http.MethodGet, target, "", "token-a")
		if response.Code != http.StatusServiceUnavailable || response.Header().Get("Retry-After") != "3600" ||
			decodeJSONMap(t, response.Body.Bytes())["error"] != "subtitle search is not configured" ||
			decodeJSONMap(t, response.Body.Bytes())["code"] != "subtitle_search_not_configured" {
			t.Fatalf("%s status=%d headers=%v body=%s", target, response.Code, response.Header(), response.Body.String())
		}
	}
}

func TestSubtitleFileDownloadsOnceAndServesTheSavedFile(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	response := f.get(t, f.filePath(7001, f.movie.ID, "EN"), "token-a")
	if response.Code != http.StatusOK || response.Body.String() != subtitleSearchSampleServed {
		t.Fatalf("status=%d body=%q", response.Code, response.Body.String())
	}
	if got := response.Header().Get("Content-Type"); got != "application/x-subrip; charset=utf-8" {
		t.Fatalf("Content-Type=%q", got)
	}
	if got := response.Header().Get("Content-Length"); got != strconv.Itoa(len(subtitleSearchSampleServed)) {
		t.Fatalf("Content-Length=%q", got)
	}
	assertPrivateNoStore(t, response)
	downloads := f.fake.matching("api.opensubtitles.com", "/api/v1/download")
	if len(downloads) != 1 || downloads[0].Method != http.MethodPost || downloads[0].Header.Get("Api-Key") != "fixture-api-key" ||
		downloads[0].Header.Get("Content-Type") != "application/json" {
		t.Fatalf("download requests=%+v", downloads)
	}
	if !reflect.DeepEqual(decodeJSONMap(t, []byte(downloads[0].Body)), map[string]any{"file_id": 7001.0, "sub_format": "srt"}) {
		t.Fatalf("download body=%s", downloads[0].Body)
	}
	links := f.fake.matching("dl.opensubtitles.org", "")
	if len(links) != 1 || links[0].Header.Get("Api-Key") != "" || links[0].Header.Get("Authorization") != "" ||
		links[0].Header.Get("User-Agent") != "OpenIPTV v1.0" {
		t.Fatalf("file fetch=%+v", links)
	}
	var language, fileName, requestedBy string
	var byteCount int
	if err := f.service.store.db.QueryRow(`SELECT language, file_name, byte_count, requested_by FROM subtitle_search_files WHERE file_id=7001`).
		Scan(&language, &fileName, &byteCount, &requestedBy); err != nil {
		t.Fatal(err)
	}
	// The language is OpenSubtitles' listing (Arabic), not the "EN" the client sent.
	if language != "ar" || fileName != "sub-7001.srt" || byteCount != len(subtitleSearchSampleServed) || requestedBy != "viewer-a" {
		t.Fatalf("saved row=%s %s %d %s", language, fileName, byteCount, requestedBy)
	}
	if got := f.service.subtitleSearch.remainingLabel(); got != "95" {
		t.Fatalf("remaining=%s", got)
	}

	// Another account, a prepare request, and another language label all get
	// the saved file without OpenSubtitles.
	f.service.subtitleSearch.cfg.DailyLimit = 1
	for _, target := range []string{f.filePath(7001, f.movie.ID, "ar"), f.filePath(7001, f.episode.ID, "en") + "&purpose=prepare"} {
		again := f.get(t, target, "token-b")
		if again.Code != http.StatusOK || again.Body.String() != subtitleSearchSampleServed {
			t.Fatalf("cached status=%d body=%q", again.Code, again.Body.String())
		}
	}
	// One search tied 7001 to the movie, one download, one fetch; the saved
	// file's later requests add nothing.
	if got := len(f.fake.matching("", "")); got != 3 {
		t.Fatalf("a saved file went upstream: %d requests", got)
	}
	if fresh := f.get(t, f.filePath(7002, f.movie.ID, "en"), "token-b"); fresh.Code != http.StatusOK {
		t.Fatalf("saved files counted toward the limit: status=%d", fresh.Code)
	}
	if count, err := f.service.store.SubtitleSearchFilesFetchedSince(t.Context(), "viewer-b", time.Now().Add(-time.Hour)); err != nil || count != 1 {
		t.Fatalf("viewer-b downloads=%d err=%v", count, err)
	}
}

func TestSubtitleFileSpendsOneDownloadForConcurrentRequests(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	release := make(chan struct{})
	f.fake.setHandler(func(w http.ResponseWriter, r *http.Request, body string) {
		if r.Host == "dl.opensubtitles.org" {
			<-release
		}
		f.fake.serveDefault(w, r, body)
	})
	results := make(chan *httptest.ResponseRecorder, 2)
	go func() { results <- f.get(t, f.filePath(7001, f.movie.ID, "en"), "token-a") }()
	deadline := time.Now().Add(5 * time.Second)
	for len(f.fake.matching("dl.opensubtitles.org", "")) == 0 {
		if time.Now().After(deadline) {
			t.Fatal("the first download did not start")
		}
		time.Sleep(5 * time.Millisecond)
	}
	go func() { results <- f.get(t, f.filePath(7001, f.movie.ID, "en"), "token-b") }()
	time.Sleep(50 * time.Millisecond)
	close(release)
	for range 2 {
		if response := <-results; response.Code != http.StatusOK || response.Body.String() != subtitleSearchSampleServed {
			t.Fatalf("status=%d body=%q", response.Code, response.Body.String())
		}
	}
	if got := len(f.fake.matching("", "/api/v1/download")); got != 1 {
		t.Fatalf("concurrent requests spent %d downloads", got)
	}
}

func TestSubtitleFileEnforcesTheDailyLimit(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{DailyLimit: 2})
	for _, fileID := range []int64{1, 2} {
		if response := f.get(t, f.filePath(fileID, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
			t.Fatalf("file %d status=%d", fileID, response.Code)
		}
	}
	limited := f.get(t, f.filePath(3, f.movie.ID, "en"), "token-a")
	if limited.Code != http.StatusTooManyRequests || limited.Header().Get("Retry-After") != "3600" ||
		decodeJSONMap(t, limited.Body.Bytes())["code"] != "subtitle_download_limit" {
		t.Fatalf("limit status=%d retry=%q", limited.Code, limited.Header().Get("Retry-After"))
	}
	if got := len(f.fake.matching("", "/api/v1/download")); got != 2 {
		t.Fatalf("the limit let %d downloads through", got)
	}
	if response := f.get(t, f.filePath(1, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("saved file after the limit status=%d", response.Code)
	}
	if response := f.get(t, f.filePath(3, f.movie.ID, "en"), "token-b"); response.Code != http.StatusOK {
		t.Fatalf("another account status=%d", response.Code)
	}

	// A charged download that could not be read still counts.
	unreadable := newSubtitleSearchFixture(t, SubtitleSearchConfig{DailyLimit: 1})
	unreadable.fake.setFile("10", []byte("not a subtitle"))
	if response := unreadable.get(t, unreadable.filePath(10, unreadable.movie.ID, "en"), "token-a"); response.Code != http.StatusUnprocessableEntity {
		t.Fatalf("unreadable status=%d body=%s", response.Code, response.Body.String())
	}
	if response := unreadable.get(t, unreadable.filePath(11, unreadable.movie.ID, "en"), "token-a"); response.Code != http.StatusTooManyRequests {
		t.Fatalf("after an unreadable download status=%d", response.Code)
	}
	// One OpenSubtitles refused without charging does not.
	refused := newSubtitleSearchFixture(t, SubtitleSearchConfig{DailyLimit: 1})
	refused.fake.setHandler(func(w http.ResponseWriter, r *http.Request, body string) {
		if strings.Contains(body, `"file_id":20`) {
			http.Error(w, "gone", http.StatusNotFound)
			return
		}
		refused.fake.serveDefault(w, r, body)
	})
	if response := refused.get(t, refused.filePath(20, refused.movie.ID, "en"), "token-a"); response.Code != http.StatusNotFound {
		t.Fatalf("missing file status=%d", response.Code)
	}
	if response := refused.get(t, refused.filePath(21, refused.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("after an uncharged refusal status=%d", response.Code)
	}
}

func TestSubtitleFilePreparationKeepsTheLastDownloads(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	f.fake.setRemaining(subtitleSearchPrepareReserve + 1)
	if response := f.get(t, f.filePath(1, f.movie.ID, "en")+"&purpose=prepare", "token-a"); response.Code != http.StatusOK {
		t.Fatalf("prepare with downloads to spare status=%d", response.Code)
	}
	f.fake.setRemaining(subtitleSearchPrepareReserve)
	if response := f.get(t, f.filePath(2, f.movie.ID, "en")+"&purpose=prepare", "token-a"); response.Code != http.StatusOK {
		t.Fatalf("prepare before the count was known status=%d", response.Code)
	}
	deferred := f.get(t, f.filePath(3, f.movie.ID, "en")+"&purpose=prepare", "token-a")
	retry, _ := strconv.Atoi(deferred.Header().Get("Retry-After"))
	if deferred.Code != http.StatusTooManyRequests || retry < 7000 || retry > 7200 ||
		decodeJSONMap(t, deferred.Body.Bytes())["code"] != "subtitle_prepare_deferred" {
		t.Fatalf("low remaining prepare status=%d retry=%q", deferred.Code, deferred.Header().Get("Retry-After"))
	}
	if got := len(f.fake.matching("", "/api/v1/download")); got != 2 {
		t.Fatalf("a deferred preparation went upstream: %d downloads", got)
	}
	if response := f.get(t, f.filePath(1, f.movie.ID, "en")+"&purpose=prepare", "token-a"); response.Code != http.StatusOK {
		t.Fatalf("prepare of a saved file status=%d", response.Code)
	}
	if response := f.get(t, f.filePath(3, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("the viewer's own request status=%d", response.Code)
	}

	quota := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	quota.fake.setHandler(func(w http.ResponseWriter, _ *http.Request, _ string) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusNotAcceptable)
		_ = json.NewEncoder(w).Encode(map[string]any{"message": "You have downloaded your allowed 20 subtitles for 24h",
			"remaining": 0, "reset_time_utc": time.Now().UTC().Add(time.Hour).Format(time.RFC3339)})
	})
	exhausted := quota.get(t, quota.filePath(1, quota.movie.ID, "en"), "token-a")
	retry, _ = strconv.Atoi(exhausted.Header().Get("Retry-After"))
	if exhausted.Code != http.StatusTooManyRequests || retry < 3500 || retry > 3600 {
		t.Fatalf("quota status=%d retry=%q", exhausted.Code, exhausted.Header().Get("Retry-After"))
	}
	if response := quota.get(t, quota.filePath(2, quota.movie.ID, "en")+"&purpose=prepare", "token-a"); response.Code != http.StatusTooManyRequests {
		t.Fatalf("prepare after an exhausted quota status=%d", response.Code)
	}
	if got := len(quota.fake.matching("", "/api/v1/download")); got != 1 {
		t.Fatalf("prepare after an exhausted quota went upstream: %d", got)
	}
}

func TestSubtitleFileRefusesUnsafeLinks(t *testing.T) {
	for name, tc := range map[string]struct {
		link     string
		redirect string
	}{
		"other host":           {link: "https://evil.example/download/1/sub.srt"},
		"look-alike host":      {link: "https://opensubtitles.org.evil.example/download/1/sub.srt"},
		"plain http":           {link: "http://dl.opensubtitles.org/download/1/sub.srt"},
		"credentials":          {link: "https://user:pass@dl.opensubtitles.org/download/1/sub.srt"},
		"redirect elsewhere":   {link: "https://dl.opensubtitles.org/download/1/sub.srt", redirect: "https://evil.example/sub.srt"},
		"redirect to http":     {link: "https://dl.opensubtitles.org/download/1/sub.srt", redirect: "http://dl.opensubtitles.org/sub.srt"},
		"no link":              {link: ""},
		"redirect within osdb": {link: "https://osdb.link/x", redirect: "https://www.opensubtitles.com/download/1/sub.srt"},
	} {
		f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
		f.fake.setHandler(func(w http.ResponseWriter, r *http.Request, body string) {
			switch {
			case r.URL.Path == "/api/v1/download":
				writeFakeJSON(w, map[string]any{"link": tc.link, "remaining": 50})
			case tc.redirect != "" && (r.Host == "dl.opensubtitles.org" || r.Host == "osdb.link"):
				http.Redirect(w, r, tc.redirect, http.StatusFound)
			default:
				f.fake.serveDefault(w, r, body)
			}
		})
		response := f.get(t, f.filePath(1, f.movie.ID, "en"), "token-a")
		if name == "redirect within osdb" {
			if response.Code != http.StatusOK || response.Body.String() != subtitleSearchSampleServed {
				t.Fatalf("%s: status=%d body=%s", name, response.Code, response.Body.String())
			}
			continue
		}
		if response.Code != http.StatusServiceUnavailable {
			t.Fatalf("%s: status=%d body=%s", name, response.Code, response.Body.String())
		}
		if got := f.fake.matching("evil.example", ""); len(got) != 0 {
			t.Fatalf("%s: fetched from an unsafe host", name)
		}
		if got := f.fake.matching("opensubtitles.org.evil.example", ""); len(got) != 0 {
			t.Fatalf("%s: fetched from a look-alike host", name)
		}
		if count, err := f.service.store.SubtitleSearchFilesFetchedSince(t.Context(), "viewer-a", time.Now().Add(-time.Hour)); err != nil || count != 1 {
			t.Fatalf("%s: a charged download was not counted: %d %v", name, count, err)
		}
	}
}

func TestSubtitleFileBoundsSizes(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	f.fake.setFile("1", []byte(strings.Repeat("x", maximumSubtitleDownloadBytes+1)))
	if response := f.get(t, f.filePath(1, f.movie.ID, "en"), "token-a"); response.Code != http.StatusRequestEntityTooLarge {
		t.Fatalf("raw too large status=%d", response.Code)
	}
	var big strings.Builder
	for index := range 16000 {
		fmt.Fprintf(&big, "%d\n%s --> %s\n%s\n\n", index+1, formatSubRipTime(int64(index)*1000),
			formatSubRipTime(int64(index)*1000+900), strings.Repeat("y", 120))
	}
	f.fake.setFile("2", []byte(big.String()))
	if response := f.get(t, f.filePath(2, f.movie.ID, "en"), "token-a"); response.Code != http.StatusRequestEntityTooLarge {
		t.Fatalf("formatted too large status=%d", response.Code)
	}
	var saved int
	if err := f.service.store.db.QueryRow(`SELECT COUNT(*) FROM subtitle_search_files`).Scan(&saved); err != nil || saved != 0 {
		t.Fatalf("oversized files were saved: %d %v", saved, err)
	}
}

func TestSubtitleSearchWithTheKeyAloneNeverLogsIn(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	if response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("search status=%d", response.Code)
	}
	if response := f.get(t, f.filePath(7001, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("file status=%d", response.Code)
	}
	requests := f.fake.matching("", "")
	if len(requests) != 3 {
		t.Fatalf("requests=%+v", requests)
	}
	for _, request := range requests {
		if request.Path == "/api/v1/login" || request.Header.Get("Authorization") != "" {
			t.Fatalf("key-only configuration logged in or sent a token: %s %s %v", request.Method, request.Path, request.Header)
		}
	}
}

func TestSubtitleFilePausesDownloadsWhileTheQuotaIsSpent(t *testing.T) {
	for name, tc := range map[string]struct {
		status           int
		retryAfter       string
		resetIn          time.Duration
		minimum, maximum int
	}{
		"406 with a reset time": {status: http.StatusNotAcceptable, resetIn: 3 * time.Hour, minimum: 10700, maximum: 10800},
		"403 without a reset":   {status: http.StatusForbidden, minimum: 3599, maximum: 3600},
		"429 with Retry-After":  {status: http.StatusTooManyRequests, retryAfter: "90", minimum: 89, maximum: 90},
		"429 alone":             {status: http.StatusTooManyRequests, minimum: 3599, maximum: 3600},
	} {
		f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
		if response := f.get(t, f.filePath(1, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
			t.Fatalf("%s: first download status=%d", name, response.Code)
		}
		f.fake.setHandler(func(w http.ResponseWriter, r *http.Request, body string) {
			if r.URL.Path != "/api/v1/download" {
				f.fake.serveDefault(w, r, body)
				return
			}
			if tc.retryAfter != "" {
				w.Header().Set("Retry-After", tc.retryAfter)
			}
			answer := map[string]any{"message": "You have downloaded your allowed 5 subtitles for 24h", "remaining": 0}
			if tc.resetIn > 0 {
				answer["reset_time_utc"] = time.Now().UTC().Add(tc.resetIn).Format(time.RFC3339)
			}
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(tc.status)
			_ = json.NewEncoder(w).Encode(answer)
		})
		assertPaused := func(response *httptest.ResponseRecorder, label string) {
			t.Helper()
			retry, _ := strconv.Atoi(response.Header().Get("Retry-After"))
			if response.Code != http.StatusTooManyRequests || retry < tc.minimum || retry > tc.maximum ||
				decodeJSONMap(t, response.Body.Bytes())["error"] != "OpenSubtitles daily download limit reached; try again later" ||
				decodeJSONMap(t, response.Body.Bytes())["code"] != "opensubtitles_quota" {
				t.Fatalf("%s %s: status=%d retry=%q body=%s", name, label, response.Code,
					response.Header().Get("Retry-After"), response.Body.String())
			}
		}
		assertPaused(f.get(t, f.filePath(2, f.movie.ID, "en"), "token-a"), "refused")
		spent := len(f.fake.matching("", "/api/v1/download"))
		assertPaused(f.get(t, f.filePath(3, f.movie.ID, "en"), "token-b"), "paused")
		assertPaused(f.get(t, f.filePath(3, f.movie.ID, "en")+"&purpose=prepare", "token-b"), "paused prepare")
		if got := len(f.fake.matching("", "/api/v1/download")); got != spent {
			t.Fatalf("%s: downloads during the pause went upstream: %d then %d", name, spent, got)
		}
		if cached := f.get(t, f.filePath(1, f.movie.ID, "en"), "token-b"); cached.Code != http.StatusOK || cached.Body.String() != subtitleSearchSampleServed {
			t.Fatalf("%s: cached file during the pause status=%d", name, cached.Code)
		}
		if search := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); search.Code != http.StatusOK {
			t.Fatalf("%s: search during the pause status=%d", name, search.Code)
		}
	}
}

func TestSubtitleFilePausesAfterTheLastDownloadUntilTheReset(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	f.fake.setRemaining(0)
	if response := f.get(t, f.filePath(1, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("last download status=%d", response.Code)
	}
	paused := f.get(t, f.filePath(2, f.movie.ID, "en"), "token-a")
	retry, _ := strconv.Atoi(paused.Header().Get("Retry-After"))
	if paused.Code != http.StatusTooManyRequests || retry < 7100 || retry > 7200 {
		t.Fatalf("after the last download status=%d retry=%q", paused.Code, paused.Header().Get("Retry-After"))
	}
	if got := len(f.fake.matching("", "/api/v1/download")); got != 1 {
		t.Fatalf("a paused download went upstream: %d", got)
	}
	if cached := f.get(t, f.filePath(1, f.movie.ID, "en"), "token-b"); cached.Code != http.StatusOK {
		t.Fatalf("cached file during the pause status=%d", cached.Code)
	}
	later := time.Now().Add(3 * time.Hour)
	f.service.subtitleSearch.now = func() time.Time { return later }
	if response := f.get(t, f.filePath(2, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("after the reset status=%d body=%s", response.Code, response.Body.String())
	}
}

func TestOpenAPISubtitleSearchSchemasMatchTheWire(t *testing.T) {
	var document struct {
		Paths      map[string]any `yaml:"paths"`
		Components struct {
			Schemas map[string]struct {
				Required   []string       `yaml:"required"`
				Properties map[string]any `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{"/v1/me/subtitle-search", "/v1/me/subtitle-files/{file_id}"} {
		if document.Paths[path] == nil {
			t.Fatalf("OpenAPI lacks %s", path)
		}
	}
	for name, value := range map[string]any{"SubtitleSearchItem": SubtitleSearchItem{}, "SubtitleSearchIdentity": SubtitleSearchIdentity{}} {
		schema := document.Components.Schemas[name]
		var required []string
		fields := reflect.TypeOf(value)
		for index := range fields.NumField() {
			tag, options, _ := strings.Cut(fields.Field(index).Tag.Get("json"), ",")
			if schema.Properties[tag] == nil {
				t.Errorf("%s.%s is not documented", name, tag)
			}
			if options != "omitempty" {
				required = append(required, tag)
			}
		}
		if len(schema.Properties) != fields.NumField() || !reflect.DeepEqual(required, schema.Required) {
			t.Errorf("%s: documented %d properties required %v, wire has %d required %v",
				name, len(schema.Properties), schema.Required, fields.NumField(), required)
		}
	}
}

// fakeOpenSubtitlesAccount answers /login (good credentials only) and /download
// by token; every download needs a login, as for an API key without anonymous
// downloads.
func fakeOpenSubtitlesAccount(f *fakeOpenSubtitles, login func(w http.ResponseWriter) bool, download func(token string) int) {
	f.setHandler(func(w http.ResponseWriter, r *http.Request, body string) {
		switch {
		case r.URL.Path == "/api/v1/login":
			if !login(w) {
				return
			}
			var credentials map[string]string
			_ = json.Unmarshal([]byte(body), &credentials)
			if credentials["username"] != "viewer" || credentials["password"] != "secret password" {
				http.Error(w, `{"message":"invalid credentials"}`, http.StatusUnauthorized)
				return
			}
			writeFakeJSON(w, map[string]any{"token": fmt.Sprintf("token-%d-abcdefghijklmnop", len(f.matching("", "/api/v1/login"))), "status": 200})
		case r.URL.Path == "/api/v1/download":
			if status := download(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")); status != http.StatusOK {
				http.Error(w, `{"message":"no"}`, status)
				return
			}
			f.serveDefault(w, r, body)
		case r.URL.Path == "/api/v1/subtitles":
			_, _ = io.WriteString(w, openSubtitlesSearchFixtureJSON)
		default:
			f.serveDefault(w, r, body)
		}
	})
}

// testClock drives the client's time; waits advance it instead of sleeping.
func testClock(f *subtitleSearchFixture) (advance func(time.Duration), waits *[]time.Duration) {
	at := time.Date(2026, 11, 29, 10, 0, 0, 0, time.UTC)
	var mu sync.Mutex
	recorded := []time.Duration{}
	client := f.service.subtitleSearch.client
	client.now = func() time.Time { mu.Lock(); defer mu.Unlock(); return at }
	f.service.subtitleSearch.now = client.now
	client.wait = func(_ context.Context, d time.Duration) error {
		mu.Lock()
		defer mu.Unlock()
		recorded = append(recorded, d)
		at = at.Add(d)
		return nil
	}
	return func(d time.Duration) { mu.Lock(); at = at.Add(d); mu.Unlock() }, &recorded
}

func TestSubtitleFileLogsInAgainOnceWhenADownloadIsRefusedThenFailsClearly(t *testing.T) {
	login := OpenSubtitlesConfig{Username: "viewer", Password: "secret password"}
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: login})
	advance, waits := testClock(f)
	fakeOpenSubtitlesAccount(f.fake, func(http.ResponseWriter) bool { return true }, func(token string) int {
		if token == "token-1-abcdefghijklmnop" {
			return http.StatusUnauthorized // expired
		}
		return http.StatusOK
	})
	advance(time.Minute)
	if response := f.get(t, f.filePath(8101, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	downloads := f.fake.matching("", "/api/v1/download")
	if logins := f.fake.matching("", "/api/v1/login"); len(logins) != 2 || len(downloads) != 2 {
		t.Fatalf("logins=%d downloads=%d", len(logins), len(downloads))
	}
	for index, want := range []string{"Bearer token-1-abcdefghijklmnop", "Bearer token-2-abcdefghijklmnop"} {
		if got := downloads[index].Header.Get("Authorization"); got != want {
			t.Fatalf("download %d carried %q", index, got)
		}
	}
	if len(*waits) != 1 || (*waits)[0] != time.Second {
		t.Fatalf("logins were not spaced a second apart: waits=%v", *waits)
	}

	// Refused again after the fresh login: one re-login, then a clear 503.
	always := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: login})
	testClock(always)
	fakeOpenSubtitlesAccount(always.fake, func(http.ResponseWriter) bool { return true }, func(string) int { return http.StatusUnauthorized })
	response := always.get(t, always.filePath(8102, always.movie.ID, "en"), "token-a")
	if response.Code != http.StatusServiceUnavailable || decodeJSONMap(t, response.Body.Bytes())["code"] != "opensubtitles_unauthorized" ||
		response.Header().Get("Retry-After") == "" || response.Header().Get("WWW-Authenticate") != "" {
		t.Fatalf("status=%d headers=%v body=%s", response.Code, response.Header(), response.Body.String())
	}
	if logins, downloads := always.fake.matching("", "/api/v1/login"), always.fake.matching("", "/api/v1/download"); len(logins) != 2 || len(downloads) != 2 {
		t.Fatalf("logins=%d downloads=%d", len(logins), len(downloads))
	}
}

func TestSubtitleSearchNeverRetriesARefusedLoginForHours(t *testing.T) {
	var logs strings.Builder
	log.SetOutput(&logs)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: OpenSubtitlesConfig{Username: "viewer", Password: "changed"}})
	advance, _ := testClock(f)
	fakeOpenSubtitlesAccount(f.fake, func(http.ResponseWriter) bool { return true }, func(token string) int {
		if token == "" {
			return http.StatusUnauthorized // no anonymous downloads for this key
		}
		return http.StatusOK
	})
	logins := func() int { return len(f.fake.matching("", "/api/v1/login")) }
	for i := 0; i < 5; i++ {
		if response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
			t.Fatalf("search %d status=%d: search keeps working on the key alone", i, response.Code)
		}
		f.service.subtitleSearch.cache = newSubtitleSearchCache(time.Hour)
		response := f.get(t, f.filePath(int64(8200+i), f.movie.ID, "en"), "token-a")
		if response.Code != http.StatusServiceUnavailable || decodeJSONMap(t, response.Body.Bytes())["code"] != "opensubtitles_login_rejected" {
			t.Fatalf("download %d status=%d body=%s", i, response.Code, response.Body.String())
		}
		if retry, _ := strconv.Atoi(response.Header().Get("Retry-After")); retry != 6*3600-i*1800 {
			t.Fatalf("Retry-After=%s", response.Header().Get("Retry-After"))
		}
		advance(30 * time.Minute)
	}
	if logins() != 1 || len(f.fake.matching("", "/api/v1/download")) != 0 {
		t.Fatalf("logins=%d downloads=%d: a refused login was retried or a download spent", logins(), len(f.fake.matching("", "/api/v1/download")))
	}
	if !strings.Contains(logs.String(), "event=subtitle_search_login_rejected status=401 attempts=1 next_attempt_in=6h0m0s") {
		t.Fatalf("logs=%s", logs.String())
	}
	advance(4 * time.Hour) // past six hours since the refusal
	_ = f.get(t, f.filePath(8300, f.movie.ID, "en"), "token-a")
	if logins() != 2 || !strings.Contains(logs.String(), "attempts=2 next_attempt_in=12h0m0s") {
		t.Fatalf("logins=%d logs=%s", logins(), logs.String())
	}
	for _, hours := range []time.Duration{11, 2} {
		advance(hours * time.Hour)
		_ = f.get(t, f.filePath(8301, f.movie.ID, "en"), "token-a")
	}
	if logins() != 3 || !strings.Contains(logs.String(), "attempts=3 next_attempt_in=24h0m0s") {
		t.Fatalf("logins=%d: the back-off doubles; logs=%s", logins(), logs.String())
	}

	// Fixed credentials: the next attempt after the wait logs in and downloads again.
	f.service.subtitleSearch.client.password = "secret password"
	advance(25 * time.Hour)
	// A day later the earlier offers have expired: the catalog searches again and finds 7003.
	if response := f.get(t, f.filePath(7003, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK || logins() != 4 {
		t.Fatalf("status=%d logins=%d", response.Code, logins())
	}
	if client := f.service.subtitleSearch.client; client.rejections != 0 || !client.rejectedUntil.IsZero() {
		t.Fatalf("rejections=%d until=%v", client.rejections, client.rejectedUntil)
	}
}

func TestSubtitleSearchHonoursTheLoginRateLimit(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: OpenSubtitlesConfig{Username: "viewer", Password: "secret password"}})
	advance, _ := testClock(f)
	limited := true
	fakeOpenSubtitlesAccount(f.fake, func(w http.ResponseWriter) bool {
		if limited {
			w.Header().Set("Retry-After", "120")
			http.Error(w, `{"message":"Throttle limit reached"}`, http.StatusTooManyRequests)
			return false
		}
		return true
	}, func(string) int { return http.StatusOK })
	response := f.get(t, f.filePath(8401, f.movie.ID, "en"), "token-a")
	if response.Code != http.StatusTooManyRequests || response.Header().Get("Retry-After") != "120" {
		t.Fatalf("status=%d retry=%s", response.Code, response.Header().Get("Retry-After"))
	}
	advance(119 * time.Second)
	_ = f.get(t, f.filePath(8401, f.movie.ID, "en"), "token-a")
	if logins := f.fake.matching("", "/api/v1/login"); len(logins) != 1 {
		t.Fatalf("logged in again inside Retry-After: %d", len(logins))
	}
	limited = false
	advance(2 * time.Second)
	if response := f.get(t, f.filePath(8401, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	if logins := f.fake.matching("", "/api/v1/login"); len(logins) != 2 {
		t.Fatalf("logins=%d", len(logins))
	}
}

func TestSubtitleSearchRenewsTheTokenBeforeItExpires(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: OpenSubtitlesConfig{Username: "viewer", Password: "secret password"}})
	advance, _ := testClock(f)
	fakeOpenSubtitlesAccount(f.fake, func(http.ResponseWriter) bool { return true }, func(string) int { return http.StatusOK })
	for _, step := range []time.Duration{0, 22 * time.Hour, 2 * time.Hour} {
		advance(step)
		f.service.subtitleSearch.cache = newSubtitleSearchCache(time.Hour)
		if response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
			t.Fatalf("status=%d", response.Code)
		}
	}
	if logins := f.fake.matching("", "/api/v1/login"); len(logins) != 2 {
		t.Fatalf("logins=%d: one login per token lifetime", len(logins))
	}
}

// Review follow-up -----------------------------------------------------------

func TestSubtitleFileMustBeOfferedForItsTitleAndFailuresAreKept(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{DailyLimit: 5})
	// Never listed for this title: refused without spending a download.
	response := f.get(t, f.filePath(999001, f.movie.ID, "en"), "token-a")
	if response.Code != http.StatusNotFound || decodeJSONMap(t, response.Body.Bytes())["code"] != "subtitle_file_not_offered" {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	if downloads := f.fake.matching("", "/api/v1/download"); len(downloads) != 0 {
		t.Fatalf("an unoffered file spent %d downloads", len(downloads))
	}
	if searches := f.fake.matching("", "/api/v1/subtitles"); len(searches) != 1 {
		t.Fatalf("the catalog checks the listing once: %d searches", len(searches))
	}
	// Listed (found by that search): downloaded.
	if response := f.get(t, f.filePath(7002, f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("listed file status=%d", response.Code)
	}

	// A file that can't be read is charged once, counted, and not tried again,
	// even after a restart.
	f.fake.setFile("7003", []byte("this is not a subtitle"))
	for attempt := 0; attempt < 3; attempt++ {
		if response := f.get(t, f.filePath(7003, f.movie.ID, "en"), "token-a"); response.Code != http.StatusUnprocessableEntity {
			t.Fatalf("attempt %d status=%d body=%s", attempt, response.Code, response.Body.String())
		}
	}
	restarted := newSubtitleSearchService(f.service.subtitleSearch.cfg, f.service.store, fakeOpenSubtitlesHTTPClient(t, f.fake))
	f.service.subtitleSearch = restarted
	if response := f.get(t, f.filePath(7003, f.movie.ID, "en"), "token-a"); response.Code != http.StatusUnprocessableEntity {
		t.Fatalf("after a restart status=%d", response.Code)
	}
	if downloads := f.fake.matching("", "/api/v1/download"); len(downloads) != 2 {
		t.Fatalf("downloads=%d: the unreadable file was charged more than once", len(downloads))
	}
	if count, err := f.service.store.SubtitleSearchFilesFetchedSince(t.Context(), "viewer-a", time.Now().Add(-time.Hour)); err != nil || count != 2 {
		t.Fatalf("counted=%d err=%v: the failed download must count", count, err)
	}
}

func TestSubtitleFileCharsetComesFromTheListingNotTheClient(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	// "مرحبا" in windows-1256, as an old Arabic SubRip file is encoded.
	arabic := []byte{0xe3, 0xd1, 0xcd, 0xc8, 0xc7}
	f.fake.setFile("7002", append([]byte("1\r\n00:00:01,000 --> 00:00:02,000\r\n"), append(arabic, "\r\n"...)...))
	// The first request says nothing about the language (or something wrong).
	response := f.get(t, "/v1/me/subtitle-files/7002?media_id="+url.QueryEscape(f.movie.ID), "token-a")
	if response.Code != http.StatusOK || !strings.Contains(response.Body.String(), "مرحبا") {
		t.Fatalf("status=%d body=%q", response.Code, response.Body.String())
	}
	again := f.get(t, f.filePath(7002, f.movie.ID, "en"), "token-b")
	if again.Body.String() != response.Body.String() {
		t.Fatalf("another account got %q", again.Body.String())
	}
}

func TestSubtitleSearchBacksOffEveryKindOfLoginFailure(t *testing.T) {
	login := OpenSubtitlesConfig{Username: "viewer", Password: "secret password"}
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: login})
	advance, _ := testClock(f)
	status := http.StatusInternalServerError
	fakeOpenSubtitlesAccount(f.fake, func(w http.ResponseWriter) bool {
		if status != http.StatusOK {
			http.Error(w, `{"message":"no"}`, status)
			return false
		}
		return true
	}, func(token string) int {
		if token == "" {
			return http.StatusUnauthorized
		}
		return http.StatusOK
	})
	logins := func() int { return len(f.fake.matching("", "/api/v1/login")) }
	// A 5xx: a minute's wait, then two; downloads say so, searches use the key.
	for _, step := range []time.Duration{0, 30 * time.Second} {
		advance(step)
		if response := f.get(t, f.filePath(8001, f.movie.ID, "en"), "token-a"); response.Code != http.StatusServiceUnavailable {
			t.Fatalf("download status=%d body=%s", response.Code, response.Body.String())
		}
	}
	if logins() != 1 || len(f.fake.matching("", "/api/v1/download")) != 0 {
		t.Fatalf("logins=%d downloads=%d", logins(), len(f.fake.matching("", "/api/v1/download")))
	}
	if response := f.get(t, f.searchPath(f.movie.ID, "en"), "token-a"); response.Code != http.StatusOK {
		t.Fatalf("search status=%d", response.Code)
	}
	advance(31 * time.Second)
	_ = f.get(t, f.filePath(8001, f.movie.ID, "en"), "token-a")
	if logins() != 2 {
		t.Fatalf("logins=%d after the minute", logins())
	}
	if client := f.service.subtitleSearch.client; client.failures != 2 || client.retryAt.Sub(client.lastLogin) != 2*time.Minute {
		t.Fatalf("failures=%d wait=%s", client.failures, client.retryAt.Sub(client.lastLogin))
	}
	// A 403 from /login is a refused account, never the download quota.
	status = http.StatusForbidden
	advance(3 * time.Minute)
	response := f.get(t, f.filePath(8002, f.movie.ID, "en"), "token-a")
	if response.Code != http.StatusServiceUnavailable || decodeJSONMap(t, response.Body.Bytes())["code"] != "opensubtitles_login_rejected" {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	if service := f.service.subtitleSearch; !service.remainingUntil.IsZero() {
		t.Fatalf("a refused login paused downloads until %v", service.remainingUntil)
	}
	advance(5 * time.Hour)
	_ = f.get(t, f.filePath(8002, f.movie.ID, "en"), "token-a")
	if logins() != 3 {
		t.Fatalf("logins=%d: a refused login waits six hours", logins())
	}
}

func TestSubtitleSearchLoginNeverHoldsARequestPastItsDeadline(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{OpenSubtitles: OpenSubtitlesConfig{Username: "viewer", Password: "secret password"}})
	release := make(chan struct{})
	fakeOpenSubtitlesAccount(f.fake, func(http.ResponseWriter) bool { <-release; return true }, func(string) int { return http.StatusOK })
	client := f.service.subtitleSearch.client
	ctx, cancel := context.WithTimeout(t.Context(), 50*time.Millisecond)
	defer cancel()
	started := time.Now()
	if _, err := client.currentSession(ctx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("err=%v", err)
	}
	if elapsed := time.Since(started); elapsed > time.Second {
		t.Fatalf("a slow login held the request for %s", elapsed)
	}
	// Nothing is locked meanwhile, and a later caller joins the same login.
	if err := client.loginRefused(); err != nil {
		t.Fatalf("loginRefused=%v", err)
	}
	joined := make(chan openSubtitlesSession, 1)
	go func() { session, _ := client.currentSession(context.Background()); joined <- session }()
	time.Sleep(20 * time.Millisecond)
	close(release)
	if session := <-joined; session.token == "" {
		t.Fatal("no token after the login finished")
	}
	if logins := f.fake.matching("", "/api/v1/login"); len(logins) != 1 {
		t.Fatalf("logins=%d: concurrent callers share one login", len(logins))
	}
}

func TestSubtitleSearchCollapsesIdenticalSearchesAndLimitsEachAccount(t *testing.T) {
	f := newSubtitleSearchFixture(t, SubtitleSearchConfig{})
	release := make(chan struct{})
	f.fake.setHandler(func(w http.ResponseWriter, r *http.Request, body string) {
		if r.URL.Path == "/api/v1/subtitles" {
			<-release
		}
		f.fake.serveDefault(w, r, body)
	})
	identity, err := f.service.store.subtitleSearchIdentity(t.Context(), f.movie.ID)
	if err != nil {
		t.Fatal(err)
	}
	service := f.service.subtitleSearch
	var group sync.WaitGroup
	results := make(chan int, 5)
	for i := 0; i < 5; i++ {
		group.Add(1)
		go func(i int) {
			defer group.Done()
			items, err := service.search(context.Background(), fmt.Sprintf("viewer-%d", i), identity, []string{"ar"}, false)
			if err == nil {
				results <- len(items)
			}
		}(i)
	}
	time.Sleep(50 * time.Millisecond)
	close(release)
	group.Wait()
	close(results)
	for count := range results {
		if count == 0 {
			t.Fatal("a joined search got nothing")
		}
	}
	if searches := f.fake.matching("", "/api/v1/subtitles"); len(searches) != 1 {
		t.Fatalf("five identical searches went upstream %d times", len(searches))
	}
	// One account: 30 uncached searches per ten minutes, then a 429; others unaffected.
	for i := 0; i < subtitleSearchAccountSearches; i++ {
		languages := []string{fmt.Sprintf("q%c%c", 'a'+i/26, 'a'+i%26)}
		if _, err := service.search(context.Background(), "viewer-z", identity, languages, false); err != nil {
			t.Fatalf("search %d: %v", i, err)
		}
	}
	_, err = service.search(context.Background(), "viewer-z", identity, []string{"zz"}, false)
	var failure *subtitleSearchError
	if !errors.Is(err, errSubtitleSearchRateLimited) || !errors.As(err, &failure) || failure.retryAfter <= 0 {
		t.Fatalf("err=%v", err)
	}
	if _, err := service.search(context.Background(), "viewer-z", identity, []string{"ar"}, false); err != nil {
		t.Fatalf("a cached search is free: %v", err)
	}
	if _, err := service.search(context.Background(), "viewer-1", identity, []string{"zz"}, false); err != nil {
		t.Fatalf("another account was limited: %v", err)
	}
}
