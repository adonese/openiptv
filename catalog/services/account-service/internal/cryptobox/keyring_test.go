package cryptobox

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"testing"
)

func ringJSON(t *testing.T, keys map[string][]byte) string {
	t.Helper()
	m := map[string]string{}
	for id, k := range keys {
		m[id] = base64.StdEncoding.EncodeToString(k)
	}
	b, _ := json.Marshal(m)
	return string(b)
}
func randomKey(t *testing.T) []byte {
	t.Helper()
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		t.Fatal(err)
	}
	return b
}
func TestSealOpenAndAADIsolation(t *testing.T) {
	k := randomKey(t)
	r, err := ParseKeyRing(ringJSON(t, map[string][]byte{"a": k}), "a")
	if err != nil {
		t.Fatal(err)
	}
	plain := []byte(`{"password":"secret"}`)
	enc, err := r.Seal("subject-1", "profile-1", plain)
	if err != nil {
		t.Fatal(err)
	}
	got, rotate, err := r.Open("subject-1", "profile-1", enc)
	if err != nil {
		t.Fatal(err)
	}
	if rotate || !bytes.Equal(got, plain) {
		t.Fatalf("unexpected result rotate=%v got=%s", rotate, got)
	}
	if _, _, err := r.Open("subject-2", "profile-1", enc); err == nil {
		t.Fatal("ciphertext opened for a different subject")
	}
}
func TestOldKeySignalsRotation(t *testing.T) {
	oldKey, newKey := randomKey(t), randomKey(t)
	oldRing, _ := ParseKeyRing(ringJSON(t, map[string][]byte{"old": oldKey}), "old")
	enc, _ := oldRing.Seal("s", "p", []byte("x"))
	newRing, _ := ParseKeyRing(ringJSON(t, map[string][]byte{"old": oldKey, "new": newKey}), "new")
	got, rotate, err := newRing.Open("s", "p", enc)
	if err != nil || string(got) != "x" || !rotate {
		t.Fatalf("got=%q rotate=%v err=%v", got, rotate, err)
	}
}
func TestHMACKeyRingIsDomainBoundAndRotationAware(t *testing.T) {
	oldKey, newKey := randomKey(t), randomKey(t)
	ring, err := ParseHMACKeyRing(ringJSON(t, map[string][]byte{"old": oldKey, "new": newKey}), "new")
	if err != nil {
		t.Fatal(err)
	}
	active, values := ring.Fingerprints("subject-a", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", []byte(`{"password":"secret"}`))
	if active != "new" || len(values) != 2 || len(values["old"]) != 64 || len(values["new"]) != 64 {
		t.Fatalf("active=%q fingerprints=%v", active, values)
	}
	_, differentSubject := ring.Fingerprints("subject-b", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", []byte(`{"password":"secret"}`))
	_, differentRequest := ring.Fingerprints("subject-a", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", []byte(`{"password":"different"}`))
	if values["new"] == differentSubject["new"] || values["new"] == differentRequest["new"] {
		t.Fatal("idempotency fingerprint was not bound to its subject and canonical body")
	}
}
func TestDedicatedHMACKeyMustNotOverlapCredentialKey(t *testing.T) {
	shared := randomKey(t)
	credentials, err := ParseKeyRing(ringJSON(t, map[string][]byte{"credential": shared}), "credential")
	if err != nil {
		t.Fatal(err)
	}
	fingerprints, err := ParseHMACKeyRing(ringJSON(t, map[string][]byte{"fingerprint": shared}), "fingerprint")
	if err != nil {
		t.Fatal(err)
	}
	if !KeyMaterialOverlaps(credentials, fingerprints) {
		t.Fatal("shared key material was not detected")
	}
	separate, err := ParseHMACKeyRing(ringJSON(t, map[string][]byte{"fingerprint": randomKey(t)}), "fingerprint")
	if err != nil {
		t.Fatal(err)
	}
	if KeyMaterialOverlaps(credentials, separate) {
		t.Fatal("independent key material was reported as overlapping")
	}
}

func TestKeyRingRejectsUnsafeKeyID(t *testing.T) {
	if _, err := ParseHMACKeyRing(ringJSON(t, map[string][]byte{"unsafe key": randomKey(t)}), "unsafe key"); err == nil {
		t.Fatal("unsafe key ID was accepted")
	}
}
func TestOpaqueCodecRejectsTampering(t *testing.T) {
	c, err := NewOpaqueCodec(randomKey(t))
	if err != nil {
		t.Fatal(err)
	}
	encoded, err := c.Encode("session", map[string]string{"sub": "u"})
	if err != nil {
		t.Fatal(err)
	}
	last := encoded[len(encoded)-1]
	replacement := byte('A')
	if last == 'A' {
		replacement = 'B'
	}
	tampered := encoded[:len(encoded)-1] + string(replacement)
	var out map[string]string
	if err = c.Decode("session", tampered, &out); err == nil {
		t.Fatal("tampered cookie was accepted")
	}
	if err = c.Decode("different-purpose", encoded, &out); err == nil {
		t.Fatal("cookie opened for a different purpose")
	}
}
