package webapp

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestCatalogPreviewRejectsEveryMutationWithEmptyCSRF(t *testing.T) {
	config, err := NewCatalogPreviewConfig("127.0.0.1:8092", "http://127.0.0.1:8092", "http://127.0.0.1:8088", "read-token")
	if err != nil {
		t.Fatal(err)
	}
	server, err := New(config, NewMemorySessionStore())
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	for _, path := range []string{
		"/actions/favorite/1:live:1", "/actions/hide/1:live:1", "/actions/watched/1:movie:1",
		"/providers", "/providers/example", "/providers/example/delete", "/auth/logout",
	} {
		t.Run(path, func(t *testing.T) {
			request := httptest.NewRequest(http.MethodPost, path, strings.NewReader("csrf=&action=remove"))
			request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
			recorder := httptest.NewRecorder()
			server.Handler().ServeHTTP(recorder, request)
			if recorder.Code != http.StatusForbidden {
				t.Fatalf("mutation status = %d, want 403", recorder.Code)
			}
		})
	}
	request := httptest.NewRequest(http.MethodPost, "/actions/progress/1:movie:1", strings.NewReader(`{"position_ms":10,"duration_ms":100}`))
	request.Header.Set("Content-Type", "application/json")
	recorder := httptest.NewRecorder()
	server.Handler().ServeHTTP(recorder, request)
	if recorder.Code != http.StatusForbidden {
		t.Fatalf("JSON mutation status = %d, want 403", recorder.Code)
	}
}
