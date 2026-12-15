package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
)

const (
	managedCatalogSourceMaxBytes = 2 << 20
	managedCatalogSourceTimeout  = 10 * time.Second
	managedCatalogProviderHeader = "X-OpenIPTV-Provider-ID"
)

var (
	ErrManagedCatalogSourceUnavailable   = errors.New("account provider service is unavailable")
	ErrManagedCatalogSourceIdentity      = errors.New("account provider identity does not match the current account")
	ErrManagedCatalogSourceInvalid       = errors.New("account provider response is invalid")
	ErrManagedCatalogSourceUnauthorized  = errors.New("account provider service rejected the current authorization")
	ErrManagedCatalogProviderRequired    = errors.New("select an account provider")
	ErrManagedCatalogProviderNotFound    = errors.New("account provider not found")
	ErrManagedCatalogProviderUnsupported = errors.New("account provider type is not supported by managed catalogs")
	ErrManagedCatalogProviderInvalid     = errors.New("account provider configuration is incomplete or invalid")
	managedCatalogProviderIDPattern      = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
)

// Configuration is returned only to the catalog backend and remains in memory.
// Never include this type in API responses, logs, job payloads, or plaintext state.
type ManagedCatalogProvider struct {
	ID            string                      `json:"id"`
	Kind          string                      `json:"kind"`
	Revision      int64                       `json:"revision"`
	DisplayName   string                      `json:"display_name"`
	Configuration ManagedCatalogConfiguration `json:"configuration"`
}

type ManagedCatalogConfiguration struct {
	Endpoint string            `json:"endpoint"`
	Username string            `json:"username"`
	Password string            `json:"password"`
	Extra    map[string]string `json:"extra"`
}

// FetchManagedCatalogProviders accepts only the configured trusted account API
// base. Its caller independently verifies the JWT and supplies that token's
// exact subject; account response fields can never choose the catalog tenant.
func FetchManagedCatalogProviders(ctx context.Context, base, token, subject string) ([]ManagedCatalogProvider, error) {
	if validateCatalogSubject(subject) != nil || token == "" || strings.ContainsAny(token, " \t\r\n") {
		return nil, ErrManagedCatalogSourceUnauthorized
	}
	endpoint, err := url.Parse(base)
	if err != nil || endpoint.Host == "" || (endpoint.Scheme != "https" && endpoint.Scheme != "http") ||
		endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" || strings.TrimSpace(base) != base {
		return nil, ErrManagedCatalogSourceUnavailable
	}
	endpoint.Path = strings.TrimRight(endpoint.Path, "/") + "/v1/bootstrap"
	endpoint.RawPath = ""
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint.String(), nil)
	if err != nil {
		return nil, ErrManagedCatalogSourceUnavailable
	}
	request.Header.Set("Authorization", "Bearer "+token)
	request.Header.Set("Accept", "application/json")
	client := &http.Client{
		Timeout:       managedCatalogSourceTimeout,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	response, err := client.Do(request)
	if err != nil {
		// Do not expose URLs or response details from an account service that
		// handles provider credentials.
		return nil, ErrManagedCatalogSourceUnavailable
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusUnauthorized || response.StatusCode == http.StatusForbidden {
		return nil, ErrManagedCatalogSourceUnauthorized
	}
	if response.StatusCode != http.StatusOK {
		return nil, ErrManagedCatalogSourceUnavailable
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, managedCatalogSourceMaxBytes+1))
	if err != nil {
		return nil, ErrManagedCatalogSourceUnavailable
	}
	defer clear(body)
	if len(body) > managedCatalogSourceMaxBytes {
		return nil, ErrManagedCatalogSourceInvalid
	}
	var bootstrap struct {
		SyncVersion int `json:"sync_version"`
		Account     struct {
			Subject string `json:"subject"`
		} `json:"account"`
		Providers []ManagedCatalogProvider `json:"providers"`
	}
	if err := json.Unmarshal(body, &bootstrap); err != nil || bootstrap.SyncVersion != 1 {
		return nil, ErrManagedCatalogSourceInvalid
	}
	if bootstrap.Account.Subject != subject {
		return nil, ErrManagedCatalogSourceIdentity
	}
	if len(bootstrap.Providers) > 200 {
		return nil, ErrManagedCatalogSourceInvalid
	}
	seen := make(map[string]struct{}, len(bootstrap.Providers))
	for _, provider := range bootstrap.Providers {
		if !managedCatalogProviderIDPattern.MatchString(provider.ID) || provider.Revision < 1 ||
			strings.TrimSpace(provider.Kind) != provider.Kind || provider.Kind == "" || len(provider.Kind) > 32 ||
			len(provider.DisplayName) > 512 || len(provider.Configuration.Endpoint) > 8192 ||
			len(provider.Configuration.Username) > 2048 || len(provider.Configuration.Password) > 8192 ||
			len(provider.Configuration.Extra) > 16 {
			return nil, ErrManagedCatalogSourceInvalid
		}
		if _, duplicate := seen[provider.ID]; duplicate {
			return nil, ErrManagedCatalogSourceInvalid
		}
		seen[provider.ID] = struct{}{}
	}
	return bootstrap.Providers, nil
}

// SelectManagedCatalogProvider never falls back after an explicit selection.
// Without a selection, only a single supported source can be selected safely.
func SelectManagedCatalogProvider(providers []ManagedCatalogProvider, providerID string) (ManagedCatalogProvider, error) {
	if providerID != "" && !managedCatalogProviderIDPattern.MatchString(providerID) {
		return ManagedCatalogProvider{}, ErrManagedCatalogProviderNotFound
	}
	var selected *ManagedCatalogProvider
	for index := range providers {
		provider := &providers[index]
		if providerID != "" {
			if provider.ID == providerID {
				selected = provider
				break
			}
			continue
		}
		if provider.Kind != "xtream" {
			continue
		}
		if selected != nil {
			return ManagedCatalogProvider{}, ErrManagedCatalogProviderRequired
		}
		selected = provider
	}
	if selected == nil {
		return ManagedCatalogProvider{}, ErrManagedCatalogProviderNotFound
	}
	if selected.Kind != "xtream" {
		return ManagedCatalogProvider{}, ErrManagedCatalogProviderUnsupported
	}
	endpoint, err := url.Parse(selected.Configuration.Endpoint)
	if err != nil || endpoint.Host == "" || (endpoint.Scheme != "http" && endpoint.Scheme != "https") ||
		endpoint.User != nil || endpoint.Fragment != "" || endpoint.RawQuery != "" || endpoint.ForceQuery || selected.Configuration.Username == "" || selected.Configuration.Password == "" {
		return ManagedCatalogProvider{}, ErrManagedCatalogProviderInvalid
	}
	return *selected, nil
}
