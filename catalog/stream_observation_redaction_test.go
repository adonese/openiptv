package main

import (
	"bytes"
	"encoding/json"
	"log"
	"strings"
	"testing"
	"time"
)

func TestStreamObservationURLRedaction(t *testing.T) {
	for _, raw := range []string{
		"https://alice:private-password@host.example/live/alice/private-password/123.ts?username=alice&password=private-password&quality=hd",
		"https://host.example/movie/alice/private-password/123.mkv",
		"https://host.example/series/alice/private-password/123.mp4",
		"https://host.example/timeshift/alice/private-password/60/2026-11-08/123.ts",
		"https://host.example/LIVE/alice/private-password/123.ts?USERNAME=alice&PASSWORD=private-password",
		"https://host.example/l%69ve/alice%2Fextra/private-password%2Fextra/123.ts?%75sername=alice&%70assword=private-password&token=private-token",
		"https://host.example/live/alice",
		"https://host.example/player_api.php?password=private-password;bad&username=alice",
	} {
		redacted := redactStreamObservationURL(raw)
		for _, secret := range []string{"alice", "private-password", "private-token", "extra"} {
			if strings.Contains(redacted, secret) {
				t.Fatalf("credential remains in redacted URL: %q", redacted)
			}
		}
		if !strings.Contains(redacted, "host.example") {
			t.Fatalf("host lost: %q", redacted)
		}
		if strings.Contains(raw, "123.") && !strings.Contains(redacted, "123.") {
			t.Fatalf("stream id lost: %q", redacted)
		}
		if again := redactStreamObservationURL(redacted); again != redacted {
			t.Fatalf("redaction not idempotent: %q -> %q", redacted, again)
		}
	}
	for _, raw := range []string{"", "https://host.example/video/black.ts", "https://host.example/123.ts?quality=hd"} {
		if got := redactStreamObservationURL(raw); got != raw {
			t.Fatalf("safe URL changed: %q", got)
		}
	}
}

func TestStreamObservationRedactionPreservesLiveAirEvidence(t *testing.T) {
	for _, tc := range []struct {
		resolved string
		signal   liveAirSignal
	}{
		{"https://host.example/video/black.ts", liveAirOff},
		{"https://host.example/live/alice/private-password/123.ts", liveAirOn},
		{"https://cdn.example/123.ts", liveAirOn},
	} {
		o := StreamObservation{ContentType: "LIVE", StreamURL: "https://host.example/live/alice/private-password/123.ts", RequestURL: "https://host.example/live/alice/private-password/123.ts", ResolvedURL: tc.resolved, Outcome: "completed", BytesRead: 100}
		redacted := redactStreamObservation(o)
		if classifyLiveAir(redacted) != tc.signal || !liveObservationMatchesStream(redacted, o.StreamURL) {
			t.Fatalf("redaction changed live evidence: %+v", redacted)
		}
		o.RequestURL = "https://host.example/live/alice/private-password/123.m3u8"
		o.ResolvedURL = "https://host.example/video/black.ts"
		if classifyLiveAir(redactStreamObservation(o)) != liveAirUnknown {
			t.Fatal("HLS exemption lost")
		}
	}
}

func TestStreamObservationRedactionBackfillPreservesRetryHashes(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "redaction-observer")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	o := streamObservationFixture(now)
	batch := streamObservationBatch{1, []StreamObservation{o}}
	if _, err := store.RecordStreamObservations(t.Context(), scope, batch, now); err != nil {
		t.Fatal(err)
	}
	var stored, hash, streamKey string
	if err := store.db.QueryRow(`SELECT payload,payload_hash,stream_key FROM stream_observations`).Scan(&stored, &hash, &streamKey); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(stored, "private-password") || strings.Contains(stored, "private-token") {
		t.Fatal("new payload stored credentials")
	}
	// Simulate a legacy row, whose hash is of the original unredacted payload.
	raw, _ := json.Marshal(o)
	if _, err := store.db.Exec(`UPDATE stream_observations SET payload=?`, string(raw)); err != nil {
		t.Fatal(err)
	}
	if n, err := store.redactLegacyStreamObservations(t.Context()); err != nil || n != 1 {
		t.Fatalf("updated=%d err=%v", n, err)
	}
	var afterHash, afterKey string
	if err := store.db.QueryRow(`SELECT payload,payload_hash,stream_key FROM stream_observations`).Scan(&stored, &afterHash, &afterKey); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(stored, "private-password") || strings.Contains(stored, "private-token") || hash != afterHash || streamKey != afterKey {
		t.Fatal("backfill retained credentials or changed hashes")
	}
	if _, err := store.RecordStreamObservations(t.Context(), scope, batch, now); err != nil {
		t.Fatalf("legacy retry failed: %v", err)
	}
	if n, err := store.redactLegacyStreamObservations(t.Context()); err != nil || n != 0 {
		t.Fatalf("backfill repeated: updated=%d err=%v", n, err)
	}
}

func TestStreamObservationRedactionBackfillPassesUndecodableRows(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "redaction-observer")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	bad, legacy := streamObservationFixture(now), streamObservationFixture(now)
	bad.EventID, legacy.EventID = "00000000-0000-0000-0000-0000000000f1", "00000000-0000-0000-0000-0000000000f2"
	if _, err := store.RecordStreamObservations(t.Context(), scope, streamObservationBatch{1, []StreamObservation{bad, legacy}}, now); err != nil {
		t.Fatal(err)
	}
	raw, _ := json.Marshal(legacy)
	if _, err := store.db.Exec(`UPDATE stream_observations SET payload=? WHERE event_id=?`, string(raw), legacy.EventID); err != nil {
		t.Fatal(err)
	}
	// The undecodable row sorts first, so a stuck cursor would never reach the legacy one.
	if _, err := store.db.Exec(`UPDATE stream_observations SET payload='{' WHERE event_id=?`, bad.EventID); err != nil {
		t.Fatal(err)
	}
	previousWriter, previousFlags := log.Writer(), log.Flags()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)
	if n, err := store.redactLegacyStreamObservations(t.Context()); err != nil || n != 1 {
		t.Fatalf("updated=%d err=%v", n, err)
	}
	var stored string
	var complete int
	if err := store.db.QueryRow(`SELECT payload FROM stream_observations WHERE event_id=?`, legacy.EventID).Scan(&stored); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`SELECT complete FROM stream_observation_redaction WHERE id=1`).Scan(&complete); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(stored, "private-password") || complete != 1 {
		t.Fatalf("backfill stopped at an undecodable row: complete=%d", complete)
	}
	if !strings.Contains(output.String(), "event=stream_observation_redact_skipped rows=1") || strings.Contains(output.String(), "{") {
		t.Fatalf("skip log = %q", output.String())
	}
}
