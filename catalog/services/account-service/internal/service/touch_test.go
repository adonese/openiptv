package service

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	"openiptv.local/account-service/internal/model"
)

type countingUserStore struct {
	*memoryStore
	upserts atomic.Int32
	fail    atomic.Bool
}

func (c *countingUserStore) UpsertUser(ctx context.Context, p model.Principal) error {
	c.upserts.Add(1)
	if c.fail.Load() {
		return errors.New("database unavailable")
	}
	return c.memoryStore.UpsertUser(ctx, p)
}

func TestTouchUserWritesAtMostOncePerIntervalUnlessIdentityChanges(t *testing.T) {
	db := &countingUserStore{memoryStore: newMemoryStore()}
	svc := New(db, nil, Options{})
	now := time.Date(2026, 11, 9, 12, 0, 0, 0, time.UTC)
	svc.now = func() time.Time { return now }
	ctx := context.Background()
	alice := model.Principal{Subject: "alice", Email: "a@example.test", Name: "Alice"}

	touch := func(p model.Principal) {
		t.Helper()
		if err := svc.TouchUser(ctx, p); err != nil {
			t.Fatalf("TouchUser: %v", err)
		}
	}
	touch(alice)
	if got := db.upserts.Load(); got != 1 {
		t.Fatalf("first touch upserts = %d, want 1", got)
	}
	if !db.users["alice"] {
		t.Fatal("a new account must exist after its first request")
	}
	now = now.Add(touchInterval - time.Second)
	touch(alice)
	if got := db.upserts.Load(); got != 1 {
		t.Fatalf("repeat touch inside the interval upserts = %d, want 1", got)
	}
	renamed := alice
	renamed.Name = "Alice B"
	touch(renamed)
	if got := db.upserts.Load(); got != 2 {
		t.Fatalf("a changed display name must be written at once, upserts = %d", got)
	}
	now = now.Add(touchInterval)
	touch(renamed)
	if got := db.upserts.Load(); got != 3 {
		t.Fatalf("touch after the interval upserts = %d, want 3", got)
	}
	touch(model.Principal{Subject: "bob"})
	if got := db.upserts.Load(); got != 4 || !db.users["bob"] {
		t.Fatalf("another subject must be written independently, upserts = %d", got)
	}
}

func TestTouchUserRetriesAfterAFailedWrite(t *testing.T) {
	db := &countingUserStore{memoryStore: newMemoryStore()}
	svc := New(db, nil, Options{})
	ctx := context.Background()
	p := model.Principal{Subject: "carol"}
	db.fail.Store(true)
	if err := svc.TouchUser(ctx, p); err == nil {
		t.Fatal("expected the write error")
	}
	db.fail.Store(false)
	if err := svc.TouchUser(ctx, p); err != nil {
		t.Fatalf("TouchUser: %v", err)
	}
	if got := db.upserts.Load(); got != 2 || !db.users["carol"] {
		t.Fatalf("a failed write must not be remembered, upserts = %d", got)
	}
}
