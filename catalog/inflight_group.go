package main

import (
	"context"
	"errors"
	"sync"
	"time"
)

var (
	errInflightCapacity = errors.New("too many distinct feed requests")
	errInflightClosed   = errors.New("feed service is closing")
	errInflightPanic    = errors.New("feed construction failed unexpectedly")
)

const maximumInflightFeedRequests = 32

type inflightCall[V any] struct {
	done    chan struct{}
	cancel  context.CancelFunc
	ctx     context.Context
	waiters int
	finish  bool
	value   V
	err     error
}

// A zero-value, bounded single-flight group, NOT a response cache. Sharing ends
// at completion. Callers must recheck response-cache validity themselves.
// Do cancels work when everyone leaves; DoFinishing lets a cache fill finish.
// Orphan workers remain counted until they actually exit.
type inflightGroup[K comparable, V any] struct {
	mu     sync.Mutex
	calls  map[K]*inflightCall[V]
	closed bool
}

func (g *inflightGroup[K, V]) Do(ctx context.Context, key K, timeout time.Duration, load func(context.Context) (V, error)) (V, error) {
	return g.do(ctx, key, timeout, load, false)
}

// DoFinishing keeps a bounded cache fill alive after its last client leaves.
func (g *inflightGroup[K, V]) DoFinishing(ctx context.Context, key K, timeout time.Duration, load func(context.Context) (V, error)) (V, error) {
	return g.do(ctx, key, timeout, load, true)
}

func (g *inflightGroup[K, V]) do(ctx context.Context, key K, timeout time.Duration, load func(context.Context) (V, error), finish bool) (V, error) {
	var zero V
	if err := ctx.Err(); err != nil {
		return zero, err
	}
	g.mu.Lock()
	if g.closed {
		g.mu.Unlock()
		return zero, errInflightClosed
	}
	if c := g.calls[key]; c != nil {
		if c.ctx.Err() != nil {
			// An abandoned worker is still draining. Do not serve its cancelled
			// result, or evade the physical worker bound by starting another.
			g.mu.Unlock()
			select {
			case <-ctx.Done():
				return zero, ctx.Err()
			case <-c.done:
				return g.do(ctx, key, timeout, load, finish)
			}
		}
		c.waiters++
		g.mu.Unlock()
		return g.wait(ctx, c)
	}
	if len(g.calls) >= maximumInflightFeedRequests {
		g.mu.Unlock()
		return zero, errInflightCapacity
	}
	if g.calls == nil {
		g.calls = make(map[K]*inflightCall[V])
	}
	// Preserve request-scoped tracing values but not a particular waiter's deadline.
	workerCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), timeout)
	c := &inflightCall[V]{done: make(chan struct{}), cancel: cancel, ctx: workerCtx, waiters: 1, finish: finish}
	g.calls[key] = c
	g.mu.Unlock()
	go func() {
		defer func() {
			if recover() != nil {
				c.err = errInflightPanic
			}
			cancel()
			g.mu.Lock()
			delete(g.calls, key)
			close(c.done) // publishes value/error to all waiting readers
			g.mu.Unlock()
		}()
		c.value, c.err = load(workerCtx)
	}()
	return g.wait(ctx, c)
}

func (g *inflightGroup[K, V]) wait(ctx context.Context, c *inflightCall[V]) (V, error) {
	defer func() {
		g.mu.Lock()
		c.waiters--
		if c.waiters == 0 && !c.finish {
			c.cancel()
		}
		g.mu.Unlock()
	}()
	select {
	case <-ctx.Done():
		var zero V
		return zero, ctx.Err()
	case <-c.done:
		return c.value, c.err
	}
}

func (g *inflightGroup[K, V]) Close() {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.closed = true
	for _, c := range g.calls {
		c.cancel()
	}
}
