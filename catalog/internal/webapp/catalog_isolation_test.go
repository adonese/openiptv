package webapp

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestCatalogCachesAndSingleflightAreViewerScoped(t *testing.T) {
	var mu sync.Mutex
	calls := make(map[string]int)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		viewer := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
		if viewer != "alice" && viewer != "bob" {
			t.Errorf("catalog read used shared/missing authorization")
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		mu.Lock()
		calls[viewer+r.URL.Path]++
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media":
			kind := ContentType(r.URL.Query().Get("type"))
			_ = json.NewEncoder(w).Encode(MediaPage{Items: []Media{{ID: viewer + string(kind), Type: kind, Name: viewer, Active: true}}, CatalogGeneration: 1})
		case "/v1/categories":
			_ = json.NewEncoder(w).Encode(CategoryPage{Items: []Category{{Name: viewer, Active: true}}, CatalogGeneration: 1})
		case "/v1/football/fixtures":
			_ = json.NewEncoder(w).Encode(FootballPage{Items: []FootballFixture{{ID: viewer}}})
		default:
			http.NotFound(w, r)
		}
	}))
	defer upstream.Close()
	server, _ := newHiddenAccountTestServer(t, upstream.URL)
	from := time.Now().UTC().Truncate(time.Minute)
	to := from.Add(time.Hour)
	load := func(viewer string) {
		ctx := withCatalogSession(t.Context(), &Session{ID: viewer + "-session", AccessToken: viewer})
		for repeat := 0; repeat < 2; repeat++ {
			home, err := server.genericHome(ctx)
			if err != nil {
				t.Error(err)
				return
			}
			if len(home.Sections) != 3 || home.Sections[0].Items[0].Media.Name != viewer {
				t.Errorf("%s received another viewer's home", viewer)
			}
			categories, _, err := server.categories(ctx, ContentMovie)
			if err != nil || len(categories) != 1 || categories[0].Name != viewer {
				t.Errorf("%s received another viewer's categories: %v", viewer, err)
			}
			categories, _, err = server.categoriesAtGeneration(ctx, ContentSeries, 1)
			if err != nil || len(categories) != 1 || categories[0].Name != viewer {
				t.Errorf("%s received another viewer's generation categories: %v", viewer, err)
			}
			fixtures, err := server.fixtures(ctx, from, to)
			if err != nil || len(fixtures.Items) != 1 || fixtures.Items[0].ID != viewer {
				t.Errorf("%s received another viewer's fixtures: %v", viewer, err)
			}
		}
	}
	// Overlap the cold requests to cover singleflight keys as well as cached reads.
	var wait sync.WaitGroup
	for _, viewer := range []string{"alice", "bob"} {
		wait.Add(1)
		go func() { defer wait.Done(); load(viewer) }()
	}
	wait.Wait()
	mu.Lock()
	defer mu.Unlock()
	for _, viewer := range []string{"alice", "bob"} {
		if calls[viewer+"/v1/media"] != 3 || calls[viewer+"/v1/football/fixtures"] != 1 {
			t.Errorf("%s cache requests = %v", viewer, calls)
		}
	}
}

func TestSignedInCatalogPagesForwardViewerBearer(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer account-access-secret" {
			t.Errorf("%s did not use current account", r.URL.Path)
		}
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/movie":
			_ = json.NewEncoder(w).Encode(Media{ID: "movie", Type: ContentMovie, Name: "Movie", Active: true, StreamURL: "https://provider.example/movie.mp4"})
		default:
			_, _ = w.Write([]byte(`{"items":[],"sections":[],"catalog_generation":1}`))
		}
	}))
	defer upstream.Close()
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	for _, path := range []string{"/", "/movies", "/series", "/live", "/search?q=movie", "/sports", "/guide", "/media/movie", "/watch/movie"} {
		t.Run(path, func(t *testing.T) {
			request := httptest.NewRequest(http.MethodGet, "http://web.test"+path, nil)
			addAuthenticatedCookie(request, server, session.ID)
			response := httptest.NewRecorder()
			server.Handler().ServeHTTP(response, request)
			if response.Code != http.StatusOK {
				t.Errorf("status=%d", response.Code)
			}
		})
	}
}

func TestHomePreservesViewerCatalogWhenRecommendationsTimeOut(t *testing.T) {
	for _, tc := range []struct {
		name         string
		feedStatus   int
		browseStatus int
		wantStatus   int
		wantFallback bool
	}{
		{"recommendations unavailable", 504, 200, 200, true},
		{"viewer denied", 403, 200, 403, false},
		{"catalog also unavailable", 503, 503, 503, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Header.Get("Authorization") != "Bearer account-access-secret" {
					t.Errorf("%s missing viewer authorization", r.URL.Path)
				}
				w.Header().Set("Content-Type", "application/json")
				switch r.URL.Path {
				case "/v1/me/home":
					w.WriteHeader(tc.feedStatus)
				case "/v1/media":
					w.WriteHeader(tc.browseStatus)
					kind := ContentType(r.URL.Query().Get("type"))
					_ = json.NewEncoder(w).Encode(MediaPage{Items: []Media{
						{ID: string(kind), Name: "Viewer title " + string(kind), Type: kind, Active: true},
					}})
				case "/v1/me/hidden-channels":
					_ = json.NewEncoder(w).Encode(HiddenChannelPage{Items: []HiddenChannel{{MediaID: "LIVE", Hidden: true}}})
				default:
					_, _ = w.Write([]byte(`{"items":[]}`))
				}
			}))
			defer upstream.Close()
			server, session := newHiddenAccountTestServer(t, upstream.URL)
			response := hiddenPageRequest(server, &session, "/", true)
			body := response.Body.String()
			if response.Code != tc.wantStatus || strings.Contains(body, "Viewer title MOVIE") != tc.wantFallback ||
				strings.Contains(body, "Personalized recommendations are temporarily unavailable") != tc.wantFallback {
				t.Fatalf("status %d, visible fallback %t", response.Code, strings.Contains(body, "Viewer title MOVIE"))
			}
			if strings.Contains(body, "Viewer title LIVE") || strings.Contains(body, "Add a provider") {
				t.Error("Home displayed a hidden channel or a misleading setup prompt")
			}
		})
	}
}

func TestCatalogAccountContextNeverFallsBackToSharedReadToken(t *testing.T) {
	var requests int
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests++
		if r.Header.Get("Authorization") != "Bearer denied-account" {
			t.Error("used shared credential")
		}
		w.WriteHeader(http.StatusForbidden)
	}))
	defer upstream.Close()
	client := NewAPIClient(Config{CatalogURL: upstream.URL, CatalogReadToken: "shared-secret", UpstreamTimeout: time.Second})
	for _, token := range []string{"", "denied-account"} {
		ctx := withCatalogSession(context.Background(), &Session{ID: "viewer", AccessToken: token})
		_, err := client.Media(ctx, "movie")
		var apiErr *APIError
		if !errors.As(err, &apiErr) {
			t.Fatalf("expected auth error, got %v", err)
		}
	}
	if _, err := client.Media(context.Background(), "movie"); err == nil {
		t.Error("production catalog read allowed without a viewer context")
	}
	if requests != 1 {
		t.Errorf("requests=%d, want only denied-account request", requests)
	}
}

func TestViewerCatalogCacheIsBounded(t *testing.T) {
	cache := make(map[string]cachedHome)
	for index := 0; index < maximumCatalogCacheEntries; index++ {
		cache[string(rune(index))] = cachedHome{expiresAt: time.Now().Add(time.Hour)}
	}
	pruneCatalogCache(cache, "new-viewer", func(entry cachedHome) time.Time { return entry.expiresAt })
	cache["new-viewer"] = cachedHome{expiresAt: time.Now().Add(time.Hour)}
	if len(cache) != maximumCatalogCacheEntries {
		t.Fatalf("cache size=%d", len(cache))
	}
}

func TestProductionWebDoesNotRequireSharedCatalogCredential(t *testing.T) {
	config := validProductionHardeningConfig()
	config.CatalogReadToken = ""
	if err := config.Validate(); err != nil {
		t.Fatal(err)
	}
}

func TestProviderSelectionRotatesSessionAndScopesEveryCatalogRequest(t *testing.T) {
	const providerID = "00000000-0000-4000-8000-000000000001"
	var selector string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/v1/providers/"+providerID {
			_ = json.NewEncoder(w).Encode(Provider{ID: providerID, Kind: "xtream", Revision: 1})
			return
		}
		selector = r.Header.Get("X-OpenIPTV-Provider-ID")
		_, _ = w.Write([]byte(`{"id":"movie"}`))
	}))
	defer upstream.Close()
	server, old := newHiddenAccountTestServer(t, upstream.URL)
	server.api.accountBase = upstream.URL
	request := httptest.NewRequest(http.MethodPost, "http://web.test/providers/"+providerID+"/select", strings.NewReader("csrf="+old.CSRF))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	addAuthenticatedCookie(request, server, old.ID)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusSeeOther {
		t.Fatalf("selection=%d %s", response.Code, response.Body.String())
	}
	nextRequest := httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
	for _, cookie := range response.Result().Cookies() {
		nextRequest.AddCookie(cookie)
	}
	id, err := cookieSessionID(nextRequest, server.config.SessionKey)
	if err != nil || id == old.ID {
		t.Fatal("provider selection did not rotate authentication session")
	}
	session, err := server.sessions.Get(t.Context(), id)
	if err != nil || session.CatalogProviderID != providerID || session.CSRF == old.CSRF {
		t.Fatal("selected provider/session scope missing")
	}
	if _, err := server.sessions.Get(t.Context(), old.ID); !errors.Is(err, ErrSessionNotFound) {
		t.Fatal("old provider session survived")
	}
	ctx := withCatalogSession(t.Context(), &session)
	if _, err := server.api.Media(ctx, "movie"); err != nil {
		t.Fatal(err)
	}
	if selector != providerID {
		t.Fatal("media did not forward owned provider selector")
	}
	if _, err := server.api.Home(ctx, session.AccessToken); err != nil {
		t.Fatal(err)
	}
	if selector != providerID {
		t.Fatal("account home did not forward owned provider selector")
	}
}
