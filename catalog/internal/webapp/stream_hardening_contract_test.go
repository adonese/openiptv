package webapp

import (
	"bytes"
	"io"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"regexp"
	"strings"
	"testing"
	"time"
)

func newHardeningTicketIssuer(t *testing.T, now *time.Time) *TicketIssuer {
	t.Helper()
	issuer, err := newTicketIssuer(bytes.Repeat([]byte{0x75}, 32), func() time.Time { return *now }, 0)
	if err != nil {
		t.Fatalf("NewTicketIssuer() error = %v", err)
	}
	t.Cleanup(issuer.Close)
	return issuer
}

func TestStreamProxyEnforcesPerSubjectQuotaIndependently(t *testing.T) {
	proxy := &StreamProxy{activeBySubject: make(map[string]int), maxPerSubject: 2}
	if !proxy.acquireSubject("viewer-a") || !proxy.acquireSubject("viewer-a") {
		t.Fatal("viewer-a could not acquire its configured capacity")
	}
	if proxy.acquireSubject("viewer-a") {
		t.Fatal("viewer-a exceeded its per-subject capacity")
	}
	if !proxy.acquireSubject("viewer-b") {
		t.Fatal("viewer-a exhausted capacity belonging to viewer-b")
	}
	proxy.releaseSubject("viewer-a")
	if !proxy.acquireSubject("viewer-a") {
		t.Fatal("released capacity was not reusable")
	}
	proxy.releaseSubject("viewer-a")
	proxy.releaseSubject("viewer-a")
	proxy.releaseSubject("viewer-b")
	if len(proxy.activeBySubject) != 0 {
		t.Fatalf("active subject counters leaked: %#v", proxy.activeBySubject)
	}
}

func TestStreamProxyErrorsAreNeverCacheable(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newHardeningTicketIssuer(t, &now)
	proxy := NewStreamProxy(issuer, false)
	images := NewImageProxy(issuer, proxy.client)

	tests := []struct {
		name   string
		invoke func(*httptest.ResponseRecorder)
		status int
	}{
		{
			name: "invalid stream ticket",
			invoke: func(response *httptest.ResponseRecorder) {
				request := httptest.NewRequest(http.MethodGet, "http://web.example/stream/not-a-ticket", nil)
				request.SetPathValue("ticket", "not-a-ticket")
				proxy.ServeHTTP(response, request, "viewer")
			},
			status: http.StatusNotFound,
		},
		{
			name: "invalid image ticket",
			invoke: func(response *httptest.ResponseRecorder) {
				request := httptest.NewRequest(http.MethodGet, "http://web.example/image/not-a-ticket", nil)
				request.SetPathValue("ticket", "not-a-ticket")
				images.ServeHTTP(response, request, "viewer")
			},
			status: http.StatusNotFound,
		},
		{
			name: "unsupported stream method",
			invoke: func(response *httptest.ResponseRecorder) {
				request := httptest.NewRequest(http.MethodPost, "http://web.example/stream/not-a-ticket", nil)
				request.SetPathValue("ticket", "not-a-ticket")
				proxy.ServeHTTP(response, request, "viewer")
			},
			status: http.StatusMethodNotAllowed,
		},
	}

	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			response := httptest.NewRecorder()
			test.invoke(response)
			if response.Code != test.status {
				t.Fatalf("status = %d, want %d", response.Code, test.status)
			}
			if got := response.Header().Get("Cache-Control"); got != "private, no-store" {
				t.Fatalf("Cache-Control = %q, want private, no-store", got)
			}
		})
	}
}

func TestStreamProxyQuotaResponseIsPrivateNoStore(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newHardeningTicketIssuer(t, &now)
	proxy := NewStreamProxy(issuer, false)
	proxy.maxPerSubject = 0
	handle, err := issuer.Issue(StreamTicket{
		Subject: "viewer", URL: "https://media.example/live.ts", MediaID: "live-1", ExpiresAt: now.Add(time.Hour),
	})
	if err != nil {
		t.Fatalf("Issue() error = %v", err)
	}
	request := httptest.NewRequest(http.MethodGet, "http://web.example/stream/"+handle, nil)
	request.SetPathValue("ticket", handle)
	response := httptest.NewRecorder()
	proxy.ServeHTTP(response, request, "viewer")
	if response.Code != http.StatusTooManyRequests {
		t.Fatalf("status = %d, want %d", response.Code, http.StatusTooManyRequests)
	}
	if got := response.Header().Get("Cache-Control"); got != "private, no-store" {
		t.Fatalf("Cache-Control = %q, want private, no-store", got)
	}
	if got := response.Header().Get("Retry-After"); got != "1" {
		t.Fatalf("Retry-After = %q, want 1", got)
	}
}

func TestBlockedStreamIPPolicy(t *testing.T) {
	tests := []struct {
		name         string
		address      netip.Addr
		allowPrivate bool
		blocked      bool
	}{
		{name: "invalid", address: netip.Addr{}, blocked: true},
		{name: "IPv4 loopback remains blocked in LAN mode", address: netip.MustParseAddr("127.0.0.1"), allowPrivate: true, blocked: true},
		{name: "IPv6 loopback remains blocked in LAN mode", address: netip.MustParseAddr("::1"), allowPrivate: true, blocked: true},
		{name: "metadata link-local remains blocked in LAN mode", address: netip.MustParseAddr("169.254.169.254"), allowPrivate: true, blocked: true},
		{name: "IPv6 link-local remains blocked in LAN mode", address: netip.MustParseAddr("fe80::1"), allowPrivate: true, blocked: true},
		{name: "multicast remains blocked in LAN mode", address: netip.MustParseAddr("224.0.0.1"), allowPrivate: true, blocked: true},
		{name: "unspecified remains blocked in LAN mode", address: netip.MustParseAddr("0.0.0.0"), allowPrivate: true, blocked: true},
		{name: "RFC1918 blocked by default", address: netip.MustParseAddr("10.10.1.8"), blocked: true},
		{name: "RFC1918 enabled explicitly", address: netip.MustParseAddr("10.10.1.8"), allowPrivate: true, blocked: false},
		{name: "CGNAT blocked by default", address: netip.MustParseAddr("100.64.0.10"), blocked: true},
		{name: "CGNAT enabled explicitly", address: netip.MustParseAddr("100.64.0.10"), allowPrivate: true, blocked: false},
		{name: "mapped loopback remains blocked in LAN mode", address: netip.MustParseAddr("::ffff:127.0.0.1"), allowPrivate: true, blocked: true},
		{name: "mapped link-local remains blocked in LAN mode", address: netip.MustParseAddr("::ffff:169.254.169.254"), allowPrivate: true, blocked: true},
		{name: "mapped RFC1918 blocked by default", address: netip.MustParseAddr("::ffff:10.10.1.8"), blocked: true},
		{name: "mapped RFC1918 enabled explicitly", address: netip.MustParseAddr("::ffff:10.10.1.8"), allowPrivate: true, blocked: false},
		{name: "mapped CGNAT blocked by default", address: netip.MustParseAddr("::ffff:100.64.0.10"), blocked: true},
		{name: "mapped CGNAT enabled explicitly", address: netip.MustParseAddr("::ffff:100.64.0.10"), allowPrivate: true, blocked: false},
		{name: "public address", address: netip.MustParseAddr("1.1.1.1"), blocked: false},
		{name: "mapped public address", address: netip.MustParseAddr("::ffff:1.1.1.1"), blocked: false},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := blockedStreamIP(test.address, test.allowPrivate); got != test.blocked {
				t.Fatalf("blockedStreamIP(%s, %t) = %t, want %t", test.address, test.allowPrivate, got, test.blocked)
			}
		})
	}
}

func TestUnsafeStreamIPNormalizesMappedIPv4(t *testing.T) {
	for _, raw := range []string{"::ffff:127.0.0.1", "::ffff:10.0.0.1", "::ffff:169.254.1.1", "::ffff:100.64.0.13"} {
		if !unsafeStreamIP(netip.MustParseAddr(raw)) {
			t.Errorf("unsafeStreamIP(%s) = false", raw)
		}
	}
	if unsafeStreamIP(netip.MustParseAddr("::ffff:1.1.1.1")) {
		t.Error("unsafeStreamIP(mapped public address) = true")
	}
}

func TestSemanticHLSURIAttributesRetainManifestLifetime(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newHardeningTicketIssuer(t, &now)
	proxy := NewStreamProxy(issuer, false)
	parent := StreamTicket{
		Subject: "viewer", URL: "https://media.example/master", MediaID: "live-1",
		CredentialOrigin: "https://media.example", ExpiresAt: now.Add(2 * time.Hour),
	}
	manifest := strings.Join([]string{
		"#EXTM3U",
		`#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",URI="audio?id=1"`,
		`#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=800000,URI="iframe?id=1"`,
		`#EXT-X-RENDITION-REPORT:URI="report?id=1",LAST-MSN=12`,
		`#EXT-X-KEY:METHOD=AES-128,URI="key?id=1"`,
	}, "\n") + "\n"
	upstream := &http.Response{
		StatusCode: http.StatusOK,
		Header:     http.Header{"Content-Type": {"application/vnd.apple.mpegurl"}},
		Body:       io.NopCloser(strings.NewReader(manifest)),
	}
	response := httptest.NewRecorder()
	base, err := url.Parse(parent.URL)
	if err != nil {
		t.Fatalf("parse base URL: %v", err)
	}
	proxy.serveManifest(response, upstream, parent, base)
	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}

	handlePattern := regexp.MustCompile(`/stream/([A-Za-z0-9_-]+)`)
	matches := handlePattern.FindAllStringSubmatch(response.Body.String(), -1)
	if len(matches) != 4 {
		t.Fatalf("rewritten handles = %d, want 4; body=%s", len(matches), response.Body.String())
	}
	children := make(map[string]StreamTicket, len(matches))
	for _, match := range matches {
		child, openErr := issuer.Open(match[1], parent.Subject)
		if openErr != nil {
			t.Fatalf("Open(%q) error = %v", match[1], openErr)
		}
		children[child.URL] = child
	}
	for _, raw := range []string{"https://media.example/audio?id=1", "https://media.example/iframe?id=1", "https://media.example/report?id=1"} {
		child, ok := children[raw]
		if !ok {
			t.Fatalf("semantic manifest child %q was not rewritten", raw)
		}
		if !child.ExpiresAt.Equal(parent.ExpiresAt) {
			t.Errorf("manifest child %q expires at %s, want parent expiry %s", raw, child.ExpiresAt, parent.ExpiresAt)
		}
	}
	key := children["https://media.example/key?id=1"]
	if !key.ExpiresAt.After(now) || key.ExpiresAt.After(now.Add(20*time.Minute)) {
		t.Errorf("key child expiry = %s, want within 20 minutes", key.ExpiresAt)
	}
}

func TestManifestAttributeLineClassifiesOnlyPlaylistBearingTags(t *testing.T) {
	tests := []struct {
		line string
		want bool
	}{
		{line: `#EXT-X-MEDIA:TYPE=AUDIO,URI="audio"`, want: true},
		{line: `#EXT-X-I-FRAME-STREAM-INF:URI="iframe"`, want: true},
		{line: `#EXT-X-RENDITION-REPORT:URI="report"`, want: true},
		{line: `#EXT-X-KEY:METHOD=AES-128,URI="key"`, want: false},
		{line: `#EXT-X-MAP:URI="init"`, want: false},
		{line: `#EXT-X-PRELOAD-HINT:TYPE=PART,URI="part"`, want: false},
	}
	for _, test := range tests {
		if got := manifestAttributeLine(test.line); got != test.want {
			t.Errorf("manifestAttributeLine(%q) = %t, want %t", test.line, got, test.want)
		}
	}
}
