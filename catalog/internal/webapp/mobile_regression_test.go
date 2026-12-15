package webapp

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"golang.org/x/net/html"
)

func TestCategoryFilterIncludesEveryEligibleCategory(t *testing.T) {
	categories := make([]Category, 0, 889)
	for i := 885; i >= 0; i-- {
		categories = append(categories, Category{RemoteID: fmt.Sprint(i), Description: fmt.Sprintf("Category %03d", i), Active: true})
	}
	categories = append(categories,
		Category{Description: "Inactive"},
		Category{Description: "Hidden", Active: true, Hidden: true},
		Category{Description: "Locked", Active: true, Locked: true},
	)
	visible := visibleCategories(categories)
	if len(visible) != 886 || visible[0].RemoteID != "0" || visible[885].RemoteID != "885" {
		t.Fatalf("category filter truncated or misordered the library: %d categories", len(visible))
	}
}

func TestPlaybackDeliveryHandlesOpaqueAndMalformedProviderURLs(t *testing.T) {
	for _, tc := range []struct{ url, extension, want string }{
		{"https://media.example/play?id=1", "", "auto"},
		{"https://media.example/live.M3U8?token=x", "", "hls"},
		{"https://media.example/play", ".m3u8", "hls"},
		{"https://media.example/folder.m3u8/movie.mp4", "", "direct"},
		{"https://media.example/movie", "mp4", "direct"},
		{"https://media.example/%", "", "direct"},
	} {
		t.Run(tc.url, func(t *testing.T) {
			if got := deliveryMode(tc.url, tc.extension); got != tc.want {
				t.Fatalf("delivery=%q, want %q", got, tc.want)
			}
		})
	}
}

func TestRepeatedHomeTitlesHaveUniqueDOMIDsAndArtworkProgress(t *testing.T) {
	server := newDemoTestServer(t)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://web.test/", nil))
	document, err := html.Parse(strings.NewReader(response.Body.String()))
	if err != nil {
		t.Fatal(err)
	}
	ids := make(map[string]bool)
	progress := 0
	var visit func(*html.Node)
	visit = func(n *html.Node) {
		for _, attr := range n.Attr {
			if attr.Key == "id" {
				if ids[attr.Val] {
					t.Errorf("duplicate DOM id %q", attr.Val)
				}
				ids[attr.Val] = true
			}
		}
		if n.Type == html.ElementNode && n.Data == "progress" {
			progress++
			art := false
			for _, attr := range n.Parent.Attr {
				if attr.Key == "class" && attr.Val == "art" {
					art = true
				}
			}
			if !art {
				t.Error("watch progress is outside its artwork frame")
			}
		}
		for child := n.FirstChild; child != nil; child = child.NextSibling {
			visit(child)
		}
	}
	visit(document)
	if progress == 0 {
		t.Fatal("missing continue-watching progress")
	}
}

func TestUnavailablePlayerExposesRecoverableError(t *testing.T) {
	server := newDemoTestServer(t)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://web.test/watch/missing", nil))
	if !strings.Contains(response.Body.String(), `role="alert"`) || !strings.Contains(response.Body.String(), "Back home") {
		t.Fatal("unavailable player omitted its error or recovery link")
	}
}
