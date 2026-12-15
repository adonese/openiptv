package main

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func waitInflight(t *testing.T, condition func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for !condition() {
		if time.Now().After(deadline) {
			t.Fatal("condition did not become true")
		}
		time.Sleep(time.Millisecond)
	}
}

func TestInflightSharesConcurrentWorkButNeverCachesResults(t *testing.T) {
	var group inflightGroup[string, int]
	var calls atomic.Int32
	release := make(chan struct{})
	load := func(context.Context) (int, error) { calls.Add(1); <-release; return 42, nil }
	var wg sync.WaitGroup
	for i := 0; i < 24; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			value, err := group.Do(context.Background(), "account-A:home", time.Second, load)
			if err != nil || value != 42 {
				t.Errorf("value=%d err=%v", value, err)
			}
		}()
	}
	waitInflight(t, func() bool {
		group.mu.Lock()
		defer group.mu.Unlock()
		return group.calls["account-A:home"] != nil && group.calls["account-A:home"].waiters == 24
	})
	close(release)
	wg.Wait()
	if calls.Load() != 1 {
		t.Fatalf("builds=%d", calls.Load())
	}
	_, _ = group.Do(context.Background(), "account-A:home", time.Second, load)
	if calls.Load() != 2 {
		t.Fatal("completed responses must not be cached")
	}
}

func TestInflightCancelledLeaderDoesNotCancelAnotherWaiter(t *testing.T) {
	var group inflightGroup[string, int]
	leader, cancelLeader := context.WithCancel(context.Background())
	defer cancelLeader()
	release := make(chan struct{})
	started := make(chan struct{})
	leaderResult := make(chan error, 1)
	load := func(ctx context.Context) (int, error) {
		close(started)
		select {
		case <-ctx.Done():
			return 0, ctx.Err()
		case <-release:
			return 7, nil
		}
	}
	go func() { _, err := group.Do(leader, "same", time.Second, load); leaderResult <- err }()
	<-started
	followerResult := make(chan error, 1)
	go func() {
		value, err := group.Do(context.Background(), "same", time.Second, load)
		if value != 7 && err == nil {
			err = fmt.Errorf("value=%d", value)
		}
		followerResult <- err
	}()
	waitInflight(t, func() bool { group.mu.Lock(); defer group.mu.Unlock(); return group.calls["same"].waiters == 2 })
	cancelLeader()
	if err := <-leaderResult; !errors.Is(err, context.Canceled) {
		t.Fatalf("leader err=%v", err)
	}
	close(release)
	if err := <-followerResult; err != nil {
		t.Fatalf("follower err=%v", err)
	}
}

func TestInflightDifferentAccountsNeverShare(t *testing.T) {
	var group inflightGroup[string, string]
	var wg sync.WaitGroup
	for _, account := range []string{"account-a", "account-b"} {
		wg.Add(1)
		go func(account string) {
			defer wg.Done()
			value, err := group.Do(context.Background(), account, time.Second,
				func(context.Context) (string, error) { return account, nil })
			if err != nil || value != account {
				t.Errorf("account=%s value=%s err=%v", account, value, err)
			}
		}(account)
	}
	wg.Wait()
}

func TestInflightOrphanCancellationAndCapacity(t *testing.T) {
	var group inflightGroup[int, int]
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var started atomic.Int32
	var wg sync.WaitGroup
	for i := 0; i < maximumInflightFeedRequests; i++ {
		wg.Add(1)
		go func(key int) {
			defer wg.Done()
			_, _ = group.Do(ctx, key, time.Second, func(worker context.Context) (int, error) {
				started.Add(1)
				<-worker.Done()
				return 0, worker.Err()
			})
		}(i)
	}
	waitInflight(t, func() bool { return int(started.Load()) == maximumInflightFeedRequests })
	_, err := group.Do(context.Background(), maximumInflightFeedRequests+1, time.Second,
		func(context.Context) (int, error) { t.Error("capacity must bound actual workers"); return 0, nil })
	if !errors.Is(err, errInflightCapacity) {
		t.Fatalf("capacity err=%v", err)
	}
	cancel()
	wg.Wait()
	waitInflight(t, func() bool { group.mu.Lock(); defer group.mu.Unlock(); return len(group.calls) == 0 })
}

func TestInflightTimeoutPanicAndClose(t *testing.T) {
	var group inflightGroup[string, int]
	_, err := group.Do(context.Background(), "timeout", 5*time.Millisecond,
		func(ctx context.Context) (int, error) { <-ctx.Done(); return 0, ctx.Err() })
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("timeout err=%v", err)
	}
	_, err = group.Do(context.Background(), "panic", time.Second,
		func(context.Context) (int, error) { panic("private body must never escape") })
	if !errors.Is(err, errInflightPanic) {
		t.Fatalf("panic err=%v", err)
	}
	group.Close()
	_, err = group.Do(context.Background(), "closed", time.Second,
		func(context.Context) (int, error) { return 1, nil })
	if !errors.Is(err, errInflightClosed) {
		t.Fatalf("closed err=%v", err)
	}
}

func TestInflightFinishingStillHonorsTimeoutAndClose(t *testing.T) {
	for _, shutdown := range []bool{false, true} {
		var group inflightGroup[string, int]
		started := make(chan struct{})
		result := make(chan error, 1)
		go func() {
			_, err := group.DoFinishing(t.Context(), "home", 50*time.Millisecond, func(ctx context.Context) (int, error) {
				close(started)
				<-ctx.Done()
				return 0, ctx.Err()
			})
			result <- err
		}()
		<-started
		want := context.DeadlineExceeded
		if shutdown {
			group.Close()
			want = context.Canceled
		}
		if err := <-result; !errors.Is(err, want) {
			t.Fatalf("shutdown=%t err=%v want=%v", shutdown, err, want)
		}
	}
}
