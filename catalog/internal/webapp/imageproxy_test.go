package webapp

import (
	"bytes"
	"context"
	"encoding/binary"
	"hash/crc32"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func imageProxyRequest(proxy *ImageProxy, method, handle, subject, width string, headers http.Header) *httptest.ResponseRecorder {
	target := "http://web.test/image/" + handle
	if width != "" {
		target += "?w=" + width
	}
	request := httptest.NewRequest(method, target, nil)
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

func imageProxyForTest(t *testing.T, issuer *TicketIssuer, now *time.Time) *ImageProxy {
	t.Helper()
	streams := NewStreamProxy(issuer, true)
	allowLoopbackUpstreamForTest(streams)
	proxy := NewImageProxy(issuer, streams.client)
	proxy.now = func() time.Time { return *now }
	return proxy
}

func testJPEG(t testing.TB, width, height int) []byte {
	t.Helper()
	picture := image.NewRGBA(image.Rect(0, 0, width, height))
	for y := 0; y < height; y++ {
		for x := 0; x < width; x++ {
			picture.SetRGBA(x, y, color.RGBA{R: uint8(x), G: uint8(y), B: uint8(x + y), A: 255})
		}
	}
	var encoded bytes.Buffer
	if err := jpeg.Encode(&encoded, picture, &jpeg.Options{Quality: 90}); err != nil {
		t.Fatalf("encode JPEG: %v", err)
	}
	return encoded.Bytes()
}

func testPNG(t testing.TB, width, height int) []byte {
	t.Helper()
	picture := image.NewNRGBA(image.Rect(0, 0, width, height))
	for y := 0; y < height; y++ {
		for x := 0; x < width; x++ {
			picture.SetNRGBA(x, y, color.NRGBA{R: uint8(x), G: 180, B: uint8(y), A: uint8(128 + (x+y)%128)})
		}
	}
	var encoded bytes.Buffer
	if err := png.Encode(&encoded, picture); err != nil {
		t.Fatalf("encode PNG: %v", err)
	}
	return encoded.Bytes()
}

func testPNG16(t testing.TB, width, height int) []byte {
	t.Helper()
	picture := image.NewNRGBA64(image.Rect(0, 0, width, height))
	for y := 0; y < height; y++ {
		for x := 0; x < width; x++ {
			picture.SetNRGBA64(x, y, color.NRGBA64{
				R: uint16(x * 257), G: uint16(y * 257), B: uint16((x + y) * 127), A: 0xffff,
			})
		}
	}
	var encoded bytes.Buffer
	if err := png.Encode(&encoded, picture); err != nil {
		t.Fatalf("encode 16-bit PNG: %v", err)
	}
	return encoded.Bytes()
}

func issueImageTicket(t *testing.T, issuer *TicketIssuer, subject, destination string, headers map[string]string, expiresAt time.Time) string {
	t.Helper()
	return issueStreamTestTicket(t, issuer, StreamTicket{
		Subject: subject, URL: destination, Headers: headers, MediaID: "image:movie-1", ExpiresAt: expiresAt,
	})
}

func TestImageProxyCreatesBoundedPrivateRenditionsAndCachesThem(t *testing.T) {
	source := testJPEG(t, 1280, 720)
	var upstreamRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstreamRequests.Add(1)
		if got := r.Header.Get("Authorization"); got != "Bearer provider-secret" {
			t.Errorf("Authorization = %q", got)
		}
		w.Header().Set("Content-Type", "image/jpeg")
		w.Header().Set("Content-Length", strconv.Itoa(len(source)))
		_, _ = w.Write(source)
	}))
	t.Cleanup(upstream.Close)

	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := imageProxyForTest(t, issuer, &now)
	handle := issueImageTicket(t, issuer, "viewer-a", upstream.URL+"/poster.jpg", map[string]string{
		"Authorization": "Bearer provider-secret",
	}, now.Add(90*time.Minute))

	first := imageProxyRequest(proxy, http.MethodGet, handle, "viewer-a", "320", nil)
	if first.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", first.Code, first.Body.String())
	}
	if got := first.Header().Get("Content-Type"); got != "image/jpeg" {
		t.Errorf("Content-Type = %q", got)
	}
	if got := first.Header().Get("Cache-Control"); got != "private, max-age=3600" {
		t.Errorf("Cache-Control = %q", got)
	}
	if got := first.Header().Get("Cross-Origin-Resource-Policy"); got != "same-origin" {
		t.Errorf("Cross-Origin-Resource-Policy = %q", got)
	}
	if first.Body.Len() >= len(source) {
		t.Errorf("rendition is %d bytes, source is %d", first.Body.Len(), len(source))
	}
	configuration, format, err := image.DecodeConfig(bytes.NewReader(first.Body.Bytes()))
	if err != nil {
		t.Fatalf("decode rendition: %v", err)
	}
	if format != "jpeg" || configuration.Width != 320 || configuration.Height != 180 {
		t.Fatalf("rendition = %s %dx%d", format, configuration.Width, configuration.Height)
	}
	etag := first.Header().Get("ETag")
	if etag == "" {
		t.Fatal("ETag is empty")
	}

	notModified := imageProxyRequest(proxy, http.MethodGet, handle, "viewer-a", "320", http.Header{"If-None-Match": {etag}})
	if notModified.Code != http.StatusNotModified || notModified.Body.Len() != 0 {
		t.Fatalf("conditional response = %d with %d bytes", notModified.Code, notModified.Body.Len())
	}
	if got := upstreamRequests.Load(); got != 1 {
		t.Fatalf("upstream requests after cache hit = %d, want 1", got)
	}
	defaultWidth := imageProxyRequest(proxy, http.MethodGet, handle, "viewer-a", "", nil)
	if defaultWidth.Code != http.StatusOK || !bytes.Equal(defaultWidth.Body.Bytes(), first.Body.Bytes()) {
		t.Fatal("omitted width did not use the cached 320px default")
	}
	if got := upstreamRequests.Load(); got != 1 {
		t.Fatalf("default width missed the 320px cache; requests=%d", got)
	}

	wrongSubject := imageProxyRequest(proxy, http.MethodGet, handle, "viewer-b", "320", nil)
	if wrongSubject.Code != http.StatusNotFound {
		t.Fatalf("cross-subject cached request status = %d, want 404", wrongSubject.Code)
	}
	if got := upstreamRequests.Load(); got != 1 {
		t.Fatalf("unauthorized cache request reached upstream; requests=%d", got)
	}

	secondWidth := imageProxyRequest(proxy, http.MethodGet, handle, "viewer-a", "160", nil)
	if secondWidth.Code != http.StatusOK {
		t.Fatalf("160px status = %d", secondWidth.Code)
	}
	configuration, _, err = image.DecodeConfig(bytes.NewReader(secondWidth.Body.Bytes()))
	if err != nil || configuration.Width != 160 || configuration.Height != 90 {
		t.Fatalf("160px rendition = %dx%d, err=%v", configuration.Width, configuration.Height, err)
	}
	if got := upstreamRequests.Load(); got != 2 {
		t.Fatalf("distinct width upstream requests = %d, want 2", got)
	}

	head := imageProxyRequest(proxy, http.MethodHead, handle, "viewer-a", "160", nil)
	if head.Code != http.StatusOK || head.Body.Len() != 0 || head.Header().Get("Content-Length") == "" {
		t.Fatalf("HEAD response = %d, bytes=%d, length=%q", head.Code, head.Body.Len(), head.Header().Get("Content-Length"))
	}
	if got := upstreamRequests.Load(); got != 2 {
		t.Fatalf("cached HEAD reached upstream; requests=%d", got)
	}
}

func TestImageProxyDoesNotEnlargeSmallProviderArtwork(t *testing.T) {
	source := testPNG(t, 96, 96)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(source)
	}))
	t.Cleanup(upstream.Close)
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := imageProxyForTest(t, issuer, &now)
	handle := issueImageTicket(t, issuer, "viewer", upstream.URL+"/logo.png", nil, now.Add(time.Hour))

	response := imageProxyRequest(proxy, http.MethodGet, handle, "viewer", "320", nil)
	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	if response.Header().Get("Content-Type") != "image/png" || !bytes.Equal(response.Body.Bytes(), source) {
		t.Fatal("small provider artwork was needlessly transcoded")
	}
}

func TestImageProxyTransforms16BitPNGWithinConservativeMemoryWeight(t *testing.T) {
	source := testPNG16(t, 800, 450)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(source)
	}))
	t.Cleanup(upstream.Close)
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := imageProxyForTest(t, issuer, &now)
	handle := issueImageTicket(t, issuer, "viewer", upstream.URL+"/artwork.png", nil, now.Add(time.Hour))

	response := imageProxyRequest(proxy, http.MethodGet, handle, "viewer", "320", nil)
	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	configuration, format, err := image.DecodeConfig(bytes.NewReader(response.Body.Bytes()))
	if err != nil || format != "jpeg" || configuration.Width != 320 || configuration.Height != 180 {
		t.Fatalf("rendition = %s %dx%d, err=%v", format, configuration.Width, configuration.Height, err)
	}
}

func TestArtworkTransformWeightAccountsForWorstCaseDecodedPixels(t *testing.T) {
	if artworkDecodedBytesPerPixel < 24 {
		t.Fatalf("decoded-pixel reservation = %d B, want at least 24 B for progressive JPEG and interlaced PNG", artworkDecodedBytesPerPixel)
	}
	outputPixels := int64(640 * 360)
	weight := artworkTransformWeight(maximumArtworkPixels, outputPixels, maximumArtworkSourceBytes)
	want := int64(maximumArtworkPixels)*artworkDecodedBytesPerPixel +
		outputPixels*artworkDestinationBytesPerPixel + maximumArtworkSourceBytes + artworkTransformOverhead
	if weight != want {
		t.Fatalf("weight = %d, want %d", weight, want)
	}
	if weight > artworkMemoryBudget {
		t.Fatalf("maximum valid transform weight %d exceeds budget %d", weight, artworkMemoryBudget)
	}
	if weight <= artworkMemoryBudget/2 {
		t.Fatalf("maximum 16-bit transforms could run concurrently: weight=%d budget=%d", weight, artworkMemoryBudget)
	}
}

func TestImageProxyRejectsUnboundedOrMislabeledInputs(t *testing.T) {
	tests := []struct {
		name        string
		body        []byte
		contentType string
	}{
		{name: "pixel bomb", body: pngWithDimensions(9_000, 9_000), contentType: "image/png"},
		{name: "mislabeled HTML", body: []byte("<!doctype html><script>alert(1)</script>"), contentType: "image/jpeg"},
		{name: "encoded body over limit", body: bytes.Repeat([]byte("x"), maximumArtworkSourceBytes+1), contentType: "image/jpeg"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				w.Header().Set("Content-Type", test.contentType)
				_, _ = w.Write(test.body)
			}))
			t.Cleanup(upstream.Close)
			now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
			issuer := newDeterministicTicketIssuer(t, &now)
			proxy := imageProxyForTest(t, issuer, &now)
			handle := issueImageTicket(t, issuer, "viewer", upstream.URL+"/hostile", nil, now.Add(time.Hour))

			response := imageProxyRequest(proxy, http.MethodGet, handle, "viewer", "320", nil)
			if response.Code != http.StatusBadGateway {
				t.Fatalf("status = %d, want 502", response.Code)
			}
			if got := response.Header().Get("Cache-Control"); got != "private, no-store" {
				t.Fatalf("Cache-Control = %q", got)
			}
		})
	}
}

func TestImageProxyWidthAllowlistRejectsBeforeUpstream(t *testing.T) {
	var upstreamRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		upstreamRequests.Add(1)
		_, _ = io.WriteString(w, "unexpected")
	}))
	t.Cleanup(upstream.Close)
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := imageProxyForTest(t, issuer, &now)
	handle := issueImageTicket(t, issuer, "viewer", upstream.URL+"/image", nil, now.Add(time.Hour))

	for _, width := range []string{"1", "319", "641", "invalid"} {
		response := imageProxyRequest(proxy, http.MethodGet, handle, "viewer", width, nil)
		if response.Code != http.StatusBadRequest {
			t.Errorf("width %q status = %d", width, response.Code)
		}
	}
	if got := upstreamRequests.Load(); got != 0 {
		t.Fatalf("invalid widths reached upstream %d times", got)
	}
}

func TestImageProxySingleflightCollapsesConcurrentMisses(t *testing.T) {
	source := testJPEG(t, 640, 360)
	var upstreamRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		upstreamRequests.Add(1)
		time.Sleep(20 * time.Millisecond)
		w.Header().Set("Content-Type", "image/jpeg")
		_, _ = w.Write(source)
	}))
	t.Cleanup(upstream.Close)
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := imageProxyForTest(t, issuer, &now)
	handle := issueImageTicket(t, issuer, "viewer", upstream.URL+"/backdrop.jpg", nil, now.Add(time.Hour))

	const requests = 16
	statuses := make(chan int, requests)
	var wait sync.WaitGroup
	for range requests {
		wait.Add(1)
		go func() {
			defer wait.Done()
			statuses <- imageProxyRequest(proxy, http.MethodGet, handle, "viewer", "320", nil).Code
		}()
	}
	wait.Wait()
	close(statuses)
	for status := range statuses {
		if status != http.StatusOK {
			t.Errorf("concurrent status = %d", status)
		}
	}
	if got := upstreamRequests.Load(); got != 1 {
		t.Fatalf("concurrent misses made %d upstream requests, want 1", got)
	}
}

func TestImageProxyStripsCredentialsOnCrossOriginRedirect(t *testing.T) {
	source := testJPEG(t, 640, 360)
	targetHeaders := make(chan http.Header, 1)
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		targetHeaders <- r.Header.Clone()
		w.Header().Set("Content-Type", "image/jpeg")
		_, _ = w.Write(source)
	}))
	t.Cleanup(target.Close)
	redirectHeaders := make(chan http.Header, 1)
	redirector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		redirectHeaders <- r.Header.Clone()
		http.Redirect(w, r, target.URL+"/art.jpg", http.StatusTemporaryRedirect)
	}))
	t.Cleanup(redirector.Close)

	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	proxy := imageProxyForTest(t, issuer, &now)
	handle := issueImageTicket(t, issuer, "viewer", redirector.URL+"/start", map[string]string{
		"Authorization": "Bearer image-secret", "Cookie": "provider=image-cookie", "X-Provider": "image-custom",
	}, now.Add(time.Hour))

	response := imageProxyRequest(proxy, http.MethodGet, handle, "viewer", "320", nil)
	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	initial, redirected := <-redirectHeaders, <-targetHeaders
	for name := range map[string]string{"Authorization": "", "Cookie": "", "X-Provider": ""} {
		if initial.Get(name) == "" {
			t.Errorf("initial request omitted %s", name)
		}
		if got := redirected.Get(name); got != "" {
			t.Errorf("redirect leaked %s=%q", name, got)
		}
	}
}

func TestArtworkCacheEnforcesByteEntryAndExpiryBounds(t *testing.T) {
	cache := newArtworkCache(5, 2)
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	keyOne, keyTwo, keyThree := shaKey(1), shaKey(2), shaKey(3)
	cache.Put(keyOne, artworkResult{body: []byte("123"), expiresAt: now.Add(time.Hour)})
	cache.Put(keyTwo, artworkResult{body: []byte("45"), expiresAt: now.Add(time.Hour)})
	if _, ok := cache.Get(keyOne, now); !ok {
		t.Fatal("recent cache entry missing")
	}
	cache.Put(keyThree, artworkResult{body: []byte("abc"), expiresAt: now.Add(time.Hour)})
	if _, ok := cache.Get(keyTwo, now); ok {
		t.Fatal("least-recently-used entry was not evicted")
	}
	if cache.bytes > 5 || cache.recent.Len() > 2 {
		t.Fatalf("cache bounds exceeded: bytes=%d entries=%d", cache.bytes, cache.recent.Len())
	}
	if _, ok := cache.Get(keyOne, now.Add(2*time.Hour)); ok {
		t.Fatal("expired entry was served")
	}
}

func BenchmarkImageProxyCached320(b *testing.B) {
	source := testJPEG(b, 1280, 720)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "image/jpeg")
		_, _ = w.Write(source)
	}))
	b.Cleanup(upstream.Close)
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer, _ := newTicketIssuer(bytes.Repeat([]byte{0x44}, 32), func() time.Time { return now }, 0)
	b.Cleanup(issuer.Close)
	proxy := imageProxyForBenchmark(issuer, &now)
	handle, _ := issuer.Issue(StreamTicket{Subject: "viewer", URL: upstream.URL, MediaID: "image:bench", ExpiresAt: now.Add(time.Hour)})
	if response := imageProxyRequest(proxy, http.MethodGet, handle, "viewer", "320", nil); response.Code != http.StatusOK {
		b.Fatalf("warm request status = %d", response.Code)
	}
	b.ReportAllocs()
	b.ResetTimer()
	for range b.N {
		response := imageProxyRequest(proxy, http.MethodGet, handle, "viewer", "320", nil)
		if response.Code != http.StatusOK {
			b.Fatalf("status = %d", response.Code)
		}
	}
}

func BenchmarkImageProxyColdTransform320(b *testing.B) {
	source := testJPEG(b, 1280, 720)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "image/jpeg")
		_, _ = w.Write(source)
	}))
	b.Cleanup(upstream.Close)
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer, _ := newTicketIssuer(bytes.Repeat([]byte{0x44}, 32), func() time.Time { return now }, 0)
	b.Cleanup(issuer.Close)
	proxy := imageProxyForBenchmark(issuer, &now)
	ticket := StreamTicket{Subject: "viewer", URL: upstream.URL, MediaID: "image:bench", ExpiresAt: now.Add(time.Hour)}
	b.ReportAllocs()
	b.ReportMetric(float64(artworkTransformWeight(1280*720, 320*180, len(source))), "memory-weight-B/op")
	b.ResetTimer()
	for range b.N {
		if _, err := proxy.load(context.Background(), ticket, 320); err != nil {
			b.Fatalf("load: %v", err)
		}
	}
}

func imageProxyForBenchmark(issuer *TicketIssuer, now *time.Time) *ImageProxy {
	streams := NewStreamProxy(issuer, true)
	allowLoopbackUpstreamForTest(streams)
	proxy := NewImageProxy(issuer, streams.client)
	proxy.now = func() time.Time { return *now }
	return proxy
}

func pngWithDimensions(width, height uint32) []byte {
	var output bytes.Buffer
	_, _ = output.Write([]byte("\x89PNG\r\n\x1a\n"))
	writePNGChunk(&output, "IHDR", func() []byte {
		data := make([]byte, 13)
		binary.BigEndian.PutUint32(data[0:4], width)
		binary.BigEndian.PutUint32(data[4:8], height)
		data[8], data[9], data[10], data[11], data[12] = 8, 6, 0, 0, 0
		return data
	}())
	writePNGChunk(&output, "IEND", nil)
	return output.Bytes()
}

func writePNGChunk(output *bytes.Buffer, kind string, data []byte) {
	_ = binary.Write(output, binary.BigEndian, uint32(len(data)))
	_, _ = output.WriteString(kind)
	_, _ = output.Write(data)
	checksum := crc32.NewIEEE()
	_, _ = checksum.Write([]byte(kind))
	_, _ = checksum.Write(data)
	_ = binary.Write(output, binary.BigEndian, checksum.Sum32())
}

func shaKey(value byte) [32]byte {
	var key [32]byte
	key[0] = value
	return key
}
