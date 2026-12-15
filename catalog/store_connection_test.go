package main

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
)

func TestOpenStoreAppliesConnectionPragmasToEveryConnection(t *testing.T) {
	dir := t.TempDir()
	store, err := openSQLiteTestStore(
		filepath.Join(dir, "catalog.db"),
		filepath.Join(dir, "catalog.archive.db"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()

	assertConnectionPragmas(t, store.db, 8, 1)
	assertConnectionPragmas(t, store.archive, 2, 2)
}

func assertConnectionPragmas(t *testing.T, db *sql.DB, count int, wantSynchronous int) {
	t.Helper()

	ctx := context.Background()
	connections := make([]*sql.Conn, 0, count)
	defer func() {
		for _, conn := range connections {
			_ = conn.Close()
		}
	}()

	for i := 0; i < count; i++ {
		conn, err := db.Conn(ctx)
		if err != nil {
			t.Fatalf("connection %d: %v", i, err)
		}
		connections = append(connections, conn)

		var foreignKeys, busyTimeout, synchronous int
		if err := conn.QueryRowContext(ctx, "PRAGMA foreign_keys").Scan(&foreignKeys); err != nil {
			t.Fatalf("connection %d foreign_keys: %v", i, err)
		}
		if err := conn.QueryRowContext(ctx, "PRAGMA busy_timeout").Scan(&busyTimeout); err != nil {
			t.Fatalf("connection %d busy_timeout: %v", i, err)
		}
		if err := conn.QueryRowContext(ctx, "PRAGMA synchronous").Scan(&synchronous); err != nil {
			t.Fatalf("connection %d synchronous: %v", i, err)
		}
		if foreignKeys != 1 {
			t.Errorf("connection %d foreign_keys = %d, want 1", i, foreignKeys)
		}
		if busyTimeout != 10000 {
			t.Errorf("connection %d busy_timeout = %d, want 10000", i, busyTimeout)
		}
		if synchronous != wantSynchronous {
			t.Errorf("connection %d synchronous = %d, want %d", i, synchronous, wantSynchronous)
		}
	}
}
