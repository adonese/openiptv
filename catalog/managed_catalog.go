package main

import (
	"context"
	"errors"
	"maps"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const maximumManagedRuntimes = 8
const managedRuntimeIdleTTL = 10 * time.Minute

// The manager never uses a provider ID alone as a tenant key. Ownership is
// checked against the account service before every acquisition, through a
// short-lived cache of the caller's provider list (managed_catalog_cache.go).
type ManagedCatalogs struct {
	root        *Service
	rootHandler http.Handler
	ctx         context.Context
	cancel      context.CancelFunc
	mu          sync.Mutex
	entries     map[string]*managedRuntimeEntry
	changed     chan struct{}
	closed      bool
	closeOnce   sync.Once
	newRuntime  func(context.Context, Config, *Store, string, string) (*TenantRuntime, error)
	fetch       func(context.Context, string, string, string) ([]ManagedCatalogProvider, error)
	janitor     sync.WaitGroup

	providerCache managedProviderCache
}

type managedRuntimeEntry struct {
	mu         sync.RWMutex
	subject    string
	providerID string
	revision   int64
	runtime    *TenantRuntime
	// Admission and cleanup state is protected by ManagedCatalogs.mu.
	users    int
	lastUsed time.Time
	retired  bool
	closing  chan struct{}
	drained  chan struct{}
}

func NewManagedCatalogs(ctx context.Context, root *Service) *ManagedCatalogs {
	life, cancel := context.WithCancel(ctx)
	manager := &ManagedCatalogs{root: root, rootHandler: root.Routes(), ctx: life, cancel: cancel,
		entries: make(map[string]*managedRuntimeEntry), changed: make(chan struct{}),
		newRuntime: NewTenantRuntime, fetch: FetchManagedCatalogProviders,
		providerCache: newManagedProviderCache(root.cfg.ManagedProviderCacheTTL)}
	manager.janitor.Add(1)
	go func() {
		defer manager.janitor.Done()
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-life.Done():
				return
			case <-ticker.C:
				manager.evictIdle()
				manager.pruneProviderCache()
			}
		}
	}()
	return manager
}

func validateManagedCatalogConfig(cfg Config) error {
	if cfg.ManagedAccountURL == "" && cfg.ManagedCatalogURL == "" {
		return nil
	}
	if !cfg.AccountAuth.Enabled {
		return errors.New("managed catalogs require account authentication")
	}
	account, err := url.Parse(cfg.ManagedAccountURL)
	if err != nil || account.Host == "" || account.User != nil || account.RawQuery != "" || account.Fragment != "" ||
		(account.Scheme != "https" && !(account.Scheme == "http" && net.ParseIP(account.Hostname()).IsLoopback())) {
		return errors.New("managed_account_url must use HTTPS or a loopback HTTP address without credentials, query or fragment")
	}
	catalog, err := url.Parse(cfg.ManagedCatalogURL)
	if err != nil || catalog.Host == "" || catalog.Scheme != "https" || catalog.User != nil || catalog.RawQuery != "" || catalog.Fragment != "" || (catalog.Path != "" && catalog.Path != "/") {
		return errors.New("managed_catalog_url must be an HTTPS origin")
	}
	return nil
}

func (m *ManagedCatalogs) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Public releases and operator APIs belong to the root service. Only
		// authenticated catalog/account routes may select a managed provider.
		if !strings.HasPrefix(r.URL.Path, "/v1/") || strings.HasPrefix(r.URL.Path, "/v1/app/") ||
			r.URL.Path == "/v1/me/stream-observations" || r.URL.Path == "/v1/me/playback-sessions" ||
			viewerProfilesPath(r.URL.Path) {
			m.rootHandler.ServeHTTP(w, r)
			return
		}
		token, bearer := strictBearerCredential(r)
		if !bearer || bearerMatches(r, m.root.cfg.ReadToken) || bearerMatches(r, m.root.cfg.AdminToken) {
			m.rootHandler.ServeHTTP(w, r)
			return
		}
		setPrivateNoStore(w)
		if m.root.accountVerifier == nil {
			writeBearerUnauthorized(w)
			return
		}
		claims, err := m.root.accountVerifier.Verify(r.Context(), token)
		if err != nil {
			writeCatalogVerificationError(w, r, err)
			return
		}
		if len(r.Header.Values(managedCatalogProviderHeader)) > 1 {
			writeErrorMessage(w, http.StatusBadRequest, "provider selector must be specified once")
			return
		}
		selected := r.Header.Get(managedCatalogProviderHeader)
		if selected != "" && !managedCatalogProviderIDPattern.MatchString(selected) {
			writeManagedCatalogError(w, ErrManagedCatalogProviderNotFound)
			return
		}
		providers, err := m.managedProviders(r.Context(), token, claims.Subject)
		if err != nil {
			writeManagedCatalogError(w, err)
			return
		}
		m.retireRemovedProviders(claims.Subject, providers)
		// The pre-platform catalog has exactly one verified owner. Reuse it
		// only when their owned source explicitly identifies this deployment.
		// No new subject or different selected provider can inherit it.
		legacy, err := m.legacyOwnerSource(r.Context(), claims.Subject, selected, providers)
		if err != nil {
			writeManagedCatalogError(w, err)
			return
		}
		if legacy {
			if selected == "" {
				selected = providers[0].ID
			}
			m.rootHandler.ServeHTTP(w, withTVTenant(r, selected))
			return
		}
		provider, err := SelectManagedCatalogProvider(providers, selected)
		if err != nil {
			writeManagedCatalogError(w, err)
			return
		}
		r = withTVTenant(r, provider.ID)
		entry, release, err := m.acquire(r.Context(), claims.Subject, provider.ID)
		if err != nil {
			if !errors.Is(err, context.Canceled) {
				writeManagedCatalogError(w, err)
			}
			return
		}
		defer release()
		for {
			entry.mu.RLock()
			if entry.runtime != nil && entry.revision == provider.Revision {
				func() { defer entry.mu.RUnlock(); entry.runtime.Handler.ServeHTTP(w, r) }()
				return
			}
			stale := entry.revision > provider.Revision
			entry.mu.RUnlock()
			if stale {
				writeErrorCode(w, http.StatusConflict, "provider_changed", "provider changed; retry the request")
				return
			}
			entry.mu.Lock()
			// A concurrent replacement may have advanced the revision after the
			// read lock above was released. Never install an older source under
			// the write lock, even when the newer construction failed.
			if entry.revision > provider.Revision {
				entry.mu.Unlock()
				writeErrorCode(w, http.StatusConflict, "provider_changed", "provider changed; retry the request")
				return
			}
			if entry.runtime == nil || entry.revision < provider.Revision {
				// Fence the highest observed account revision before attempting any
				// replacement. A bad endpoint or transient provisioning failure must
				// not permit a delayed bootstrap response to revive old credentials.
				entry.revision = provider.Revision
				if entry.runtime != nil {
					_ = entry.runtime.Close()
					entry.runtime = nil
				}
				cfg := m.root.cfg
				cfg.ManagedAccountURL, cfg.ManagedCatalogURL = "", ""
				cfg.UpstreamBaseURL = provider.Configuration.Endpoint
				cfg.UpstreamUsername = provider.Configuration.Username
				cfg.UpstreamPassword = provider.Configuration.Password
				cfg.managedSourceHeaders, err = managedCatalogSourceHeaders(provider.Configuration)
				if err != nil {
					entry.mu.Unlock()
					writeManagedCatalogError(w, err)
					return
				}
				cfg.UserAgent = ""
				cfg.ProviderName = provider.DisplayName
				cfg.ManagedSourceRevision = provider.Revision
				cfg.SyncOnStart = false
				// Operator-only integrations and stream-consuming probes are
				// not implicitly enabled for another account's subscription.
				cfg.TelegramAlerts = TelegramAlertConfig{}
				cfg.StreamProbes.Enabled = false
				cfg.MediaSegments = MediaSegmentConfig{}
				cfg.AnimeFiller = AnimeFillerConfig{}
				cfg.MetadataEnrichment.TMDB.Episodes = false
				cfg.Recommendations.AIReranker = AIRecommendationConfig{}
				cfg.GenreClassification = GenreClassificationConfig{}
				runtime, runtimeErr := m.newRuntime(m.ctx, cfg, m.root.store, claims.Subject, provider.ID)
				if runtimeErr != nil {
					entry.mu.Unlock()
					writeManagedCatalogError(w, ErrManagedCatalogSourceUnavailable)
					return
				}
				runtime.Service.accountVerifier = m.root.accountVerifier
				runtime.Service.viewerProfileStore = m.root.store
				entry.runtime = runtime
			}
			entry.mu.Unlock()
		}
	})
}

func (m *ManagedCatalogs) legacyOwnerSource(ctx context.Context, subject, selected string, providers []ManagedCatalogProvider) (bool, error) {
	var verified int
	err := m.root.store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM default_owner_migrations m JOIN account_profiles a
        ON a.subject_id=m.owner_subject AND a.profile_id='default' AND a.storage_profile_id='default'
        WHERE m.owner_subject=? AND m.phase='COMPLETE'`, subject).Scan(&verified)
	if err != nil {
		return false, ErrManagedCatalogSourceUnavailable
	}
	if verified != 1 {
		return false, nil
	}
	matches := 0
	for _, provider := range providers {
		if selected != "" && provider.ID != selected {
			continue
		}
		config := provider.Configuration
		switch provider.Kind {
		case "catalog_server":
			endpoint := strings.TrimRight(config.Endpoint, "/")
			// Existing onboarding accepts origin, /v1, and /openapi.yaml.
			endpoint = strings.TrimSuffix(strings.TrimSuffix(endpoint, "/openapi.yaml"), "/v1")
			if endpoint == strings.TrimRight(m.root.cfg.ManagedCatalogURL, "/") {
				matches++
			}
		case "xtream":
			if normalizeBaseURL(config.Endpoint) == normalizeBaseURL(m.root.cfg.UpstreamBaseURL) && config.Username == m.root.cfg.UpstreamUsername && config.Password == m.root.cfg.UpstreamPassword {
				headers, err := managedCatalogSourceHeaders(config)
				if err != nil {
					return false, err
				}
				if maps.Equal(headers, m.root.upstream.defaultHeaders()) {
					matches++
				}
			}
		}
	}
	if selected == "" && len(providers) != 1 {
		return false, nil
	}
	return matches == 1, nil
}

func (m *ManagedCatalogs) acquire(ctx context.Context, subject, providerID string) (*managedRuntimeEntry, func(), error) {
	key, err := tenantSchemaName(subject, providerID)
	if err != nil {
		return nil, nil, ErrManagedCatalogProviderInvalid
	}
	for {
		if err := ctx.Err(); err != nil {
			return nil, nil, err
		}
		m.mu.Lock()
		// Cancellation can arrive while this caller waits for admission. Do
		// not pin a namespace or construct a runtime for a departed request.
		if err := ctx.Err(); err != nil {
			m.mu.Unlock()
			return nil, nil, err
		}
		if m.closed || m.ctx.Err() != nil {
			m.mu.Unlock()
			return nil, nil, ErrManagedCatalogSourceUnavailable
		}
		entry := m.entries[key]
		if entry != nil && entry.retired {
			m.mu.Unlock()
			return nil, nil, ErrManagedCatalogProviderNotFound
		}
		if entry != nil && entry.closing != nil {
			done := entry.closing
			m.mu.Unlock()
			if err := m.waitForRuntimeClose(ctx, done); err != nil {
				return nil, nil, err
			}
			continue
		}
		if entry == nil {
			closing := false
			for candidate, other := range m.entries {
				if other.users == 0 && time.Since(other.lastUsed) >= managedRuntimeIdleTTL {
					m.startRuntimeCloseLocked(candidate, other)
				}
				closing = closing || other.closing != nil
			}
			if len(m.entries) >= maximumManagedRuntimes {
				changed := m.changed
				m.mu.Unlock()
				if !closing {
					return nil, nil, ErrManagedCatalogSourceUnavailable
				}
				if err := m.waitForRuntimeClose(ctx, changed); err != nil {
					return nil, nil, err
				}
				continue
			}
			entry = &managedRuntimeEntry{subject: subject, providerID: providerID}
			m.entries[key] = entry
		}
		entry.users++
		entry.lastUsed = time.Now()
		m.mu.Unlock()
		return entry, func() {
			m.mu.Lock()
			entry.users--
			entry.lastUsed = time.Now()
			var closing <-chan struct{}
			if entry.users == 0 {
				if entry.drained != nil {
					close(entry.drained)
					entry.drained = nil
				}
				if entry.retired && m.entries[key] == entry {
					closing = m.startRuntimeCloseLocked(key, entry)
				}
			}
			m.mu.Unlock()
			if closing != nil {
				<-closing
			}
		}, nil
	}
}

func (m *ManagedCatalogs) waitForRuntimeClose(ctx context.Context, done <-chan struct{}) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-m.ctx.Done():
		return ErrManagedCatalogSourceUnavailable
	case <-done:
		return nil
	}
}

// The map retains namespace ownership, and closing entries still count against
// the runtime limit, until every request, worker and database pool has stopped.
// Slow shutdown only blocks waiters for this namespace or for a full manager;
// it never holds the shared admission mutex while doing that work.
func (m *ManagedCatalogs) startRuntimeCloseLocked(key string, entry *managedRuntimeEntry) <-chan struct{} {
	if entry.closing != nil {
		return entry.closing
	}
	entry.closing = make(chan struct{})
	var drained <-chan struct{}
	if entry.users > 0 {
		entry.drained = make(chan struct{})
		drained = entry.drained
	}
	go func() {
		if drained != nil {
			<-drained
		}
		entry.mu.Lock()
		if entry.runtime != nil {
			_ = entry.runtime.Close()
			entry.runtime = nil
		}
		entry.mu.Unlock()
		m.mu.Lock()
		if m.entries[key] == entry {
			delete(m.entries, key)
		}
		close(entry.closing)
		close(m.changed)
		m.changed = make(chan struct{})
		m.mu.Unlock()
	}()
	return entry.closing
}

func (m *ManagedCatalogs) Close() {
	m.closeOnce.Do(func() {
		m.mu.Lock()
		m.closed = true
		done := make([]<-chan struct{}, 0, len(m.entries))
		for key, entry := range m.entries {
			done = append(done, m.startRuntimeCloseLocked(key, entry))
		}
		m.mu.Unlock()
		m.cancel()
		m.janitor.Wait()
		for _, closed := range done {
			<-closed
		}
	})
}

func writeManagedCatalogError(w http.ResponseWriter, err error) {
	status, code := http.StatusServiceUnavailable, "catalog_unavailable"
	switch {
	case errors.Is(err, ErrManagedCatalogSourceUnauthorized):
		status, code = http.StatusUnauthorized, "account_authorization_required"
	case errors.Is(err, ErrManagedCatalogSourceIdentity):
		status, code = http.StatusForbidden, "account_identity_mismatch"
	case errors.Is(err, ErrManagedCatalogProviderNotFound):
		status, code = http.StatusNotFound, "account_provider_not_found"
	case errors.Is(err, ErrManagedCatalogProviderRequired):
		status, code = http.StatusConflict, "account_provider_required"
	case errors.Is(err, ErrManagedCatalogProviderUnsupported), errors.Is(err, ErrManagedCatalogProviderInvalid):
		status, code = http.StatusUnprocessableEntity, "account_provider_unsupported"
	}
	writeErrorCode(w, status, code, err.Error())
}

func (m *ManagedCatalogs) evictIdle() {
	m.mu.Lock()
	done := make([]<-chan struct{}, 0, len(m.entries))
	for key, entry := range m.entries {
		if entry.users == 0 && time.Since(entry.lastUsed) >= managedRuntimeIdleTTL {
			done = append(done, m.startRuntimeCloseLocked(key, entry))
		}
	}
	m.mu.Unlock()
	for _, closed := range done {
		<-closed
	}
}

func (m *ManagedCatalogs) retireRemovedProviders(subject string, providers []ManagedCatalogProvider) {
	current := make(map[string]bool, len(providers))
	for _, provider := range providers {
		current[provider.ID] = true
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	for key, entry := range m.entries {
		if entry.subject == subject && !current[entry.providerID] {
			entry.retired = true
			if entry.users == 0 {
				m.startRuntimeCloseLocked(key, entry)
			}
		}
	}
}
