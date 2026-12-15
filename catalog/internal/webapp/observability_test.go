package webapp

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestObservePreservesFlushAndSanitizesLogsAndMetrics(t *testing.T) {
	var logs bytes.Buffer
	server := &Server{
		metrics: new(metricsRegistry),
		logger:  slog.New(slog.NewJSONHandler(&logs, &slog.HandlerOptions{Level: slog.LevelDebug})),
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /stream/{ticket}", func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("first"))
		w.(http.Flusher).Flush()
		_, _ = w.Write([]byte("second"))
	})
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodGet, "/stream/provider-user-password?access_token=auth-secret", nil)
	request.Header.Set("Authorization", "Bearer private-token")
	server.observe(mux).ServeHTTP(recorder, request)

	if !recorder.Flushed {
		t.Fatal("wrapped response did not preserve Flush")
	}
	if got := recorder.Body.String(); got != "firstsecond" {
		t.Fatalf("body = %q", got)
	}
	if got := recorder.Header().Get("Server-Timing"); !strings.Contains(got, "app;dur=") {
		t.Fatalf("Server-Timing = %q", got)
	}
	combined := logs.String() + server.metrics.prometheus()
	for _, secret := range []string{"provider-user-password", "auth-secret", "private-token"} {
		if strings.Contains(combined, secret) {
			t.Fatalf("observability output leaked %q: %s", secret, combined)
		}
	}
	if !strings.Contains(combined, "/stream/{ticket}") {
		t.Fatalf("observability output lacks route pattern: %s", combined)
	}
}

func TestServerTimingSeparatesRenderAndUpstreams(t *testing.T) {
	server := &Server{metrics: new(metricsRegistry), logger: slog.New(slog.NewTextHandler(&bytes.Buffer{}, nil))}
	handler := server.observe(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		observeUpstream(r.Context(), "catalog", time.Now().Add(-2*time.Millisecond), nil)
		observeUpstream(r.Context(), "account", time.Now().Add(-time.Millisecond), errors.New("unavailable"))
		observeRender(r.Context(), time.Now().Add(-time.Millisecond), nil)
		w.WriteHeader(http.StatusBadGateway)
	}))
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, httptest.NewRequest(http.MethodGet, "/", nil))

	value := recorder.Header().Get("Server-Timing")
	for _, name := range []string{"app;dur=", "render;dur=", "catalog;dur=", "account;dur="} {
		if !strings.Contains(value, name) {
			t.Fatalf("Server-Timing %q lacks %q", value, name)
		}
	}
	metrics := server.metrics.prometheus()
	if !strings.Contains(metrics, `openiptv_web_upstream_errors_total{service="account"} 1`) {
		t.Fatalf("metrics did not count account error:\n%s", metrics)
	}
}

func TestMetricsEndpointIsDirectLoopbackOnly(t *testing.T) {
	server := &Server{metrics: new(metricsRegistry)}
	tests := []struct {
		name       string
		remoteAddr string
		host       string
		forwarded  string
		want       int
	}{
		{"local", "127.0.0.1:32100", "localhost:8091", "", http.StatusOK},
		{"proxied", "127.0.0.1:32100", "localhost:8091", "203.0.113.4", http.StatusNotFound},
		{"remote", "192.0.2.8:32100", "localhost:8091", "", http.StatusNotFound},
		{"public host", "127.0.0.1:32100", "iptv.example", "", http.StatusNotFound},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			request := httptest.NewRequest(http.MethodGet, "http://"+test.host+"/metrics", nil)
			request.RemoteAddr = test.remoteAddr
			request.Header.Set("X-Forwarded-For", test.forwarded)
			recorder := httptest.NewRecorder()
			server.metricsHandler(recorder, request)
			if recorder.Code != test.want {
				t.Fatalf("status = %d, want %d", recorder.Code, test.want)
			}
		})
	}
}

func TestFriendlyUpstreamStatusIsRendered(t *testing.T) {
	renderer, err := NewRenderer()
	if err != nil {
		t.Fatal(err)
	}
	server := &Server{metrics: new(metricsRegistry), logger: slog.Default(), renderer: renderer}
	handler := server.observe(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data := PageData{Title: "Live", Error: "The catalog could not be loaded."}
		markUpstreamFailure(&data, &APIError{Status: http.StatusServiceUnavailable}, data.Error)
		if err := renderer.Render(w, r, "browse", data); err != nil {
			t.Error(err)
		}
	}))
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, httptest.NewRequest(http.MethodGet, "/live", nil))
	if recorder.Code != http.StatusServiceUnavailable {
		t.Fatalf("status = %d, want 503", recorder.Code)
	}
	if !strings.Contains(recorder.Body.String(), "The catalog could not be loaded.") {
		t.Fatal("friendly error message missing")
	}
	if !strings.Contains(recorder.Header().Get("Server-Timing"), "render;dur=") {
		t.Fatalf("Server-Timing = %q", recorder.Header().Get("Server-Timing"))
	}
}

func TestUpstreamResponseStatus(t *testing.T) {
	tests := []struct {
		err  error
		want int
	}{
		{&APIError{Status: http.StatusBadGateway}, http.StatusBadGateway},
		{&APIError{Status: http.StatusServiceUnavailable}, http.StatusServiceUnavailable},
		{&APIError{Status: http.StatusTooManyRequests}, http.StatusServiceUnavailable},
		{&APIError{Status: http.StatusNotFound}, http.StatusNotFound},
		{context.DeadlineExceeded, http.StatusServiceUnavailable},
		{errors.New("connection refused"), http.StatusBadGateway},
	}
	for _, test := range tests {
		if got := upstreamResponseStatus(test.err); got != test.want {
			t.Errorf("upstreamResponseStatus(%v) = %d, want %d", test.err, got, test.want)
		}
	}
}
