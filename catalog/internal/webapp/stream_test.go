package webapp

import (
	"bytes"
	"io"
	"net/http"
	"net/http/httptest"
	"regexp"
	"sort"
	"strings"
	"testing"
	"time"
)

func issueStreamTestTicket(t *testing.T, issuer *TicketIssuer, ticket StreamTicket) string {
	t.Helper()
	handle, err := issuer.Issue(ticket)
	if err != nil {
		t.Fatalf("Issue() error = %v", err)
	}
	return handle
}

func proxyStreamRequest(proxy *StreamProxy, method, handle, subject string, headers http.Header) *httptest.ResponseRecorder {
	request := httptest.NewRequest(method, "http://web.test/stream/"+handle, nil)
	request.SetPathValue("ticket", handle)
	for name, values := range headers {
		for _, value := range values {
			request.Header.Add(name, value)
		}
	}
	response := httptest.NewRecorder()
	proxy.ServeHTTP(response, request, subject)
	return response
}

func allowLoopbackUpstreamForTest(proxy *StreamProxy) {
	proxy.client.Transport = http.DefaultTransport.(*http.Transport).Clone()
}

func TestStreamProxyRewritesEveryHLSURIToSubjectBoundHandles(t *testing.T) {
	receivedHeaders := make(chan http.Header, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		receivedHeaders <- r.Header.Clone()
		w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
		_, _ = io.WriteString(w, "#EXTM3U\n"+
			"#EXT-X-STREAM-INF:BANDWIDTH=800000\n"+
			"variant/low.m3u8\n"+
			"#EXT-X-KEY:METHOD=AES-128,URI=\"keys/key.bin\"\n"+
			"segment-1.ts?token=manifest-query-secret-marker\n")
	}))
	t.Cleanup(upstream.Close)

	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := NewStreamProxy(issuer, true)
	allowLoopbackUpstreamForTest(proxy)
	credentials := map[string]string{
		"Authorization": "Bearer upstream-secret-marker",
		"Cookie":        "provider_session=cookie-secret-marker",
		"X-Provider":    "custom-secret-marker",
	}
	handle := issueStreamTestTicket(t, issuer, StreamTicket{
		Subject: "session-a", URL: upstream.URL + "/master.m3u8", Headers: credentials,
		MediaID: "live-1", ExpiresAt: now.Add(time.Hour),
	})
	response := proxyStreamRequest(proxy, http.MethodGet, handle, "session-a", nil)
	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	if got := response.Header().Get("Content-Type"); got != "application/vnd.apple.mpegurl" {
		t.Errorf("Content-Type = %q", got)
	}
	if got := response.Header().Get("Cache-Control"); got != "private, no-store" {
		t.Errorf("Cache-Control = %q", got)
	}
	upstreamRequest := <-receivedHeaders
	for name, want := range credentials {
		if got := upstreamRequest.Get(name); got != want {
			t.Errorf("upstream %s = %q, want %q", name, got, want)
		}
	}

	body := response.Body.String()
	for _, secret := range []string{upstream.URL, "upstream-secret-marker", "cookie-secret-marker", "custom-secret-marker", "manifest-query-secret-marker"} {
		if strings.Contains(body, secret) {
			t.Errorf("rewritten manifest leaked %q: %s", secret, body)
		}
	}
	handlePattern := regexp.MustCompile(`/stream/([A-Za-z0-9_-]+)`)
	matches := handlePattern.FindAllStringSubmatch(body, -1)
	if len(matches) != 3 {
		t.Fatalf("rewritten handle count = %d, want 3; body=%s", len(matches), body)
	}
	wantURLs := []string{
		upstream.URL + "/keys/key.bin",
		upstream.URL + "/segment-1.ts?token=manifest-query-secret-marker",
		upstream.URL + "/variant/low.m3u8",
	}
	gotURLs := make([]string, 0, len(matches))
	for _, match := range matches {
		child, err := issuer.Open(match[1], "session-a")
		if err != nil {
			t.Fatalf("Open(child %q) error = %v", match[1], err)
		}
		gotURLs = append(gotURLs, child.URL)
		for name, want := range credentials {
			if got := child.Headers[name]; got != want {
				t.Errorf("child %s header %s = %q, want %q", child.URL, name, got, want)
			}
		}
		if child.URL != upstream.URL+"/variant/low.m3u8" && child.ExpiresAt.After(now.Add(20*time.Minute)) {
			t.Errorf("non-manifest child expiry = %s, want no later than %s", child.ExpiresAt, now.Add(20*time.Minute))
		}
	}
	sort.Strings(gotURLs)
	sort.Strings(wantURLs)
	if strings.Join(gotURLs, "\n") != strings.Join(wantURLs, "\n") {
		t.Fatalf("child URLs = %q, want %q", gotURLs, wantURLs)
	}
}

func TestStreamProxyForwardsRangeAndOnlySafeResponseHeaders(t *testing.T) {
	receivedHeaders := make(chan http.Header, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		receivedHeaders <- r.Header.Clone()
		w.Header().Set("Content-Type", "video/mp4")
		w.Header().Set("Content-Range", "bytes 2-5/10")
		w.Header().Set("Accept-Ranges", "bytes")
		w.Header().Set("ETag", `"media-v1"`)
		w.Header().Set("Set-Cookie", "upstream_secret=must-not-leak")
		w.Header().Set("X-Upstream-Secret", "must-not-leak")
		w.WriteHeader(http.StatusPartialContent)
		_, _ = io.WriteString(w, "2345")
	}))
	t.Cleanup(upstream.Close)

	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := NewStreamProxy(issuer, true)
	allowLoopbackUpstreamForTest(proxy)
	handle := issueStreamTestTicket(t, issuer, StreamTicket{
		Subject: "session", URL: upstream.URL + "/movie.mp4", MediaID: "movie-1",
		Headers:   map[string]string{"Authorization": "Bearer provider-token", "X-Provider": "provider-value"},
		ExpiresAt: now.Add(time.Hour),
	})
	response := proxyStreamRequest(proxy, http.MethodGet, handle, "session", http.Header{
		"Range":         {"bytes=2-5"},
		"If-Range":      {`"media-v1"`},
		"X-Evil-Header": {"must-not-forward"},
	})
	if response.Code != http.StatusPartialContent || response.Body.String() != "2345" {
		t.Fatalf("response = %d %q", response.Code, response.Body.String())
	}
	requestHeaders := <-receivedHeaders
	for name, want := range map[string]string{
		"Range": "bytes=2-5", "If-Range": `"media-v1"`,
		"Authorization": "Bearer provider-token", "X-Provider": "provider-value",
	} {
		if got := requestHeaders.Get(name); got != want {
			t.Errorf("upstream %s = %q, want %q", name, got, want)
		}
	}
	if got := requestHeaders.Get("X-Evil-Header"); got != "" {
		t.Errorf("arbitrary browser header reached upstream: %q", got)
	}
	for _, name := range []string{"Set-Cookie", "X-Upstream-Secret"} {
		if got := response.Header().Get(name); got != "" {
			t.Errorf("proxy copied unsafe response header %s=%q", name, got)
		}
	}
	for name, want := range map[string]string{
		"Content-Type": "video/mp4", "Content-Range": "bytes 2-5/10", "Accept-Ranges": "bytes", "ETag": `"media-v1"`,
	} {
		if got := response.Header().Get(name); got != want {
			t.Errorf("response %s = %q, want %q", name, got, want)
		}
	}
}

func TestStreamProxyStripsCredentialsOnCrossOriginRedirect(t *testing.T) {
	targetHeaders := make(chan http.Header, 1)
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		targetHeaders <- r.Header.Clone()
		w.Header().Set("Content-Type", "video/mp2t")
		_, _ = io.WriteString(w, "redirected-stream")
	}))
	t.Cleanup(target.Close)
	redirectHeaders := make(chan http.Header, 1)
	redirector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		redirectHeaders <- r.Header.Clone()
		http.Redirect(w, r, target.URL+"/asset.ts", http.StatusTemporaryRedirect)
	}))
	t.Cleanup(redirector.Close)

	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := NewStreamProxy(issuer, true)
	allowLoopbackUpstreamForTest(proxy)
	credentials := map[string]string{
		"Authorization": "Bearer redirect-secret-marker",
		"Cookie":        "provider_session=redirect-cookie-marker",
		"X-Provider":    "redirect-custom-marker",
		"Referer":       "https://provider.example/credential-path",
	}
	handle := issueStreamTestTicket(t, issuer, StreamTicket{
		Subject: "session", URL: redirector.URL + "/start", MediaID: "live-1",
		Headers: credentials, ExpiresAt: now.Add(time.Hour),
	})
	response := proxyStreamRequest(proxy, http.MethodGet, handle, "session", http.Header{"Range": {"bytes=10-"}})
	if response.Code != http.StatusOK || response.Body.String() != "redirected-stream" {
		t.Fatalf("response = %d %q", response.Code, response.Body.String())
	}
	initial := <-redirectHeaders
	for name, want := range credentials {
		if got := initial.Get(name); got != want {
			t.Errorf("initial request %s = %q, want %q", name, got, want)
		}
	}
	redirected := <-targetHeaders
	for name := range credentials {
		if got := redirected.Get(name); got != "" {
			t.Errorf("cross-origin redirect leaked %s=%q", name, got)
		}
	}
	if got := redirected.Get("Range"); got != "bytes=10-" {
		t.Errorf("redirected Range = %q, want bytes=10-", got)
	}
}

func TestStreamProxyPreservesCredentialsOnSameOriginRedirect(t *testing.T) {
	initialHeaders := make(chan http.Header, 1)
	finalHeaders := make(chan http.Header, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/start":
			initialHeaders <- r.Header.Clone()
			http.Redirect(w, r, "/final", http.StatusTemporaryRedirect)
		case "/final":
			finalHeaders <- r.Header.Clone()
			w.Header().Set("Content-Type", "video/mp4")
			_, _ = io.Copy(w, bytes.NewBufferString("same-origin-stream"))
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)

	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := NewStreamProxy(issuer, true)
	allowLoopbackUpstreamForTest(proxy)
	credentials := map[string]string{
		"Authorization": "Bearer same-origin-token", "Cookie": "provider_session=same-origin-cookie", "X-Provider": "same-origin-custom",
	}
	handle := issueStreamTestTicket(t, issuer, StreamTicket{
		Subject: "session", URL: upstream.URL + "/start", MediaID: "movie-1",
		Headers: credentials, ExpiresAt: now.Add(time.Hour),
	})
	response := proxyStreamRequest(proxy, http.MethodGet, handle, "session", nil)
	if response.Code != http.StatusOK || response.Body.String() != "same-origin-stream" {
		t.Fatalf("response = %d %q", response.Code, response.Body.String())
	}
	initial := <-initialHeaders
	final := <-finalHeaders
	for name, want := range credentials {
		if got := initial.Get(name); got != want {
			t.Errorf("initial request %s = %q, want %q", name, got, want)
		}
		if got := final.Get(name); got != want {
			t.Errorf("same-origin redirect %s = %q, want %q", name, got, want)
		}
	}
}
