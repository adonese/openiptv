package webapp

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	netproxy "golang.org/x/net/proxy"
)

const maximumManifestBytes = 4 << 20

var manifestURI = regexp.MustCompile(`URI="([^"]+)"`)

var streamBufferPool = sync.Pool{New: func() any { return make([]byte, 64<<10) }}

type StreamProxy struct {
	tickets         *TicketIssuer
	client          *http.Client
	sem             chan struct{}
	subjectMu       sync.Mutex
	activeBySubject map[string]int
	maxPerSubject   int
	logger          *slog.Logger
	egress          string
}

func NewStreamProxy(tickets *TicketIssuer, allowPrivate bool) *StreamProxy {
	dialer := &net.Dialer{Timeout: 5 * time.Second, KeepAlive: 30 * time.Second}
	return newStreamProxy(tickets, allowPrivate, dialer, "direct")
}

func newStreamProxyWithEgress(tickets *TicketIssuer, allowPrivate bool, relayURL string) (*StreamProxy, error) {
	address, err := streamProxyAddress(relayURL)
	if err != nil {
		return nil, err
	}
	if address == "" {
		return NewStreamProxy(tickets, allowPrivate), nil
	}
	forward := &net.Dialer{Timeout: 5 * time.Second, KeepAlive: 30 * time.Second}
	dialer, err := netproxy.SOCKS5("tcp", address, nil, forward)
	if err != nil {
		return nil, errors.New("cannot initialize stream relay")
	}
	contextDialer, ok := dialer.(netproxy.ContextDialer)
	if !ok {
		return nil, errors.New("stream relay must support cancellation")
	}
	return newStreamProxy(tickets, allowPrivate, contextDialer, "socks5"), nil
}

func newStreamProxy(tickets *TicketIssuer, allowPrivate bool, dialer netproxy.ContextDialer, egress string) *StreamProxy {
	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			// Bound DNS, connection attempts and the SOCKS handshake together.
			// This deadline ends at connection setup; streams may run for hours.
			ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
			defer cancel()
			host, port, err := net.SplitHostPort(address)
			if err != nil {
				return nil, errors.New("invalid upstream address")
			}
			ips, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
			if err != nil || len(ips) == 0 {
				return nil, errors.New("upstream host did not resolve")
			}
			var lastErr error
			for _, ip := range ips {
				// Normalize IPv4-mapped IPv6 before both policy evaluation and
				// dialing. Otherwise ::ffff:100.64.0.0/10 can evade the IPv4
				// CGNAT/Tailscale prefix check while reaching the same address.
				ip = ip.Unmap()
				if blockedStreamIP(ip, allowPrivate) {
					lastErr = errors.New("private stream destinations are disabled")
					continue
				}
				// Give the relay the validated numeric address, never a hostname
				// it could resolve again to bypass the destination policy.
				connection, err := dialer.DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
				if err == nil {
					return connection, nil
				}
				lastErr = err
			}
			if lastErr == nil {
				lastErr = errors.New("no safe upstream address")
			}
			return nil, lastErr
		},
		ForceAttemptHTTP2: true, MaxIdleConns: 128, MaxIdleConnsPerHost: 24,
		IdleConnTimeout: 90 * time.Second, TLSHandshakeTimeout: 5 * time.Second,
		ResponseHeaderTimeout: 12 * time.Second, ExpectContinueTimeout: time.Second,
		DisableCompression: true, MaxResponseHeaderBytes: 64 << 10,
	}
	client := &http.Client{Transport: transport}
	client.CheckRedirect = func(request *http.Request, via []*http.Request) error {
		if len(via) >= 5 {
			return errors.New("too many stream redirects")
		}
		previous := via[len(via)-1]
		if !sameOrigin(previous.URL, request.URL) {
			// Cross-origin CDNs may receive a signed redirect URL, but never the
			// provider's custom credentials or the credential-bearing Referer.
			original := request.Header
			request.Header = make(http.Header)
			request.Header.Set("Accept", "*/*")
			request.Header.Set("Accept-Encoding", "identity")
			request.Header.Set("User-Agent", "OpenIPTV-Web/0.1")
			for _, name := range []string{"Range", "If-Range", "If-Modified-Since", "If-None-Match"} {
				if value := original.Get(name); value != "" {
					request.Header.Set(name, value)
				}
			}
		}
		request.Header.Del("Referer")
		return nil
	}
	return &StreamProxy{
		tickets: tickets, client: client, sem: make(chan struct{}, 128),
		activeBySubject: make(map[string]int), maxPerSubject: 12,
		logger: slog.Default(), egress: egress,
	}
}

func unsafeStreamIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	cgnat := netip.MustParsePrefix("100.64.0.0/10")
	return !ip.IsValid() || ip.IsLoopback() || ip.IsPrivate() || cgnat.Contains(ip) || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified()
}

func blockedStreamIP(ip netip.Addr, allowPrivate bool) bool {
	ip = ip.Unmap()
	if !ip.IsValid() || ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() {
		return true
	}
	if allowPrivate {
		return false
	}
	return ip.IsPrivate() || netip.MustParsePrefix("100.64.0.0/10").Contains(ip)
}

func (p *StreamProxy) ServeHTTP(w http.ResponseWriter, r *http.Request, subject string) {
	w.Header().Set("Cache-Control", "private, no-store")
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	handle := r.PathValue("ticket")
	ticket, err := p.tickets.Open(handle, subject)
	if err != nil {
		http.Error(w, "stream unavailable", http.StatusNotFound)
		return
	}
	if !p.acquireSubject(subject) {
		w.Header().Set("Retry-After", "1")
		http.Error(w, "viewer stream capacity reached", http.StatusTooManyRequests)
		return
	}
	defer p.releaseSubject(subject)
	select {
	case p.sem <- struct{}{}:
		defer func() { <-p.sem }()
	default:
		w.Header().Set("Retry-After", "1")
		http.Error(w, "stream capacity reached", http.StatusServiceUnavailable)
		return
	}
	request, err := http.NewRequestWithContext(r.Context(), r.Method, ticket.URL, nil)
	if err != nil {
		http.Error(w, "stream unavailable", http.StatusBadGateway)
		return
	}
	request.Header.Set("Accept", "*/*")
	request.Header.Set("Accept-Encoding", "identity")
	request.Header.Set("User-Agent", "OpenIPTV-Web/0.1")
	for name, value := range ticket.Headers {
		request.Header.Set(name, value)
	}
	for _, name := range []string{"Range", "If-Range", "If-Modified-Since", "If-None-Match"} {
		if value := r.Header.Get(name); value != "" {
			request.Header.Set(name, value)
		}
	}
	response, err := p.client.Do(request)
	if err != nil {
		if r.Context().Err() == nil {
			p.logger.Warn("stream upstream failure", "reason", streamFailureReason(err), "egress", p.egress)
		}
		http.Error(w, "stream upstream unavailable", http.StatusBadGateway)
		return
	}
	defer response.Body.Close()
	if response.Header.Get("Content-Encoding") != "" && response.Header.Get("Content-Encoding") != "identity" {
		p.logger.Warn("stream upstream failure", "reason", "unsupported_encoding", "egress", p.egress)
		http.Error(w, "unsupported stream encoding", http.StatusBadGateway)
		return
	}
	if response.StatusCode < 200 || response.StatusCode >= 400 {
		p.logger.Warn("stream upstream failure", "reason", "http_status", "upstream_status", response.StatusCode, "egress", p.egress)
		http.Error(w, "stream upstream rejected request", http.StatusBadGateway)
		return
	}
	contentType := response.Header.Get("Content-Type")
	finalURL := response.Request.URL
	if isManifest(finalURL.String(), contentType) && r.Method != http.MethodHead {
		p.serveManifest(w, response, ticket, finalURL)
		return
	}
	copyStreamHeaders(w.Header(), response.Header)
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(response.StatusCode)
	if r.Method == http.MethodHead {
		return
	}
	buffer := streamBufferPool.Get().([]byte)
	_, _ = io.CopyBuffer(w, response.Body, buffer)
	streamBufferPool.Put(buffer)
}

func streamFailureReason(err error) string {
	// Transport errors often embed provider URLs, including credentials. Keep
	// diagnostic values fixed and never log the error or upstream response body.
	var networkError net.Error
	if errors.As(err, &networkError) && networkError.Timeout() {
		return "timeout"
	}
	return "connection"
}

func (p *StreamProxy) serveManifest(w http.ResponseWriter, response *http.Response, parent StreamTicket, base *url.URL) {
	limited := &io.LimitedReader{R: response.Body, N: maximumManifestBytes + 1}
	scanner := bufio.NewScanner(limited)
	scanner.Buffer(make([]byte, 16<<10), 128<<10)
	var output strings.Builder
	output.Grow(64 << 10)
	lineCount := 0
	children := 0
	nextIsManifest := false
	for scanner.Scan() {
		lineCount++
		if lineCount > 4096 || output.Len() > 2<<20 {
			http.Error(w, "oversized HLS manifest", http.StatusBadGateway)
			return
		}
		line := scanner.Text()
		if strings.HasPrefix(line, "#") {
			nextIsManifest = strings.HasPrefix(line, "#EXT-X-STREAM-INF")
			attributeIsManifest := manifestAttributeLine(line)
			var rewriteErr error
			line = manifestURI.ReplaceAllStringFunc(line, func(match string) string {
				children++
				if children > 2048 {
					rewriteErr = errors.New("too many HLS children")
					return ""
				}
				raw := manifestURI.FindStringSubmatch(match)[1]
				child, err := p.childURL(base, raw, parent, attributeIsManifest || strings.Contains(strings.ToLower(raw), ".m3u8"))
				if err != nil {
					rewriteErr = err
					return ""
				}
				return `URI="` + child + `"`
			})
			if rewriteErr != nil {
				http.Error(w, "invalid HLS manifest", http.StatusBadGateway)
				return
			}
		} else if strings.TrimSpace(line) != "" {
			children++
			if children > 2048 {
				http.Error(w, "oversized HLS manifest", http.StatusBadGateway)
				return
			}
			rewritten, err := p.childURL(base, strings.TrimSpace(line), parent, nextIsManifest || strings.Contains(strings.ToLower(line), ".m3u8"))
			if err != nil {
				http.Error(w, "invalid HLS manifest", http.StatusBadGateway)
				return
			}
			line = rewritten
			nextIsManifest = false
		}
		output.WriteString(line)
		output.WriteByte('\n')
	}
	if scanner.Err() != nil || limited.N <= 0 {
		http.Error(w, "invalid or oversized HLS manifest", http.StatusBadGateway)
		return
	}
	w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(response.StatusCode)
	_, _ = io.WriteString(w, output.String())
}

func (p *StreamProxy) acquireSubject(subject string) bool {
	p.subjectMu.Lock()
	defer p.subjectMu.Unlock()
	if p.activeBySubject[subject] >= p.maxPerSubject {
		return false
	}
	p.activeBySubject[subject]++
	return true
}

func (p *StreamProxy) releaseSubject(subject string) {
	p.subjectMu.Lock()
	if p.activeBySubject[subject] <= 1 {
		delete(p.activeBySubject, subject)
	} else {
		p.activeBySubject[subject]--
	}
	p.subjectMu.Unlock()
}

func manifestAttributeLine(line string) bool {
	return strings.HasPrefix(line, "#EXT-X-MEDIA:") ||
		strings.HasPrefix(line, "#EXT-X-I-FRAME-STREAM-INF:") ||
		strings.HasPrefix(line, "#EXT-X-RENDITION-REPORT:")
}

func (p *StreamProxy) childURL(base *url.URL, raw string, parent StreamTicket, manifest bool) (string, error) {
	reference, err := url.Parse(raw)
	if err != nil {
		return "", err
	}
	resolved := base.ResolveReference(reference)
	if resolved.Scheme != "http" && resolved.Scheme != "https" {
		return "", errors.New("unsupported HLS URI")
	}
	child := parent
	child.URL = resolved.String()
	if streamOrigin(child.URL) != child.CredentialOrigin {
		child.Headers = nil
	}
	if !manifest {
		expires := p.tickets.now().UTC().Add(20 * time.Minute).Truncate(time.Minute)
		if expires.Before(child.ExpiresAt) {
			child.ExpiresAt = expires
		}
	}
	handle, err := p.tickets.Issue(child)
	if err != nil {
		return "", err
	}
	return "/stream/" + handle, nil
}

func isManifest(rawURL, contentType string) bool {
	parsed, _ := url.Parse(rawURL)
	return strings.HasSuffix(strings.ToLower(parsed.Path), ".m3u8") ||
		strings.Contains(strings.ToLower(contentType), "mpegurl")
}

func copyStreamHeaders(destination, source http.Header) {
	for _, name := range []string{"Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified"} {
		if value := source.Get(name); value != "" {
			destination.Set(name, value)
		}
	}
}

func contentLength(header http.Header) int64 {
	value, _ := strconv.ParseInt(header.Get("Content-Length"), 10, 64)
	return value
}

func streamOrigin(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil {
		return "unknown"
	}
	return fmt.Sprintf("%s://%s", parsed.Scheme, parsed.Host)
}

func sameOrigin(left, right *url.URL) bool {
	return strings.EqualFold(left.Scheme, right.Scheme) && strings.EqualFold(left.Host, right.Host)
}
