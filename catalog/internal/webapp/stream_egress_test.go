package webapp

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestStreamProxyConfig(t *testing.T) {
	for _, raw := range []string{"", "socks5://127.0.0.1:19080", "socks5://[::1]:19080"} {
		config := validProductionHardeningConfig()
		config.StreamProxyURL = raw
		if err := config.Validate(); err != nil {
			t.Errorf("valid relay %q: %v", raw, err)
		}
	}
	for _, raw := range []string{
		"http://127.0.0.1:19080", "socks5h://127.0.0.1:19080", "socks5://localhost:19080",
		"socks5://192.168.1.1:19080", "socks5://0.0.0.0:19080", "socks5://127.0.0.1",
		"socks5://127.0.0.1:0", "socks5://127.0.0.1:65536", "socks5://127.0.0.1:19080/",
		"socks5://user:private-marker@127.0.0.1:19080", "socks5://127.0.0.1:19080?private-marker",
		"socks5://127.0.0.1:19080?", "socks5://127.0.0.1:19080#private-marker",
	} {
		config := validProductionHardeningConfig()
		config.StreamProxyURL = raw
		if err := config.Validate(); err == nil || strings.Contains(err.Error(), "private-marker") {
			t.Errorf("invalid relay %q: expected redacted validation error, got %v", raw, err)
		}
	}
	t.Setenv("IPTV_WEB_STREAM_PROXY_URL", "socks5://127.0.0.1:19080")
	config, err := ConfigFromEnvWithDemo(true)
	if err != nil || config.StreamProxyURL != "socks5://127.0.0.1:19080" {
		t.Fatalf("environment relay = %q, error = %v", config.StreamProxyURL, err)
	}
	preview, err := NewCatalogPreviewConfig("127.0.0.1:8092", "http://127.0.0.1:8092", "http://127.0.0.1:8088", "read-token")
	if err != nil || preview.StreamProxyURL != config.StreamProxyURL {
		t.Fatalf("preview relay = %q, error = %v", preview.StreamProxyURL, err)
	}
}

// This relay terminates SOCKS locally and serves HTTP on the established
// connection. No test contacts the public addresses used as provider fixtures.
func testStreamRelay(t *testing.T, handler http.Handler) string {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var workers sync.WaitGroup
	workers.Add(1)
	go func() {
		defer workers.Done()
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			workers.Add(1)
			go func() {
				defer workers.Done()
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
				var greeting [3]byte
				if _, err := io.ReadFull(conn, greeting[:]); err != nil || greeting != [3]byte{5, 1, 0} {
					t.Errorf("invalid SOCKS greeting: %v", err)
					return
				}
				_, _ = conn.Write([]byte{5, 0})
				var command [4]byte
				if _, err := io.ReadFull(conn, command[:]); err != nil || command[0] != 5 || command[1] != 1 {
					t.Errorf("invalid SOCKS command: %v", err)
					return
				}
				size := 4
				if command[3] == 4 {
					size = 16
				} else if command[3] != 1 {
					t.Error("relay received a hostname instead of a validated IP")
					return
				}
				target := make([]byte, size+2)
				if _, err := io.ReadFull(conn, target); err != nil {
					t.Error(err)
					return
				}
				ip, _ := netip.AddrFromSlice(target[:size])
				if blockedStreamIP(ip, false) || binary.BigEndian.Uint16(target[size:]) != 80 {
					t.Error("relay received an unsafe target or unexpected port")
					return
				}
				_, _ = conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
				request, err := http.ReadRequest(bufio.NewReader(conn))
				if err != nil {
					t.Error(err)
					return
				}
				defer request.Body.Close()
				recorder := httptest.NewRecorder()
				handler.ServeHTTP(recorder, request)
				response := recorder.Result()
				defer response.Body.Close()
				response.Close = true
				_ = response.Write(conn)
			}()
		}
	}()
	t.Cleanup(func() { _ = listener.Close(); workers.Wait() })
	return "socks5://" + listener.Addr().String()
}

func TestStreamRelayCarriesRedirectManifestAndRangedSegment(t *testing.T) {
	relay := testStreamRelay(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/start":
			if r.Header.Get("Authorization") != "Bearer provider-secret" {
				t.Error("initial request lost provider authentication")
			}
			http.Redirect(w, r, "http://203.0.113.11/provider-secret/live.m3u8", http.StatusFound)
		case "/provider-secret/live.m3u8":
			if r.Header.Get("Authorization") != "" {
				t.Error("cross-origin redirect leaked credentials")
			}
			w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
			_, _ = io.WriteString(w, "#EXTM3U\n#EXTINF:6,\nsegment.ts?token=provider-secret\n")
		case "/provider-secret/segment.ts":
			if r.Header.Get("Range") != "bytes=2-5" || r.Header.Get("Authorization") != "" {
				t.Error("segment lost range or gained cross-origin credentials")
			}
			w.Header().Set("Content-Type", "video/mp2t")
			w.Header().Set("Content-Range", "bytes 2-5/10")
			w.WriteHeader(http.StatusPartialContent)
			_, _ = io.WriteString(w, "2345")
		default:
			t.Errorf("unexpected request path: %s", r.URL.Path)
		}
	}))
	now := time.Now()
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy, err := newStreamProxyWithEgress(issuer, false, relay)
	if err != nil {
		t.Fatal(err)
	}
	handle := issueStreamTestTicket(t, issuer, StreamTicket{
		Subject: "viewer", URL: "http://203.0.113.10/start", Headers: map[string]string{"Authorization": "Bearer provider-secret"},
		MediaID: "live-1", ExpiresAt: now.Add(time.Hour),
	})
	manifest := proxyStreamRequest(proxy, http.MethodGet, handle, "viewer", nil)
	if manifest.Code != http.StatusOK || strings.Contains(manifest.Body.String(), "provider-secret") {
		t.Fatalf("manifest = %d %q", manifest.Code, manifest.Body.String())
	}
	lines := strings.Split(strings.TrimSpace(manifest.Body.String()), "\n")
	child := strings.TrimPrefix(lines[len(lines)-1], "/stream/")
	segment := proxyStreamRequest(proxy, http.MethodGet, child, "viewer", http.Header{"Range": {"bytes=2-5"}})
	if segment.Code != http.StatusPartialContent || segment.Body.String() != "2345" {
		t.Fatalf("segment = %d %q", segment.Code, segment.Body.String())
	}
	if response := proxyStreamRequest(proxy, http.MethodGet, child, "another-viewer", nil); response.Code != http.StatusNotFound {
		t.Errorf("relay bypassed ticket binding: %d", response.Code)
	}
}

type streamDialFunc func(context.Context, string, string) (net.Conn, error)

func (f streamDialFunc) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	return f(ctx, network, address)
}

func TestStreamRelayCannotBypassDestinationPolicy(t *testing.T) {
	calls := 0
	dialer := streamDialFunc(func(ctx context.Context, network, address string) (net.Conn, error) {
		calls++
		return nil, errors.New("relay connection unavailable")
	})
	proxy := newStreamProxy(nil, false, dialer, "socks5")
	dial := proxy.client.Transport.(*http.Transport).DialContext
	for _, address := range []string{"127.0.0.1:80", "[::1]:80", "10.0.0.1:80", "100.64.0.1:80", "169.254.169.254:80", "[::ffff:100.64.0.1]:80", "localhost:80"} {
		if conn, err := dial(context.Background(), "tcp", address); err == nil {
			conn.Close()
			t.Errorf("unsafe target accepted: %s", address)
		}
	}
	if calls != 0 {
		t.Fatalf("unsafe target reached relay: %d calls", calls)
	}
	if _, err := dial(context.Background(), "tcp", "203.0.113.10:80"); err == nil || err.Error() != "relay connection unavailable" || calls != 1 {
		t.Fatalf("relay failure did not propagate: error=%v, calls=%d", err, calls)
	}
}

func TestStreamRelayHandshakeHonorsCancellation(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	done := make(chan struct{})
	go func() {
		defer close(done)
		conn, err := listener.Accept()
		if err == nil {
			defer conn.Close()
			_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
			_, _ = io.Copy(io.Discard, conn) // Accept TCP but never finish SOCKS.
		}
	}()
	proxy, err := newStreamProxyWithEgress(nil, false, "socks5://"+listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	_, err = proxy.client.Transport.(*http.Transport).DialContext(ctx, "tcp", "203.0.113.10:80")
	if err == nil {
		t.Fatal("stalled SOCKS handshake succeeded")
	}
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("cancelled handshake kept the connection open")
	}
}

func TestStreamFailureLogsExcludeProviderCredentials(t *testing.T) {
	for _, transportError := range []bool{false, true} {
		t.Run(map[bool]string{false: "HTTP rejection", true: "transport error"}[transportError], func(t *testing.T) {
			now := time.Now()
			issuer := newDeterministicTicketIssuer(t, &now)
			proxy := NewStreamProxy(issuer, false)
			var logs bytes.Buffer
			proxy.logger = slog.New(slog.NewJSONHandler(&logs, nil))
			proxy.client.Transport = streamRoundTripFunc(func(r *http.Request) (*http.Response, error) {
				if transportError {
					return nil, &url.Error{Op: "Get", URL: r.URL.String(), Err: errors.New("provider-secret")}
				}
				return &http.Response{StatusCode: 456, Header: make(http.Header), Body: io.NopCloser(strings.NewReader("provider-secret")), Request: r}, nil
			})
			handle := issueStreamTestTicket(t, issuer, StreamTicket{
				Subject: "private-viewer", URL: "http://provider.example/provider-secret/live.m3u8", MediaID: "live-1", ExpiresAt: now.Add(time.Hour),
			})
			response := proxyStreamRequest(proxy, http.MethodGet, handle, "private-viewer", nil)
			if response.Code != http.StatusBadGateway {
				t.Fatalf("response status = %d", response.Code)
			}
			for _, secret := range []string{"provider.example", "provider-secret", "private-viewer", handle} {
				if strings.Contains(logs.String()+response.Body.String(), secret) {
					t.Errorf("failure leaked %q", secret)
				}
			}
			if !strings.Contains(logs.String(), "stream upstream failure") || (!transportError && !strings.Contains(logs.String(), `"upstream_status":456`)) {
				t.Errorf("missing useful diagnostic: %s", logs.String())
			}
		})
	}
}

type streamRoundTripFunc func(*http.Request) (*http.Response, error)

func (f streamRoundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
