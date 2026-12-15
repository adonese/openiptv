package webapp

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func newDemoTestServer(t *testing.T) *Server {
	t.Helper()
	config := Config{
		PublicURL:        "http://web.test",
		CatalogURL:       "http://catalog.test",
		AccountURL:       "http://account.test",
		CatalogReadToken: "catalog-read-token-secret-marker",
		OIDCClientSecret: "oidc-client-secret-marker",
		SessionKey:       bytes.Repeat([]byte{0x11}, 32),
		TicketKey:        bytes.Repeat([]byte{0x22}, 32),
		Demo:             true,
		SessionLifetime:  8 * time.Hour,
		UpstreamTimeout:  time.Second,
	}
	server, err := New(config, NewMemorySessionStore())
	if err != nil {
		t.Fatalf("New() error = %v", err)
	}
	server.demoSession.AccessToken = "viewer-access-token-secret-marker"
	server.demoSession.RefreshToken = "viewer-refresh-token-secret-marker"
	t.Cleanup(server.Close)
	return server
}

func addAuthenticatedCookie(request *http.Request, server *Server, id string) {
	request.AddCookie(&http.Cookie{
		Name: sessionCookieName, Value: signedSessionCookieValue(id, server.config.SessionKey),
	})
}

func TestServerCloseStopsOwnedTicketIssuer(t *testing.T) {
	server := newDemoTestServer(t)
	if _, err := server.tickets.Issue(StreamTicket{
		Subject: "session", URL: "https://media.example/live.m3u8?token=secret", MediaID: "live",
		Headers: map[string]string{"Authorization": "Bearer secret"}, ExpiresAt: time.Now().Add(time.Hour),
	}); err != nil {
		t.Fatalf("Issue() error = %v", err)
	}

	server.Close()
	server.Close()
	select {
	case <-server.tickets.cleanupDone:
	default:
		t.Fatal("Server.Close returned before its ticket cleanup worker stopped")
	}
	server.tickets.mu.RLock()
	closedAndReleased := server.tickets.closed && len(server.tickets.tickets) == 0 && len(server.tickets.expiries) == 0 && len(server.tickets.key) == 0
	server.tickets.mu.RUnlock()
	if !closedAndReleased {
		t.Fatal("Server.Close did not close and release its owned ticket issuer")
	}
}

func TestDemoRouteSurfaceRendersFullAndHTMXResponses(t *testing.T) {
	server := newDemoTestServer(t)
	handler := server.Handler()
	routes := []struct {
		path string
		want string
	}{
		{path: "/", want: "<h1>Watch</h1>"},
		{path: "/live", want: "<h1>Live</h1>"},
		{path: "/movies", want: "<h1>Movies</h1>"},
		{path: "/series", want: "<h1>Series</h1>"},
		{path: "/search?q=rain", want: "<h1>Search</h1>"},
		{path: "/sports", want: "<h1>Sport</h1>"},
		{path: "/guide", want: "<h1>Guide</h1>"},
		{path: "/favorites", want: "<h1>Favorites</h1>"},
		{path: "/recordings", want: "<h1>Recordings</h1>"},
		{path: "/media/demo:movie:after-rain", want: "After the Rain"},
		{path: "/watch/demo:movie:after-rain", want: "data-player"},
		{path: "/providers", want: "<h1>Providers</h1>"},
		{path: "/settings", want: "<h1>Settings</h1>"},
	}
	modes := []struct {
		name string
		hx   bool
	}{
		{name: "full"},
		{name: "htmx", hx: true},
	}
	secretMarkers := []string{
		server.config.CatalogReadToken,
		server.config.OIDCClientSecret,
		server.demoSession.AccessToken,
		server.demoSession.RefreshToken,
	}

	for _, mode := range modes {
		for _, route := range routes {
			mode, route := mode, route
			t.Run(mode.name+" "+route.path, func(t *testing.T) {
				request := httptest.NewRequest(http.MethodGet, "http://web.test"+route.path, nil)
				if mode.hx {
					request.Header.Set("HX-Request", "true")
				}
				response := httptest.NewRecorder()
				handler.ServeHTTP(response, request)

				if response.Code != http.StatusOK {
					t.Fatalf("status = %d, want %d; body=%s", response.Code, http.StatusOK, response.Body.String())
				}
				body := response.Body.String()
				if !strings.Contains(body, route.want) {
					t.Fatalf("body does not contain %q: %s", route.want, body)
				}
				if mode.hx {
					if strings.Contains(strings.ToLower(body), "<!doctype html>") || !strings.HasPrefix(body, "<title>") {
						t.Fatalf("HTMX response is not a title-prefixed fragment: %s", body)
					}
				} else if !strings.HasPrefix(strings.ToLower(body), "<!doctype html>") || !strings.Contains(body, `<main id="content"`) {
					t.Fatalf("full response is not a complete document: %s", body)
				}
				assertHTMLSecurityHeaders(t, response.Header())
				if got := response.Header().Get("Cache-Control"); got != "private, no-store" {
					t.Errorf("Cache-Control = %q, want private, no-store", got)
				}
				if !headerContainsToken(response.Header(), "Vary", "HX-Request") {
					t.Errorf("Vary = %q, want HX-Request", response.Header().Values("Vary"))
				}
				for _, secret := range secretMarkers {
					if secret != "" && strings.Contains(body, secret) {
						t.Errorf("response leaked secret marker %q", secret)
					}
				}
			})
		}
	}
}

func TestHealthAndStaticResponsesKeepSecurityPolicy(t *testing.T) {
	server := newDemoTestServer(t)
	handler := server.Handler()

	t.Run("health", func(t *testing.T) {
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://web.test/healthz", nil))
		if response.Code != http.StatusOK || response.Body.String() != "{\"status\":\"ok\"}\n" {
			t.Fatalf("health response = %d %q", response.Code, response.Body.String())
		}
		if got := response.Header().Get("Cache-Control"); got != "no-store" {
			t.Errorf("Cache-Control = %q, want no-store", got)
		}
		assertHTMLSecurityHeaders(t, response.Header())
	})

	t.Run("static", func(t *testing.T) {
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://web.test/static/app.css?v=1", nil))
		if response.Code != http.StatusOK || response.Body.Len() == 0 {
			t.Fatalf("static response = %d with %d bytes", response.Code, response.Body.Len())
		}
		if got := response.Header().Get("Cache-Control"); got != "public, max-age=31536000, immutable" {
			t.Errorf("Cache-Control = %q", got)
		}
		assertHTMLSecurityHeaders(t, response.Header())
	})
}

func TestSecurityMiddlewareRejectsCrossSiteMutation(t *testing.T) {
	server := newDemoTestServer(t)
	request := httptest.NewRequest(http.MethodPost, "http://web.test/auth/logout", strings.NewReader("csrf=anything"))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("Sec-Fetch-Site", "cross-site")
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusForbidden || !strings.Contains(response.Body.String(), "cross-site request rejected") {
		t.Fatalf("response = %d %q", response.Code, response.Body.String())
	}
	assertHTMLSecurityHeaders(t, response.Header())
}

func TestNativeSameOriginFormMutationWorksWithoutHTMX(t *testing.T) {
	server := newDemoTestServer(t)
	form := url.Values{
		"csrf":      {server.demoSession.CSRF},
		"action":    {"add"},
		"return_to": {"/movies"},
	}
	request := httptest.NewRequest(
		http.MethodPost, "http://web.test/actions/favorite/demo:movie:after-rain", strings.NewReader(form.Encode()),
	)
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("Origin", "http://web.test")
	request.Header.Set("Sec-Fetch-Site", "same-origin")
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusSeeOther || response.Header().Get("Location") != "/movies" {
		t.Fatalf("native mutation = %d, Location=%q, body=%s", response.Code, response.Header().Get("Location"), response.Body.String())
	}
	if response.Header().Get("Referrer-Policy") != "strict-origin" {
		t.Fatalf("Referrer-Policy = %q, want strict-origin", response.Header().Get("Referrer-Policy"))
	}
}

func TestSecretBearingModelsAreReducedBeforeTemplateRendering(t *testing.T) {
	renderer, err := NewRenderer()
	if err != nil {
		t.Fatalf("NewRenderer() error = %v", err)
	}
	const (
		password = "provider-password-secret-marker"
		token    = "provider-bearer-secret-marker"
		query    = "provider-query-secret-marker"
	)
	media := Media{
		ID: "secret-media", Type: ContentMovie, Name: "Safe title", Active: true,
		StreamURL: "https://provider.example/live?token=" + query,
		Headers:   map[string]string{"Authorization": "Bearer " + token, "Cookie": "password=" + password},
	}
	provider := Provider{
		ID: "secret-provider", DisplayName: "Safe provider", Kind: "catalog_server", Revision: 1,
		Secret: ProviderSecret{
			Endpoint: "https://user:" + password + "@provider.example:8443/private?token=" + query,
			Username: "provider-user", Password: password, Extra: map[string]string{"access_token": token},
		},
	}
	request := httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
	views := []struct {
		name string
		page string
		data PageData
	}{
		{
			name: "browse card", page: "browse",
			data: PageData{Title: "Movies", Cards: []Card{mediaCard(media, false, nil, "/image/opaque-image-handle", "")}},
		},
		{
			name: "details", page: "details",
			data: PageData{Title: "Safe title", Media: pointerToMediaView(mediaView(media, "/image/opaque-detail-handle"))},
		},
		{
			name: "providers", page: "providers",
			data: PageData{Title: "Providers", Providers: providerViews([]Provider{provider}), Viewer: Viewer{CSRF: "csrf-value"}},
		},
		{
			name: "player", page: "player",
			data: PageData{Title: "Safe title", Player: &PlayerView{ID: media.ID, Title: media.Name, Kind: media.Type, Source: "/stream/opaque-stream-handle", Poster: "/image/opaque-poster-handle", CSRF: "csrf-value"}},
		},
	}
	for _, view := range views {
		view := view
		t.Run(view.name, func(t *testing.T) {
			response := httptest.NewRecorder()
			if err := renderer.Render(response, request, view.page, view.data); err != nil {
				t.Fatalf("Render() error = %v", err)
			}
			body := response.Body.String()
			for _, secret := range []string{password, token, query, media.StreamURL, provider.Secret.Username} {
				if strings.Contains(body, secret) {
					t.Errorf("rendered %s leaked %q", view.name, secret)
				}
			}
			if view.name == "providers" && !strings.Contains(body, "https://provider.example:8443") {
				t.Errorf("provider view omitted sanitized origin: %s", body)
			}
		})
	}
}

func pointerToMediaView(value MediaView) *MediaView { return &value }

func assertHTMLSecurityHeaders(t *testing.T, header http.Header) {
	t.Helper()
	checks := map[string]string{
		"Content-Security-Policy":    "default-src 'self'",
		"Referrer-Policy":            "strict-origin",
		"Permissions-Policy":         "camera=()",
		"Cross-Origin-Opener-Policy": "same-origin",
		"X-Frame-Options":            "DENY",
		"X-Content-Type-Options":     "nosniff",
	}
	for name, want := range checks {
		if got := header.Get(name); !strings.Contains(got, want) {
			t.Errorf("%s = %q, want it to contain %q", name, got, want)
		}
	}
}

func headerContainsToken(header http.Header, name, wanted string) bool {
	for _, value := range header.Values(name) {
		for _, token := range strings.Split(value, ",") {
			if strings.EqualFold(strings.TrimSpace(token), wanted) {
				return true
			}
		}
	}
	return false
}
