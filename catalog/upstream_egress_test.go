package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestUpstreamProxyConfiguration(t *testing.T) {
	for _, raw := range []string{"", "socks5://127.0.0.1:1080", "socks5://[::1]:1080"} {
		if _, err := upstreamProxyAddress(raw); err != nil {
			t.Fatalf("valid relay rejected: %v", err)
		}
	}
	for _, raw := range []string{
		"http://127.0.0.1:1080", "socks5h://127.0.0.1:1080", "socks5://localhost:1080",
		"socks5://192.168.1.1:1080", "socks5://0.0.0.0:1080", "socks5://127.0.0.1",
		"socks5://127.0.0.1:0", "socks5://127.0.0.1:65536", "socks5://127.0.0.1:1080/",
		"socks5://user:private-marker@127.0.0.1:1080", "socks5://127.0.0.1:1080?private-marker",
		"socks5://127.0.0.1:1080?", "socks5://127.0.0.1:1080#private-marker",
	} {
		cfg := Config{ListenAddr: ":8088", DatabaseURL: "postgres:///catalog", ArchiveDatabaseURL: "postgres:///archive", UpstreamProxyURL: raw}
		if err := cfg.Validate(); err == nil || strings.Contains(err.Error(), "private-marker") {
			t.Fatalf("invalid relay accepted or validation exposed its input: %v", err)
		}
	}
}

// Complete SOCKS negotiation and answer HTTP on that socket. Public fixture
// addresses never leave the test process; the test inspects the pinned target.
func testProviderRelay(t *testing.T, handler http.Handler) (string, *atomic.Int32) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var connections atomic.Int32
	var workers sync.WaitGroup
	workers.Add(1)
	go func() {
		defer workers.Done()
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			connections.Add(1)
			workers.Add(1)
			go func() {
				defer workers.Done()
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
				var greeting [3]byte
				if _, err := io.ReadFull(conn, greeting[:]); err != nil || greeting != [3]byte{5, 1, 0} {
					t.Error("invalid SOCKS greeting")
					return
				}
				_, _ = conn.Write([]byte{5, 0})
				var command [4]byte
				if _, err := io.ReadFull(conn, command[:]); err != nil || command != [4]byte{5, 1, 0, 1} {
					t.Error("relay did not receive a pinned IPv4 CONNECT")
					return
				}
				var target [6]byte
				if _, err := io.ReadFull(conn, target[:]); err != nil {
					t.Error(err)
					return
				}
				ip, _ := netip.AddrFromSlice(target[:4])
				if ip.String() != "8.8.8.8" || binary.BigEndian.Uint16(target[4:]) != 80 {
					t.Error("relay received an unexpected destination")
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
	return "socks5://" + listener.Addr().String(), &connections
}

func TestProviderRelayCarriesEpisodeRequestsForOperatorAndManagedClients(t *testing.T) {
	for _, managed := range []bool{false, true} {
		t.Run(map[bool]string{false: "operator", true: "managed"}[managed], func(t *testing.T) {
			relay, connections := testProviderRelay(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Query().Get("action") != "get_series_info" || r.URL.Query().Get("series_id") != "42" ||
					r.URL.Query().Get("username") != "viewer" || r.URL.Query().Get("password") != "provider-secret" ||
					r.Header.Get("X-Provider") != "owned-header" || r.Host != "8.8.8.8" {
					t.Error("provider request lost its identity, credentials or headers")
				}
				_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"123","title":"Episode 1","season":1,"episode_num":1,"container_extension":"mp4"}]}}`)
			}))
			x := NewXtreamClient(Config{UpstreamBaseURL: "http://8.8.8.8", UpstreamUsername: "viewer", UpstreamPassword: "provider-secret",
				UpstreamProxyURL: relay, managedSourceHeaders: map[string]string{"X-Provider": "owned-header"}})
			if managed {
				x.client = managedXtreamHTTPClient(relay)
			}
			defer x.client.CloseIdleConnections()
			episodes, err := x.SeriesEpisodes(t.Context(), "42")
			if err != nil || len(episodes) != 1 || episodes[0].EpisodeNumber != 1 || connections.Load() != 1 {
				t.Fatalf("episode fetch through relay failed: count=%d err=%v connections=%d", len(episodes), err, connections.Load())
			}
			if !strings.HasPrefix(episodes[0].StreamURL, "http://8.8.8.8/series/") {
				t.Fatal("relay address replaced the original playback URL")
			}
		})
	}
}

func TestProviderRelayRejectsPrivateDestinationsAndManagedCrossOriginRedirects(t *testing.T) {
	relay, connections := testProviderRelay(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://1.1.1.1/player_api.php?password=provider-secret", http.StatusFound)
	}))
	for _, client := range []*http.Client{NewXtreamClient(Config{UpstreamProxyURL: relay}).client, managedXtreamHTTPClient(relay)} {
		defer client.CloseIdleConnections()
		for _, target := range []string{"http://127.0.0.1:8088", "http://100.64.0.12", "http://169.254.169.254", "http://[::1]"} {
			if response, err := client.Get(target); err == nil {
				response.Body.Close()
				t.Fatal("private destination reached the relay")
			}
		}
	}
	if connections.Load() != 0 {
		t.Fatal("private destination opened a relay connection")
	}
	client := managedXtreamHTTPClient(relay)
	defer client.CloseIdleConnections()
	if response, err := client.Get("http://8.8.8.8/player_api.php?password=provider-secret"); err == nil {
		response.Body.Close()
		t.Fatal("cross-origin redirect was followed")
	}
	if connections.Load() != 1 {
		t.Fatal("cross-origin redirect opened another relay connection")
	}
}

func TestProviderRelayFailureNeverFallsBackToDirect(t *testing.T) {
	for _, relay := range []string{"http://invalid", "socks5://127.0.0.1:1"} {
		var directCalls int
		dial := upstreamEgressDialContext(relay, func(context.Context, string, string) (net.Conn, error) {
			directCalls++
			return nil, nil
		})
		if _, err := dial(t.Context(), "tcp", "8.8.8.8:80"); err == nil || directCalls != 0 {
			t.Fatalf("failed relay attempted direct egress: calls=%d err=%v", directCalls, err)
		}
	}
}

func TestProviderRelayCancellationClosesStalledHandshake(t *testing.T) {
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
			_, _ = io.Copy(io.Discard, conn)
		}
	}()
	dial := upstreamEgressDialContext("socks5://"+listener.Addr().String(), nil)
	ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	if _, err := dial(ctx, "tcp", "8.8.8.8:80"); err == nil {
		t.Fatal("stalled handshake succeeded")
	}
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("cancelled handshake left its socket open")
	}
}
