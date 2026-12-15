package main

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"sync"
	"testing"
	"time"
)

func TestVODDetailAlreadyCanceledRequestDoesNotQueueWork(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://provider.invalid")
	fixture.service.vodDetailTimeout = 100 * time.Millisecond
	for range maximumConcurrentVODDetailFetches {
		fixture.service.vodDetailFetchSlots <- struct{}{}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := fixture.service.refreshVODDetails(ctx, fixture.media); !errors.Is(err, context.Canceled) {
		t.Fatalf("already canceled request error=%v", err)
	}
	fixture.service.vodDetailMu.Lock()
	pending := len(fixture.service.vodDetailCalls)
	fixture.service.vodDetailMu.Unlock()
	if pending != 0 {
		t.Fatalf("canceled request queued %d background provider calls", pending)
	}
}

type vodDetailAdmissionObservedContext struct {
	context.Context
	checked chan struct{}
	once    sync.Once
}

func (c *vodDetailAdmissionObservedContext) Err() error {
	err := c.Context.Err()
	c.once.Do(func() { close(c.checked) })
	return err
}

func TestVODDetailCancellationWhileAwaitingAdmissionDoesNotQueueWork(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://provider.invalid")
	for range maximumConcurrentVODDetailFetches {
		fixture.service.vodDetailFetchSlots <- struct{}{}
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	observed := &vodDetailAdmissionObservedContext{Context: ctx, checked: make(chan struct{})}
	result := make(chan error, 1)
	fixture.service.vodDetailMu.Lock()
	go func() {
		_, err := fixture.service.refreshVODDetails(observed, fixture.media)
		result <- err
	}()
	select {
	case <-observed.checked:
	case <-time.After(time.Second):
		fixture.service.vodDetailMu.Unlock()
		t.Fatal("request did not reach admission")
	}
	// The caller leaves while the admission lock is occupied. No shared work
	// exists yet, so this request must not start a detached cache fill.
	cancel()
	fixture.service.vodDetailMu.Unlock()
	if err := <-result; !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled admission error=%v", err)
	}
	fixture.service.vodDetailMu.Lock()
	pending := len(fixture.service.vodDetailCalls)
	fixture.service.vodDetailMu.Unlock()
	if pending != 0 {
		t.Fatalf("request canceled before admission queued %d provider calls", pending)
	}
}

func TestVODDetailCloseCancelsProviderAndRejectsNewWork(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://provider.invalid")
	fixture.service.vodDetailTimeout = time.Second
	started := make(chan struct{}, 1)
	fixture.service.upstream.client.Transport = roundTripperFunc(func(r *http.Request) (*http.Response, error) {
		started <- struct{}{}
		<-r.Context().Done()
		return nil, r.Context().Err()
	})
	result := make(chan error, 1)
	go func() {
		_, err := fixture.service.refreshVODDetails(t.Context(), fixture.media)
		result <- err
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("provider request did not start")
	}
	closed := make(chan struct{})
	go func() { fixture.service.Close(); close(closed) }()
	select {
	case <-closed:
	case <-time.After(300 * time.Millisecond):
		t.Fatal("service close waited for the provider timeout instead of canceling its request")
	}
	if err := <-result; !errors.Is(err, context.Canceled) {
		t.Fatalf("provider request was not canceled during close: %v", err)
	}
	_, err := fixture.service.refreshVODDetails(t.Context(), fixture.media)
	if !errors.Is(err, errVODDetailClosed) {
		t.Fatalf("closed detail service accepted new work: %v", err)
	}
	select {
	case <-started:
		t.Fatal("closed detail service started another provider request")
	default:
	}
}

func TestVODDetailDistinctPendingCallsAreBounded(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://provider.invalid")
	fixture.service.vodDetailTimeout = time.Second
	for range maximumConcurrentVODDetailFetches {
		fixture.service.vodDetailFetchSlots <- struct{}{}
	}
	var wg sync.WaitGroup
	for index := range maximumPendingVODDetailCalls {
		wg.Add(1)
		go func() {
			defer wg.Done()
			media := fixture.media
			media.ID = fmt.Sprintf("1:movie:pending-%d", index)
			_, _ = fixture.service.refreshVODDetails(t.Context(), media)
		}()
	}
	defer wg.Wait()
	waitInflight(t, func() bool {
		fixture.service.vodDetailMu.Lock()
		defer fixture.service.vodDetailMu.Unlock()
		return len(fixture.service.vodDetailCalls) == maximumPendingVODDetailCalls
	})
	ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	_, err := fixture.service.refreshVODDetails(ctx, fixture.media)
	if !errors.Is(err, errVODDetailCapacity) {
		t.Fatalf("over-capacity request should fall back immediately; err=%v", err)
	}
	fixture.service.vodDetailMu.Lock()
	pending := len(fixture.service.vodDetailCalls)
	fixture.service.vodDetailMu.Unlock()
	if pending != maximumPendingVODDetailCalls {
		t.Fatalf("pending provider work=%d, want bounded at %d", pending, maximumPendingVODDetailCalls)
	}
	fixture.service.Close()
}
