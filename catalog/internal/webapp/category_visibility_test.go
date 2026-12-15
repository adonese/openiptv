package webapp

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestGenericHomeRefreshesCategoriesToAgreedMediaGeneration(t *testing.T) {
	var mediaRequests atomic.Int32
	var categoryRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media":
			mediaRequests.Add(1)
			contentType := ContentType(r.URL.Query().Get("type"))
			categoryID := "category-" + strings.ToLower(string(contentType))
			_ = json.NewEncoder(w).Encode(MediaPage{
				Items: []Media{{
					ID: "media-" + strings.ToLower(string(contentType)), ProviderID: 1,
					Type: contentType, CategoryRemoteID: categoryID, Name: string(contentType),
					Active: true, Generation: 42,
				}},
				CatalogGeneration: 42,
			})
		case "/v1/categories":
			categoryRequests.Add(1)
			generation := int64(41)
			categories := []Category{{ProviderID: 1, RemoteID: "stale", Type: ContentLive, Active: true}}
			if r.URL.Query().Get("catalog_generation") == "42" {
				generation = 42
				categories = []Category{
					{ProviderID: 1, RemoteID: "category-live", Type: ContentLive, Active: true},
					{ProviderID: 1, RemoteID: "category-movie", Type: ContentMovie, Active: true},
					{ProviderID: 1, RemoteID: "category-series", Type: ContentSeries, Active: true},
				}
			}
			_ = json.NewEncoder(w).Encode(CategoryPage{Items: categories, CatalogGeneration: generation})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = true
	server.api.catalogBase = upstream.URL

	home, err := server.genericHome(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if mediaRequests.Load() != 3 || categoryRequests.Load() != 2 {
		t.Fatalf("requests: media=%d categories=%d, want 3 and 2", mediaRequests.Load(), categoryRequests.Load())
	}
	if len(home.Sections) != 3 {
		t.Fatalf("sections = %d, want 3", len(home.Sections))
	}
	for _, section := range home.Sections {
		if len(section.Items) != 1 {
			t.Errorf("section %s items = %d, want 1", section.ID, len(section.Items))
		}
	}
}

func TestGenericHomeFailsClosedWhenMediaGenerationsDiffer(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media":
			generation := int64(42)
			if r.URL.Query().Get("type") == string(ContentSeries) {
				generation = 43
			}
			_ = json.NewEncoder(w).Encode(MediaPage{CatalogGeneration: generation})
		case "/v1/categories":
			_ = json.NewEncoder(w).Encode(CategoryPage{CatalogGeneration: 42})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = true
	server.api.catalogBase = upstream.URL

	if _, err := server.genericHome(t.Context()); err == nil || !strings.Contains(err.Error(), "catalog generation changed") {
		t.Fatalf("genericHome() error = %v, want mixed-generation rejection", err)
	}
	if len(server.genericHomeCache) != 0 {
		t.Fatal("mixed-generation home projection was cached")
	}
}

func TestGuideExcludesCategoryHiddenChannelsBeforeFetchingPrograms(t *testing.T) {
	var hiddenPrograms atomic.Int32
	var visiblePrograms atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/v1/media":
			_ = json.NewEncoder(w).Encode(MediaPage{Items: []Media{
				{ID: "1:live:category-hidden", ProviderID: 1, Type: ContentLive, CategoryRemoteID: "hidden", Name: "Category secret", Active: true, Generation: 11},
				{ID: "1:live:visible", ProviderID: 1, Type: ContentLive, CategoryRemoteID: "visible", Name: "Visible channel", Active: true, Generation: 11},
			}, CatalogGeneration: 11})
		case r.URL.Path == "/v1/categories":
			if got := r.URL.Query().Get("catalog_generation"); got != "11" {
				t.Errorf("category generation = %q, want 11", got)
			}
			_ = json.NewEncoder(w).Encode(CategoryPage{Items: []Category{
				{ProviderID: 1, RemoteID: "hidden", Type: ContentLive, Hidden: true, Active: true},
				{ProviderID: 1, RemoteID: "visible", Type: ContentLive, Active: true},
			}, CatalogGeneration: 11})
		case strings.Contains(r.URL.Path, "1:live:category-hidden/programs"):
			hiddenPrograms.Add(1)
			_ = json.NewEncoder(w).Encode(ProgramPage{})
		case strings.Contains(r.URL.Path, "1:live:visible/programs"):
			visiblePrograms.Add(1)
			_ = json.NewEncoder(w).Encode(ProgramPage{})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	config, err := NewCatalogPreviewConfig("127.0.0.1:8092", "http://127.0.0.1:8092", upstream.URL, "read-token")
	if err != nil {
		t.Fatal(err)
	}
	server, err := New(config, NewMemorySessionStore())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(server.Close)

	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092/guide?channel=1:live:category-hidden", nil))
	if response.Code != http.StatusNotFound || hiddenPrograms.Load() != 0 || strings.Contains(response.Body.String(), "Category secret") {
		t.Fatalf("hidden category response=%d program calls=%d body=%s", response.Code, hiddenPrograms.Load(), response.Body.String())
	}

	response = httptest.NewRecorder()
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092/guide?channel=1:live:visible", nil))
	if response.Code != http.StatusOK || visiblePrograms.Load() != 1 || !strings.Contains(response.Body.String(), "Visible channel") {
		t.Fatalf("visible category response=%d program calls=%d body=%s", response.Code, visiblePrograms.Load(), response.Body.String())
	}
}

func TestFavoritesExcludeUnavailableCategoriesAtTheirMediaGeneration(t *testing.T) {
	const generation = int64(17)
	media := []Media{
		{ID: "1:movie:hidden", ProviderID: 1, Type: ContentMovie, CategoryRemoteID: "hidden", Name: "Hidden category title", Active: true, Generation: generation},
		{ID: "1:movie:locked", ProviderID: 1, Type: ContentMovie, CategoryRemoteID: "locked", Name: "Locked category title", Active: true, Generation: generation},
		{ID: "1:movie:visible", ProviderID: 1, Type: ContentMovie, CategoryRemoteID: "visible", Name: "Visible favorite", Active: true, Generation: generation},
	}
	var categoryRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/me/favorites":
			items := make([]Favorite, len(media))
			for index := range media {
				items[index] = Favorite{MediaID: media[index].ID, Media: &media[index]}
			}
			_ = json.NewEncoder(w).Encode(FavoritePage{Items: items})
		case "/v1/me/hidden-channels":
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{})
		case "/v1/categories":
			categoryRequests.Add(1)
			if got := r.URL.Query().Get("catalog_generation"); got != fmt.Sprint(generation) {
				t.Errorf("category generation = %q, want %d", got, generation)
			}
			_ = json.NewEncoder(w).Encode(CategoryPage{Items: []Category{
				{ProviderID: 1, RemoteID: "hidden", Type: ContentMovie, Hidden: true, Active: true},
				{ProviderID: 1, RemoteID: "visible", Type: ContentMovie, Active: true},
			}, CatalogGeneration: generation})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	response := hiddenPageRequest(server, &session, "/favorites", false)
	body := response.Body.String()
	if response.Code != http.StatusOK || categoryRequests.Load() != 1 || !strings.Contains(body, "Visible favorite") {
		t.Fatalf("favorites response=%d category requests=%d body=%s", response.Code, categoryRequests.Load(), body)
	}
	for _, unavailable := range []string{"Hidden category title", "Locked category title"} {
		if strings.Contains(body, unavailable) {
			t.Errorf("favorites rendered %q", unavailable)
		}
	}
}

func TestFavoritesFailClosedOnMixedMediaGenerations(t *testing.T) {
	var categoryRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/me/favorites":
			first := Media{ID: "1:movie:first", Type: ContentMovie, Name: "First generation", Active: true, Generation: 20}
			second := Media{ID: "1:movie:second", Type: ContentMovie, Name: "Second generation", Active: true, Generation: 21}
			_ = json.NewEncoder(w).Encode(FavoritePage{Items: []Favorite{{MediaID: first.ID, Media: &first}, {MediaID: second.ID, Media: &second}}})
		case "/v1/me/hidden-channels":
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{})
		case "/v1/categories":
			categoryRequests.Add(1)
			_ = json.NewEncoder(w).Encode(CategoryPage{CatalogGeneration: 21})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	response := hiddenPageRequest(server, &session, "/favorites", false)
	if response.Code != http.StatusBadGateway || categoryRequests.Load() != 0 || strings.Contains(response.Body.String(), "First generation") || strings.Contains(response.Body.String(), "Second generation") {
		t.Fatalf("mixed-generation response=%d category requests=%d body=%s", response.Code, categoryRequests.Load(), response.Body.String())
	}
}

func TestFavoritesUseFreshCategoriesForLegacyMediaWithoutGeneration(t *testing.T) {
	var categoryRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/me/favorites":
			media := Media{
				ID: "1:movie:legacy", ProviderID: 1, Type: ContentMovie,
				CategoryRemoteID: "visible", Name: "Legacy favorite", Active: true,
			}
			_ = json.NewEncoder(w).Encode(FavoritePage{Items: []Favorite{{MediaID: media.ID, Media: &media}}})
		case "/v1/me/hidden-channels":
			_ = json.NewEncoder(w).Encode(HiddenChannelPage{})
		case "/v1/categories":
			categoryRequests.Add(1)
			if generation := r.URL.Query().Get("catalog_generation"); generation != "" {
				t.Errorf("legacy media requested pinned generation %q", generation)
			}
			_ = json.NewEncoder(w).Encode(CategoryPage{Items: []Category{
				{ProviderID: 1, RemoteID: "visible", Type: ContentMovie, Active: true},
			}, CatalogGeneration: 30})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	response := hiddenPageRequest(server, &session, "/favorites", false)
	if response.Code != http.StatusOK || categoryRequests.Load() != 1 || !strings.Contains(response.Body.String(), "Legacy favorite") {
		t.Fatalf("legacy favorites response=%d category requests=%d body=%s", response.Code, categoryRequests.Load(), response.Body.String())
	}
}
