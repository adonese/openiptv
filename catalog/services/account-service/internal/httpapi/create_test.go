package httpapi

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"openiptv.local/account-service/internal/cryptobox"
	"openiptv.local/account-service/internal/model"
	"openiptv.local/account-service/internal/service"
	"openiptv.local/account-service/internal/store"
)

type createTestIdempotency struct {
	version  int16
	keyID    string
	mac      string
	response model.ProviderRecord
}

type createTestStore struct {
	mu          sync.Mutex
	rows        map[string]model.ProviderRecord
	idempotency map[string]createTestIdempotency
}

func newCreateTestStore() *createTestStore {
	return &createTestStore{rows: make(map[string]model.ProviderRecord), idempotency: make(map[string]createTestIdempotency)}
}

func (*createTestStore) Ping(context.Context) error                          { return nil }
func (*createTestStore) UpsertUser(context.Context, model.Principal) error   { return nil }
func (*createTestStore) CountProviders(context.Context, string) (int, error) { return 0, nil }
func (*createTestStore) ListProviders(context.Context, string) ([]model.ProviderRecord, error) {
	return nil, nil
}
func (*createTestStore) GetProvider(context.Context, string, string) (model.ProviderRecord, error) {
	return model.ProviderRecord{}, store.ErrNotFound
}
func (*createTestStore) CreateProvider(context.Context, model.ProviderRecord) (model.ProviderRecord, error) {
	panic("non-idempotent create must not be used by the API")
}
func (s *createTestStore) CreateProviderIdempotent(_ context.Context, record model.ProviderRecord, key string, fingerprints store.IdempotencyFingerprints, max int) (model.ProviderRecord, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	scopeKey := record.Subject + "\x00" + key
	if prior, ok := s.idempotency[scopeKey]; ok {
		expected, available := fingerprints.MACByKeyID[prior.keyID]
		if !available || prior.version != fingerprints.Version {
			return model.ProviderRecord{}, false, store.ErrIdempotencyResultUnavailable
		}
		if prior.mac != expected {
			return model.ProviderRecord{}, false, store.ErrIdempotencyConflict
		}
		return prior.response, true, nil
	}
	count := 0
	for _, row := range s.rows {
		if row.Subject == record.Subject {
			count++
		}
	}
	if count >= max {
		return model.ProviderRecord{}, false, store.ErrQuota
	}
	record.Revision = 1
	record.CreatedAt = time.Date(2026, time.August, 18, 12, 0, 0, 0, time.UTC)
	record.UpdatedAt = record.CreatedAt
	s.rows[record.ID] = record
	response := record
	response.SecretEnvelope = nil
	s.idempotency[scopeKey] = createTestIdempotency{
		version:  fingerprints.Version,
		keyID:    fingerprints.ActiveKeyID,
		mac:      fingerprints.MACByKeyID[fingerprints.ActiveKeyID],
		response: response,
	}
	return record, false, nil
}
func (*createTestStore) UpdateProvider(context.Context, model.ProviderRecord, int64) (model.ProviderRecord, error) {
	return model.ProviderRecord{}, store.ErrNotFound
}
func (*createTestStore) ReplaceEnvelope(context.Context, string, string, int64, []byte) error {
	return nil
}
func (*createTestStore) DeleteProvider(context.Context, string, string, int64) error {
	return store.ErrNotFound
}

func TestAPICreateIdempotencyContractAndCatalogServer(t *testing.T) {
	db := newCreateTestStore()
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		t.Fatal(err)
	}
	keyJSON, err := json.Marshal(map[string]string{"active": base64.StdEncoding.EncodeToString(key)})
	if err != nil {
		t.Fatal(err)
	}
	ring, err := cryptobox.ParseKeyRing(string(keyJSON), "active")
	if err != nil {
		t.Fatal(err)
	}
	idemRing, err := cryptobox.ParseHMACKeyRing(string(keyJSON), "active")
	if err != nil {
		t.Fatal(err)
	}
	server := &Server{
		d: Dependencies{
			Accounts: service.New(db, ring, service.Options{MaxProvidersPerAccount: 3, IdempotencyKeys: idemRing}),
			Logger:   slog.New(slog.NewTextHandler(io.Discard, nil)),
		},
		basePath: "/account",
	}
	principal := model.Principal{Subject: "account-A"}
	idempotencyKey := "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	body := `{"display_name":"Firestick catalog","kind":"catalog_server","configuration":{"endpoint":"https://catalog.example.test/v1","extra":{"access_token":"provider-secret","header.X-Tenant":"home"}}}`

	first := callAPICreate(t, server, principal, idempotencyKey, body)
	if first.Code != http.StatusCreated {
		t.Fatalf("first status=%d body=%s", first.Code, first.Body.String())
	}
	if first.Header().Get("ETag") != `"1"` || first.Header().Get("Location") == "" || first.Header().Get("Location") != "/account/v1/providers/"+providerIDFromBody(t, first.Body.Bytes()) {
		t.Fatalf("first headers=%v", first.Header())
	}
	firstBody := append([]byte(nil), first.Body.Bytes()...)
	providerID := providerIDFromBody(t, firstBody)
	edited := db.rows[providerID]
	edited.DisplayName = "Portal edit after response loss"
	edited.Revision++
	edited.UpdatedAt = edited.UpdatedAt.Add(time.Minute)
	db.rows[providerID] = edited

	replay := callAPICreate(t, server, principal, idempotencyKey, body)
	if replay.Code != http.StatusOK || replay.Header().Get("ETag") != first.Header().Get("ETag") || !bytes.Equal(replay.Body.Bytes(), firstBody) {
		t.Fatalf("replay status=%d headers=%v body=%s", replay.Code, replay.Header(), replay.Body.String())
	}
	if len(db.rows) != 1 {
		t.Fatalf("replay created %d provider rows", len(db.rows))
	}

	conflict := callAPICreate(t, server, principal, idempotencyKey, `{"display_name":"Different","kind":"catalog_server","configuration":{"endpoint":"https://catalog.example.test/v1"}}`)
	if conflict.Code != http.StatusConflict || !bytes.Contains(conflict.Body.Bytes(), []byte(`"code":"idempotency_conflict"`)) {
		t.Fatalf("conflict status=%d body=%s", conflict.Code, conflict.Body.String())
	}
	missing := callAPICreate(t, server, principal, "", body)
	if missing.Code != http.StatusBadRequest || !bytes.Contains(missing.Body.Bytes(), []byte(`"code":"invalid_idempotency_key"`)) {
		t.Fatalf("missing key status=%d body=%s", missing.Code, missing.Body.String())
	}

	var response model.Provider
	if err := json.Unmarshal(firstBody, &response); err != nil {
		t.Fatal(err)
	}
	if response.Kind != "catalog_server" || response.Secret.Extra["access_token"] != "provider-secret" {
		t.Fatalf("catalog provider was not preserved: %+v", response)
	}
	for _, row := range db.rows {
		if bytes.Contains(row.SecretEnvelope, []byte("provider-secret")) {
			t.Fatal("provider access token reached storage in plaintext")
		}
	}
}

func callAPICreate(t *testing.T, server *Server, principal model.Principal, key, body string) *httptest.ResponseRecorder {
	t.Helper()
	request := httptest.NewRequest(http.MethodPost, "/v1/providers", bytes.NewBufferString(body))
	request.Header.Set("Content-Type", "application/json")
	if key != "" {
		request.Header.Set("Idempotency-Key", key)
	}
	response := httptest.NewRecorder()
	server.apiCreate(response, request, principal)
	return response
}

func providerIDFromBody(t *testing.T, body []byte) string {
	t.Helper()
	var value struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(body, &value); err != nil {
		t.Fatal(err)
	}
	return value.ID
}

var _ store.Store = (*createTestStore)(nil)
