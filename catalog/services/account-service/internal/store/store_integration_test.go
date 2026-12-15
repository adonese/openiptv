package store

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"strings"
	"testing"

	"openiptv.local/account-service/internal/model"
)

func TestPostgresCreateProviderIdempotentImmutableReplay(t *testing.T) {
	databaseURL := os.Getenv("ACCOUNT_STORE_TEST_DATABASE_URL")
	if databaseURL == "" {
		t.Skip("ACCOUNT_STORE_TEST_DATABASE_URL is not set")
	}
	ctx := context.Background()
	db, err := OpenPostgres(ctx, databaseURL)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var databaseName string
	if err = db.pool.QueryRow(ctx, `SELECT current_database()`).Scan(&databaseName); err != nil {
		t.Fatal(err)
	}
	if !strings.HasSuffix(databaseName, "_test") &&
		!(databaseName == "openiptv_account" && os.Getenv("ACCOUNT_STORE_TEST_EPHEMERAL") == "1") {
		t.Fatalf("refusing integration test against non-test database %q", databaseName)
	}

	subject := "store-test-" + randomHex(t, 12)
	if err = db.UpsertUser(ctx, model.Principal{Subject: subject}); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_, _ = db.pool.Exec(context.Background(), `DELETE FROM account_user WHERE subject=$1`, subject)
	})

	requestKey := "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	fingerprints := IdempotencyFingerprints{
		Version:     IdempotencyMACVersion,
		ActiveKeyID: "integration-v1",
		MACByKeyID:  map[string]string{"integration-v1": strings.Repeat("a", 64)},
	}
	record := model.ProviderRecord{
		ID: randomUUID(t), Subject: subject, DisplayName: "Original",
		Kind: "catalog_server", SecretEnvelope: []byte("ciphertext-one"),
	}
	first, replay, err := db.CreateProviderIdempotent(ctx, record, requestKey, fingerprints, 2)
	if err != nil || replay {
		t.Fatalf("first=%+v replay=%v err=%v", first, replay, err)
	}
	edited, err := db.UpdateProvider(ctx, model.ProviderRecord{
		ID: first.ID, Subject: subject, DisplayName: "Later portal edit",
		Kind: first.Kind, SecretEnvelope: []byte("ciphertext-two"),
	}, first.Revision)
	if err != nil {
		t.Fatal(err)
	}

	replayRecord := record
	replayRecord.ID = randomUUID(t)
	replayRecord.SecretEnvelope = []byte("fresh-request-ciphertext")
	got, replay, err := db.CreateProviderIdempotent(ctx, replayRecord, requestKey, fingerprints, 2)
	if err != nil || !replay {
		t.Fatalf("post-edit replay=%v err=%v", replay, err)
	}
	if got.ID != first.ID || got.DisplayName != first.DisplayName || got.Kind != first.Kind ||
		got.Revision != first.Revision || !got.CreatedAt.Equal(first.CreatedAt) ||
		!got.UpdatedAt.Equal(first.UpdatedAt) || len(got.SecretEnvelope) != 0 {
		t.Fatalf("replay metadata changed: got=%+v first=%+v", got, first)
	}
	if err = db.DeleteProvider(ctx, subject, first.ID, edited.Revision); err != nil {
		t.Fatal(err)
	}
	if _, replay, err = db.CreateProviderIdempotent(ctx, replayRecord, requestKey, fingerprints, 2); err != nil || !replay {
		t.Fatalf("post-delete replay=%v err=%v", replay, err)
	}

	conflict := fingerprints
	conflict.MACByKeyID = map[string]string{"integration-v1": strings.Repeat("b", 64)}
	if _, _, err = db.CreateProviderIdempotent(ctx, replayRecord, requestKey, conflict, 2); !errors.Is(err, ErrIdempotencyConflict) {
		t.Fatalf("changed request fingerprint err=%v", err)
	}
	missingHistoricalKey := IdempotencyFingerprints{
		Version:     IdempotencyMACVersion,
		ActiveKeyID: "integration-v2",
		MACByKeyID:  map[string]string{"integration-v2": strings.Repeat("c", 64)},
	}
	if _, _, err = db.CreateProviderIdempotent(ctx, replayRecord, requestKey, missingHistoricalKey, 2); !errors.Is(err, ErrIdempotencyResultUnavailable) {
		t.Fatalf("missing historical key err=%v", err)
	}
}

func randomHex(t *testing.T, bytes int) string {
	t.Helper()
	value := make([]byte, bytes)
	if _, err := rand.Read(value); err != nil {
		t.Fatal(err)
	}
	return hex.EncodeToString(value)
}

func randomUUID(t *testing.T) string {
	t.Helper()
	raw := make([]byte, 16)
	if _, err := rand.Read(raw); err != nil {
		t.Fatal(err)
	}
	raw[6] = (raw[6] & 0x0f) | 0x40
	raw[8] = (raw[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", raw[0:4], raw[4:6], raw[6:8], raw[8:10], raw[10:16])
}
