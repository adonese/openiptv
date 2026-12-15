package main

import (
	"context"
	"errors"
	"log"
	"sync"
	"time"
)

const (
	// A viewer request that was answered from storage never waits for these.
	maximumBackgroundEpisodeRefreshes   = 2
	maximumBackgroundVODDetailRefreshes = 1
	// After a failed revalidation, reads stop retrying the provider for this
	// long. Movies and series are retried sooner by the durable queue.
	providerRefreshRetryAfter = technicalInfoRetryBase
	// Durable retries requested by a viewer read rank with series details.
	providerRefreshRetryPriority     = streamProbeDetailsPriority
	providerRefreshQueueWriteTimeout = 5 * time.Second
	maximumProviderRefreshCooldowns  = 4096
)

// providerRefreshGroup revalidates cached provider data after a request has
// already been answered from storage. A key has at most one revalidation in
// flight, the group bounds how many run at once, and a failed key is not
// retried by later reads until its cooldown expires. Admission and
// WaitGroup.Add share one lock, so close stops admission, cancels running
// work, and waits for every goroutine the group started.
type providerRefreshGroup[K comparable] struct {
	mu         sync.Mutex
	limit      int
	retryAfter time.Duration
	closed     bool
	running    map[K]context.CancelFunc
	retryAt    map[K]time.Time
	wg         sync.WaitGroup
}

// start reports whether a revalidation was started. run receives a context
// that keeps the request's values but not its cancellation; it is cancelled
// only by close. A non-nil error from run starts the key's cooldown, so run
// returns nil for outcomes that say nothing about the provider, such as
// shutdown or a full request group.
func (g *providerRefreshGroup[K]) start(parent context.Context, key K, now time.Time, run func(context.Context) error) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.closed {
		return false
	}
	if _, running := g.running[key]; running {
		return false
	}
	if until, found := g.retryAt[key]; found {
		if now.Before(until) {
			return false
		}
		delete(g.retryAt, key)
	}
	if len(g.running) >= max(g.limit, 1) {
		// The next read of a still-outdated entry tries again.
		return false
	}
	if g.running == nil {
		g.running = make(map[K]context.CancelFunc)
	}
	ctx, cancel := context.WithCancel(context.WithoutCancel(parent))
	g.running[key] = cancel
	g.wg.Add(1)
	go func() {
		defer g.wg.Done()
		defer cancel()
		var err error
		defer func() {
			if recovered := recover(); recovered != nil {
				log.Printf("provider revalidation panicked: %v", recovered)
				err = errInflightPanic
			}
			g.finish(key, err)
		}()
		err = run(ctx)
	}()
	return true
}

func (g *providerRefreshGroup[K]) finish(key K, err error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	delete(g.running, key)
	if err == nil || g.closed || g.retryAfter <= 0 {
		return
	}
	now := time.Now()
	if g.retryAt == nil {
		g.retryAt = make(map[K]time.Time)
	}
	if _, found := g.retryAt[key]; !found && len(g.retryAt) >= maximumProviderRefreshCooldowns {
		for candidate, until := range g.retryAt {
			if !now.Before(until) {
				delete(g.retryAt, candidate)
			}
		}
		// Forgetting a cooldown only permits one earlier retry by a later read.
		for candidate := range g.retryAt {
			if len(g.retryAt) < maximumProviderRefreshCooldowns {
				break
			}
			delete(g.retryAt, candidate)
		}
	}
	g.retryAt[key] = now.Add(g.retryAfter)
}

func (g *providerRefreshGroup[K]) close() {
	g.mu.Lock()
	g.closed = true
	for _, cancel := range g.running {
		cancel()
	}
	g.mu.Unlock()
	g.wg.Wait()
}

// providerRefreshInconclusive reports outcomes that say nothing about the
// provider: shutdown cancelled the shared worker, or a request group was full.
func providerRefreshInconclusive(ctx context.Context, err error) bool {
	return err == nil || ctx.Err() != nil || errors.Is(err, context.Canceled) ||
		errors.Is(err, errInflightClosed) || errors.Is(err, errInflightCapacity) ||
		errors.Is(err, errVODDetailClosed) || errors.Is(err, errVODDetailCapacity)
}

// requestDurableProviderRefresh hands a failed revalidation to the durable
// technical-info queue: the scheduled batch retries it with exponential
// backoff instead of the next viewer read.
func (s *Service) requestDurableProviderRefresh(ctx context.Context, operation string, media Media) {
	if ctx.Err() != nil {
		return
	}
	writeCtx, cancel := context.WithTimeout(ctx, providerRefreshQueueWriteTimeout)
	defer cancel()
	if _, err := s.store.RequestTechnicalInfoRefresh(
		writeCtx, media, providerRefreshRetryPriority, time.Now().UTC(),
	); err != nil && ctx.Err() == nil {
		log.Printf("%s durable retry request failed media_id=%q error=%q", operation, media.ID, redactError(err))
		if isTransientStorageError(err) {
			s.reportStorageContention(operation+"_retry_request", "background/"+operation, 0, 0, err)
		}
	}
}
