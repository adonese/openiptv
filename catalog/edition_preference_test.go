package main

import (
	"context"
	"encoding/json"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"go/types"
	"net/http"
	"os"
	"reflect"
	"sort"
	"strings"
	"testing"
)

// The names below are the copies frame-sampled on 2026-11-06.
func TestEditionLikelyBurnedInFollowsSampledMarkets(t *testing.T) {
	for _, test := range []struct {
		name      string
		burned    bool
		languages []string
	}{
		{name: "GR - Son-In-Law (2026)", burned: true, languages: []string{"el"}},
		{name: "AL - Son-in-Law (2026)", burned: true, languages: []string{"sq"}},
		{name: "AL - Back to the Future (1985)", burned: true, languages: []string{"sq"}},
		{name: "TR - The Marvels (2023)", burned: true, languages: []string{"tr"}},
		{name: "IS - Back to the Future (1985)"}, // mixed in the sample: 1 of 2
		{name: "RU - Napoleon (2023)"},
		{name: "DE - Oppenheimer (2023)"},
		{name: "AR-SUBS - Son-In-Law (2026)", burned: true},
		{name: "4K-NF - Son-in-Law (2026)"},
		{name: "NF - Son-in-Law (2026)"},
		{name: "SC - Son-in-Law (2026)"},
		{name: "PT - O Genro 2026"},
		{name: "NL - Back to the Future (1985)"},
		{name: "EN - Back to the Future (1985)"},
		{name: "EN-TOP - 30. Back to the Future (1985)"},
		{name: "UNV - Back to the Future (1985)"},
		{name: "Back to the Future - Part II"},
	} {
		if got := editionLikelyBurnedIn(test.name); got != test.burned {
			t.Errorf("%q burned in = %v, want %v", test.name, got, test.burned)
		}
		if got := editionMarketBurnedInLanguages(test.name); !reflect.DeepEqual(got, test.languages) {
			t.Errorf("%q market languages = %v, want %v", test.name, got, test.languages)
		}
	}
}

func TestEditionPreferenceListsCleanLargestCopiesFirst(t *testing.T) {
	// Widths are the ones measured for these copies, or 0 where none was.
	widths := map[string]int{
		"GR - Son-In-Law (2026)": 0, "AR-SUBS - Son-In-Law (2026)": 0, "PT - O Genro 2026": 1920,
		"NF - Son-in-Law (2026)": 1920, "4K-NF - Son-in-Law (2026)": 0, "AL - Son-in-Law (2026)": 0,
		"EN - Mission: Impossible - Fallout  (2018)": 1280, "4K-SC - Resident Evil (2026)": 3832,
	}
	score := func(name string) int { return editionPreferenceScore(name, widths[name], false) }
	if score("4K-NF - Son-in-Law (2026)") <= score("NF - Son-in-Law (2026)") {
		t.Fatal("a 4K label does not outrank a measured 1080p copy")
	}
	if score("4K-SC - Resident Evil (2026)") <= score("NF - Son-in-Law (2026)") {
		t.Fatal("a measured 3832-wide copy is not treated as 4K")
	}
	if score("NF - Son-in-Law (2026)") <= score("EN - Mission: Impossible - Fallout  (2018)") {
		t.Fatal("1080p does not outrank a measured 1280-wide copy")
	}
	if score("NF - Son-in-Law (2026)") != score("PT - O Genro 2026") {
		t.Fatal("section language changed the order without measured evidence")
	}
	for _, burned := range []string{"GR - Son-In-Law (2026)", "AR-SUBS - Son-In-Law (2026)", "AL - Son-in-Law (2026)"} {
		if score(burned) >= score("EN - Mission: Impossible - Fallout  (2018)") {
			t.Fatalf("%q is not ranked below every clean copy", burned)
		}
	}
	if got := editionPreferenceScore("4K-GR - Example (2026)", 3840, true); got >= editionPreferenceScore("Example (2026)", 0, false) {
		t.Fatalf("4K outweighs burned-in subtitles: %d", got)
	}
}

func TestMarketSubtitleHintOnlyForFilms(t *testing.T) {
	film := Media{Type: ContentMovie, Name: "GR - Son-In-Law (2026)"}
	populateMediaDerived(&film)
	hint := film.Presentation.SubtitleHint
	if hint == nil || hint.BurnedIn != presentationBurnedInLikely || !reflect.DeepEqual(hint.Languages, []string{"el"}) ||
		hint.Provenance != providerMarketProvenance {
		t.Fatalf("film hint = %#v", hint)
	}
	explicit := Media{Type: ContentMovie, Name: "AR-SUBS - Son-In-Law (2026)"}
	populateMediaDerived(&explicit)
	if explicit.Presentation.SubtitleHint == nil || explicit.Presentation.SubtitleHint.Provenance != presentationProvenanceProviderTitle {
		t.Fatalf("explicit marker lost its own hint: %#v", explicit.Presentation.SubtitleHint)
	}
	channel := Media{Type: ContentLive, Name: "AL - TV Klan HD"}
	populateMediaDerived(&channel)
	if channel.Presentation.SubtitleHint != nil {
		t.Fatalf("live channel got a subtitle hint: %#v", channel.Presentation.SubtitleHint)
	}
	series := Media{Type: ContentSeries, Name: "TR - Kurulus Osman (2019)"}
	populateMediaDerived(&series)
	if series.Presentation.SubtitleHint != nil {
		t.Fatalf("unsampled series got a market hint: %#v", series.Presentation.SubtitleHint)
	}
	clean := Media{Type: ContentMovie, Name: "NF - Son-in-Law (2026)"}
	populateMediaDerived(&clean)
	if clean.Presentation.SubtitleHint != nil {
		t.Fatalf("clean copy got a subtitle hint: %#v", clean.Presentation.SubtitleHint)
	}
}

func TestMovieVersionsListCleanCopiesFirst(t *testing.T) {
	movie := func(remote, name string) Media {
		year := 2026
		return Media{ID: stableMediaID(1, ContentMovie, remote), ProviderID: 1, RemoteID: remote, Type: ContentMovie,
			Name: name, CategoryRemoteID: "movies", Year: &year, Metadata: map[string]string{"tmdb_id": "1651233"}}
	}
	greek := movie("1969266", "GR - Son-In-Law (2026)")
	netflix := movie("1978525", "NF - Son-in-Law (2026)")
	uhd := movie("1976451", "4K-NF - Son-in-Law (2026)")
	arabic := movie("1971071", "AR-SUBS - Son-In-Law (2026)")
	other := movie("other", "NF - Another Film (2026)")
	other.Metadata = map[string]string{"tmdb_id": "42"}
	store := newVersionFixture(t, []Media{greek, netflix, uhd, arabic, other})
	scope := versionScope(t, store, "owner")
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	got, err := store.SeriesVersions(ctx, greek.ID, true)
	if err != nil {
		t.Fatal(err)
	}
	actual := []string{}
	for _, item := range got {
		actual = append(actual, item.Name)
	}
	want := []string{uhd.Name, netflix.Name, arabic.Name}
	if !reflect.DeepEqual(actual, want) {
		t.Fatalf("versions = %v, want %v", actual, want)
	}
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"owner-token": {Subject: "owner"}})
	response := performAccountRequest(service.Routes(), http.MethodGet, "/v1/media/"+greek.ID+"/versions", "", "owner-token")
	if response.Code != http.StatusOK || !strings.Contains(response.Body.String(), uhd.ID) {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	if !strings.Contains(response.Body.String(), `"burned_in":"LIKELY"`) {
		t.Fatalf("versions response lacks the burned-in hint: %s", response.Body.String())
	}
}

func TestSelectableSubtitlesOnlyOrderCopiesWithinAPictureClass(t *testing.T) {
	// Measured: NF Son-in-Law 1920 wide with 36 subtitle tracks, PT 1920 wide with none.
	if editionPreferenceScore("NF - Son-in-Law (2026)", 1920, true) <= editionPreferenceScore("PT - O Genro 2026", 1920, false) {
		t.Fatal("measured selectable subtitles do not order copies of one picture class")
	}
	for _, width := range []int{0, 960, 1280, 1920, 3840} {
		if editionPreferenceScore("Example (2026)", width, true) <= editionPreferenceScore("Example (2026)", width, false) {
			t.Errorf("width %d: selectable subtitles add nothing", width)
		}
	}
	// Width classes from SD up: subtitles never lift a copy into the next class.
	classes := []int{960, 1280, 1920, 3840}
	for index := 1; index < len(classes); index++ {
		lower := editionPreferenceScore("Example (2026)", classes[index-1], true)
		higher := editionPreferenceScore("Example (2026)", classes[index], false)
		if lower >= higher {
			t.Errorf("%d wide with subtitles (%d) outranks %d wide without (%d)", classes[index-1], lower, classes[index], higher)
		}
	}
	if editionPreferenceScore("4K-NF - Example (2026)", 0, false) <= editionPreferenceScore("NF - Example (2026)", 1920, true) {
		t.Error("subtitles on a 1080p copy outrank a 4K-labelled copy")
	}
	if editionPreferenceScore("GR - Example (2026)", 3840, true) >= editionPreferenceScore("Example (2026)", 0, false) {
		t.Error("subtitles lift a likely burned-in copy above a clean one")
	}
}

func TestMovieVersionsPreferMeasuredSelectableSubtitles(t *testing.T) {
	movie := func(remote, name string) Media {
		year := 2026
		return Media{ID: stableMediaID(1, ContentMovie, remote), ProviderID: 1, RemoteID: remote, Type: ContentMovie,
			Name: name, CategoryRemoteID: "movies", Year: &year, Metadata: map[string]string{"tmdb_id": "1651233"}}
	}
	greek := movie("1969266", "GR - Son-In-Law (2026)")
	netflix := movie("1978525", "NF - Son-in-Law (2026)")
	portuguese := movie("1980112", "PT - O Genro 2026")
	uhd := movie("1976451", "4K-NF - Son-in-Law (2026)")
	arabic := movie("1971071", "AR-SUBS - Son-In-Law (2026)")
	store := newVersionFixture(t, []Media{greek, netflix, portuguese, uhd, arabic})
	versionScope(t, store, "owner")
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"owner-token": {Subject: "owner"}})
	handler := service.Routes()
	observe := func(media Media, body string) {
		t.Helper()
		response := performAccountRequest(handler, http.MethodPut, "/v1/me/video-observations/"+media.ID, body, "owner-token")
		if response.Code != http.StatusOK {
			t.Fatalf("observe %s status=%d body=%s", media.Name, response.Code, response.Body.String())
		}
	}
	versions := func(query string) []string {
		t.Helper()
		response := performAccountRequest(handler, http.MethodGet, "/v1/media/"+greek.ID+"/versions"+query, "", "owner-token")
		var decoded ListResponse[Media]
		if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &decoded) != nil {
			t.Fatalf("versions status=%d body=%s", response.Code, response.Body.String())
		}
		names := []string{}
		for _, item := range decoded.Items {
			names = append(names, item.Name)
		}
		return names
	}

	// Both 1080p copies measured without track lists tie and fall back to ID order.
	observe(netflix, `{"width":1920,"height":800,"source":"MEDIA3_HEADER_READ"}`)
	observe(portuguese, `{"width":1920,"height":800,"source":"MEDIA3_HEADER_READ"}`)
	tied := versions("")
	if len(tied) != 4 || tied[0] != uhd.Name || tied[3] != arabic.Name {
		t.Fatalf("versions before track lists = %v", tied)
	}
	first, second := netflix, portuguese
	if tied[1] == portuguese.Name {
		first, second = portuguese, netflix
	}
	// The copy that lost the tie is measured with selectable subtitles, the
	// other with none, which is not evidence either way.
	subtitles := make([]string, 36)
	for index := range subtitles {
		subtitles[index] = fmt.Sprintf(`{"language":"l%d","default":false,"forced":false}`, index)
	}
	observe(second, `{"width":1920,"height":800,"source":"MEDIA3_HEADER_READ","subtitles":[`+strings.Join(subtitles, ",")+`]}`)
	observe(first, `{"width":1920,"height":800,"source":"MEDIA3_HEADER_READ","audio":[{"language":"pt","default":true}],"subtitles":[]}`)
	want := []string{uhd.Name, second.Name, first.Name, arabic.Name}
	if got := versions(""); !reflect.DeepEqual(got, want) {
		t.Fatalf("versions = %v, want %v", got, want)
	}
	for _, tc := range []struct{ language, first string }{
		{"pt-BR", first.Name}, {"por", first.Name}, {"fa", uhd.Name},
	} {
		if got := versions("?audio_language=" + tc.language); got[0] != tc.first {
			t.Errorf("audio_language=%s first=%s want %s", tc.language, got[0], tc.first)
		}
	}
	for _, query := range []string{"?audio_language=und", "?audio_language=en&audio_language=fa"} {
		response := performAccountRequest(handler, http.MethodGet, "/v1/media/"+greek.ID+"/versions"+query, "", "owner-token")
		if response.Code != http.StatusBadRequest {
			t.Errorf("%s status %d", query, response.Code)
		}
	}

}

func TestSeriesVersionsIgnoreMeasuredSubtitles(t *testing.T) {
	ids := map[string]string{"imdb": "tt0411008", "tmdb": "4607"}
	a := versionMedia("a", "GR - Lost (2004)", 2004, ids)
	b := versionMedia("b", "NF - Lost (2004)", 2004, ids)
	c := versionMedia("c", "4K-NF - Lost (2004)", 2004, ids)
	d := versionMedia("d", "Lost (2004)", 2004, ids)
	store := newVersionFixture(t, []Media{a, b, c, d})
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, versionScope(t, store, "owner"))
	order := func() []string {
		t.Helper()
		got, err := store.SeriesVersions(ctx, a.ID, true)
		if err != nil {
			t.Fatal(err)
		}
		ids := []string{}
		for _, item := range got {
			ids = append(ids, item.ID)
		}
		return ids
	}
	before := order()
	if len(before) != 3 || !sort.StringsAreSorted(before) {
		t.Fatalf("series versions before observations = %v", before)
	}
	// Measure the copy listed last as 4K with selectable subtitles.
	if _, err := store.RecordVideoObservation(t.Context(), before[2], VideoObservation{Width: 3840, Height: 2160,
		Source: videoObservationSourceHeaderRead, Subtitles: []ObservedSubtitleTrack{{Language: "en"}}}); err != nil {
		t.Fatal(err)
	}
	if after := order(); !reflect.DeepEqual(after, before) {
		t.Fatalf("series order changed from %v to %v", before, after)
	}
}

// The copy ranking and the measured track lists reach clients only through
// the movie branch of GET /v1/media/{id}/versions. Recommendations, Continue
// watching, home rows and series ordering never call them.
func TestEditionPreferenceOnlyOrdersMovieVersions(t *testing.T) {
	allowed := map[string][]string{
		"editionPreferenceScore":      {"seriesVersionsResponse"},
		"mediaHasSelectableSubtitles": {"seriesVersionsResponse"},
		"mediaVideoWidth":             {"seriesVersionsResponse"},
		"SubtitleTracks":              {"mediaHasSelectableSubtitles", "storedVideoMetadata"},
		"AudioTracks":                 {"storedVideoMetadata", "movieAudioPreference"},
		"seriesVersionsResponse":      {"SeriesVersions", "seriesVersions"},
		"SeriesVersions":              nil, // tests only
		"seriesVersions":              {"Routes"},
	}
	references := map[string]map[string]bool{}
	var scoreGuards, versionRoutes []string
	entries, err := os.ReadDir(".")
	if err != nil {
		t.Fatal(err)
	}
	fileSet := token.NewFileSet()
	for _, entry := range entries {
		name := entry.Name()
		if entry.IsDir() || !strings.HasSuffix(name, ".go") || strings.HasSuffix(name, "_test.go") {
			continue
		}
		file, err := parser.ParseFile(fileSet, name, nil, 0)
		if err != nil {
			t.Fatal(err)
		}
		for _, declaration := range file.Decls {
			owner, root := "<package scope>", ast.Node(nil)
			switch typed := declaration.(type) {
			case *ast.FuncDecl:
				owner, root = typed.Name.Name, typed.Body
			case *ast.GenDecl:
				if typed.Tok == token.VAR || typed.Tok == token.CONST {
					root = typed
				}
			}
			if root == nil || reflect.ValueOf(root).IsNil() {
				continue
			}
			var stack []ast.Node
			ast.Inspect(root, func(node ast.Node) bool {
				if node == nil {
					stack = stack[:len(stack)-1]
					return true
				}
				stack = append(stack, node)
				switch typed := node.(type) {
				case *ast.Ident:
					if _, watched := allowed[typed.Name]; watched {
						if references[typed.Name] == nil {
							references[typed.Name] = map[string]bool{}
						}
						references[typed.Name][owner] = true
					}
				case *ast.CallExpr:
					if function, ok := typed.Fun.(*ast.Ident); ok && function.Name == "editionPreferenceScore" {
						guard := ""
						for index := len(stack) - 2; index >= 0; index-- {
							if branch, ok := stack[index].(*ast.IfStmt); ok {
								guard = types.ExprString(branch.Cond)
								break
							}
						}
						scoreGuards = append(scoreGuards, guard)
					}
					if selector, ok := typed.Fun.(*ast.SelectorExpr); ok && selector.Sel.Name == "HandleFunc" && len(typed.Args) == 2 {
						usesVersions := false
						ast.Inspect(typed.Args[1], func(node ast.Node) bool {
							if ident, ok := node.(*ast.Ident); ok && ident.Name == "seriesVersions" {
								usesVersions = true
							}
							return true
						})
						if pattern, ok := typed.Args[0].(*ast.BasicLit); ok && usesVersions {
							versionRoutes = append(versionRoutes, pattern.Value)
						}
					}
				}
				return true
			})
		}
	}
	for name, owners := range allowed {
		got := []string{}
		for owner := range references[name] {
			got = append(got, owner)
		}
		sort.Strings(got)
		want := append([]string{}, owners...)
		sort.Strings(want)
		if len(got) == 0 && len(want) == 0 {
			continue
		}
		if !reflect.DeepEqual(got, want) {
			t.Errorf("%s is referenced from %v, want only %v", name, got, want)
		}
	}
	if !reflect.DeepEqual(scoreGuards, []string{"selected.MediaType == ContentMovie"}) {
		t.Errorf("editionPreferenceScore call guards = %q, want one call under the movie branch", scoreGuards)
	}
	if !reflect.DeepEqual(versionRoutes, []string{`"GET /v1/media/{series_id}/versions"`}) {
		t.Errorf("versions handler routes = %v", versionRoutes)
	}
}

func TestMovieAudioPreferenceUsesMeasuredPrimaryLanguage(t *testing.T) {
	for _, tc := range []struct {
		name   string
		tracks []ObservedAudioTrack
		want   int
	}{
		{"unknown", nil, 0}, {"measured silent", []ObservedAudioTrack{}, -1},
		{"other language", []ObservedAudioTrack{{Language: "ara"}}, -1},
		{"unlabelled", []ObservedAudioTrack{{Language: "und"}, {Language: "en"}}, 0},
		{"missing", []ObservedAudioTrack{{}}, 0},
		{"bibliographic Persian", []ObservedAudioTrack{{Language: "per"}}, 1},
		{"regional Persian", []ObservedAudioTrack{{Language: "fa_IR"}}, 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			copy := Media{Name: "IR - Example", VideoMetadata: &VideoMetadata{AudioTracks: tc.tracks}}
			if got := movieAudioPreference(copy, "fa"); got != tc.want {
				t.Fatalf("got %d want %d", got, tc.want)
			}
		})
	}
}
