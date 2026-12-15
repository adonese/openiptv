package webapp

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func TestDetailsFavoriteUsesPageRedirectInsteadOfCardFragment(t *testing.T) {
	server := newDemoTestServer(t)
	id := "demo:movie:after-rain"
	form := url.Values{
		"csrf":    {server.demoSession.CSRF},
		"action":  {"add"},
		"context": {"details"},
	}
	request := httptest.NewRequest(http.MethodPost, "/actions/favorite/"+id, strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("HX-Request", "true")
	response := httptest.NewRecorder()

	server.Handler().ServeHTTP(response, request)

	if response.Code != http.StatusNoContent || response.Header().Get("HX-Redirect") != "/media/demo:movie:after-rain" {
		t.Fatalf("favorite response = %d, HX-Redirect=%q, body=%s", response.Code, response.Header().Get("HX-Redirect"), response.Body.String())
	}
}

func TestFavoritesRemovalSwapsTheRemovedCardWithEmptyMarkup(t *testing.T) {
	server := newDemoTestServer(t)
	pageRequest := httptest.NewRequest(http.MethodGet, "/favorites", nil)
	pageResponse := httptest.NewRecorder()
	server.Handler().ServeHTTP(pageResponse, pageRequest)
	if pageResponse.Code != http.StatusOK || !strings.Contains(pageResponse.Body.String(), `name="context" value="favorites"`) {
		t.Fatalf("favorites page is missing mutation context: status=%d", pageResponse.Code)
	}

	id := "demo:movie:after-rain"
	form := url.Values{
		"csrf":    {server.demoSession.CSRF},
		"action":  {"remove"},
		"context": {"favorites"},
	}
	request := httptest.NewRequest(http.MethodPost, "/actions/favorite/"+id, strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("HX-Request", "true")
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusOK || response.Body.Len() != 0 || response.Header().Get("HX-Redirect") != "" {
		t.Fatalf("favorite removal response = %d, redirect=%q, body=%q", response.Code, response.Header().Get("HX-Redirect"), response.Body.String())
	}
}

func TestMutationFormsCarryExplicitPageReturnDestination(t *testing.T) {
	server := newDemoTestServer(t)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://web.test/movies?q=rain", nil))
	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	if !strings.Contains(response.Body.String(), `name="return_to" value="/movies?q=rain"`) {
		t.Fatalf("browse mutation form has no explicit page return destination: %s", response.Body.String())
	}
}

func TestNoJSMutationsUseOnlyValidatedLocalReturnDestinations(t *testing.T) {
	tests := []struct {
		name       string
		path       string
		action     string
		returnTo   string
		wantTarget string
	}{
		{name: "favorite safe", path: "/actions/favorite/demo:movie:after-rain", action: "add", returnTo: "/movies?q=rain", wantTarget: "/movies?q=rain"},
		{name: "favorite external", path: "/actions/favorite/demo:movie:after-rain", action: "add", returnTo: "https://evil.example/steal", wantTarget: "/favorites"},
		{name: "hide safe", path: "/actions/hide/demo:live:world-news", action: "add", returnTo: "/live?category_id=sport", wantTarget: "/live?category_id=sport"},
		{name: "hide scheme relative", path: "/actions/hide/demo:live:world-news", action: "add", returnTo: "//evil.example/steal", wantTarget: "/live"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			server := newDemoTestServer(t)
			form := url.Values{
				"csrf":      {server.demoSession.CSRF},
				"action":    {test.action},
				"return_to": {test.returnTo},
			}
			request := httptest.NewRequest(http.MethodPost, "http://web.test"+test.path, strings.NewReader(form.Encode()))
			request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
			response := httptest.NewRecorder()
			server.Handler().ServeHTTP(response, request)
			if response.Code != http.StatusSeeOther || response.Header().Get("Location") != test.wantTarget {
				t.Fatalf("response = %d, Location=%q, body=%s", response.Code, response.Header().Get("Location"), response.Body.String())
			}
		})
	}
}
