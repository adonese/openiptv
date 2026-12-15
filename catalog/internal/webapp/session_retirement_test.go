package webapp

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"
)

type retirementTestSessionStore struct {
	mu                sync.Mutex
	sessions          map[string]Session
	deleteFailures    map[string]error
	deleteStarted     chan string
	deleteRelease     <-chan struct{}
	deleteReleaseByID map[string]<-chan struct{}
}

func newRetirementTestSessionStore() *retirementTestSessionStore {
	return &retirementTestSessionStore{
		sessions:       make(map[string]Session),
		deleteFailures: make(map[string]error),
	}
}

func (s *retirementTestSessionStore) Get(_ context.Context, id string) (Session, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	session, ok := s.sessions[id]
	if !ok {
		return Session{}, ErrSessionNotFound
	}
	return session, nil
}

func (s *retirementTestSessionStore) Create(_ context.Context, session Session) error {
	s.mu.Lock()
	if _, exists := s.sessions[session.ID]; exists {
		s.mu.Unlock()
		return errors.New("session already exists")
	}
	s.sessions[session.ID] = session
	s.mu.Unlock()
	return nil
}

func (s *retirementTestSessionStore) Update(_ context.Context, session Session) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, exists := s.sessions[session.ID]; !exists {
		return ErrSessionNotFound
	}
	s.sessions[session.ID] = session
	return nil
}

func (s *retirementTestSessionStore) Delete(ctx context.Context, id string) error {
	if s.deleteStarted != nil {
		select {
		case s.deleteStarted <- id:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	release := s.deleteRelease
	if perID := s.deleteReleaseByID[id]; perID != nil {
		release = perID
	}
	if release != nil {
		select {
		case <-release:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.deleteFailures[id]; err != nil {
		return err
	}
	delete(s.sessions, id)
	return nil
}

func TestRepeatedRetirementCannotOverflowCompletedMarkerCeiling(t *testing.T) {
	const maximum = 2
	delegate := newRetirementTestSessionStore()
	store := NewCachedSessionStore(delegate, maximum, 30*time.Second)
	sessions := []Session{
		{ID: "repeat-a", ExpiresAt: time.Now().Add(time.Hour)},
		{ID: "repeat-b", ExpiresAt: time.Now().Add(time.Hour)},
		{ID: "repeat-c", ExpiresAt: time.Now().Add(time.Hour)},
	}
	for _, session := range sessions {
		if err := store.Create(context.Background(), session); err != nil {
			t.Fatal(err)
		}
	}
	for _, session := range sessions[:2] {
		if err := store.Delete(context.Background(), session.ID); err != nil {
			t.Fatal(err)
		}
	}

	releaseA := make(chan struct{})
	delegate.deleteStarted = make(chan string, 1)
	delegate.deleteReleaseByID = map[string]<-chan struct{}{sessions[0].ID: releaseA}
	repeatDone := make(chan error, 1)
	go func() { repeatDone <- store.Delete(context.Background(), sessions[0].ID) }()
	select {
	case id := <-delegate.deleteStarted:
		if id != sessions[0].ID {
			t.Fatalf("blocked Delete id = %q", id)
		}
	case <-time.After(time.Second):
		t.Fatal("repeated Delete did not start")
	}
	if err := store.Delete(context.Background(), sessions[2].ID); err != nil {
		t.Fatalf("Delete(C) error = %v", err)
	}
	assertRetirementStateBounded(t, store, maximum, maximum, 1)
	close(releaseA)
	select {
	case err := <-repeatDone:
		if err != nil {
			t.Fatalf("repeated Delete(A) error = %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("repeated Delete(A) did not finish")
	}
	assertRetirementStateBounded(t, store, maximum, maximum, 0)
}

func (s *retirementTestSessionStore) Close() {}

func TestCachedSessionRetirementTombstonesHaveHardCeiling(t *testing.T) {
	const maximum = 2
	delegate := newRetirementTestSessionStore()
	store := NewCachedSessionStore(delegate, maximum, 30*time.Second)
	sessions := []Session{
		{ID: "ceiling-one", ExpiresAt: time.Now().Add(time.Hour)},
		{ID: "ceiling-two", ExpiresAt: time.Now().Add(time.Hour)},
		{ID: "ceiling-three", ExpiresAt: time.Now().Add(time.Hour)},
	}
	for _, session := range sessions {
		if err := store.Create(context.Background(), session); err != nil {
			t.Fatalf("Create(%q) error = %v", session.ID, err)
		}
	}
	for _, session := range sessions {
		if err := store.Delete(context.Background(), session.ID); err != nil {
			t.Fatalf("Delete(%q) error = %v", session.ID, err)
		}
	}
	assertRetirementStateBounded(t, store, maximum, 2, 0)
	for _, session := range sessions {
		if _, err := delegate.Get(context.Background(), session.ID); !errors.Is(err, ErrSessionNotFound) {
			t.Fatalf("durable session %q survived Delete: %v", session.ID, err)
		}
	}
	// Even the marker evicted at the ceiling cannot be recreated by refresh:
	// durable refresh writes are update-only.
	if err := store.Update(context.Background(), sessions[0]); !errors.Is(err, ErrSessionNotFound) {
		t.Fatalf("Update() recreated a durably deleted session: %v", err)
	}
}

func TestCachedSessionConcurrentDeletesNeverFailAtRetirementCeiling(t *testing.T) {
	const maximum = 2
	release := make(chan struct{})
	delegate := newRetirementTestSessionStore()
	delegate.deleteStarted = make(chan string, 3)
	delegate.deleteRelease = release
	store := NewCachedSessionStore(delegate, maximum, 30*time.Second)
	ids := distinctSessionStripeIDs(store, 3)
	sessions := make([]Session, len(ids))
	for index, id := range ids {
		sessions[index] = Session{ID: id, ExpiresAt: time.Now().Add(time.Hour)}
		if err := store.Create(context.Background(), sessions[index]); err != nil {
			t.Fatalf("Create(%q) error = %v", id, err)
		}
	}

	deleteDone := make([]chan error, len(ids))
	for index := range ids {
		deleteDone[index] = make(chan error, 1)
		go func(index int) {
			deleteDone[index] <- store.Delete(context.Background(), ids[index])
		}(index)
		select {
		case got := <-delegate.deleteStarted:
			if got != ids[index] {
				t.Fatalf("durable Delete started for %q, want %q", got, ids[index])
			}
		case <-time.After(time.Second):
			t.Fatalf("durable Delete(%q) did not start", ids[index])
		}
	}
	assertRetirementStateBounded(t, store, maximum, 0, len(ids))

	if _, err := store.Get(context.Background(), ids[0]); !errors.Is(err, ErrSessionNotFound) {
		t.Fatalf("Get() during durable deletion error = %v, want ErrSessionNotFound", err)
	}
	updateDone := make(chan error, 1)
	go func() { updateDone <- store.Update(context.Background(), sessions[0]) }()
	close(release)
	for index, done := range deleteDone {
		select {
		case err := <-done:
			if err != nil {
				t.Fatalf("Delete(%q) error = %v", ids[index], err)
			}
		case <-time.After(time.Second):
			t.Fatalf("Delete(%q) did not finish", ids[index])
		}
	}
	select {
	case err := <-updateDone:
		if !errors.Is(err, ErrSessionNotFound) {
			t.Fatalf("concurrent Update() after successful Delete error = %v, want ErrSessionNotFound", err)
		}
	case <-time.After(time.Second):
		t.Fatal("concurrent Update() did not finish")
	}
	assertRetirementStateBounded(t, store, maximum, maximum, 0)
}

func TestCachedSessionFailedDeleteReleasesRetirementCapacity(t *testing.T) {
	deleteErr := errors.New("injected durable delete failure")
	delegate := newRetirementTestSessionStore()
	delegate.deleteFailures["retry"] = deleteErr
	store := NewCachedSessionStore(delegate, 1, 30*time.Second)
	session := Session{ID: "retry", ExpiresAt: time.Now().Add(time.Hour)}
	if err := store.Create(context.Background(), session); err != nil {
		t.Fatalf("Create() error = %v", err)
	}
	if err := store.Delete(context.Background(), session.ID); !errors.Is(err, deleteErr) {
		t.Fatalf("Delete() error = %v, want injected failure", err)
	}
	assertRetirementStateBounded(t, store, 1, 0, 0)
	if got, err := store.Get(context.Background(), session.ID); err != nil || got.ID != session.ID {
		t.Fatalf("failed Delete() was not retriable: got=%#v err=%v", got, err)
	}

	delegate.mu.Lock()
	delete(delegate.deleteFailures, session.ID)
	delegate.mu.Unlock()
	if err := store.Delete(context.Background(), session.ID); err != nil {
		t.Fatalf("retried Delete() error = %v", err)
	}
	assertRetirementStateBounded(t, store, 1, 1, 0)
}

func assertRetirementStateBounded(t *testing.T, store *CachedSessionStore, maximum, retired, retiring int) {
	t.Helper()
	store.mu.Lock()
	defer store.mu.Unlock()
	if len(store.retired) != retired || len(store.retiring) != retiring {
		t.Fatalf("retirement state = retired:%d retiring:%d, want retired:%d retiring:%d", len(store.retired), len(store.retiring), retired, retiring)
	}
	if len(store.retired) > maximum {
		t.Fatalf("retirement state exceeded maximum %d: retired:%d retiring:%d", maximum, len(store.retired), len(store.retiring))
	}
}

func distinctSessionStripeIDs(store *CachedSessionStore, count int) []string {
	ids := make([]string, 0, count)
	stripes := make(map[*sync.Mutex]struct{}, count)
	for candidate := 0; len(ids) < count; candidate++ {
		id := fmt.Sprintf("stripe-%d", candidate)
		stripe := store.stripe(id)
		if _, exists := stripes[stripe]; exists {
			continue
		}
		stripes[stripe] = struct{}{}
		ids = append(ids, id)
	}
	return ids
}
