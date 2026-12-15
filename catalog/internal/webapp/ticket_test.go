package webapp

import (
	"bytes"
	"fmt"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func newDeterministicTicketIssuer(t *testing.T, now *time.Time) *TicketIssuer {
	t.Helper()
	issuer, err := newTicketIssuer(bytes.Repeat([]byte{0x5a}, 32), func() time.Time { return *now }, 0)
	if err != nil {
		t.Fatalf("NewTicketIssuer() error = %v", err)
	}
	t.Cleanup(issuer.Close)
	return issuer
}

func TestTicketIssuerBoundsStoredFieldsAndHeaders(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	base := StreamTicket{
		Subject: "session", URL: "https://media.example/live.m3u8", MediaID: "live-1",
		Headers: map[string]string{"Authorization": "Bearer provider-token"}, ExpiresAt: now.Add(time.Hour),
	}
	tests := []struct {
		name   string
		mutate func(*StreamTicket)
	}{
		{name: "URL", mutate: func(ticket *StreamTicket) {
			ticket.URL = "https://media.example/" + strings.Repeat("a", maximumTicketURLBytes)
		}},
		{name: "subject", mutate: func(ticket *StreamTicket) { ticket.Subject = strings.Repeat("s", maximumTicketSubjectBytes+1) }},
		{name: "media ID", mutate: func(ticket *StreamTicket) { ticket.MediaID = strings.Repeat("m", maximumTicketMediaIDBytes+1) }},
		{name: "credential origin", mutate: func(ticket *StreamTicket) {
			ticket.CredentialOrigin = strings.Repeat("o", maximumTicketCredentialOriginBytes+1)
		}},
		{name: "header count", mutate: func(ticket *StreamTicket) {
			ticket.Headers = make(map[string]string, maximumTicketHeaders+1)
			for index := 0; index <= maximumTicketHeaders; index++ {
				ticket.Headers[fmt.Sprintf("X-Provider-%d", index)] = "value"
			}
		}},
		{name: "header name", mutate: func(ticket *StreamTicket) {
			ticket.Headers = map[string]string{strings.Repeat("X", maximumTicketHeaderNameBytes+1): "value"}
		}},
		{name: "header value", mutate: func(ticket *StreamTicket) {
			ticket.Headers = map[string]string{"Cookie": strings.Repeat("v", maximumTicketHeaderValueBytes+1)}
		}},
		{name: "header aggregate", mutate: func(ticket *StreamTicket) {
			ticket.Headers = map[string]string{
				"X-Provider-1": strings.Repeat("a", 7<<10),
				"X-Provider-2": strings.Repeat("b", 7<<10),
				"X-Provider-3": strings.Repeat("c", 7<<10),
				"X-Provider-4": strings.Repeat("d", 7<<10),
				"X-Provider-5": strings.Repeat("e", 7<<10),
			}
		}},
		{name: "duplicate canonical header", mutate: func(ticket *StreamTicket) {
			ticket.Headers = map[string]string{"X-Provider": "one", "x-provider": "two"}
		}},
		{name: "invalid header name", mutate: func(ticket *StreamTicket) { ticket.Headers = map[string]string{"Bad Header": "value"} }},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			issuer := newDeterministicTicketIssuer(t, &now)
			ticket := base
			test.mutate(&ticket)
			if _, err := issuer.Issue(ticket); err == nil {
				t.Fatal("Issue() accepted an oversized or invalid ticket")
			}
			if len(issuer.tickets) != 0 || len(issuer.expiries) != 0 {
				t.Fatal("rejected ticket consumed issuer capacity")
			}
		})
	}
}

func TestTicketIssuerAcceptsBoundedProviderHLSCredentials(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	ticket := StreamTicket{
		Subject: "session", MediaID: "live-1", ExpiresAt: now.Add(time.Hour),
		URL: "https://media.example/live.m3u8?signature=" + strings.Repeat("a", 16<<10),
		Headers: map[string]string{
			"Authorization": "Bearer " + strings.Repeat("b", 4<<10),
			"Cookie":        "provider=" + strings.Repeat("c", 4<<10),
		},
	}
	handle, err := issuer.Issue(ticket)
	if err != nil {
		t.Fatalf("Issue() rejected bounded provider HLS ticket: %v", err)
	}
	if _, err := issuer.Open(handle, ticket.Subject); err != nil {
		t.Fatalf("Open() rejected bounded provider HLS ticket: %v", err)
	}
	const maximumManifestFanout = 2_048
	if maximumTicketsPerSubject < 4*maximumManifestFanout || maximumTickets < 8*maximumTicketsPerSubject {
		t.Fatalf("ticket count ceilings do not preserve bounded HLS fanout: per-subject=%d global=%d", maximumTicketsPerSubject, maximumTickets)
	}
	typicalChild := StreamTicket{Subject: "session", URL: "https://media.example/segment-00001.ts?sig=short", MediaID: "live-1"}
	if streamTicketStorageBytes(typicalChild)*4*maximumManifestFanout > maximumTicketBytesPerSubject {
		t.Fatal("ordinary HLS child tickets do not fit within the per-viewer byte ceiling")
	}
}

func TestTicketIssuerExpiryHeapReclaimsAndRevokesWithoutTombstones(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	issuer.max = 3
	issuer.maxPerSubject = 3
	handles := make([]string, 0, 3)
	for index := 0; index < 3; index++ {
		handle, err := issuer.Issue(StreamTicket{
			Subject: "session", URL: fmt.Sprintf("https://media.example/%d.ts", index), MediaID: fmt.Sprint(index),
			ExpiresAt: now.Add(time.Duration(index+1) * time.Minute),
		})
		if err != nil {
			t.Fatalf("Issue(%d): %v", index, err)
		}
		handles = append(handles, handle)
	}
	now = now.Add(90 * time.Second)
	replacement, err := issuer.Issue(StreamTicket{Subject: "other", URL: "https://media.example/new.ts", MediaID: "new", ExpiresAt: now.Add(time.Hour)})
	if err != nil {
		t.Fatalf("Issue() did not reclaim the earliest expiry: %v", err)
	}
	if _, err := issuer.Open(handles[0], "session"); err == nil {
		t.Fatal("expired ticket remained open after heap cleanup")
	}
	if len(issuer.tickets) != 3 || len(issuer.expiries) != 3 {
		t.Fatalf("issuer structures diverged after cleanup: tickets=%d expiries=%d", len(issuer.tickets), len(issuer.expiries))
	}
	issuer.RevokeSubject("other")
	if _, err := issuer.Open(replacement, "other"); err == nil {
		t.Fatal("revoked replacement remained open")
	}
	if len(issuer.tickets) != 2 || len(issuer.expiries) != 2 {
		t.Fatalf("revocation left heap tombstones: tickets=%d expiries=%d", len(issuer.tickets), len(issuer.expiries))
	}
}

func TestTicketIssuerBackgroundCleanupReclaimsExpiredSecretStorage(t *testing.T) {
	start := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	var clock atomic.Int64
	clock.Store(start.UnixNano())
	issuer, err := newTicketIssuer(
		bytes.Repeat([]byte{0x6b}, 32),
		func() time.Time { return time.Unix(0, clock.Load()).UTC() },
		2*time.Millisecond,
	)
	if err != nil {
		t.Fatalf("newTicketIssuer() error = %v", err)
	}
	t.Cleanup(issuer.Close)

	const secret = "expiration-cleanup-secret-marker"
	handle, err := issuer.Issue(StreamTicket{
		Subject: "idle-session", MediaID: "secret-stream",
		URL:       "https://media.example/live.m3u8?access_token=" + secret,
		Headers:   map[string]string{"Authorization": "Bearer " + secret, "Cookie": "provider=" + secret},
		ExpiresAt: start.Add(time.Minute),
	})
	if err != nil {
		t.Fatalf("Issue() error = %v", err)
	}
	issuer.mu.RLock()
	record := issuer.tickets[handle]
	if record == nil || !strings.Contains(record.ticket.URL, secret) || record.ticket.Headers["Authorization"] != "Bearer "+secret {
		issuer.mu.RUnlock()
		t.Fatal("test precondition failed: secret-bearing ticket was not retained")
	}
	issuer.mu.RUnlock()
	record = nil

	// No Issue or Open call follows this clock advance. The background sweep is
	// solely responsible for dropping every reference and byte-accounting entry.
	clock.Store(start.Add(time.Minute).UnixNano())
	deadline := time.NewTimer(2 * time.Second)
	defer deadline.Stop()
	poll := time.NewTicker(time.Millisecond)
	defer poll.Stop()
	for {
		issuer.mu.RLock()
		reclaimed := len(issuer.tickets) == 0 && len(issuer.byKey) == 0 && len(issuer.bySubject) == 0 &&
			len(issuer.expiries) == 0 && issuer.bytes == 0 && len(issuer.bytesBySubject) == 0
		ticketCount, expiryCount, byteCount := len(issuer.tickets), len(issuer.expiries), issuer.bytes
		issuer.mu.RUnlock()
		if reclaimed {
			break
		}
		select {
		case <-poll.C:
		case <-deadline.C:
			t.Fatalf("background cleanup retained expired storage: tickets=%d expiries=%d bytes=%d", ticketCount, expiryCount, byteCount)
		}
	}
}

func TestTicketIssuerCloseIsConcurrentAndIdempotent(t *testing.T) {
	issuer, err := newTicketIssuer(bytes.Repeat([]byte{0x7c}, 32), time.Now, time.Millisecond)
	if err != nil {
		t.Fatalf("newTicketIssuer() error = %v", err)
	}
	t.Cleanup(issuer.Close)
	if _, err := issuer.Issue(StreamTicket{
		Subject: "session", URL: "https://media.example/live.m3u8?token=secret", MediaID: "live",
		Headers: map[string]string{"Authorization": "Bearer secret"}, ExpiresAt: time.Now().Add(time.Hour),
	}); err != nil {
		t.Fatalf("Issue() error = %v", err)
	}

	const closerCount = 8
	var closers sync.WaitGroup
	closers.Add(closerCount)
	for range closerCount {
		go func() {
			defer closers.Done()
			issuer.Close()
		}()
	}
	closed := make(chan struct{})
	go func() {
		closers.Wait()
		close(closed)
	}()
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("concurrent Close calls did not finish")
	}
	select {
	case <-issuer.cleanupDone:
	default:
		t.Fatal("Close returned before the cleanup worker stopped")
	}

	issuer.mu.RLock()
	released := issuer.closed && len(issuer.tickets) == 0 && len(issuer.byKey) == 0 && len(issuer.bySubject) == 0 &&
		len(issuer.expiries) == 0 && issuer.bytes == 0 && len(issuer.bytesBySubject) == 0 && len(issuer.key) == 0
	issuer.mu.RUnlock()
	if !released {
		t.Fatal("Close did not release all issuer-owned secret storage")
	}
	if _, err := issuer.Issue(StreamTicket{
		Subject: "session", URL: "https://media.example/after-close.ts", MediaID: "closed", ExpiresAt: time.Now().Add(time.Hour),
	}); err == nil || !strings.Contains(err.Error(), "closed") {
		t.Fatalf("Issue() after Close error = %v, want closed issuer", err)
	}
}

func TestTicketIssuerBindsHandlesToSubjectAndRevokesThem(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	ticket := StreamTicket{
		Subject: "session-a", URL: "https://media.example/live.m3u8", MediaID: "live-1",
		Headers: map[string]string{"Authorization": "Bearer provider-token"}, ExpiresAt: now.Add(time.Hour),
	}
	handle, err := issuer.Issue(ticket)
	if err != nil {
		t.Fatalf("Issue() error = %v", err)
	}
	opened, err := issuer.Open(handle, "session-a")
	if err != nil || opened.URL != ticket.URL {
		t.Fatalf("Open() = %+v, %v", opened, err)
	}
	if _, err := issuer.Open(handle, "session-b"); err == nil {
		t.Fatal("a different session opened a subject-bound ticket")
	}
	issuer.RevokeSubject("session-a")
	if _, err := issuer.Open(handle, "session-a"); err == nil {
		t.Fatal("revoked ticket remained usable")
	}
}

func TestTicketIssuerDeduplicatesOnlyEquivalentTickets(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	base := StreamTicket{
		Subject: "session-a", URL: "https://media.example/live.m3u8", MediaID: "live-1",
		Headers: map[string]string{"Authorization": "Bearer one", "X-Device": "web"}, ExpiresAt: now.Add(time.Hour),
	}
	first, err := issuer.Issue(base)
	if err != nil {
		t.Fatalf("first Issue() error = %v", err)
	}
	second, err := issuer.Issue(base)
	if err != nil {
		t.Fatalf("second Issue() error = %v", err)
	}
	if first != second || len(issuer.tickets) != 1 {
		t.Fatalf("equivalent tickets were not deduplicated: first=%q second=%q count=%d", first, second, len(issuer.tickets))
	}

	changed := base
	changed.Headers = map[string]string{"Authorization": "Bearer two", "X-Device": "web"}
	third, err := issuer.Issue(changed)
	if err != nil {
		t.Fatalf("changed Issue() error = %v", err)
	}
	if third == first {
		t.Fatal("ticket with different credentials reused the old handle")
	}
	changed = base
	changed.Subject = "session-b"
	fourth, err := issuer.Issue(changed)
	if err != nil {
		t.Fatalf("different-subject Issue() error = %v", err)
	}
	if fourth == first {
		t.Fatal("ticket with a different subject reused the old handle")
	}
}

func TestTicketIssuerKeyEncodingIsUnambiguousAndDeterministic(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	base := StreamTicket{
		Subject: "session", URL: "https://media.example/live.m3u8", MediaID: "live-1",
		CredentialOrigin: "https://media.example", ExpiresAt: now.Add(time.Hour),
	}

	t.Run("embedded delimiter across subject and media ID", func(t *testing.T) {
		issuer := newDeterministicTicketIssuer(t, &now)
		first := base
		first.Subject, first.MediaID = "a", "b\x00c"
		second := base
		second.Subject, second.MediaID = "a\x00b", "c"

		firstHandle, err := issuer.Issue(first)
		if err != nil {
			t.Fatalf("first Issue() error = %v", err)
		}
		secondHandle, err := issuer.Issue(second)
		if err != nil {
			t.Fatalf("second Issue() error = %v", err)
		}
		if firstHandle == secondHandle {
			t.Fatal("distinct subject/media fields collided in the ticket key")
		}
		if _, err := issuer.Open(firstHandle, first.Subject); err != nil {
			t.Fatalf("Open(first) error = %v", err)
		}
		if _, err := issuer.Open(secondHandle, second.Subject); err != nil {
			t.Fatalf("Open(second) error = %v", err)
		}
	})

	t.Run("embedded delimiter across header fields", func(t *testing.T) {
		issuer := newDeterministicTicketIssuer(t, &now)
		first := base
		first.Headers = map[string]string{"A": "x\x00b\x00y"}
		second := base
		second.Headers = map[string]string{"A": "x", "B": "y"}

		firstHandle, err := issuer.Issue(first)
		if err != nil {
			t.Fatalf("first Issue() error = %v", err)
		}
		secondHandle, err := issuer.Issue(second)
		if err != nil {
			t.Fatalf("second Issue() error = %v", err)
		}
		if firstHandle == secondHandle {
			t.Fatal("distinct header fields collided in the ticket key")
		}
	})

	t.Run("header case cannot change deterministic order", func(t *testing.T) {
		issuer := newDeterministicTicketIssuer(t, &now)
		first := base
		first.Headers = map[string]string{"X-B": "two", "x-a": "one"}
		second := base
		second.Headers = map[string]string{"x-b": "two", "X-A": "one"}

		firstHandle, err := issuer.Issue(first)
		if err != nil {
			t.Fatalf("first Issue() error = %v", err)
		}
		secondHandle, err := issuer.Issue(second)
		if err != nil {
			t.Fatalf("second Issue() error = %v", err)
		}
		if firstHandle != secondHandle {
			t.Fatal("case-equivalent headers produced different ticket keys")
		}
	})
}

func TestTicketIssuerEnforcesExpiry(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	if _, err := issuer.Issue(StreamTicket{Subject: "session", URL: "https://media.example/a.ts", MediaID: "a", ExpiresAt: now}); err == nil {
		t.Fatal("Issue() accepted an already-expired ticket")
	}
	if _, err := issuer.Issue(StreamTicket{Subject: "session", URL: "https://media.example/a.ts", MediaID: "a", ExpiresAt: now.Add(25 * time.Hour)}); err == nil {
		t.Fatal("Issue() accepted an excessively long-lived ticket")
	}

	handle, err := issuer.Issue(StreamTicket{Subject: "session", URL: "https://media.example/a.ts", MediaID: "a", ExpiresAt: now.Add(time.Minute)})
	if err != nil {
		t.Fatalf("Issue() error = %v", err)
	}
	now = now.Add(time.Minute)
	if _, err := issuer.Open(handle, "session"); err == nil {
		t.Fatal("Open() accepted a ticket at its expiry boundary")
	}
}

func TestTicketIssuerEnforcesGlobalAndPerSubjectLimits(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)

	t.Run("global", func(t *testing.T) {
		issuer := newDeterministicTicketIssuer(t, &now)
		issuer.max = 1
		issuer.maxPerSubject = 10
		if _, err := issuer.Issue(StreamTicket{Subject: "session-a", URL: "https://media.example/a.ts", MediaID: "a", ExpiresAt: now.Add(time.Hour)}); err != nil {
			t.Fatalf("first Issue() error = %v", err)
		}
		if _, err := issuer.Issue(StreamTicket{Subject: "session-b", URL: "https://media.example/b.ts", MediaID: "b", ExpiresAt: now.Add(time.Hour)}); err == nil || !strings.Contains(err.Error(), "capacity") {
			t.Fatalf("second Issue() error = %v, want capacity error", err)
		}
	})

	t.Run("per subject", func(t *testing.T) {
		issuer := newDeterministicTicketIssuer(t, &now)
		issuer.max = 10
		issuer.maxPerSubject = 1
		if _, err := issuer.Issue(StreamTicket{Subject: "session-a", URL: "https://media.example/a.ts", MediaID: "a", ExpiresAt: now.Add(time.Hour)}); err != nil {
			t.Fatalf("first Issue() error = %v", err)
		}
		if _, err := issuer.Issue(StreamTicket{Subject: "session-a", URL: "https://media.example/b.ts", MediaID: "b", ExpiresAt: now.Add(time.Hour)}); err == nil || !strings.Contains(err.Error(), "subject capacity") {
			t.Fatalf("same-subject Issue() error = %v, want subject capacity error", err)
		}
		if _, err := issuer.Issue(StreamTicket{Subject: "session-b", URL: "https://media.example/c.ts", MediaID: "c", ExpiresAt: now.Add(time.Hour)}); err != nil {
			t.Fatalf("other-subject Issue() error = %v", err)
		}
	})

	t.Run("expired entries are reclaimed", func(t *testing.T) {
		localNow := now
		issuer := newDeterministicTicketIssuer(t, &localNow)
		issuer.max = 1
		issuer.maxPerSubject = 1
		if _, err := issuer.Issue(StreamTicket{Subject: "session-a", URL: "https://media.example/a.ts", MediaID: "a", ExpiresAt: localNow.Add(time.Minute)}); err != nil {
			t.Fatalf("first Issue() error = %v", err)
		}
		localNow = localNow.Add(2 * time.Minute)
		if _, err := issuer.Issue(StreamTicket{Subject: "session-b", URL: "https://media.example/b.ts", MediaID: "b", ExpiresAt: localNow.Add(time.Minute)}); err != nil {
			t.Fatalf("Issue() did not reclaim expired capacity: %v", err)
		}
	})
}

func TestTicketIssuerOwnsStoredAndReturnedHeaders(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	issuer := newDeterministicTicketIssuer(t, &now)
	headers := map[string]string{"Authorization": "Bearer original"}
	handle, err := issuer.Issue(StreamTicket{
		Subject: "session", URL: "https://media.example/a.ts", MediaID: "a",
		Headers: headers, ExpiresAt: now.Add(time.Hour),
	})
	if err != nil {
		t.Fatal(err)
	}
	headers["Authorization"] = "Bearer mutated-input"
	headers["X-Unbounded"] = strings.Repeat("x", maximumTicketHeaderValueBytes+1)

	opened, err := issuer.Open(handle, "session")
	if err != nil {
		t.Fatal(err)
	}
	if opened.Headers["Authorization"] != "Bearer original" || opened.Headers["X-Unbounded"] != "" {
		t.Fatalf("input map mutated stored headers: %#v", opened.Headers)
	}
	opened.Headers["Authorization"] = "Bearer mutated-output"
	openedAgain, err := issuer.Open(handle, "session")
	if err != nil {
		t.Fatal(err)
	}
	if openedAgain.Headers["Authorization"] != "Bearer original" {
		t.Fatalf("Open returned the stored map by reference: %#v", openedAgain.Headers)
	}
}

func TestTicketIssuerEnforcesAndReclaimsByteBudgets(t *testing.T) {
	now := time.Date(2026, time.September, 3, 12, 0, 0, 0, time.UTC)
	base := StreamTicket{
		Subject: "session-a", URL: "https://media.example/a.ts", MediaID: "a",
		CredentialOrigin: "https://media.example", ExpiresAt: now.Add(time.Minute),
	}
	weight := streamTicketStorageBytes(base)

	t.Run("per subject", func(t *testing.T) {
		issuer := newDeterministicTicketIssuer(t, &now)
		issuer.maxBytes = weight * 10
		issuer.maxBytesPerSubject = weight
		if _, err := issuer.Issue(base); err != nil {
			t.Fatal(err)
		}
		second := base
		second.URL = "https://media.example/b.ts"
		second.MediaID = "b"
		if _, err := issuer.Issue(second); err == nil || !strings.Contains(err.Error(), "subject byte capacity") {
			t.Fatalf("second Issue() error = %v, want subject byte capacity", err)
		}
	})

	t.Run("global and expiry reclamation", func(t *testing.T) {
		localNow := now
		issuer := newDeterministicTicketIssuer(t, &localNow)
		issuer.maxBytes = weight
		issuer.maxBytesPerSubject = weight * 10
		if _, err := issuer.Issue(base); err != nil {
			t.Fatal(err)
		}
		second := base
		second.Subject = "session-b"
		second.URL = "https://media.example/b.ts"
		second.MediaID = "b"
		if _, err := issuer.Issue(second); err == nil || !strings.Contains(err.Error(), "byte capacity") {
			t.Fatalf("second Issue() error = %v, want global byte capacity", err)
		}
		localNow = localNow.Add(2 * time.Minute)
		second.ExpiresAt = localNow.Add(time.Minute)
		if _, err := issuer.Issue(second); err != nil {
			t.Fatalf("expired byte capacity was not reclaimed: %v", err)
		}
		if issuer.bytes != streamTicketStorageBytes(second) || issuer.bytesBySubject["session-a"] != 0 {
			t.Fatalf("byte accounting after reclaim = total %d, subjects %#v", issuer.bytes, issuer.bytesBySubject)
		}
		issuer.RevokeSubject("session-b")
		if issuer.bytes != 0 || len(issuer.bytesBySubject) != 0 {
			t.Fatalf("byte accounting after revoke = total %d, subjects %#v", issuer.bytes, issuer.bytesBySubject)
		}
	})
}
