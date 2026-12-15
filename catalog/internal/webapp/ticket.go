package webapp

import (
	"container/heap"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"net/url"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	maximumTicketURLBytes              = 32 << 10
	maximumTicketSubjectBytes          = 256
	maximumTicketMediaIDBytes          = 2 << 10
	maximumTicketCredentialOriginBytes = 2 << 10
	maximumTicketHeaders               = 32
	maximumTicketHeaderNameBytes       = 128
	maximumTicketHeaderValueBytes      = 8 << 10
	maximumTicketHeaderBytes           = 32 << 10
	maximumTickets                     = 64 << 10
	maximumTicketStoreBytes            = 256 << 20
	// The count ceiling permits four 2,048-child HLS manifest fanouts. The
	// independent byte ceiling stops unusually large credentials or URLs from
	// turning that count allowance into unbounded retained memory.
	maximumTicketsPerSubject      = 8 << 10
	maximumTicketBytesPerSubject  = 64 << 20
	ticketStorageOverheadBytes    = 512
	ticketHeaderOverheadBytes     = 64
	ticketExpirationSweepInterval = time.Minute
)

// StreamTicket is held only in server memory. Browser-visible handles are
// short random values, so provider URLs, query credentials and headers never
// appear in HTML, history, manifests, logs or analytics.
type StreamTicket struct {
	Subject          string
	URL              string
	Headers          map[string]string
	MediaID          string
	CredentialOrigin string
	ExpiresAt        time.Time
}

type TicketIssuer struct {
	mu                 sync.RWMutex
	tickets            map[string]*storedTicket
	byKey              map[string]string
	bySubject          map[string]map[string]struct{}
	expiries           ticketExpiryHeap
	now                func() time.Time
	max                int
	maxPerSubject      int
	bytes              int64
	bytesBySubject     map[string]int64
	maxBytes           int64
	maxBytesPerSubject int64
	key                []byte
	cleanupStop        chan struct{}
	cleanupDone        chan struct{}
	closeOnce          sync.Once
	closed             bool
}

type storedTicket struct {
	handle      string
	key         string
	ticket      StreamTicket
	expiryIndex int
	weight      int64
}

type ticketExpiryHeap []*storedTicket

func (h ticketExpiryHeap) Len() int { return len(h) }

func (h ticketExpiryHeap) Less(left, right int) bool {
	if h[left].ticket.ExpiresAt.Equal(h[right].ticket.ExpiresAt) {
		return h[left].handle < h[right].handle
	}
	return h[left].ticket.ExpiresAt.Before(h[right].ticket.ExpiresAt)
}

func (h ticketExpiryHeap) Swap(left, right int) {
	h[left], h[right] = h[right], h[left]
	h[left].expiryIndex, h[right].expiryIndex = left, right
}

func (h *ticketExpiryHeap) Push(value any) {
	record := value.(*storedTicket)
	record.expiryIndex = len(*h)
	*h = append(*h, record)
}

func (h *ticketExpiryHeap) Pop() any {
	old := *h
	last := len(old) - 1
	record := old[last]
	old[last] = nil
	record.expiryIndex = -1
	*h = old[:last]
	return record
}

// NewTicketIssuer starts proactive expiration cleanup. The caller must call
// Close when the issuer is no longer in use.
func NewTicketIssuer(key []byte) (*TicketIssuer, error) {
	return newTicketIssuer(key, time.Now, ticketExpirationSweepInterval)
}

// newTicketIssuer accepts its clock before the cleanup worker starts so tests
// can use a fake clock without racing an already-running goroutine. A zero
// cleanup interval disables the worker for deterministic unit tests.
func newTicketIssuer(key []byte, now func() time.Time, cleanupInterval time.Duration) (*TicketIssuer, error) {
	if len(key) != 32 {
		return nil, errors.New("stream ticket key must be 32 bytes")
	}
	if now == nil {
		return nil, errors.New("stream ticket clock is required")
	}
	if cleanupInterval < 0 {
		return nil, errors.New("stream ticket cleanup interval cannot be negative")
	}
	issuer := &TicketIssuer{
		tickets: make(map[string]*storedTicket), byKey: make(map[string]string), bySubject: make(map[string]map[string]struct{}),
		bytesBySubject: make(map[string]int64), now: now,
		max: maximumTickets, maxPerSubject: maximumTicketsPerSubject,
		maxBytes: maximumTicketStoreBytes, maxBytesPerSubject: maximumTicketBytesPerSubject,
		key: append([]byte(nil), key...), cleanupStop: make(chan struct{}), cleanupDone: make(chan struct{}),
	}
	if cleanupInterval > 0 {
		go issuer.cleanupLoop(cleanupInterval)
	} else {
		close(issuer.cleanupDone)
	}
	return issuer, nil
}

func (i *TicketIssuer) cleanupLoop(interval time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	defer close(i.cleanupDone)
	for {
		select {
		case <-ticker.C:
			i.cleanupExpired()
		case <-i.cleanupStop:
			return
		}
	}
}

func (i *TicketIssuer) cleanupExpired() {
	now := i.now()
	i.mu.Lock()
	if !i.closed {
		i.deleteExpiredLocked(now)
	}
	i.mu.Unlock()
}

// Close stops the cleanup worker and releases all retained tickets and the
// issuer's private signing-key copy. It is safe to call more than once.
func (i *TicketIssuer) Close() {
	if i == nil {
		return
	}
	i.closeOnce.Do(func() {
		i.mu.Lock()
		i.closed = true
		i.mu.Unlock()

		if i.cleanupStop != nil {
			close(i.cleanupStop)
		}
		if i.cleanupDone != nil {
			<-i.cleanupDone
		}

		i.mu.Lock()
		i.tickets = nil
		i.byKey = nil
		i.bySubject = nil
		i.expiries = nil
		i.bytes = 0
		i.bytesBySubject = nil
		for index := range i.key {
			i.key[index] = 0
		}
		i.key = nil
		i.mu.Unlock()
	})
}

func (i *TicketIssuer) Issue(ticket StreamTicket) (string, error) {
	now := i.now()
	if ticket.ExpiresAt.IsZero() {
		ticket.ExpiresAt = now.Add(8 * time.Hour)
	}
	if ticket.CredentialOrigin == "" {
		parsed, _ := url.Parse(ticket.URL)
		ticket.CredentialOrigin = parsed.Scheme + "://" + parsed.Host
	}
	if err := validateStreamTicket(ticket, now); err != nil {
		return "", err
	}
	ticket = ownStreamTicket(ticket)
	weight := streamTicketStorageBytes(ticket)
	key := streamTicketKey(ticket)
	i.mu.Lock()
	if i.closed {
		i.mu.Unlock()
		return "", errors.New("stream ticket issuer is closed")
	}
	if existing := i.byKey[key]; existing != "" {
		if current, ok := i.tickets[existing]; ok && current.ticket.ExpiresAt.After(now) {
			i.mu.Unlock()
			return existing, nil
		}
		if current := i.tickets[existing]; current != nil {
			i.removeTicketLocked(current)
		} else {
			delete(i.byKey, key)
		}
	}
	if len(i.tickets) >= i.max || len(i.bySubject[ticket.Subject]) >= i.maxPerSubject ||
		i.bytes+weight > i.maxBytes || i.bytesBySubject[ticket.Subject]+weight > i.maxBytesPerSubject {
		i.deleteExpiredLocked(now)
	}
	if len(i.tickets) >= i.max {
		i.mu.Unlock()
		return "", errors.New("stream ticket capacity reached")
	}
	if len(i.bySubject[ticket.Subject]) >= i.maxPerSubject {
		i.mu.Unlock()
		return "", errors.New("stream ticket subject capacity reached")
	}
	if i.bytes+weight > i.maxBytes {
		i.mu.Unlock()
		return "", errors.New("stream ticket byte capacity reached")
	}
	if i.bytesBySubject[ticket.Subject]+weight > i.maxBytesPerSubject {
		i.mu.Unlock()
		return "", errors.New("stream ticket subject byte capacity reached")
	}
	handle := ""
	for range 3 {
		seed, err := randomToken(18)
		if err != nil {
			i.mu.Unlock()
			return "", err
		}
		mac := hmac.New(sha256.New, i.key)
		_, _ = mac.Write([]byte(seed))
		candidate := base64.RawURLEncoding.EncodeToString(mac.Sum(nil)[:18])
		if i.tickets[candidate] == nil {
			handle = candidate
			break
		}
	}
	if handle == "" {
		i.mu.Unlock()
		return "", errors.New("stream ticket handle collision")
	}
	record := &storedTicket{handle: handle, key: key, ticket: ticket, expiryIndex: -1, weight: weight}
	i.tickets[handle] = record
	i.byKey[key] = handle
	if i.bySubject[ticket.Subject] == nil {
		i.bySubject[ticket.Subject] = make(map[string]struct{})
	}
	i.bySubject[ticket.Subject][handle] = struct{}{}
	i.bytes += weight
	i.bytesBySubject[ticket.Subject] += weight
	heap.Push(&i.expiries, record)
	i.mu.Unlock()
	return handle, nil
}

func (i *TicketIssuer) Open(handle, subject string) (StreamTicket, error) {
	if len(handle) < 20 || len(handle) > 64 {
		return StreamTicket{}, errors.New("invalid stream ticket")
	}
	i.mu.RLock()
	record, ok := i.tickets[handle]
	closed := i.closed
	i.mu.RUnlock()
	if closed || !ok || record.ticket.Subject != subject || !record.ticket.ExpiresAt.After(i.now()) {
		return StreamTicket{}, errors.New("invalid or expired stream ticket")
	}
	return cloneStreamTicket(record.ticket), nil
}

func (i *TicketIssuer) RevokeSubject(subject string) {
	i.mu.Lock()
	for handle := range i.bySubject[subject] {
		if record := i.tickets[handle]; record != nil {
			i.removeTicketLocked(record)
		}
	}
	delete(i.bySubject, subject)
	i.mu.Unlock()
}

func (i *TicketIssuer) deleteExpiredLocked(now time.Time) {
	for len(i.expiries) > 0 && !i.expiries[0].ticket.ExpiresAt.After(now) {
		record := heap.Pop(&i.expiries).(*storedTicket)
		i.deleteTicketMapsLocked(record)
	}
}

func (i *TicketIssuer) removeTicketLocked(record *storedTicket) {
	if record.expiryIndex >= 0 {
		heap.Remove(&i.expiries, record.expiryIndex)
	}
	i.deleteTicketMapsLocked(record)
}

func (i *TicketIssuer) deleteTicketMapsLocked(record *storedTicket) {
	if i.tickets[record.handle] != record {
		return
	}
	delete(i.tickets, record.handle)
	if i.byKey[record.key] == record.handle {
		delete(i.byKey, record.key)
	}
	delete(i.bySubject[record.ticket.Subject], record.handle)
	if len(i.bySubject[record.ticket.Subject]) == 0 {
		delete(i.bySubject, record.ticket.Subject)
	}
	i.bytes -= record.weight
	i.bytesBySubject[record.ticket.Subject] -= record.weight
	if i.bytesBySubject[record.ticket.Subject] == 0 {
		delete(i.bytesBySubject, record.ticket.Subject)
	}
}

func ownStreamTicket(ticket StreamTicket) StreamTicket {
	ticket.Subject = strings.Clone(ticket.Subject)
	ticket.URL = strings.Clone(ticket.URL)
	ticket.MediaID = strings.Clone(ticket.MediaID)
	ticket.CredentialOrigin = strings.Clone(ticket.CredentialOrigin)
	ticket.Headers = ownTicketHeaders(ticket.Headers)
	return ticket
}

func ownTicketHeaders(headers map[string]string) map[string]string {
	if len(headers) == 0 {
		return nil
	}
	cloned := make(map[string]string, len(headers))
	for name, value := range headers {
		cloned[strings.Clone(name)] = strings.Clone(value)
	}
	return cloned
}

func cloneStreamTicket(ticket StreamTicket) StreamTicket {
	if len(ticket.Headers) == 0 {
		ticket.Headers = nil
		return ticket
	}
	cloned := make(map[string]string, len(ticket.Headers))
	for name, value := range ticket.Headers {
		// Strings are immutable and the stored ticket already owns each backing
		// allocation. Copy only the mutable map on this hot path.
		cloned[name] = value
	}
	ticket.Headers = cloned
	return ticket
}

func streamTicketStorageBytes(ticket StreamTicket) int64 {
	weight := int64(ticketStorageOverheadBytes + len(ticket.Subject) + len(ticket.URL) + len(ticket.MediaID) + len(ticket.CredentialOrigin))
	for name, value := range ticket.Headers {
		weight += int64(ticketHeaderOverheadBytes + len(name) + len(value))
	}
	return weight
}

func streamTicketKey(ticket StreamTicket) string {
	digest := sha256.New()
	var encodedLength [8]byte
	writeField := func(value string) {
		binary.BigEndian.PutUint64(encodedLength[:], uint64(len(value)))
		_, _ = digest.Write(encodedLength[:])
		_, _ = digest.Write([]byte(value))
	}
	writeField("openiptv-stream-ticket-key-v2")
	writeField(ticket.Subject)
	writeField(ticket.MediaID)
	writeField(ticket.URL)
	writeField(ticket.CredentialOrigin)
	writeField(ticket.ExpiresAt.UTC().Format(time.RFC3339Nano))

	names := make([]string, 0, len(ticket.Headers))
	for name := range ticket.Headers {
		names = append(names, name)
	}
	sort.Slice(names, func(left, right int) bool {
		return strings.ToLower(names[left]) < strings.ToLower(names[right])
	})
	binary.BigEndian.PutUint64(encodedLength[:], uint64(len(names)))
	_, _ = digest.Write(encodedLength[:])
	for _, name := range names {
		writeField(strings.ToLower(name))
		writeField(ticket.Headers[name])
	}
	return hex.EncodeToString(digest.Sum(nil))
}

func validateStreamTicket(ticket StreamTicket, now time.Time) error {
	if len(ticket.URL) == 0 || len(ticket.URL) > maximumTicketURLBytes || len(ticket.Subject) == 0 || len(ticket.Subject) > maximumTicketSubjectBytes ||
		len(ticket.MediaID) == 0 || len(ticket.MediaID) > maximumTicketMediaIDBytes || len(ticket.CredentialOrigin) > maximumTicketCredentialOriginBytes {
		return errors.New("stream ticket fields exceed their bounds")
	}
	parsed, err := url.Parse(ticket.URL)
	if err != nil || parsed.Host == "" || (parsed.Scheme != "http" && parsed.Scheme != "https") {
		return errors.New("invalid stream destination")
	}
	if !ticket.ExpiresAt.After(now) || ticket.ExpiresAt.After(now.Add(24*time.Hour)) {
		return errors.New("invalid or expired stream ticket")
	}
	if len(ticket.Headers) > maximumTicketHeaders {
		return errors.New("too many stream headers")
	}
	headerBytes := 0
	headerNames := make(map[string]struct{}, len(ticket.Headers))
	for name, value := range ticket.Headers {
		lower := strings.ToLower(strings.TrimSpace(name))
		headerBytes += len(name) + len(value)
		if len(name) == 0 || len(name) > maximumTicketHeaderNameBytes || len(value) > maximumTicketHeaderValueBytes ||
			headerBytes > maximumTicketHeaderBytes || strings.TrimSpace(name) != name ||
			!validTicketHeaderName(name) || strings.ContainsAny(value, "\r\n") || blockedForwardHeader(lower) {
			return errors.New("invalid stream header")
		}
		if _, duplicate := headerNames[lower]; duplicate {
			return errors.New("duplicate stream header")
		}
		headerNames[lower] = struct{}{}
	}
	return nil
}

func validTicketHeaderName(name string) bool {
	if name == "" {
		return false
	}
	for index := range len(name) {
		character := name[index]
		if (character >= 'a' && character <= 'z') || (character >= 'A' && character <= 'Z') ||
			(character >= '0' && character <= '9') || strings.ContainsRune("!#$%&'*+-.^_`|~", rune(character)) {
			continue
		}
		return false
	}
	return true
}

func blockedForwardHeader(name string) bool {
	switch name {
	case "host", "connection", "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "content-length":
		return true
	default:
		return strings.HasPrefix(name, "sec-") || strings.HasPrefix(name, "x-forwarded-")
	}
}
