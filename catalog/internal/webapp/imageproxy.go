package webapp

import (
	"bytes"
	"container/list"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"image"
	"image/color"
	"image/draw"
	_ "image/gif"
	"image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	xdraw "golang.org/x/image/draw"
	"golang.org/x/sync/semaphore"
	"golang.org/x/sync/singleflight"
)

const (
	maximumArtworkSourceBytes       = 4 << 20
	maximumArtworkPixels            = 6_000_000
	maximumArtworkDimension         = 8_192
	maximumArtworkCacheBytes        = 32 << 20
	maximumArtworkCacheItems        = 4_096
	artworkMemoryBudget             = 160 << 20
	artworkDecodedBytesPerPixel     = 24
	artworkDestinationBytesPerPixel = 4
	artworkTransformOverhead        = 8 << 20
	artworkCacheTTL                 = 6 * time.Hour
	artworkRequestTimeout           = 15 * time.Second
)

var artworkWidths = map[int]struct{}{160: {}, 320: {}, 640: {}}

// ImageProxy turns provider artwork into bounded, cacheable 16:9 renditions.
// Every request is authorized with its session-bound ticket before consulting
// the cache; provider destinations and credentials never become cache keys or
// validators visible to the browser.
type ImageProxy struct {
	tickets      *TicketIssuer
	client       *http.Client
	fetches      chan struct{}
	transforms   chan struct{}
	memory       *semaphore.Weighted
	loads        singleflight.Group
	cache        *artworkCache
	now          func() time.Time
	cacheTTL     time.Duration
	requestLimit time.Duration
}

func NewImageProxy(tickets *TicketIssuer, client *http.Client) *ImageProxy {
	return &ImageProxy{
		tickets: tickets, client: client,
		fetches: make(chan struct{}, 8), transforms: make(chan struct{}, 2),
		memory: semaphore.NewWeighted(artworkMemoryBudget),
		cache:  newArtworkCache(maximumArtworkCacheBytes, maximumArtworkCacheItems),
		now:    time.Now, cacheTTL: artworkCacheTTL, requestLimit: artworkRequestTimeout,
	}
}

func (p *ImageProxy) ServeHTTP(w http.ResponseWriter, r *http.Request, subject string) {
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("Cross-Origin-Resource-Policy", "same-origin")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	ticket, err := p.tickets.Open(r.PathValue("ticket"), subject)
	if err != nil || !strings.HasPrefix(ticket.MediaID, "image:") {
		http.NotFound(w, r)
		return
	}
	width, err := artworkWidth(r)
	if err != nil {
		http.Error(w, "invalid image width", http.StatusBadRequest)
		return
	}
	key := artworkKey(ticket, width)
	result, ok := p.cache.Get(key, p.now())
	if !ok {
		loaded, loadErr, _ := p.loads.Do(string(key[:]), func() (any, error) {
			if cached, hit := p.cache.Get(key, p.now()); hit {
				return cached, nil
			}
			ctx, cancel := context.WithTimeout(r.Context(), p.requestLimit)
			defer cancel()
			generated, generateErr := p.load(ctx, ticket, width)
			if generateErr != nil {
				return artworkResult{}, generateErr
			}
			generated.expiresAt = p.now().Add(p.cacheTTL)
			p.cache.Put(key, generated)
			return generated, nil
		})
		if loadErr != nil {
			http.Error(w, "image unavailable", http.StatusBadGateway)
			return
		}
		result = loaded.(artworkResult)
	}
	p.writeResult(w, r, ticket, result)
}

func (p *ImageProxy) load(ctx context.Context, ticket StreamTicket, width int) (artworkResult, error) {
	select {
	case p.fetches <- struct{}{}:
		defer func() { <-p.fetches }()
	case <-ctx.Done():
		return artworkResult{}, ctx.Err()
	}

	request, err := http.NewRequestWithContext(ctx, http.MethodGet, ticket.URL, nil)
	if err != nil {
		return artworkResult{}, err
	}
	request.Header.Set("Accept", "image/jpeg,image/png,image/gif,image/*;q=0.5")
	request.Header.Set("Accept-Encoding", "identity")
	request.Header.Set("User-Agent", "OpenIPTV-Web/0.1")
	for name, value := range ticket.Headers {
		request.Header.Set(name, value)
	}
	response, err := p.client.Do(request)
	if err != nil {
		return artworkResult{}, err
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return artworkResult{}, errors.New("image upstream rejected request")
	}
	if encoding := response.Header.Get("Content-Encoding"); encoding != "" && !strings.EqualFold(encoding, "identity") {
		return artworkResult{}, errors.New("compressed image response is unsupported")
	}
	if length := contentLength(response.Header); length > maximumArtworkSourceBytes {
		return artworkResult{}, errors.New("image response is too large")
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, maximumArtworkSourceBytes+1))
	if err != nil {
		return artworkResult{}, err
	}
	if len(body) == 0 || len(body) > maximumArtworkSourceBytes {
		return artworkResult{}, errors.New("image response is empty or too large")
	}
	contentType := http.DetectContentType(body)
	if !transformableArtworkType(contentType) {
		return artworkResult{}, errors.New("unsupported image response")
	}
	configuration, _, err := image.DecodeConfig(bytes.NewReader(body))
	if err != nil || !safeArtworkDimensions(configuration.Width, configuration.Height) {
		return artworkResult{}, errors.New("invalid image dimensions")
	}

	// Tiny provider logos are already cheaper than a rendition. Keeping their
	// original bytes also preserves transparency and the few animated logos.
	if configuration.Width <= width && configuration.Height <= width && len(body) <= 64<<10 {
		return newArtworkResult(body, contentType), nil
	}

	outputWidth := min(width, configuration.Width)
	outputHeight := outputWidth * 9 / 16
	if outputHeight < 1 {
		outputHeight = 1
	}
	pixels := int64(configuration.Width) * int64(configuration.Height)
	outputPixels := int64(outputWidth) * int64(outputHeight)
	weight := artworkTransformWeight(pixels, outputPixels, len(body))
	if weight > artworkMemoryBudget {
		return artworkResult{}, errors.New("image exceeds transform memory budget")
	}
	select {
	case p.transforms <- struct{}{}:
		defer func() { <-p.transforms }()
	case <-ctx.Done():
		return artworkResult{}, ctx.Err()
	}
	if err := p.memory.Acquire(ctx, weight); err != nil {
		return artworkResult{}, err
	}
	defer p.memory.Release(weight)

	source, _, err := image.Decode(bytes.NewReader(body))
	if err != nil || !safeArtworkDimensions(source.Bounds().Dx(), source.Bounds().Dy()) {
		return artworkResult{}, errors.New("invalid image data")
	}
	destination := image.NewRGBA(image.Rect(0, 0, outputWidth, outputHeight))
	draw.Draw(destination, destination.Bounds(), image.NewUniform(color.RGBA{R: 17, G: 20, B: 17, A: 255}), image.Point{}, draw.Src)
	xdraw.ApproxBiLinear.Scale(destination, destination.Bounds(), source, artworkCrop(source.Bounds()), draw.Over, nil)

	var encoded bytes.Buffer
	encoded.Grow(outputWidth * outputHeight / 4)
	if err := jpeg.Encode(&encoded, destination, &jpeg.Options{Quality: 82}); err != nil {
		return artworkResult{}, err
	}
	return newArtworkResult(encoded.Bytes(), "image/jpeg"), nil
}

// artworkTransformWeight reserves a conservative decoder high-water mark for
// progressive four-component JPEG and interlaced 16-bit PNG inputs,
// independent of GC timing. It also covers the RGBA destination, encoded
// source bytes, and decoder/scaler/encoder working space. This intentionally
// trades parallel transforms of unusually large provider artwork for a
// predictable heap ceiling; typical artwork remains constrained by the
// two-transform semaphore instead.
func artworkTransformWeight(sourcePixels, outputPixels int64, sourceBytes int) int64 {
	return sourcePixels*artworkDecodedBytesPerPixel +
		outputPixels*artworkDestinationBytesPerPixel +
		int64(sourceBytes) + artworkTransformOverhead
}

func (p *ImageProxy) writeResult(w http.ResponseWriter, r *http.Request, ticket StreamTicket, result artworkResult) {
	maxAge := int64(time.Hour / time.Second)
	if remaining := int64(ticket.ExpiresAt.Sub(p.now()) / time.Second); remaining < maxAge {
		maxAge = remaining
	}
	if maxAge < 0 {
		maxAge = 0
	}
	w.Header().Set("Cache-Control", "private, max-age="+strconv.FormatInt(maxAge, 10))
	w.Header().Set("Content-Type", result.contentType)
	w.Header().Set("ETag", result.etag)
	if etagMatches(r.Header.Get("If-None-Match"), result.etag) {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	w.Header().Set("Content-Length", strconv.Itoa(len(result.body)))
	if r.Method == http.MethodHead {
		return
	}
	_, _ = w.Write(result.body)
}

func artworkWidth(r *http.Request) (int, error) {
	values := r.URL.Query()["w"]
	if len(values) == 0 || (len(values) == 1 && values[0] == "") {
		return 320, nil
	}
	if len(values) != 1 {
		return 0, errors.New("multiple image widths")
	}
	width, err := strconv.Atoi(values[0])
	if err != nil {
		return 0, err
	}
	if _, ok := artworkWidths[width]; !ok {
		return 0, errors.New("unsupported image width")
	}
	return width, nil
}

func safeArtworkDimensions(width, height int) bool {
	if width < 1 || height < 1 || width > maximumArtworkDimension || height > maximumArtworkDimension {
		return false
	}
	return int64(width)*int64(height) <= maximumArtworkPixels
}

func transformableArtworkType(contentType string) bool {
	switch contentType {
	case "image/gif", "image/jpeg", "image/png":
		return true
	default:
		return false
	}
}

func artworkCrop(bounds image.Rectangle) image.Rectangle {
	width, height := bounds.Dx(), bounds.Dy()
	if int64(width)*9 > int64(height)*16 {
		croppedWidth := max(1, height*16/9)
		left := bounds.Min.X + (width-croppedWidth)/2
		return image.Rect(left, bounds.Min.Y, left+croppedWidth, bounds.Max.Y)
	}
	croppedHeight := max(1, width*9/16)
	top := bounds.Min.Y + (height-croppedHeight)/2
	return image.Rect(bounds.Min.X, top, bounds.Max.X, top+croppedHeight)
}

func artworkKey(ticket StreamTicket, width int) [sha256.Size]byte {
	hash := sha256.New()
	_, _ = hash.Write([]byte("openiptv-artwork-v1\x00" + ticket.URL + "\x00" + strconv.Itoa(width)))
	names := make([]string, 0, len(ticket.Headers))
	for name := range ticket.Headers {
		names = append(names, name)
	}
	sort.Slice(names, func(left, right int) bool { return strings.ToLower(names[left]) < strings.ToLower(names[right]) })
	for _, name := range names {
		_, _ = hash.Write([]byte("\x00" + strings.ToLower(name) + "\x00" + ticket.Headers[name]))
	}
	var key [sha256.Size]byte
	copy(key[:], hash.Sum(nil))
	return key
}

func etagMatches(header, etag string) bool {
	for _, candidate := range strings.Split(header, ",") {
		candidate = strings.TrimSpace(candidate)
		if candidate == "*" || candidate == etag || strings.TrimPrefix(candidate, "W/") == etag {
			return true
		}
	}
	return false
}

type artworkResult struct {
	body        []byte
	contentType string
	etag        string
	expiresAt   time.Time
}

func newArtworkResult(body []byte, contentType string) artworkResult {
	digest := sha256.Sum256(body)
	return artworkResult{
		body: body, contentType: contentType,
		etag: `"` + base64.RawURLEncoding.EncodeToString(digest[:18]) + `"`,
	}
}

type artworkCache struct {
	mu         sync.Mutex
	items      map[[sha256.Size]byte]*list.Element
	recent     list.List
	bytes      int
	maxBytes   int
	maxEntries int
}

type artworkCacheEntry struct {
	key   [sha256.Size]byte
	value artworkResult
}

func newArtworkCache(maxBytes, maxEntries int) *artworkCache {
	return &artworkCache{items: make(map[[sha256.Size]byte]*list.Element), maxBytes: maxBytes, maxEntries: maxEntries}
}

func (c *artworkCache) Get(key [sha256.Size]byte, now time.Time) (artworkResult, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	element := c.items[key]
	if element == nil {
		return artworkResult{}, false
	}
	entry := element.Value.(artworkCacheEntry)
	if !entry.value.expiresAt.After(now) {
		c.remove(element)
		return artworkResult{}, false
	}
	c.recent.MoveToFront(element)
	return entry.value, true
}

func (c *artworkCache) Put(key [sha256.Size]byte, value artworkResult) {
	if len(value.body) > c.maxBytes || c.maxBytes <= 0 || c.maxEntries <= 0 {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if existing := c.items[key]; existing != nil {
		c.remove(existing)
	}
	element := c.recent.PushFront(artworkCacheEntry{key: key, value: value})
	c.items[key] = element
	c.bytes += len(value.body)
	for c.bytes > c.maxBytes || c.recent.Len() > c.maxEntries {
		c.remove(c.recent.Back())
	}
}

func (c *artworkCache) remove(element *list.Element) {
	if element == nil {
		return
	}
	entry := element.Value.(artworkCacheEntry)
	delete(c.items, entry.key)
	c.bytes -= len(entry.value.body)
	c.recent.Remove(element)
}
