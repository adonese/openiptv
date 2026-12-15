package webapp

// Guards for the web client's look: it shares the TV app's palette, typeface and
// focus language (deploy/tizen/app/launch.css :root), so the two read as one product.

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func getDemo(t *testing.T, server *Server, target string, header ...string) *httptest.ResponseRecorder {
	t.Helper()
	request := httptest.NewRequest(http.MethodGet, "http://web.test"+target, nil)
	for i := 0; i+1 < len(header); i += 2 {
		request.Header.Set(header[i], header[i+1])
	}
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	return response
}

func TestStandalonePlayerKeepsBackAndOnlyLoadsRelevantScripts(t *testing.T) {
	server := newDemoTestServer(t)
	for _, ua := range []string{"Mozilla/5.0", "Mozilla/5.0 (SMART-TV; Tizen 6.0)"} {
		for _, target := range []string{"/search?q=rain", "/watch/demo:movie:after-rain"} {
			body := getDemo(t, server, target, "User-Agent", ua).Body.String()
			player := strings.HasPrefix(target, "/watch/")
			if strings.Contains(body, "/static/remote.js?") != isSamsungTV(ua) ||
				strings.Contains(body, "/static/player.js?") != player ||
				strings.Contains(body, "/static/device-signin.js?") || !strings.Contains(body, "/static/app.js?") {
				t.Errorf("%s: unexpected scripts for %q", target, ua)
			}
			for _, script := range []string{"htmx-", "browse.js", "feed-activity.js"} {
				if strings.Contains(body, "/static/"+script) == player {
					t.Errorf("%s: wrong loading policy for %s", target, script)
				}
			}
		}
	}
}

func TestWebSharesTheTVPaletteTypefaceAndFocus(t *testing.T) {
	server := newDemoTestServer(t)
	css := getDemo(t, server, "/static/app.css").Body.String()
	for _, want := range []string{"--ink:#080c12", "--signal:#62d8b0", "--steel:#9fc9e6", "--on-air:#d93a3a", `font-family:"Archivo"`, "--focus:var(--text)"} {
		if !strings.Contains(css, want) {
			t.Errorf("app.css is missing the shared token %q", want)
		}
	}
	for _, old := range []string{"#c8ff35", "--lime", "#090b0a"} {
		if strings.Contains(strings.ToLower(css), old) {
			t.Errorf("app.css still carries the old palette %q", old)
		}
	}
	page := getDemo(t, server, "/").Body.String()
	if !strings.Contains(page, `name="theme-color" content="#080c12"`) || !strings.Contains(page, `class="brand-mark"`) {
		t.Error("the page chrome does not use the shared ink theme colour and brand mark")
	}
	font := getDemo(t, server, "/static/archivo.woff2?v=1")
	if font.Code != http.StatusOK || font.Header().Get("Content-Type") != "font/woff2" {
		t.Fatalf("Archivo font: status %d, content type %q", font.Code, font.Header().Get("Content-Type"))
	}
	for _, name := range []string{"archivo-latin.woff2", "archivo-latin-ext.woff2"} {
		url := server.renderer.Asset(name)
		if url == "" || !strings.Contains(css, "url("+strings.TrimPrefix(url, "/static/")+")") {
			t.Errorf("%s: stale stylesheet font URL", name)
		}
		if strings.Contains(page, url) != (name == "archivo-latin.woff2") {
			t.Errorf("%s: only preload the common character set", name)
		}
		response := getDemo(t, server, url)
		if response.Code != http.StatusOK || response.Header().Get("Content-Type") != "font/woff2" ||
			!strings.HasPrefix(response.Body.String(), "wOF2") || response.Body.Len() >= 55*1024 {
			t.Errorf("%s: unusable or oversized subset (%d bytes)", name, response.Body.Len())
		}
	}
}

// Boosted navigation swaps #content before htmx processes it, so a trigger scoped to the
// whole document ("from:select") binds to nothing and filters stop updating. Triggers must
// be relative to their form, and every request shows the shared progress bar.
func TestRequestsShowProgressAndFiltersStayLiveAfterNavigation(t *testing.T) {
	server := newDemoTestServer(t)
	for _, target := range []string{"/movies", "/search?q=rain", "/guide"} {
		body := getDemo(t, server, target).Body.String()
		if !strings.Contains(body, `hx-indicator="#loading-bar"`) || !strings.Contains(body, `id="loading-bar"`) {
			t.Errorf("%s: no shared request progress indicator", target)
		}
		partial := getDemo(t, server, target, "HX-Request", "true").Body.String()
		if strings.Contains(partial, "from:select") || strings.Contains(partial, "from:input") {
			t.Errorf("%s: a document-wide hx-trigger source breaks after boosted navigation", target)
		}
		if !strings.Contains(partial, `hx-trigger="`) {
			t.Errorf("%s: the picker or filters lost live updates", target)
		}
	}
}

// Phones get four section tabs plus More (Sport, Guide, Favorites, Settings); search is an
// icon in the header. Signed-out visitors see no section navigation, only Sign in.
func TestPhoneNavigationHasFourTabsAndMoreAndHidesWhenSignedOut(t *testing.T) {
	server := newDemoTestServer(t)
	body := getDemo(t, server, "/sports").Body.String()
	nav := body[strings.Index(body, `<nav class="primary-nav"`):strings.Index(body, "</nav>")]
	tabs := strings.Count(nav, `<a href="`) - strings.Count(nav, `class="nav-extra"`) - strings.Count(nav[strings.Index(nav, `id="more-menu"`):], `<a href="`)
	if tabs != 4 {
		t.Errorf("phone bar has %d section tabs, want 4 (Home, Live, Movies, Series)", tabs)
	}
	menu := nav[strings.Index(nav, `id="more-menu"`):]
	for _, want := range []string{`href="/sports" aria-current="page"`, `href="/guide"`, `href="/favorites"`, `href="/settings"`} {
		if !strings.Contains(menu, want) {
			t.Errorf("More menu is missing %s", want)
		}
	}
	if !strings.Contains(nav, `popovertarget="more-menu"`) || !strings.Contains(body, `class="compact-search" href="/search"`) {
		t.Error("phone navigation lacks the More button or the header search icon")
	}

	request := httptest.NewRequest(http.MethodGet, "/", nil)
	data := server.pageData(request, nil, "home", "Home", "")
	recorder := httptest.NewRecorder()
	if err := server.renderer.Render(recorder, request, "home", data); err != nil {
		t.Fatal(err)
	}
	guest := recorder.Body.String()
	if strings.Contains(guest, `class="primary-nav"`) || strings.Contains(guest, `class="quick-search"`) || !strings.Contains(guest, `href="/auth/login">Sign in</a>`) {
		t.Error("signed-out visitors should see only the brand and Sign in in the header")
	}
}

// Details read like the TV: the eyebrow says what the title is (never health), one meta line in
// the TV's order, a monogram when there is no artwork, numbered episodes and an auto season picker.
func TestDetailsSpeakToViewersNotOperators(t *testing.T) {
	server := newDemoTestServer(t)
	movie := getDemo(t, server, "/media/demo:movie:last-horizon").Body.String()
	for _, leak := range []string{"· ok", "· OK", ">ok<", "warning", "No synopsis"} {
		if strings.Contains(movie, leak) {
			t.Errorf("movie details show %q", leak)
		}
	}
	for _, want := range []string{`<p class="eyebrow">Movie</p>`, `<p class="meta-line"><span>2026</span><span>1 h 30 min</span><span>Science fiction</span></p>`, `class="detail-hero no-art"`, `<span class="monogram" aria-hidden="true">LH</span>`} {
		if !strings.Contains(movie, want) {
			t.Errorf("movie details lack %s", want)
		}
	}
	series := getDemo(t, server, "/media/demo:series:northern-lights").Body.String()
	if !strings.Contains(series, `<div class="episode-art"><span aria-hidden="true">1</span></div>`) || !strings.Contains(series, `<p class="episode-meta">45 min</p>`) {
		t.Error("episodes without stills need a number tile and a plain meta line")
	}

	request := httptest.NewRequest(http.MethodGet, "/media/x", nil)
	session := server.demoSession
	data := server.pageData(request, &session, "", "Details", "")
	data.Media = &MediaView{ID: "x", Title: "X", Kind: ContentSeries, RatingURL: "/actions/rate/x", CSRF: "c", Rated: "liked_it", WatchHref: "#episodes"}
	data.Notice = "Rating saved."
	data.Episodes = []EpisodeView{{ID: "e", Number: 3, Title: "Three", Href: "/watch/e"}}
	data.Seasons, data.SelectedSeason = []int{1, 2}, 2
	recorder := httptest.NewRecorder()
	if err := server.renderer.Render(recorder, request, "details", data); err != nil {
		t.Fatal(err)
	}
	body := recorder.Body.String()
	for _, want := range []string{
		`value="clear_rating" aria-pressed="true">Liked it</button>`, `value="loved_it" aria-pressed="false">Loved it</button>`,
		`<span class="rating-status" role="status">Rating saved.</span>`,
		`class="season-picker" action="/media/x" method="get" hx-get="/media/x" hx-trigger="change, submit"`, `<option value="2" selected>Season 2</option>`,
	} {
		if !strings.Contains(body, want) {
			t.Errorf("details lack %s", want)
		}
	}
	if strings.Contains(body, "Clear rating") {
		t.Error("a separate Clear rating button is back; pressing the chosen rating clears it")
	}
}

func TestMetaDurationAndGenresMatchTheTV(t *testing.T) {
	for _, test := range []struct {
		ms   int64
		want string
	}{{45 * 60000, "45 min"}, {60 * 60000, "1 h"}, {83 * 60000, "1 h 23 min"}, {20000, "1 min"}} {
		if got := metaDuration(&test.ms); got != test.want {
			t.Errorf("metaDuration(%d) = %q, want %q", test.ms, got, test.want)
		}
	}
	if got := metaGenres("Drama / Crime, drama|Thriller", 2); got != "Drama, Crime" {
		t.Errorf("metaGenres = %q", got)
	}
}

// Tiles carry at most a LIVE and a VIP badge, no one-click Hide, and one short meta line;
// the preview line names the kind in words (D3, D4, W6, W7).
func TestCardsCarryOnlyDistinguishingBadgesAndNoDestructiveAction(t *testing.T) {
	server := newDemoTestServer(t)
	home := getDemo(t, server, "/").Body.String()
	for _, gone := range []string{`title="Hide channel"`, `class="kind">movie`, `class="kind">series`, "Quick look", `data-preview-metadata="MOVIE`} {
		if strings.Contains(home, gone) {
			t.Errorf("home still renders %q", gone)
		}
	}
	if !strings.Contains(home, `<span class="kind live">Live</span>`) {
		t.Error("live tiles lost their LIVE badge")
	}
	if !strings.Contains(home, `data-preview-metadata="Movie · 2026 · 1 h 30 min · Science fiction"`) {
		t.Error("preview meta is not in the TV's order and words")
	}
	if !strings.Contains(home, " min left</p>") {
		t.Error("a title in progress should say how much is left")
	}
}

// An unknown address keeps the site chrome and offers a way on; empty and error states share
// one component (W9, W22, W23, D8).
func TestUnknownPagesAndEmptyStatesOfferAWayOn(t *testing.T) {
	server := newDemoTestServer(t)
	missing := getDemo(t, server, "/nope")
	body := missing.Body.String()
	if missing.Code != http.StatusNotFound || !strings.Contains(missing.Header().Get("Content-Type"), "text/html") {
		t.Fatalf("unknown page: status %d, type %q", missing.Code, missing.Header().Get("Content-Type"))
	}
	for _, want := range []string{`class="topbar"`, `class="primary-nav"`, `<h2>We can’t find that page</h2>`, `<a class="button primary" href="/">Back home</a>`, `<a class="button" href="/search">Search</a>`} {
		if !strings.Contains(body, want) {
			t.Errorf("404 page lacks %s", want)
		}
	}
	recordings := getDemo(t, server, "/recordings").Body.String()
	if strings.Contains(recordings, "DVR") || strings.Contains(recordings, "contract") || !strings.Contains(recordings, "Recordings are coming soon") {
		t.Error("recordings should say they are coming soon, in viewer words")
	}
	player := getDemo(t, server, "/watch/missing").Body.String()
	if !strings.Contains(player, `<section class="state">`) || !strings.Contains(player, `<a class="button primary" href="/">Back home</a>`) {
		t.Error("the player error is not the shared state with a Back home button")
	}
	if strings.Contains(getDemo(t, server, "/").Body.String()+player, `class="empty`) {
		t.Error("an old one-off empty box is still rendered")
	}
}

// Settings rows that open a page look like it (chevron) and facts read as facts; providers show
// friendly types and only open the Add form when there is nothing yet; pickers update on change
// (W11, W13, W14, W24).
func TestAccountPagesAndPickersReadClearly(t *testing.T) {
	server := newDemoTestServer(t)
	settings := getDemo(t, server, "/settings").Body.String()
	if strings.Contains(settings, `<p class="eyebrow">OpenIPTV</p>`) || strings.Count(settings, `<svg class="icon"`) < 3 || !strings.Contains(settings, `<dt>Playback</dt>`) {
		t.Error("settings rows need chevrons and the inert rows must read as facts")
	}
	request := httptest.NewRequest(http.MethodGet, "/providers", nil)
	session := server.demoSession
	for _, test := range []struct {
		providers []ProviderView
		open      bool
	}{{nil, true}, {providerViews([]Provider{{ID: "p", DisplayName: "Home", Kind: "catalog_server"}}), false}} {
		data := server.pageData(request, &session, "providers", "Providers", "")
		data.Providers = test.providers
		recorder := httptest.NewRecorder()
		if err := server.renderer.Render(recorder, request, "providers", data); err != nil {
			t.Fatal(err)
		}
		body := recorder.Body.String()
		if open := strings.Contains(body, `<details class="provider-add" open>`); open != test.open {
			t.Errorf("Add form open=%v with %d providers", open, len(test.providers))
		}
		if len(test.providers) > 0 && (!strings.Contains(body, "<span>Catalog server</span>") || strings.Contains(body, "<span>catalog_server</span>")) {
			t.Error("provider type is shown as a raw enum")
		}
	}
	if demo := getDemo(t, server, "/providers").Body.String(); !strings.Contains(demo, "<span>Catalog server</span>") {
		t.Error("the demo provider row lost its type label")
	}
	if more := getDemo(t, server, "/settings").Body.String(); !strings.Contains(more, `<a href="/settings" aria-current="page">`) {
		t.Error("on Settings the phone's More menu should mark Settings as current")
	}
	sports := getDemo(t, server, "/sports").Body.String()
	if !strings.Contains(sports, `hx-get="/sports" hx-trigger="change, submit"`) || !strings.Contains(sports, `class="button no-js-only"`) {
		t.Error("the competition picker should update on change, keeping its button for no-JS only")
	}
	movies := getDemo(t, server, "/movies").Body.String()
	if !strings.Contains(movies, "<span>Search</span>") || !strings.Contains(movies, `class="no-js-only" type="submit">Apply`) {
		t.Error("filters should say Search and keep Apply for no-JS only")
	}
}

// Category filters show the catalog's cleaned display name, never the raw provider label (D5).
func TestCategoryFilterUsesTheCleanDisplayName(t *testing.T) {
	categories := visibleCategories([]Category{
		{RemoteID: "1", Name: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", Description: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", DisplayName: "General", Active: true},
		{RemoteID: "2", Description: "Arabic", Active: true},
	})
	if categories[0].Label() != "Arabic" || categories[1].Label() != "General" {
		t.Fatalf("labels/order = %q, %q", categories[0].Label(), categories[1].Label())
	}
	server := newDemoTestServer(t)
	request := httptest.NewRequest(http.MethodGet, "/live", nil)
	session := server.demoSession
	data := server.pageData(request, &session, "live", "Live", "")
	data.Categories = categories
	recorder := httptest.NewRecorder()
	if err := server.renderer.Render(recorder, request, "browse", data); err != nil {
		t.Fatal(err)
	}
	if body := recorder.Body.String(); strings.Contains(body, "ᴴᴰ") || !strings.Contains(body, `<option value="1" >General</option>`) {
		t.Error("category filter shows the raw provider label")
	}
}

func TestLiveLogosAreContainedOnDarkTiles(t *testing.T) {
	server := newDemoTestServer(t)
	css := getDemo(t, server, "/static/app.css").Body.String()
	if !strings.Contains(css, ".card[data-preview-kind=LIVE] .art img,.detail-art.is-logo img{object-fit:contain") {
		t.Error("channel logos must be contained, not cropped")
	}
	request := httptest.NewRequest(http.MethodGet, "/media/x", nil)
	session := server.demoSession
	data := server.pageData(request, &session, "", "Details", "")
	data.Media = &MediaView{ID: "x", Title: "News", Kind: ContentLive, Image: "/image/logo"}
	recorder := httptest.NewRecorder()
	if err := server.renderer.Render(recorder, request, "details", data); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(recorder.Body.String(), `class="detail-art tone-0 is-logo"`) {
		t.Error("a channel's details art should use the logo treatment")
	}
}

func TestPlayerBufferingAndLiveLogosStayCompact(t *testing.T) {
	server := newDemoTestServer(t)
	css := getDemo(t, server, "/static/app.css").Body.String()
	for _, want := range []string{
		".player-status[data-state=loading]::before{",
		".player-logo{width:56px;height:36px;",
		".browse-preview[data-preview-kind=LIVE] .preview-art{",
		".browse-preview[data-preview-kind=LIVE] .preview-art img{object-fit:contain;",
	} {
		if !strings.Contains(css, want) {
			t.Errorf("app.css lacks %q", want)
		}
	}

	request := httptest.NewRequest(http.MethodGet, "/watch/live-1", nil)
	session := server.demoSession
	data := server.pageData(request, &session, "", "Live Channel", "")
	data.Player = &PlayerView{
		ID: "live-1", Title: "News HD", Kind: ContentLive, Source: "/stream/live",
		Poster: "/image/channel-logo", DetailsHref: "/media/live-1", CSRF: "c", Live: true, Delivery: "hls",
	}
	recorder := httptest.NewRecorder()
	if err := server.renderer.Render(recorder, request, "player", data); err != nil {
		t.Fatal(err)
	}
	body := recorder.Body.String()
	if strings.Contains(body, `poster="`) {
		t.Error("player <video> must not blow up a channel logo or poster across the whole frame")
	}
	for _, want := range []string{
		`class="player-logo" src="/image/channel-logo?w=160" alt="" width="56" height="36"`,
		`class="player-status" role="status" data-state="loading">Preparing stream…`,
	} {
		if !strings.Contains(body, want) {
			t.Errorf("live player lacks %q", want)
		}
	}

	liveBrowse := getDemo(t, server, "/live").Body.String()
	if !strings.Contains(liveBrowse, `data-preview-kind="LIVE"`) {
		t.Error("live browse preview should mark data-preview-kind=LIVE so channel logos stay contained")
	}
	if !strings.Contains(liveBrowse, `class="icon" viewBox="0 0 24 24" width="24" height="24"`) {
		t.Error("inline SVG icons should declare intrinsic 24x24 dimensions")
	}
}
