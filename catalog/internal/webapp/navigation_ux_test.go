package webapp

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
)

func TestHideChannelFromDetailsRedirectsToLiveInsteadOfSelf(t *testing.T) {
	server := newDemoTestServer(t)
	form := url.Values{
		"csrf":      {server.demoSession.CSRF},
		"action":    {"add"},
		"context":   {"details"},
		"return_to": {"/media/demo:live:world-news"},
	}
	req := httptest.NewRequest(http.MethodPost, "http://web.test/actions/hide/demo:live:world-news", strings.NewReader(form.Encode()))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	rec := httptest.NewRecorder()
	server.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusSeeOther || rec.Header().Get("Location") != "/live" {
		t.Fatalf("got %d Location=%q, want 303 /live", rec.Code, rec.Header().Get("Location"))
	}
}

func TestGuideKeepsGlobalSearchCleanAndLinksSelectedChannel(t *testing.T) {
	server := newDemoTestServer(t)
	body := getDemo(t, server, "/guide").Body.String()
	if !strings.Contains(body, `id="global-q" name="q" type="search" value=""`) {
		t.Fatalf("guide leaked selected channel ID into #global-q")
	}
	if !strings.Contains(body, `>Watch live</a>`) || !strings.Contains(body, `>Channel details</a>`) {
		t.Fatalf("guide is missing direct Watch live / Channel details links")
	}
	if !strings.Contains(body, `hx-target="#guide-schedule"`) {
		t.Fatalf("guide channel picker should swap #guide-schedule rather than #content")
	}

	missing := getDemo(t, server, "/guide?channel=does-not-exist")
	if missing.Code != http.StatusNotFound {
		t.Fatalf("got status %d for unknown channel, want 404", missing.Code)
	}
	missingBody := missing.Body.String()
	if !strings.Contains(missingBody, "That channel is unavailable.") {
		t.Fatalf("guide dropped 404 error message from template")
	}
	if !strings.Contains(missingBody, `<option value="" selected disabled>Choose a channel</option>`) {
		t.Fatalf("guide 404 should include an unselected placeholder option so channel #1 can fire change")
	}
}

func TestFavoritesFiltersAndSortsItems(t *testing.T) {
	server := newDemoTestServer(t)
	filtered := getDemo(t, server, "/favorites?q=horizon&sort=name_asc").Body.String()
	if !strings.Contains(filtered, "Last Horizon") || strings.Contains(filtered, "After Rain") {
		t.Fatalf("favorites did not filter results by q")
	}
	if !strings.Contains(filtered, `placeholder="Filter favorites…"`) {
		t.Fatalf("favorites search input missing placeholder hint")
	}
	empty := getDemo(t, server, "/favorites?q=zzz-no-such-title").Body.String()
	if !strings.Contains(empty, "Clear filters") {
		t.Fatalf("filtered empty favorites state should include a Clear filters link")
	}
}

func TestSearchPreservesTypeFilterAndUsesReplaceURL(t *testing.T) {
	server := newDemoTestServer(t)
	body := getDemo(t, server, "/search?type=MOVIE&q=rain").Body.String()
	if !strings.Contains(body, `name="type"`) || !strings.Contains(body, `<option value="MOVIE" selected>Movies</option>`) {
		t.Fatalf("search filter bar missing active type selector")
	}
	if !strings.Contains(body, `hx-replace-url="true"`) {
		t.Fatalf("filter bar should replace URL instead of pushing every debounced pause")
	}
	if !strings.Contains(body, `change from:find #filter-type, change from:find #filter-category, change from:find #filter-sort`) {
		t.Fatalf("filter bar should scope change events individually to each select element")
	}
}

func TestSearchCanRefreshOnlyResultsWithoutReplacingControls(t *testing.T) {
	server := newDemoTestServer(t)
	for _, tc := range []struct {
		target  string
		partial bool
		filters bool
	}{
		{"browse-results-shell", true, false},
		{"browse-results-shell", false, true}, // A type change needs fresh categories.
		{"content", true, true},
		{"", true, true},
	} {
		req := httptest.NewRequest(http.MethodGet, "/search?type=MOVIE&q=horizon", nil)
		if tc.target != "" {
			req.Header.Set("HX-Request", "true")
			req.Header.Set("HX-Target", tc.target)
		}
		if tc.partial {
			req.Header.Set("X-OpenIPTV-Results-Only", "true")
		}
		rec := httptest.NewRecorder()
		server.Handler().ServeHTTP(rec, req)
		body := rec.Body.String()
		if rec.Code != 200 || !strings.Contains(body, "The Last Horizon") ||
			!strings.Contains(body, `id="browse-results-shell"`) || !strings.Contains(body, `data-type="MOVIE"`) ||
			strings.Contains(body, `id="filter-category"`) != tc.filters ||
			strings.Contains(body, `id="content"`) != (tc.target == "") {
			t.Errorf("unexpected response for %+v (status %d)", tc, rec.Code)
		}
	}
}

func TestHiddenChannelsKeepsFirstPageLinkOnFinalPage(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/v1/me/hidden-channels" {
			_, _ = w.Write([]byte(`{"items":[{"media_id":"1:live:one","hidden":true}],"next_cursor":""}`))
			return
		}
		_ = json.NewEncoder(w).Encode(Media{ID: "1:live:one", Name: "Channel One", Type: ContentLive, Active: true})
	}))
	defer upstream.Close()
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	resp := hiddenPageRequest(server, &session, "/hidden-channels?cursor=page2", true)
	if resp.Code != http.StatusOK || !strings.Contains(resp.Body.String(), `>First page</a>`) {
		t.Fatalf("final page of /hidden-channels lost its First page link (status=%d)", resp.Code)
	}
}

func TestDetailsBreadcrumbAndZeroEpisodeCTA(t *testing.T) {
	server := newDemoTestServer(t)
	req := httptest.NewRequest(http.MethodGet, "/media/empty-series", nil)
	session := server.demoSession
	data := server.pageData(req, &session, "", "Empty Show", "")
	data.Media = &MediaView{ID: "empty-series", Title: "Empty Show", Kind: ContentSeries, WatchHref: "#episodes", SectionHref: "/series", SectionLabel: "Series"}
	rec := httptest.NewRecorder()
	if err := server.renderer.Render(rec, req, "details", data); err != nil {
		t.Fatal(err)
	}
	body := rec.Body.String()
	if strings.Contains(body, "Browse episodes") {
		t.Fatalf("series with zero episodes should not show a dead Browse episodes button")
	}
	if !strings.Contains(body, "No episodes yet") || !strings.Contains(body, `href="/series"`) {
		t.Fatalf("series details missing empty episode state or parent section breadcrumb")
	}
}

func TestBaseFragmentScrollingAndCSSSelectorFix(t *testing.T) {
	server := newDemoTestServer(t)
	home := getDemo(t, server, "/").Body.String()
	if strings.Contains(home, `hx-swap="innerHTML show:window:top"`) {
		t.Fatalf("body hx-swap should not declare show:window:top which overrides cross-page #fragment scrolling")
	}
	if !strings.Contains(home, `href="/live">View all</a>`) {
		t.Fatalf("generic Home live rail should populate View all link")
	}
	providers := getDemo(t, server, "/providers").Body.String()
	if !strings.Contains(providers, `>Back to settings</a>`) || !strings.Contains(providers, `class="avatar"`) || !strings.Contains(providers, `aria-current="page"`) {
		t.Fatalf("/providers should link back to settings and highlight Settings active state")
	}
	css := getDemo(t, server, "/static/app.css").Body.String()
	if strings.Contains(css, ".quick-search /* Base field:") {
		t.Fatalf("dangling .quick-search selector prefix still scopes base input styling")
	}
}

func TestGuideSupportsSearchPaginationAndDirectChannelPastCap(t *testing.T) {
	var blockedPrograms atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media":
			if r.URL.Query().Get("q") == "news35" {
				_ = json.NewEncoder(w).Encode(MediaPage{
					Items: []Media{{ID: "1:live:ch-35", Type: ContentLive, Name: "News 35", Active: true}},
				})
				return
			}
			if r.URL.Query().Get("cursor") == "page2" {
				_ = json.NewEncoder(w).Encode(MediaPage{
					Items: []Media{{ID: "1:live:ch-31", Type: ContentLive, Name: "Channel 31", Active: true}},
				})
				return
			}
			items := make([]Media, 30)
			for i := range items {
				items[i] = Media{ID: fmt.Sprintf("1:live:ch-%d", i+1), Type: ContentLive, Name: fmt.Sprintf("Channel %d", i+1), Active: true}
			}
			_ = json.NewEncoder(w).Encode(MediaPage{Items: items, NextCursor: "page2"})
		case "/v1/media/1:live:ch-35":
			_ = json.NewEncoder(w).Encode(Media{ID: "1:live:ch-35", Type: ContentLive, Name: "News 35", Active: true})
		case "/v1/media/1:live:ch-hidden":
			_ = json.NewEncoder(w).Encode(Media{ID: "1:live:ch-hidden", Type: ContentLive, Name: "Hidden 36", Active: true})
		case "/v1/media/1:live:ch-locked":
			_ = json.NewEncoder(w).Encode(Media{ID: "1:live:ch-locked", Type: ContentLive, Name: "Locked 37", Active: true, Locked: true})
		case "/v1/media/1:movie:film":
			_ = json.NewEncoder(w).Encode(Media{ID: "1:movie:film", Type: ContentMovie, Name: "Not live", Active: true})
		case "/v1/media/1:live:ch-err":
			http.Error(w, `{"code":"unavailable"}`, http.StatusServiceUnavailable)
		case "/v1/me/hidden-channels":
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: []HiddenChannel{{MediaID: "1:live:ch-hidden", Hidden: true}}})
		case "/v1/me/hidden-channels/1:live:ch-35":
			http.NotFound(w, r)
		case "/v1/media/1:live:ch-35/programs":
			_ = json.NewEncoder(w).Encode(ProgramPage{Items: []Program{{ID: "p35", MediaID: "1:live:ch-35", Title: "Channel 35 show"}}})
		case "/v1/media/1:live:ch-1/programs", "/v1/media/1:live:ch-31/programs":
			_ = json.NewEncoder(w).Encode(ProgramPage{})
		default:
			if strings.HasSuffix(r.URL.Path, "/programs") {
				blockedPrograms.Add(1)
			}
			http.NotFound(w, r)
		}
	}))
	defer upstream.Close()
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	page1 := hiddenPageRequest(server, &session, "/guide", false)
	if page1.Code != http.StatusOK || !strings.Contains(page1.Body.String(), `href="/guide?cursor=page2">Next page</a>`) {
		t.Fatalf("guide page 1 missing Next page link: status=%d", page1.Code)
	}
	page2 := hiddenPageRequest(server, &session, "/guide?cursor=page2", false)
	if page2.Code != http.StatusOK || !strings.Contains(page2.Body.String(), `href="/guide">First page</a>`) || !strings.Contains(page2.Body.String(), "Channel 31") {
		t.Fatalf("guide page 2 missing First page link or channel 31: status=%d", page2.Code)
	}
	filtered := hiddenPageRequest(server, &session, "/guide?q=news35", false)
	filteredBody := filtered.Body.String()
	if filtered.Code != http.StatusOK || !strings.Contains(filteredBody, "Channel 35 show") || !strings.Contains(filteredBody, `id="global-q" name="q" type="search" value=""`) {
		t.Fatalf("guide query failed or leaked into #global-q: status=%d", filtered.Code)
	}
	direct := hiddenPageRequest(server, &session, "/guide?channel=1:live:ch-35", false)
	directBody := direct.Body.String()
	if direct.Code != http.StatusOK || !strings.Contains(directBody, `<option value="1:live:ch-35" selected>News 35</option>`) || !strings.Contains(directBody, "Channel 35 show") {
		t.Fatalf("direct guide channel past 30 failed: status=%d body=%s", direct.Code, directBody)
	}
	for _, tc := range []struct {
		id     string
		status int
	}{
		{"1:live:ch-hidden", http.StatusNotFound},
		{"1:live:ch-locked", http.StatusNotFound},
		{"1:movie:film", http.StatusNotFound},
		{"1:live:ch-err", http.StatusServiceUnavailable},
	} {
		rec := hiddenPageRequest(server, &session, "/guide?channel="+tc.id, false)
		if rec.Code != tc.status {
			t.Fatalf("direct guide %s: got %d, want %d", tc.id, rec.Code, tc.status)
		}
	}
	if blockedPrograms.Load() != 0 {
		t.Fatalf("fetched programs %d time(s) for ineligible direct channels", blockedPrograms.Load())
	}
}

func TestCategoryFilterGroupsByMetadataContentTypeAndLargeAlphabet(t *testing.T) {
	server := newDemoTestServer(t)
	session := server.demoSession
	render := func(target, active string, kind ContentType, cats []Category) string {
		req := httptest.NewRequest(http.MethodGet, "http://web.test"+target, nil)
		data := server.pageData(req, &session, active, "Browse", "")
		data.Type = kind
		data.Categories = visibleCategories(cats)
		rec := httptest.NewRecorder()
		if err := server.renderer.Render(rec, req, "browse", data); err != nil {
			t.Fatal(err)
		}
		return rec.Body.String()
	}
	liveHTML := render("/live", "live", ContentLive, []Category{
		{RemoteID: "1", DisplayName: "News", GroupName: "UK", Prefix: "GB", Type: ContentLive, Active: true},
		{RemoteID: "2", DisplayName: "Drama", Prefix: "Arabic", Type: ContentLive, Active: true},
		{RemoteID: "3", DisplayName: "World", Type: ContentLive, Active: true},
	})
	for _, want := range []string{`<optgroup label="Arabic">`, `<optgroup label="UK">`, `<optgroup label="Other">`, `<option value="1" >News</option>`} {
		if !strings.Contains(liveHTML, want) {
			t.Errorf("live category select missing %s", want)
		}
	}
	if strings.Index(liveHTML, `<optgroup label="Arabic">`) > strings.Index(liveHTML, `<optgroup label="UK">`) {
		t.Errorf("category optgroups are not sorted alphabetically")
	}
	searchHTML := render("/search", "search", "", []Category{
		{RemoteID: "s1", DisplayName: "Crime", Type: ContentSeries, Active: true},
		{RemoteID: "l1", DisplayName: "News", Type: ContentLive, Active: true},
		{RemoteID: "m1", DisplayName: "Sci-Fi", Type: ContentMovie, Active: true},
	})
	for _, want := range []string{`<optgroup label="Live TV">`, `<optgroup label="Movies">`, `<optgroup label="Series">`} {
		if !strings.Contains(searchHTML, want) {
			t.Errorf("untyped search category select missing %s", want)
		}
	}
	many := make([]Category, 886)
	for i := range many {
		letter := rune('A' + (i % 26))
		many[i] = Category{RemoteID: fmt.Sprint(i), DisplayName: fmt.Sprintf("%c Channel %03d", letter, i), Type: ContentMovie, Active: true}
	}
	largeHTML := render("/movies", "movies", ContentMovie, many)
	if !strings.Contains(largeHTML, `<optgroup label="A">`) || !strings.Contains(largeHTML, `<optgroup label="Z">`) {
		t.Errorf("large ungrouped category select should group alphabetically")
	}
	for i := range many {
		needle := fmt.Sprintf(`<option value="%d" >`, i)
		if !strings.Contains(largeHTML, needle) {
			t.Fatalf("large grouped category select dropped option %d", i)
		}
	}
}

func TestEpisodePlayerPrevNextProgressAndSeriesContext(t *testing.T) {
	const seriesID = "1:series:epic"
	episodes := make([]Episode, 0, 43)
	episodes = append(episodes, Episode{ID: "1:ep:s1e1", SeriesID: seriesID, ProviderID: 5, SeasonNumber: 1, EpisodeNumber: 1, Name: "Pilot"})
	for i := 1; i <= 42; i++ {
		episodes = append(episodes, Episode{
			ID: fmt.Sprintf("1:ep:s2e%d", i), SeriesID: seriesID, ProviderID: 5,
			SeasonNumber: 2, EpisodeNumber: i, Name: fmt.Sprintf("Chapter %d", i),
			DurationMS: int64Ptr(3_600_000),
		})
	}
	byID := make(map[string]Episode, len(episodes))
	for _, ep := range episodes {
		byID[ep.ID] = ep
	}
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/v1/media/"+seriesID:
			_ = json.NewEncoder(w).Encode(Media{ID: seriesID, ProviderID: 5, Type: ContentSeries, Name: "Epic", Active: true})
		case r.URL.Path == "/v1/media/"+seriesID+"/episodes":
			_ = json.NewEncoder(w).Encode(EpisodePage{Items: episodes})
		case strings.HasPrefix(r.URL.Path, "/v1/media/"+seriesID+"/episodes/"):
			epID := strings.TrimPrefix(r.URL.Path, "/v1/media/"+seriesID+"/episodes/")
			ep, ok := byID[epID]
			if !ok {
				http.NotFound(w, r)
				return
			}
			_ = json.NewEncoder(w).Encode(ep)
		case r.URL.Path == "/v1/me/progress":
			_ = json.NewEncoder(w).Encode(ProgressPage{Items: []PlaybackState{
				{MediaID: "1:ep:s2e41", PositionMS: 1_800_000, DurationMS: 3_600_000},
				{MediaID: "1:ep:s2e42", PositionMS: 3_600_000, DurationMS: 3_600_000, Completed: true},
			}})
		case r.URL.Path == "/v1/me/devices":
			_, _ = w.Write([]byte(`{"devices":[{"installation_id":"tv1","name":"Living Room","capabilities":["details"]}]}`))
		case r.URL.Path == "/v1/me/devices/tv1/commands":
			w.WriteHeader(http.StatusAccepted)
		case r.URL.Path == "/v1/me/interactions":
			_, _ = w.Write([]byte(`{"results":[]}`))
		default:
			_, _ = w.Write([]byte(`{"items":[]}`))
		}
	}))
	defer upstream.Close()
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	detailsResp := hiddenPageRequest(server, &session, "/media/"+seriesID+"?season=2&episode_page=2", false)
	detailsBody := detailsResp.Body.String()
	for _, want := range []string{
		`/watch/1:ep:s2e41?series=1%3Aseries%3Aepic&amp;season=2&amp;episode_page=2`,
		`aria-label="50 percent watched" value="50" max="100"`,
		`aria-label="Watched" value="100" max="100"`,
		`hx-replace-url="true"`,
		`<span id="rating-series-context" hidden><input type="hidden" name="season" value="2"><input type="hidden" name="episode_page" value="2"></span>`,
		`<span id="tv-series-context" hidden><input type="hidden" name="season" value="2"><input type="hidden" name="episode_page" value="2"></span>`,
	} {
		if !strings.Contains(detailsBody, want) {
			t.Errorf("series details missing %s", want)
		}
	}

	watchCtx := hiddenPageRequest(server, &session, "/watch/1:ep:s2e41?series="+seriesID+"&season=2&episode_page=2", false).Body.String()
	for _, want := range []string{
		`href="/watch/1:ep:s2e40?series=1%3Aseries%3Aepic&amp;season=2" aria-label="Previous episode: S2 E40 · Chapter 40">Previous</a>`,
		`href="/watch/1:ep:s2e42?series=1%3Aseries%3Aepic&amp;season=2&amp;episode_page=2" aria-label="Next episode: S2 E42 · Chapter 42">Next</a>`,
		`href="/media/1:series:epic?season=2&amp;episode_page=2">Details</a>`,
	} {
		if !strings.Contains(watchCtx, want) {
			t.Errorf("episode player with context missing %s\nbody=%s", want, watchCtx)
		}
	}
	watchBare := hiddenPageRequest(server, &session, "/watch/1:ep:s2e41?series="+seriesID, false).Body.String()
	if !strings.Contains(watchBare, `href="/media/1:series:epic">Details</a>`) {
		t.Errorf("episode player without season param should keep bare series DetailsHref")
	}

	post := func(path string, form url.Values, htmx bool) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodPost, "http://web.test"+path, strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		if htmx {
			req.Header.Set("HX-Request", "true")
		}
		addAuthenticatedCookie(req, server, session.ID)
		rec := httptest.NewRecorder()
		server.Handler().ServeHTTP(rec, req)
		return rec
	}
	rateResp := post("/actions/rate/"+seriesID, url.Values{"csrf": {session.CSRF}, "rating": {"liked_it"}, "season": {"2"}, "episode_page": {"2"}}, true)
	wantRate := "/media/" + seriesID + "?rated=liked_it&season=2&episode_page=2"
	if rateResp.Code != http.StatusSeeOther || rateResp.Header().Get("Location") != wantRate || rateResp.Header().Get("HX-Replace-Url") != wantRate || rateResp.Header().Get("HX-Redirect") != "" {
		t.Fatalf("HTMX rating redirect = %d location=%q replace=%q hx-redirect=%q", rateResp.Code, rateResp.Header().Get("Location"), rateResp.Header().Get("HX-Replace-Url"), rateResp.Header().Get("HX-Redirect"))
	}
	tvKey := "11111111-1111-4111-8111-111111111111"
	tvCtx := post("/actions/tv", url.Values{"csrf": {session.CSRF}, "key": {tvKey}, "device": {"tv1"}, "type": {"details"}, "media_id": {seriesID}, "season": {"2"}, "episode_page": {"2"}}, false)
	if tvCtx.Code != http.StatusSeeOther || tvCtx.Header().Get("Location") != "/media/"+seriesID+"?tv=queued&season=2&episode_page=2" {
		t.Fatalf("TV redirect with context = %d location=%q", tvCtx.Code, tvCtx.Header().Get("Location"))
	}
	tvBare := post("/actions/tv", url.Values{"csrf": {session.CSRF}, "key": {tvKey}, "device": {"tv1"}, "type": {"details"}, "media_id": {seriesID}}, false)
	if tvBare.Code != http.StatusSeeOther || tvBare.Header().Get("Location") != "/media/"+seriesID+"?tv=queued" {
		t.Fatalf("TV redirect without context = %d location=%q", tvBare.Code, tvBare.Header().Get("Location"))
	}
}

func TestCardsExposeDirectDetailsHrefForLiveAndEpisodes(t *testing.T) {
	server := newDemoTestServer(t)
	liveBody := getDemo(t, server, "/live").Body.String()
	for _, want := range []string{
		`data-preview-details="/media/demo:live:world-news"`,
		`data-preview-details-link href="/media/demo:live:world-news"`,
		`class="card-details" href="/media/demo:live:world-news"`,
	} {
		if !strings.Contains(liveBody, want) {
			t.Errorf("/live missing %s", want)
		}
	}
	movieBody := getDemo(t, server, "/movies").Body.String()
	if strings.Contains(movieBody, `class="card-details"`) || !strings.Contains(movieBody, `data-preview-details-link hidden`) {
		t.Errorf("/movies should not expose a duplicate Details action")
	}
	epCard, ok := feedCard(FeedItem{
		Kind:         ContentEpisode,
		Episode:      &Episode{ID: "1:ep:9", SeriesID: "1:series:4", SeriesName: "Harbor", SeasonNumber: 1, EpisodeNumber: 9, Name: "Storm"},
		ParentSeries: &Media{ID: "1:series:4", Type: ContentSeries, Name: "Harbor", Active: true},
	}, false, func(Media) string { return "" }, "csrf")
	if !ok || epCard.DetailsHref != "/media/1:series:4" {
		t.Fatalf("episode feedCard DetailsHref = %q (ok=%v), want /media/1:series:4", epCard.DetailsHref, ok)
	}
}
