package webapp

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
)

func TestProviderCreatePreservesIdempotencyKeyAcrossAmbiguousRetry(t *testing.T) {
	const key = "11111111-1111-4111-8111-111111111111"
	var mu sync.Mutex
	var observedKeys []string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/v1/providers":
			mu.Lock()
			observedKeys = append(observedKeys, r.Header.Get("Idempotency-Key"))
			attempt := len(observedKeys)
			mu.Unlock()
			if attempt == 1 {
				http.Error(w, `{"code":"upstream_timeout"}`, http.StatusGatewayTimeout)
				return
			}
			w.WriteHeader(http.StatusCreated)
		case r.Method == http.MethodGet && r.URL.Path == "/v1/bootstrap":
			_, _ = w.Write([]byte(`{"providers":[]}`))
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	server.api.accountBase = upstream.URL
	form := url.Values{
		"csrf":            {session.CSRF},
		"idempotency_key": {key},
		"display_name":    {"Home"},
		"kind":            {"xtream"},
		"endpoint":        {"https://provider.example.test"},
		"username":        {"viewer"},
		"password":        {"provider-password-must-not-render"},
	}

	first := providerCreateRequest(server, &session, form)
	if first.Code != http.StatusSeeOther {
		t.Fatalf("first create status = %d, body=%s", first.Code, first.Body.String())
	}
	retryLocation := first.Header().Get("Location")
	parsed, err := url.Parse(retryLocation)
	if err != nil || parsed.Path != "/providers" || parsed.Query().Get("idempotency_key") != key {
		t.Fatalf("retry Location = %q, parse error=%v", retryLocation, err)
	}

	pageRequest := httptest.NewRequest(http.MethodGet, "http://web.test"+retryLocation, nil)
	addAuthenticatedCookie(pageRequest, server, session.ID)
	page := httptest.NewRecorder()
	server.Handler().ServeHTTP(page, pageRequest)
	if page.Code != http.StatusOK || !strings.Contains(page.Body.String(), `name="idempotency_key" value="`+key+`"`) {
		t.Fatalf("retry page did not preserve idempotency key: status=%d body=%s", page.Code, page.Body.String())
	}
	if strings.Contains(page.Body.String(), form.Get("password")) {
		t.Fatal("retry page rendered a submitted provider secret")
	}

	second := providerCreateRequest(server, &session, form)
	if second.Code != http.StatusSeeOther || second.Header().Get("Location") != "/providers?notice=Provider+connected" {
		t.Fatalf("second create response = %d Location=%q body=%s", second.Code, second.Header().Get("Location"), second.Body.String())
	}
	mu.Lock()
	keys := append([]string(nil), observedKeys...)
	mu.Unlock()
	if len(keys) != 2 || keys[0] != key || keys[1] != key {
		t.Fatalf("Idempotency-Key sequence = %#v", keys)
	}
}

func providerCreateRequest(server *Server, session *Session, form url.Values) *httptest.ResponseRecorder {
	request := httptest.NewRequest(http.MethodPost, "http://web.test/providers", strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	addAuthenticatedCookie(request, server, session.ID)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	return response
}
