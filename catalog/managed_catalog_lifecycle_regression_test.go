package main

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"
)

type managedWaitObservedContext struct {
	context.Context
	observed chan struct{}
	once     sync.Once
}

func (c *managedWaitObservedContext) Done() <-chan struct{} {
	c.once.Do(func() { close(c.observed) })
	return c.Context.Done()
}

type managedAdmissionObservedContext struct {
	context.Context
	checked chan struct{}
	once    sync.Once
}

func (c *managedAdmissionObservedContext) Err() error {
	err := c.Context.Err()
	c.once.Do(func() { close(c.checked) })
	return err
}

func TestManagedRuntimeCancellationWhileAwaitingAdmissionDoesNotAcquireNamespace(t *testing.T) {
	rootStore, _, _, _ := newFeedFixture(t)
	manager := NewManagedCatalogs(t.Context(), NewService(Config{}, rootStore))
	t.Cleanup(manager.Close)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	observed := &managedAdmissionObservedContext{Context: ctx, checked: make(chan struct{})}
	result := make(chan error, 1)
	manager.mu.Lock()
	go func() {
		_, release, err := manager.acquire(observed, "canceled-admission-owner", testManagedRouterProviderID)
		if release != nil {
			release()
		}
		result <- err
	}()
	select {
	case <-observed.checked:
	case <-time.After(time.Second):
		manager.mu.Unlock()
		t.Fatal("request did not reach admission")
	}
	// A caller that leaves while waiting for the shared lock must not reserve
	// a namespace or reach runtime construction under the manager's lifetime.
	cancel()
	manager.mu.Unlock()
	if err := <-result; !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled admission error=%v", err)
	}
	manager.mu.Lock()
	retained := len(manager.entries)
	manager.mu.Unlock()
	if retained != 0 {
		t.Fatalf("request canceled before admission reserved %d namespaces", retained)
	}
}

func TestManagedRuntimeCleanupDoesNotBlockOtherAccounts(t *testing.T) {
	for _, trigger := range []string{"idle eviction", "removed provider", "last retired request"} {
		t.Run(trigger, func(t *testing.T) {
			rootStore, _, _, _ := newFeedFixture(t)
			manager := NewManagedCatalogs(t.Context(), NewService(Config{}, rootStore))
			t.Cleanup(manager.Close)
			entry, releaseOld, err := manager.acquire(t.Context(), "slow-close-owner", testManagedRouterProviderID)
			if err != nil {
				t.Fatal(err)
			}
			tenantStore, _, _, _ := newFeedFixture(t)
			stopping := make(chan struct{})
			finishWorker := make(chan struct{})
			var finishOnce sync.Once
			finish := func() { finishOnce.Do(func() { close(finishWorker) }) }
			t.Cleanup(finish)
			entry.runtime = &TenantRuntime{Service: NewService(Config{}, tenantStore), cancel: func() { close(stopping) }}
			entry.runtime.goRun(func() { <-finishWorker })
			var startCleanup func()
			switch trigger {
			case "idle eviction":
				releaseOld()
				manager.mu.Lock()
				entry.lastUsed = time.Now().Add(-managedRuntimeIdleTTL - time.Second)
				manager.mu.Unlock()
				startCleanup = manager.evictIdle
			case "removed provider":
				releaseOld()
				startCleanup = func() { manager.retireRemovedProviders("slow-close-owner", nil) }
			case "last retired request":
				manager.retireRemovedProviders("slow-close-owner", nil)
				startCleanup = releaseOld
			}
			cleanupDone := make(chan struct{})
			go func() { startCleanup(); close(cleanupDone) }()
			select {
			case <-stopping:
			case <-time.After(3 * time.Second):
				t.Fatal("runtime cleanup did not start")
			}
			otherAccountDone := make(chan error, 1)
			go func() {
				_, releaseOther, err := manager.acquire(t.Context(), "unrelated-owner", testManagedRouterProviderID)
				if releaseOther != nil {
					releaseOther()
				}
				otherAccountDone <- err
			}()
			select {
			case err := <-otherAccountDone:
				if err != nil {
					t.Fatal(err)
				}
			case <-time.After(time.Second):
				t.Error("another account's catalog request waited for an unrelated background worker to stop")
			}
			finish()
			select {
			case <-cleanupDone:
			case <-time.After(3 * time.Second):
				t.Fatal("runtime cleanup did not finish")
			}
		})
	}
}

func TestManagedRuntimeCloseWaitIsCancellable(t *testing.T) {
	rootStore, _, _, _ := newFeedFixture(t)
	manager := NewManagedCatalogs(t.Context(), NewService(Config{}, rootStore))
	t.Cleanup(manager.Close)
	entry, release, err := manager.acquire(t.Context(), "cancel-owner", testManagedRouterProviderID)
	if err != nil {
		t.Fatal(err)
	}
	tenantStore, _, _, _ := newFeedFixture(t)
	stopping := make(chan struct{})
	finishWorker := make(chan struct{})
	finish := sync.OnceFunc(func() { close(finishWorker) })
	t.Cleanup(finish)
	entry.runtime = &TenantRuntime{Service: NewService(Config{}, tenantStore), cancel: func() { close(stopping) }}
	entry.runtime.goRun(func() { <-finishWorker })
	release()
	manager.mu.Lock()
	entry.lastUsed = time.Now().Add(-managedRuntimeIdleTTL - time.Second)
	manager.mu.Unlock()
	evicted := make(chan struct{})
	go func() { manager.evictIdle(); close(evicted) }()
	select {
	case <-stopping:
	case <-time.After(3 * time.Second):
		t.Fatal("runtime cleanup did not start")
	}
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	waitContext := &managedWaitObservedContext{Context: ctx, observed: make(chan struct{})}
	result := make(chan error, 1)
	go func() {
		_, releaseNext, err := manager.acquire(waitContext, "cancel-owner", testManagedRouterProviderID)
		if releaseNext != nil {
			releaseNext()
		}
		result <- err
	}()
	select {
	case <-waitContext.observed:
	case <-time.After(time.Second):
		t.Fatal("namespace waiter did not begin observing cancellation")
	}
	cancel()
	select {
	case err := <-result:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("canceled namespace waiter returned %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("canceled catalog request remained blocked on namespace cleanup")
	}
	manager.mu.Lock()
	users, retained := entry.users, len(manager.entries)
	manager.mu.Unlock()
	if users != 0 || retained != 1 {
		t.Fatalf("canceled request changed namespace ownership: users=%d entries=%d", users, retained)
	}
	finish()
	select {
	case <-evicted:
	case <-time.After(3 * time.Second):
		t.Fatal("runtime cleanup did not finish")
	}
}

func TestManagedRuntimeCapacityCountsClosingNamespaces(t *testing.T) {
	rootStore, _, _, _ := newFeedFixture(t)
	manager := NewManagedCatalogs(t.Context(), NewService(Config{}, rootStore))
	t.Cleanup(manager.Close)
	var idle *managedRuntimeEntry
	for index := range maximumManagedRuntimes {
		entry, release, err := manager.acquire(t.Context(), fmt.Sprintf("capacity-owner-%d", index), testManagedRouterProviderID)
		if err != nil {
			t.Fatal(err)
		}
		if index == 0 {
			idle = entry
			release()
		} else {
			t.Cleanup(release)
		}
	}
	tenantStore, _, _, _ := newFeedFixture(t)
	stopping := make(chan struct{})
	finishWorker := make(chan struct{})
	finish := sync.OnceFunc(func() { close(finishWorker) })
	t.Cleanup(finish)
	idle.runtime = &TenantRuntime{Service: NewService(Config{}, tenantStore), cancel: func() { close(stopping) }}
	idle.runtime.goRun(func() { <-finishWorker })
	manager.mu.Lock()
	idle.lastUsed = time.Now().Add(-managedRuntimeIdleTTL - time.Second)
	manager.mu.Unlock()
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	result := make(chan error, 1)
	go func() {
		_, release, err := manager.acquire(ctx, "new-capacity-owner", testManagedRouterProviderID)
		if release != nil {
			release()
		}
		result <- err
	}()
	select {
	case <-stopping:
	case <-time.After(3 * time.Second):
		t.Fatal("admission did not begin reclaiming an idle slot")
	}
	manager.mu.Lock()
	retained := len(manager.entries)
	done := idle.closing
	manager.mu.Unlock()
	if retained != maximumManagedRuntimes {
		t.Fatalf("closing runtime did not retain its capacity slot: entries=%d", retained)
	}
	select {
	case err := <-result:
		t.Fatalf("new runtime finished admission before a slot became available: %v", err)
	default:
	}
	cancel()
	select {
	case err := <-result:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("canceled capacity waiter returned %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("capacity waiter did not honor request cancellation")
	}
	finish()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("idle slot did not finish closing")
	}
	_, release, err := manager.acquire(t.Context(), "new-capacity-owner", testManagedRouterProviderID)
	if err != nil {
		t.Fatalf("released slot remained unavailable: %v", err)
	}
	release()
}

func TestManagedRuntimeCloseDrainsAcquiredRequestBeforeNamespaceRelease(t *testing.T) {
	rootStore, _, _, _ := newFeedFixture(t)
	manager := NewManagedCatalogs(t.Context(), NewService(Config{}, rootStore))
	t.Cleanup(manager.Close)
	entry, release, err := manager.acquire(t.Context(), "draining-owner", testManagedRouterProviderID)
	if err != nil {
		t.Fatal(err)
	}
	release = sync.OnceFunc(release)
	t.Cleanup(release)
	closed := make(chan struct{})
	go func() { manager.Close(); close(closed) }()
	select {
	case <-manager.ctx.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("manager shutdown did not close admission")
	}
	if _, releaseNext, err := manager.acquire(t.Context(), "late-owner", testManagedRouterProviderID); !errors.Is(err, ErrManagedCatalogSourceUnavailable) {
		if releaseNext != nil {
			releaseNext()
		}
		t.Fatalf("shutdown accepted a new request: %v", err)
	}
	select {
	case <-closed:
		t.Fatal("shutdown released a namespace while an acquired request could still install its runtime")
	default:
	}
	tenantStore, _, _, _ := newFeedFixture(t)
	stopping := make(chan struct{})
	entry.mu.Lock()
	entry.runtime = &TenantRuntime{Service: NewService(Config{}, tenantStore), cancel: func() { close(stopping) }}
	entry.mu.Unlock()
	release()
	select {
	case <-closed:
	case <-time.After(3 * time.Second):
		t.Fatal("manager did not finish after the acquired request released its namespace")
	}
	select {
	case <-stopping:
	default:
		t.Fatal("runtime installed by an already-acquired request leaked during shutdown")
	}
	manager.mu.Lock()
	retained := len(manager.entries)
	manager.mu.Unlock()
	if retained != 0 {
		t.Fatalf("closed manager retained %d namespaces", retained)
	}
}
