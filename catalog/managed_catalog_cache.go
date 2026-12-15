package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"sync"
	"time"
)

// Every bearer catalog request needs the caller's provider list from the
// account service. Its database sits a cross-region round trip away, which put
// a ~0.5 s floor under every account-scoped request. The list changes only when
// the account owner edits a provider (production's one provider has never been
// edited), so each subject's list is reused:
//
//   - JWT verification (signature, issuer, expiry, catalog audience) still
//     runs on every request, before the list is read.
//   - A verified token for a subject with a cached list is answered from it.
//     A token the account service has not accepted yet is checked against it in
//     the background, by the same fetch that refreshes the list.
//   - A token the account service rejects is remembered and never answered from
//     the cache again, and the subject's list is dropped, so the next request
//     waits for a fresh one.
//   - Each subject keeps only the newest list, ordered by when its fetch
//     started. An older response never replaces a newer one, so a provider
//     that a newer list dropped (and retireRemovedProviders retired) is never
//     served from the cache again.
//   - Concurrent fetches for one subject and token are shared.
//   - Nothing is served past the TTL. Once a list or a token's acceptance is
//     older than the refresh age (managedProviderRefreshAge), a request is
//     answered from the cache and refreshes it in the background. A refresh that
//     fails for another reason leaves the list to expire, after which the next
//     request fetches.
//
// Access tokens live 5 minutes, and the TV asks every 20–60 s. Keying the
// cache by token made every rotated token, and every request after an idle,
// wait on the account service; now a request waits only after a catalog
// restart or a TTL of idle.
//
// The trade-offs:
//   - A provider removal or credential change made in the account portal
//     reaches the catalog on the first request after the next background
//     refresh, so one request may still see the old list.
//   - The account service also requires its own audience in the token. A token
//     that carries the catalog audience but not the account one (the app's and
//     the web's carry both) is answered from the cache once before the
//     background check rejects it.
//   - During an account service outage a caller keeps its last list for up to
//     the TTL.
const (
	defaultManagedProviderCacheTTL = 24 * time.Hour
	managedProviderRefreshAge      = 30 * time.Second
	// How long accepted and rejected token hashes are remembered. Tokens live
	// 5 minutes, so an older hash can no longer pass JWT verification.
	managedProviderTokenMemory = time.Hour
)

type managedProviderCache struct {
	ttl      time.Duration
	now      func() time.Time
	mu       sync.Mutex
	seq      uint64
	subjects map[string]*managedProviderSnapshot
	flights  map[managedProviderKey]*managedProviderFlight
	// Tokens the account service rejected, with when it did.
	rejected map[managedProviderKey]time.Time
}

type managedProviderSnapshot struct {
	seq       uint64
	fetchedAt time.Time
	providers []ManagedCatalogProvider
	// Token hashes the account service accepted, with when it last did.
	tokens map[[sha256.Size]byte]time.Time
}

type managedProviderKey struct {
	subject string
	token   [sha256.Size]byte
}

type managedProviderFlight struct {
	done      chan struct{}
	providers []ManagedCatalogProvider
	err       error
}

func newManagedProviderCache(ttl time.Duration) managedProviderCache {
	return managedProviderCache{ttl: ttl, now: time.Now,
		subjects: make(map[string]*managedProviderSnapshot),
		flights:  make(map[managedProviderKey]*managedProviderFlight),
		rejected: make(map[managedProviderKey]time.Time)}
}

func (c *managedProviderCache) clock() time.Time {
	if c.now != nil {
		return c.now()
	}
	return time.Now()
}

// refreshAge is how old an entry gets before a request refreshes it in the
// background: 30 s, or half the TTL when that is shorter.
func (c *managedProviderCache) refreshAge() time.Duration {
	return min(c.ttl/2, managedProviderRefreshAge)
}

func (c *managedProviderCache) tokenMemory() time.Duration {
	return min(c.ttl, managedProviderTokenMemory)
}

// managedProviders returns the caller's providers. The slice is shared between
// requests and must be treated as read-only.
func (m *ManagedCatalogs) managedProviders(ctx context.Context, token, subject string) ([]ManagedCatalogProvider, error) {
	c := &m.providerCache
	if c.ttl <= 0 {
		return m.fetch(ctx, m.root.cfg.ManagedAccountURL, token, subject)
	}
	key := managedProviderKey{subject: subject, token: sha256.Sum256([]byte(token))}
	now := c.clock()
	c.mu.Lock()
	_, rejected := c.rejected[key]
	if snapshot := c.subjects[subject]; snapshot != nil && !rejected {
		if age := now.Sub(snapshot.fetchedAt); age >= 0 && age < c.ttl {
			accepted, known := snapshot.tokens[key.token]
			if !known || max(age, now.Sub(accepted)) >= c.refreshAge() {
				m.startProviderFetchLocked(key, token)
			}
			providers := snapshot.providers
			c.mu.Unlock()
			return providers, nil
		}
	}
	flight := m.startProviderFetchLocked(key, token)
	c.mu.Unlock()
	select {
	case <-flight.done:
		return flight.providers, flight.err
	case <-ctx.Done():
		return nil, ErrManagedCatalogSourceUnavailable
	}
}

// startProviderFetchLocked joins the running fetch for key or starts one. The
// fetch belongs to the manager, not to a request, so one caller giving up does
// not fail the others waiting on it.
func (m *ManagedCatalogs) startProviderFetchLocked(key managedProviderKey, token string) *managedProviderFlight {
	c := &m.providerCache
	if flight := c.flights[key]; flight != nil {
		return flight
	}
	c.seq++
	seq := c.seq
	flight := &managedProviderFlight{done: make(chan struct{})}
	c.flights[key] = flight
	go func() {
		ctx, cancel := context.WithTimeout(m.ctx, managedCatalogSourceTimeout+time.Second)
		providers, err := m.fetch(ctx, m.root.cfg.ManagedAccountURL, token, key.subject)
		cancel()
		c.mu.Lock()
		delete(c.flights, key)
		snapshot := c.subjects[key.subject]
		now := c.clock()
		switch {
		case err == nil:
			delete(c.rejected, key)
			if snapshot == nil || snapshot.seq < seq {
				next := &managedProviderSnapshot{seq: seq, fetchedAt: now, providers: providers,
					tokens: make(map[[sha256.Size]byte]time.Time)}
				if snapshot != nil {
					for hash, accepted := range snapshot.tokens {
						if now.Sub(accepted) < c.tokenMemory() {
							next.tokens[hash] = accepted
						}
					}
				}
				snapshot = next
				c.subjects[key.subject] = snapshot
			}
			snapshot.tokens[key.token] = now
		case errors.Is(err, ErrManagedCatalogSourceUnauthorized) || errors.Is(err, ErrManagedCatalogSourceIdentity):
			c.rejected[key] = now
			delete(c.subjects, key.subject)
		}
		flight.providers, flight.err = providers, err
		c.mu.Unlock()
		close(flight.done)
	}()
	return flight
}

func (m *ManagedCatalogs) pruneProviderCache() {
	c := &m.providerCache
	if c.ttl <= 0 {
		return
	}
	now := c.clock()
	c.mu.Lock()
	defer c.mu.Unlock()
	for subject, snapshot := range c.subjects {
		if now.Sub(snapshot.fetchedAt) >= c.ttl {
			delete(c.subjects, subject)
			continue
		}
		for hash, accepted := range snapshot.tokens {
			if now.Sub(accepted) >= c.tokenMemory() {
				delete(snapshot.tokens, hash)
			}
		}
	}
	for key, at := range c.rejected {
		if now.Sub(at) >= c.tokenMemory() {
			delete(c.rejected, key)
		}
	}
}
