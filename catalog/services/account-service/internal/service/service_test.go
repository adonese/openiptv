package service

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"openiptv.local/account-service/internal/cryptobox"
	"openiptv.local/account-service/internal/model"
	"openiptv.local/account-service/internal/store"
)

type memoryStore struct {
	mu          sync.Mutex
	users       map[string]bool
	rows        map[string]model.ProviderRecord
	idempotency map[string]memoryIdempotency
}

type memoryIdempotency struct {
	version  int16
	keyID    string
	mac      string
	response model.ProviderRecord
}

func newMemoryStore() *memoryStore {
	return &memoryStore{users: map[string]bool{}, rows: map[string]model.ProviderRecord{}, idempotency: map[string]memoryIdempotency{}}
}
func (m *memoryStore) Ping(context.Context) error { return nil }
func (m *memoryStore) UpsertUser(_ context.Context, p model.Principal) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.users[p.Subject] = true
	return nil
}
func (m *memoryStore) CountProviders(_ context.Context, sub string) (int, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	n := 0
	for _, r := range m.rows {
		if r.Subject == sub {
			n++
		}
	}
	return n, nil
}
func (m *memoryStore) ListProviders(_ context.Context, sub string) ([]model.ProviderRecord, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []model.ProviderRecord
	for _, r := range m.rows {
		if r.Subject == sub {
			out = append(out, r)
		}
	}
	return out, nil
}
func (m *memoryStore) GetProvider(_ context.Context, sub, id string) (model.ProviderRecord, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	r, ok := m.rows[id]
	if !ok || r.Subject != sub {
		return model.ProviderRecord{}, store.ErrNotFound
	}
	return r, nil
}
func (m *memoryStore) CreateProvider(_ context.Context, r model.ProviderRecord) (model.ProviderRecord, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	r.Revision = 1
	r.CreatedAt = time.Now()
	r.UpdatedAt = r.CreatedAt
	m.rows[r.ID] = r
	return r, nil
}
func (m *memoryStore) CreateProviderIdempotent(_ context.Context, r model.ProviderRecord, key string, fingerprints store.IdempotencyFingerprints, max int) (model.ProviderRecord, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	scopeKey := r.Subject + "\x00" + key
	if entry, ok := m.idempotency[scopeKey]; ok {
		expected, available := fingerprints.MACByKeyID[entry.keyID]
		if !available || entry.version != fingerprints.Version {
			return model.ProviderRecord{}, false, store.ErrIdempotencyResultUnavailable
		}
		if entry.mac != expected {
			return model.ProviderRecord{}, false, store.ErrIdempotencyConflict
		}
		return entry.response, true, nil
	}
	count := 0
	for _, row := range m.rows {
		if row.Subject == r.Subject {
			count++
		}
	}
	if count >= max {
		return model.ProviderRecord{}, false, store.ErrQuota
	}
	r.Revision = 1
	r.CreatedAt = time.Now()
	r.UpdatedAt = r.CreatedAt
	m.rows[r.ID] = r
	response := r
	response.SecretEnvelope = nil
	m.idempotency[scopeKey] = memoryIdempotency{
		version:  fingerprints.Version,
		keyID:    fingerprints.ActiveKeyID,
		mac:      fingerprints.MACByKeyID[fingerprints.ActiveKeyID],
		response: response,
	}
	return r, false, nil
}
func (m *memoryStore) UpdateProvider(_ context.Context, r model.ProviderRecord, expected int64) (model.ProviderRecord, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	old, ok := m.rows[r.ID]
	if !ok || old.Subject != r.Subject {
		return model.ProviderRecord{}, store.ErrNotFound
	}
	if old.Revision != expected {
		return model.ProviderRecord{}, store.ErrConflict
	}
	r.Revision = old.Revision + 1
	r.CreatedAt = old.CreatedAt
	r.UpdatedAt = time.Now()
	m.rows[r.ID] = r
	return r, nil
}
func (m *memoryStore) ReplaceEnvelope(_ context.Context, sub, id string, revision int64, env []byte) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	r, ok := m.rows[id]
	if ok && r.Subject == sub && r.Revision == revision {
		r.SecretEnvelope = env
		m.rows[id] = r
	}
	return nil
}
func (m *memoryStore) DeleteProvider(_ context.Context, sub, id string, expected int64) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	r, ok := m.rows[id]
	if !ok || r.Subject != sub {
		return store.ErrNotFound
	}
	if r.Revision != expected {
		return store.ErrConflict
	}
	delete(m.rows, id)
	return nil
}
func TestProviderOwnershipAndEncryption(t *testing.T) {
	ctx := context.Background()
	db := newMemoryStore()
	key := make([]byte, 32)
	_, _ = rand.Read(key)
	raw, _ := json.Marshal(map[string]string{"k1": base64.StdEncoding.EncodeToString(key)})
	ring, err := cryptobox.ParseKeyRing(string(raw), "k1")
	if err != nil {
		t.Fatal(err)
	}
	idemRing, err := cryptobox.ParseHMACKeyRing(string(raw), "k1")
	if err != nil {
		t.Fatal(err)
	}
	svc := New(db, ring, Options{MaxProvidersPerAccount: 2, IdempotencyKeys: idemRing})
	_ = db.UpsertUser(ctx, model.Principal{Subject: "alice"})
	_ = db.UpsertUser(ctx, model.Principal{Subject: "bob"})
	created, err := svc.Create(ctx, "alice", "Home", "xtream", model.ProviderSecret{Endpoint: "https://iptv.example", Username: "alice-user", Password: "top-secret"})
	if err != nil {
		t.Fatal(err)
	}
	for _, r := range db.rows {
		if strings.Contains(string(r.SecretEnvelope), "top-secret") {
			t.Fatal("plaintext secret reached storage")
		}
	}
	if _, err = svc.Get(ctx, "bob", created.ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("cross-account read err=%v", err)
	}
	if _, err = svc.Update(ctx, "bob", created.ID, "Changed", "xtream", model.ProviderSecret{
		Endpoint: "https://other.example", Username: "bob-user", Password: "other-secret",
	}, created.Revision, false); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("cross-account update err=%v", err)
	}
	if err = svc.Delete(ctx, "bob", created.ID, created.Revision); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("cross-account delete err=%v", err)
	}
	list, err := svc.List(ctx, "bob")
	if err != nil || len(list) != 0 {
		t.Fatalf("bob list=%v err=%v", list, err)
	}
	got, err := svc.Get(ctx, "alice", created.ID)
	if err != nil || got.Secret.Password != "top-secret" {
		t.Fatalf("got=%+v err=%v", got, err)
	}
}

func TestIdempotentCatalogServerCreateIsSubjectScoped(t *testing.T) {
	ctx := context.Background()
	db := newMemoryStore()
	key := make([]byte, 32)
	_, _ = rand.Read(key)
	raw, _ := json.Marshal(map[string]string{"k1": base64.StdEncoding.EncodeToString(key)})
	ring, err := cryptobox.ParseKeyRing(string(raw), "k1")
	if err != nil {
		t.Fatal(err)
	}
	idemRing, err := cryptobox.ParseHMACKeyRing(string(raw), "k1")
	if err != nil {
		t.Fatal(err)
	}
	svc := New(db, ring, Options{MaxProvidersPerAccount: 2, IdempotencyKeys: idemRing})
	for _, sub := range []string{"alice", "bob"} {
		_ = db.UpsertUser(ctx, model.Principal{Subject: sub})
	}
	idempotencyKey := "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	secret := model.ProviderSecret{
		Endpoint: " https://catalog.example.test/v1 ",
		Extra: map[string]string{
			"access_token":    "provider-secret-token",
			"header.X-Tenant": "living-room",
		},
	}
	first, replay, err := svc.CreateIdempotent(ctx, "alice", idempotencyKey, "Home catalog", "catalog_server", secret)
	if err != nil || replay {
		t.Fatalf("first create replay=%v err=%v", replay, err)
	}
	ledger := db.idempotency["alice\x00"+idempotencyKey]
	canonical, err := json.Marshal(struct {
		DisplayName   string               `json:"display_name"`
		Kind          string               `json:"kind"`
		Configuration model.ProviderSecret `json:"configuration"`
	}{DisplayName: "Home catalog", Kind: "catalog_server", Configuration: model.ProviderSecret{
		Endpoint: "https://catalog.example.test/v1",
		Extra: map[string]string{
			"access_token":    "provider-secret-token",
			"header.X-Tenant": "living-room",
		},
	}})
	if err != nil {
		t.Fatal(err)
	}
	unkeyed := sha256.Sum256(canonical)
	if ledger.mac == hex.EncodeToString(unkeyed[:]) {
		t.Fatal("idempotency ledger stored an offline-guessable unkeyed request hash")
	}
	if ledger.mac == "" || len(ledger.response.SecretEnvelope) != 0 {
		t.Fatal("idempotency ledger did not retain only keyed fingerprint and non-secret metadata")
	}
	second, replay, err := svc.CreateIdempotent(ctx, "alice", idempotencyKey, "Home catalog", "catalog_server", secret)
	if err != nil || !replay || second.ID != first.ID || second.Revision != first.Revision {
		t.Fatalf("replay=%+v replayFlag=%v err=%v", second, replay, err)
	}
	if second.Secret.Endpoint != "https://catalog.example.test/v1" || second.Secret.Extra["access_token"] != "provider-secret-token" {
		t.Fatalf("catalog configuration was not preserved: %+v", second.Secret)
	}
	row := db.rows[first.ID]
	row.DisplayName = "Portal edit after response loss"
	row.Revision++
	row.UpdatedAt = row.UpdatedAt.Add(time.Minute)
	db.rows[first.ID] = row
	afterEdit, replay, err := svc.CreateIdempotent(ctx, "alice", idempotencyKey, "Home catalog", "catalog_server", secret)
	if err != nil || !replay || !reflect.DeepEqual(afterEdit, first) {
		t.Fatalf("post-edit replay changed original response: got=%+v want=%+v replay=%v err=%v", afterEdit, first, replay, err)
	}
	delete(db.rows, first.ID)
	afterDelete, replay, err := svc.CreateIdempotent(ctx, "alice", idempotencyKey, "Home catalog", "catalog_server", secret)
	if err != nil || !replay || !reflect.DeepEqual(afterDelete, first) {
		t.Fatalf("post-delete replay changed original response: got=%+v want=%+v replay=%v err=%v", afterDelete, first, replay, err)
	}
	if _, _, err = svc.CreateIdempotent(ctx, "alice", idempotencyKey, "Different", "catalog_server", secret); !errors.Is(err, store.ErrIdempotencyConflict) {
		t.Fatalf("same key with a different request err=%v", err)
	}
	bob, replay, err := svc.CreateIdempotent(ctx, "bob", idempotencyKey, "Home catalog", "catalog_server", secret)
	if err != nil || replay || bob.ID == first.ID {
		t.Fatalf("subject scoped create bob=%+v replay=%v err=%v", bob, replay, err)
	}
	for _, row := range db.rows {
		if strings.Contains(string(row.SecretEnvelope), "provider-secret-token") {
			t.Fatal("catalog access token reached storage in plaintext")
		}
	}
}

func TestIdempotencyHMACKeyRotationFailsClosed(t *testing.T) {
	ctx := context.Background()
	db := newMemoryStore()
	credentialRaw := testRingJSON(t, map[string][]byte{"credential": testRandomKey(t)})
	credentialRing, err := cryptobox.ParseKeyRing(credentialRaw, "credential")
	if err != nil {
		t.Fatal(err)
	}
	oldKey, newKey := testRandomKey(t), testRandomKey(t)
	oldRing, err := cryptobox.ParseHMACKeyRing(testRingJSON(t, map[string][]byte{"old": oldKey}), "old")
	if err != nil {
		t.Fatal(err)
	}
	retainedRing, err := cryptobox.ParseHMACKeyRing(testRingJSON(t, map[string][]byte{"old": oldKey, "new": newKey}), "new")
	if err != nil {
		t.Fatal(err)
	}
	retiredRing, err := cryptobox.ParseHMACKeyRing(testRingJSON(t, map[string][]byte{"new": newKey}), "new")
	if err != nil {
		t.Fatal(err)
	}
	_ = db.UpsertUser(ctx, model.Principal{Subject: "alice"})
	key := "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	secret := model.ProviderSecret{Endpoint: "https://catalog.example.test/v1", Password: "secret"}
	oldService := New(db, credentialRing, Options{MaxProvidersPerAccount: 2, IdempotencyKeys: oldRing})
	first, replay, err := oldService.CreateIdempotent(ctx, "alice", key, "Home", "catalog_server", secret)
	if err != nil || replay {
		t.Fatalf("initial create replay=%v err=%v", replay, err)
	}
	rotatedService := New(db, credentialRing, Options{MaxProvidersPerAccount: 2, IdempotencyKeys: retainedRing})
	got, replay, err := rotatedService.CreateIdempotent(ctx, "alice", key, "Home", "catalog_server", secret)
	if err != nil || !replay || !reflect.DeepEqual(got, first) {
		t.Fatalf("retained-key replay got=%+v replay=%v err=%v", got, replay, err)
	}
	retiredService := New(db, credentialRing, Options{MaxProvidersPerAccount: 2, IdempotencyKeys: retiredRing})
	if _, _, err = retiredService.CreateIdempotent(ctx, "alice", key, "Home", "catalog_server", secret); !errors.Is(err, store.ErrIdempotencyResultUnavailable) {
		t.Fatalf("missing historical HMAC key err=%v", err)
	}
}

func testRandomKey(t *testing.T) []byte {
	t.Helper()
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		t.Fatal(err)
	}
	return key
}

func testRingJSON(t *testing.T, keys map[string][]byte) string {
	t.Helper()
	encoded := make(map[string]string, len(keys))
	for id, key := range keys {
		encoded[id] = base64.StdEncoding.EncodeToString(key)
	}
	raw, err := json.Marshal(encoded)
	if err != nil {
		t.Fatal(err)
	}
	return string(raw)
}

func TestCreateIdempotencyKeyValidationAndQuotaReplay(t *testing.T) {
	ctx := context.Background()
	db := newMemoryStore()
	key := make([]byte, 32)
	_, _ = rand.Read(key)
	raw, _ := json.Marshal(map[string]string{"k1": base64.StdEncoding.EncodeToString(key)})
	ring, err := cryptobox.ParseKeyRing(string(raw), "k1")
	if err != nil {
		t.Fatal(err)
	}
	idemRing, err := cryptobox.ParseHMACKeyRing(string(raw), "k1")
	if err != nil {
		t.Fatal(err)
	}
	svc := New(db, ring, Options{MaxProvidersPerAccount: 1, IdempotencyKeys: idemRing})
	_ = db.UpsertUser(ctx, model.Principal{Subject: "alice"})
	secret := model.ProviderSecret{Endpoint: "https://iptv.example.test"}
	if _, _, err = svc.CreateIdempotent(ctx, "alice", "not-a-uuid", "One", "m3u", secret); !errors.Is(err, ErrInvalidIdempotencyKey) {
		t.Fatalf("invalid key err=%v", err)
	}
	if _, _, err = svc.CreateIdempotent(ctx, "alice", " bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "One", "m3u", secret); !errors.Is(err, ErrInvalidIdempotencyKey) {
		t.Fatalf("non-canonical whitespace key err=%v", err)
	}
	badExtra := model.ProviderSecret{Endpoint: "https://iptv.example.test", Extra: map[string]string{"header.X-Test": "safe\r\ninjected"}}
	if _, _, err = svc.CreateIdempotent(ctx, "alice", "53e9ce10-eb00-4eeb-badf-fd163656aff3", "One", "catalog_server", badExtra); !errors.Is(err, ErrInvalid) {
		t.Fatalf("unsafe custom header metadata err=%v", err)
	}
	idempotencyKey := "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
	first, replay, err := svc.CreateIdempotent(ctx, "alice", idempotencyKey, "One", "m3u", secret)
	if err != nil || replay {
		t.Fatalf("first=%+v replay=%v err=%v", first, replay, err)
	}
	if _, replay, err = svc.CreateIdempotent(ctx, "alice", idempotencyKey, "One", "m3u", secret); err != nil || !replay {
		t.Fatalf("quota-safe replay replay=%v err=%v", replay, err)
	}
	if _, _, err = svc.CreateIdempotent(ctx, "alice", "53e9ce10-eb00-4eeb-badf-fd163656aff3", "Two", "m3u", secret); !errors.Is(err, ErrQuota) {
		t.Fatalf("quota err=%v", err)
	}
}
