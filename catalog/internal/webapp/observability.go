package webapp

import (
	"context"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type requestMetricKey struct {
	method string
	route  string
	status int
}

type requestMetric struct {
	requests   atomic.Uint64
	durationNS atomic.Uint64
	bytes      atomic.Uint64
}

type upstreamMetric struct {
	requests   atomic.Uint64
	errors     atomic.Uint64
	durationNS atomic.Uint64
}

type metricsRegistry struct {
	inFlight atomic.Int64
	routes   sync.Map // requestMetricKey -> *requestMetric; route patterns are mux-owned and bounded.
	catalog  upstreamMetric
	account  upstreamMetric
	renders  upstreamMetric
}

type timingValue struct {
	count    uint64
	duration time.Duration
}

type requestTimings struct {
	started time.Time
	metrics *metricsRegistry
	mu      sync.Mutex
	values  map[string]timingValue
}

type requestTimingsKey struct{}

func newRequestTimings(metrics *metricsRegistry, started time.Time) *requestTimings {
	return &requestTimings{started: started, metrics: metrics, values: make(map[string]timingValue, 3)}
}

func requestTimingsFrom(ctx context.Context) *requestTimings {
	value, _ := ctx.Value(requestTimingsKey{}).(*requestTimings)
	return value
}

func observeUpstream(ctx context.Context, service string, started time.Time, err error) {
	if service != "catalog" && service != "account" {
		return
	}
	timings := requestTimingsFrom(ctx)
	if timings == nil {
		return
	}
	duration := time.Since(started)
	timings.mu.Lock()
	value := timings.values[service]
	value.count++
	value.duration += duration
	timings.values[service] = value
	timings.mu.Unlock()
	metric := &timings.metrics.catalog
	if service == "account" {
		metric = &timings.metrics.account
	}
	metric.requests.Add(1)
	metric.durationNS.Add(uint64(duration))
	if err != nil {
		metric.errors.Add(1)
	}
}

func observeRender(ctx context.Context, started time.Time, err error) {
	timings := requestTimingsFrom(ctx)
	if timings == nil {
		return
	}
	duration := time.Since(started)
	timings.mu.Lock()
	value := timings.values["render"]
	value.count++
	value.duration += duration
	timings.values["render"] = value
	timings.mu.Unlock()
	timings.metrics.renders.requests.Add(1)
	timings.metrics.renders.durationNS.Add(uint64(duration))
	if err != nil {
		timings.metrics.renders.errors.Add(1)
	}
}

func (t *requestTimings) serverTiming() string {
	t.mu.Lock()
	values := make(map[string]timingValue, len(t.values))
	for name, value := range t.values {
		values[name] = value
	}
	t.mu.Unlock()
	parts := []string{"app;dur=" + milliseconds(time.Since(t.started))}
	for _, name := range []string{"render", "catalog", "account"} {
		if value := values[name]; value.count > 0 {
			parts = append(parts, name+";dur="+milliseconds(value.duration))
		}
	}
	return strings.Join(parts, ", ")
}

func milliseconds(duration time.Duration) string {
	return strconv.FormatFloat(float64(duration)/float64(time.Millisecond), 'f', 2, 64)
}

type observedResponseWriter struct {
	http.ResponseWriter
	timings *requestTimings
	status  int
	bytes   uint64
}

func (w *observedResponseWriter) WriteHeader(status int) {
	if w.status != 0 {
		return
	}
	w.status = status
	if w.timings != nil {
		w.Header().Set("Server-Timing", w.timings.serverTiming())
	}
	w.ResponseWriter.WriteHeader(status)
}

func (w *observedResponseWriter) Write(body []byte) (int, error) {
	if w.status == 0 {
		w.WriteHeader(http.StatusOK)
	}
	written, err := w.ResponseWriter.Write(body)
	w.bytes += uint64(written)
	return written, err
}

// Unwrap lets http.ResponseController retain the underlying writer's optional
// streaming capabilities without buffering response bodies.
func (w *observedResponseWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w *observedResponseWriter) Flush() {
	if w.status == 0 {
		w.WriteHeader(http.StatusOK)
	}
	_ = http.NewResponseController(w.ResponseWriter).Flush()
}

func normalizedMethod(method string) string {
	switch method {
	case http.MethodGet, http.MethodHead, http.MethodPost, http.MethodPut, http.MethodDelete, http.MethodOptions:
		return method
	default:
		return "OTHER"
	}
}

func routePattern(r *http.Request) string {
	pattern := r.Pattern
	if space := strings.IndexByte(pattern, ' '); space >= 0 {
		pattern = pattern[space+1:]
	}
	if pattern == "" {
		return "unmatched"
	}
	return pattern
}

func (m *metricsRegistry) observeRequest(method, route string, status int, bytes uint64, duration time.Duration) {
	key := requestMetricKey{method: normalizedMethod(method), route: route, status: status}
	value, _ := m.routes.LoadOrStore(key, new(requestMetric))
	metric := value.(*requestMetric)
	metric.requests.Add(1)
	metric.durationNS.Add(uint64(duration))
	metric.bytes.Add(bytes)
}

func (s *Server) observe(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		started := time.Now()
		timings := newRequestTimings(s.metrics, started)
		r = r.WithContext(context.WithValue(r.Context(), requestTimingsKey{}, timings))
		writer := &observedResponseWriter{ResponseWriter: w, timings: timings}
		s.metrics.inFlight.Add(1)
		defer func() {
			s.metrics.inFlight.Add(-1)
			if writer.status == 0 {
				writer.status = http.StatusOK
			}
			duration := time.Since(started)
			route := routePattern(r)
			s.metrics.observeRequest(r.Method, route, writer.status, writer.bytes, duration)
			level := slog.LevelDebug
			if writer.status >= 500 {
				level = slog.LevelWarn
			} else if duration >= 750*time.Millisecond && route != "/stream/{ticket}" && route != "/image/{ticket}" {
				level = slog.LevelInfo
			}
			if s.logger.Enabled(r.Context(), level) {
				s.logger.LogAttrs(r.Context(), level, "web request",
					slog.String("method", normalizedMethod(r.Method)),
					slog.String("route", route),
					slog.Int("status", writer.status),
					slog.Uint64("bytes", writer.bytes),
					slog.Float64("duration_ms", float64(duration)/float64(time.Millisecond)),
				)
			}
		}()
		next.ServeHTTP(writer, r)
	})
}

func (s *Server) metricsHandler(w http.ResponseWriter, r *http.Request) {
	if !localMetricsRequest(r) {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = fmt.Fprint(w, s.metrics.prometheus())
}

func localMetricsRequest(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil || net.ParseIP(host) == nil || !net.ParseIP(host).IsLoopback() {
		return false
	}
	host = r.Host
	if parsed, _, splitErr := net.SplitHostPort(host); splitErr == nil {
		host = parsed
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	localHost := strings.EqualFold(host, "localhost") || (ip != nil && ip.IsLoopback())
	return localHost && r.Header.Get("Forwarded") == "" && r.Header.Get("X-Forwarded-For") == ""
}

func (m *metricsRegistry) prometheus() string {
	var rows []struct {
		key    requestMetricKey
		metric *requestMetric
	}
	m.routes.Range(func(key, value any) bool {
		rows = append(rows, struct {
			key    requestMetricKey
			metric *requestMetric
		}{key.(requestMetricKey), value.(*requestMetric)})
		return true
	})
	sort.Slice(rows, func(i, j int) bool {
		left, right := rows[i].key, rows[j].key
		return left.route+left.method+strconv.Itoa(left.status) < right.route+right.method+strconv.Itoa(right.status)
	})
	var out strings.Builder
	out.WriteString("# TYPE openiptv_web_http_requests_in_flight gauge\n")
	fmt.Fprintf(&out, "openiptv_web_http_requests_in_flight %d\n", m.inFlight.Load())
	out.WriteString("# TYPE openiptv_web_http_requests_total counter\n")
	for _, row := range rows {
		labels := fmt.Sprintf("method=%q,route=%q,status=%q", row.key.method, row.key.route, strconv.Itoa(row.key.status))
		fmt.Fprintf(&out, "openiptv_web_http_requests_total{%s} %d\n", labels, row.metric.requests.Load())
		fmt.Fprintf(&out, "openiptv_web_http_request_duration_seconds_sum{%s} %.6f\n", labels, float64(row.metric.durationNS.Load())/float64(time.Second))
		fmt.Fprintf(&out, "openiptv_web_http_response_bytes_total{%s} %d\n", labels, row.metric.bytes.Load())
	}
	for _, service := range []struct {
		name   string
		metric *upstreamMetric
	}{{"catalog", &m.catalog}, {"account", &m.account}} {
		fmt.Fprintf(&out, "openiptv_web_upstream_requests_total{service=%q} %d\n", service.name, service.metric.requests.Load())
		fmt.Fprintf(&out, "openiptv_web_upstream_errors_total{service=%q} %d\n", service.name, service.metric.errors.Load())
		fmt.Fprintf(&out, "openiptv_web_upstream_duration_seconds_sum{service=%q} %.6f\n", service.name, float64(service.metric.durationNS.Load())/float64(time.Second))
	}
	fmt.Fprintf(&out, "openiptv_web_render_total %d\n", m.renders.requests.Load())
	fmt.Fprintf(&out, "openiptv_web_render_errors_total %d\n", m.renders.errors.Load())
	fmt.Fprintf(&out, "openiptv_web_render_duration_seconds_sum %.6f\n", float64(m.renders.durationNS.Load())/float64(time.Second))
	return out.String()
}
