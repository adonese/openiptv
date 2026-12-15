package webapp

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestWatchLiveAvoidsProgressHistoryRoundTrip(t *testing.T) {
	var hiddenRequests atomic.Int32
	var progressRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/live-channel":
			_ = json.NewEncoder(w).Encode(Media{
				ID: "live-channel", Type: ContentLive, Name: "Live channel", Active: true,
				StreamURL: "https://provider.example/live.m3u8", ContainerExtension: "m3u8",
			})
		case "/v1/media/movie":
			_ = json.NewEncoder(w).Encode(Media{
				ID: "movie", Type: ContentMovie, Name: "Movie", Active: true,
				StreamURL: "https://provider.example/movie.mp4", ContainerExtension: "mp4",
			})
		case "/v1/me/hidden-channels/live-channel":
			hiddenRequests.Add(1)
			http.NotFound(w, r)
		case "/v1/me/progress/movie":
			progressRequests.Add(1)
			http.NotFound(w, r)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	requestWatch := func(id string) *httptest.ResponseRecorder {
		t.Helper()
		request := httptest.NewRequest(http.MethodGet, "http://web.test/watch/"+id, nil)
		addAuthenticatedCookie(request, server, session.ID)
		response := httptest.NewRecorder()
		server.Handler().ServeHTTP(response, request)
		return response
	}

	if response := requestWatch("live-channel"); response.Code != http.StatusOK || !strings.Contains(response.Body.String(), "Live channel") {
		t.Fatalf("live watch response = %d %s", response.Code, response.Body.String())
	}
	if hiddenRequests.Load() != 1 {
		t.Fatalf("live eligibility hidden requests = %d, want 1", hiddenRequests.Load())
	}
	if progressRequests.Load() != 0 {
		t.Fatalf("live watch loaded progress %d time(s)", progressRequests.Load())
	}

	if response := requestWatch("movie"); response.Code != http.StatusOK || !strings.Contains(response.Body.String(), "Movie") {
		t.Fatalf("movie watch response = %d %s", response.Code, response.Body.String())
	}
	if progressRequests.Load() != 1 {
		t.Fatalf("on-demand watch progress requests = %d, want 1", progressRequests.Load())
	}
}

func TestBrowseArtworkPriorityIsBoundedAndHomeRailsStayLazy(t *testing.T) {
	items := make([]Media, 8)
	feedItems := make([]FeedItem, len(items))
	for index := range items {
		items[index] = Media{
			ID: "movie-" + string(rune('a'+index)), Type: ContentMovie,
			Name: "Movie", LogoURL: "https://images.example/poster.jpg", Active: true,
		}
		feedItems[index] = FeedItem{ID: items[index].ID, MediaID: items[index].ID, Kind: items[index].Type, Media: &items[index]}
	}
	image := func(media Media) string { return "/image/" + media.ID }

	cards := mediaCards(items, nil, image, "")
	prioritizeBrowseArtwork(cards)
	for index, card := range cards {
		if got, want := card.ImageEager, index < eagerBrowseArtworkCount; got != want {
			t.Errorf("browse card %d eager = %t, want %t", index, got, want)
		}
		if got, want := card.ImageHighPriority, false; got != want {
			t.Errorf("browse card %d high priority = %t, want %t", index, got, want)
		}
	}

	renderer, err := NewRenderer()
	if err != nil {
		t.Fatal(err)
	}
	render := func(page string, data PageData) string {
		t.Helper()
		response := httptest.NewRecorder()
		if err := renderer.Render(response, httptest.NewRequest(http.MethodGet, "http://web.test/", nil), page, data); err != nil {
			t.Fatal(err)
		}
		return response.Body.String()
	}
	browseHTML := render("browse", PageData{Title: "Movies", Cards: cards})
	if got := strings.Count(browseHTML, `loading="eager"`); got != eagerBrowseArtworkCount {
		t.Errorf("eager browse images = %d, want %d", got, eagerBrowseArtworkCount)
	}
	if got := strings.Count(browseHTML, `loading="lazy"`); got != len(cards)-eagerBrowseArtworkCount {
		t.Errorf("lazy browse images = %d, want %d", got, len(cards)-eagerBrowseArtworkCount)
	}
	if got := strings.Count(browseHTML, `fetchpriority="high"`); got != 1 {
		t.Errorf("high-priority browse images = %d, want 1", got)
	}

	rails := homeRails(HomeResponse{Sections: []FeedSection{{ID: "movies", Title: "Movies", Items: feedItems}}}, nil, nil, true, image, "")
	if len(rails) != 1 || len(rails[0].Cards) != len(items) {
		t.Fatalf("home rails = %#v", rails)
	}
	for index, card := range rails[0].Cards {
		if card.ImageEager || card.ImageHighPriority {
			t.Errorf("home card %d was prioritized: %#v", index, card)
		}
	}
	homeHTML := render("home", PageData{Title: "Home", Rails: rails, Viewer: Viewer{Name: "Viewer"}})
	if strings.Contains(homeHTML, `loading="eager"`) || strings.Count(homeHTML, `fetchpriority="high"`) != 1 {
		t.Fatal("only the fixed home preview should have high-priority artwork")
	}
	if got := strings.Count(homeHTML, `loading="lazy"`); got != len(items) {
		t.Errorf("lazy home images = %d, want %d", got, len(items))
	}
}
