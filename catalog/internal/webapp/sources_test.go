package webapp

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestOtherSourcesShowsOnlyVerifiedVisibleCopiesInOneScopedRead(t *testing.T) {
	var reads atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reads.Add(1)
		if r.Method != http.MethodGet || r.URL.RequestURI() != "/v1/media/1:movie:a/versions?include_locked=false&fields=sources" ||
			r.Header.Get("Authorization") != "Bearer account-access-secret" ||
			r.Header.Get("X-OpenIPTV-Profile-ID") != "viewer-one" || r.Header.Get("X-OpenIPTV-Provider-ID") != "catalog-one" {
			t.Error("unexpected or unscoped source lookup")
		}
		page := sourcePage{ExactWork: &ExactWork{RootIDs: []string{"1:movie:a", "1:movie:b"}}}
		root := &page.ExactWork.Root
		root.ID, root.MediaType, root.ProviderID, root.CurrentGeneration = "1:movie:a", ContentMovie, 1, 5
		item := Media{ID: "1:movie:b", Type: ContentMovie, ProviderID: 1, Generation: 5, Active: true,
			TechnicalInfo: &TechnicalInfo{Width: 1920, Height: 1080}, ContainerExtension: "mkv",
			StreamURL: "https://private.invalid/secret.mkv", Name: "provider title", Headers: map[string]string{"Authorization": "private header"},
			Presentation: MediaPresentation{Tags: []string{"LANGUAGE:AR", "QUALITY:HD", "SOURCE:private", "LANGUAGE:https://private.invalid"}}}
		page.Items = []sourceOffer{{Media: item}, {Media: item}}
		for id, change := range map[string]func(*Media){
			"1:movie:a":      func(m *Media) {},
			"unrelated":      func(m *Media) {},
			"wrong-provider": func(m *Media) { m.ProviderID++ },
			"wrong-kind":     func(m *Media) { m.Type = ContentSeries },
			"stale":          func(m *Media) { m.Generation-- },
			"dead":           func(m *Media) { m.Active = false },
			"locked":         func(m *Media) { m.Locked = true },
			"hidden":         func(m *Media) { m.Hidden = true },
			"../elsewhere":   func(m *Media) {},
		} {
			copy := item
			copy.ID = id
			change(&copy)
			page.Items = append(page.Items, sourceOffer{Media: copy})
			if id != "unrelated" && id != root.ID {
				page.ExactWork.RootIDs = append(page.ExactWork.RootIDs, id)
			}
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(page)
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	session.CatalogProviderID, session.ViewerProfileID = "catalog-one", "viewer-one"
	if err := server.sessions.Update(t.Context(), session); err != nil {
		t.Fatal(err)
	}
	const path = "/media/1:movie:a/sources"
	hiddenPageRequest(server, nil, path, true)
	if reads.Load() != 0 {
		t.Fatal("signed-out request reached the catalog")
	}
	got := hiddenPageRequest(server, &session, path+"?include_locked=true&profile_id=other", true)
	if got.Code != http.StatusOK || got.Header().Get("Cache-Control") != "private, no-store" || reads.Load() != 1 {
		t.Fatalf("status %d, cache %q, reads %d", got.Code, got.Header().Get("Cache-Control"), reads.Load())
	}
	body := got.Body.String()
	if strings.Count(body, "data-source-choice") != 1 || !strings.Contains(body, `href="/media/1:movie:b"`) ||
		!strings.Contains(body, "Source 1 · 1920×1080 · AR · MKV") {
		t.Errorf("expected just one visible source with its format and language")
	}
	for _, forbidden := range []string{"private", "provider title", "secret", "Authorization", "wrong-provider", "elsewhere", "unrelated", "/watch/"} {
		if strings.Contains(body, forbidden) {
			t.Errorf("source list included %q", forbidden)
		}
	}
}

func TestOtherSourcesRequiresAnUnlockedMatchingRoot(t *testing.T) {
	work := &ExactWork{RootIDs: []string{"b"}}
	work.Root.ID, work.Root.MediaType, work.Root.ProviderID, work.Root.CurrentGeneration = "a", ContentSeries, 1, 3
	page := sourcePage{ExactWork: work, Items: []sourceOffer{{Media: Media{ID: "b", Type: ContentSeries, ProviderID: 1, Generation: 3, Active: true}}}}
	if len(page.choices("a")) != 0 {
		t.Fatal("unverified root allowed a source link")
	}
	work.RootIDs = append(work.RootIDs, "a")
	if len(page.choices("a")) != 1 || len(page.choices("b")) != 0 {
		t.Fatal("source list was not bound to the requested series")
	}
	work.Root.Locked = true
	if len(page.choices("a")) != 0 {
		t.Fatal("locked root allowed a source link")
	}
}

func TestOtherSourcesCanRetryWithoutLeavingDetails(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		http.Error(w, "private upstream diagnostic", http.StatusServiceUnavailable)
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	const path = "/media/1:movie:a/sources"
	for _, partial := range []bool{true, false} {
		got := hiddenPageRequest(server, &session, path, partial)
		body := got.Body.String()
		if got.Code != http.StatusServiceUnavailable || strings.Contains(body, "private upstream diagnostic") {
			t.Errorf("unexpected error response, partial %v, status %d", partial, got.Code)
		}
		for _, part := range []string{`href="/media/1:movie:a"`, `href="` + path + `"`, `hx-get="` + path + `"`,
			`hx-target="#source-list"`, `hx-push-url="false"`, `role="alert"`, "Try again"} {
			if !strings.Contains(body, part) {
				t.Errorf("error did not offer %q, partial %v", part, partial)
			}
		}
	}
}

func TestSourceLabelUsesObservedMovieTracksWithoutPromisingThemForASeries(t *testing.T) {
	var item sourceOffer
	err := json.Unmarshal([]byte(`{"type":"MOVIE","technical_info":{"width":720,"height":480},
		"presentation":{"tags":["LANGUAGE:FR","SUBTITLE:CC","QUALITY:HD"]},
		"video_metadata":{"width":1920,"height":800,
	    "audio_tracks":[{"language":"eng"},{"language":"en-US"},{"language":"ARA"},{"language":"und"}],
	    "subtitle_tracks":[{"language":"fa"},{"language":"mul"},{"language":"unknown"}]}}`), &item)
	if err != nil {
		t.Fatal(err)
	}
	if got := sourceLabel(item, 1); got != "Source 1 · 1920×800 · Audio EN/AR · Subtitles FA" {
		t.Errorf("movie label %q", got)
	}
	item.Type = ContentSeries
	if got := sourceLabel(item, 2); got != "Source 2 · 720×480 · FR · Subtitled" {
		t.Errorf("series label %q", got)
	}
}
