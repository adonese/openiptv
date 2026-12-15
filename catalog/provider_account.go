package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"slices"
	"strings"
	"time"
)

const (
	providerAccountAction = "account_info"
	// The status route and alerts read a recent copy; probe gating needs the
	// current connection count.
	providerAccountStatusMaxAge = 10 * time.Minute
	providerAccountProbeMaxAge  = 30 * time.Second
	providerAccountFetchTimeout = 15 * time.Second
	// Warn this long before the subscription ends, once per day.
	providerAccountExpiryWarning = 14 * 24 * time.Hour
	providerAccountAlertInterval = 24 * time.Hour
	providerStatusActive         = "Active"
)

// ProviderAccount is the provider's own description of the subscription,
// normalized from player_api.php without an action. Credentials and the
// provider's welcome message are never kept.
type ProviderAccount struct {
	Authenticated        bool       `json:"authenticated"`
	Status               string     `json:"status"`
	ExpiresAt            *time.Time `json:"expires_at,omitempty"`
	Trial                bool       `json:"trial"`
	MaxConnections       int        `json:"max_connections"`
	ActiveConnections    int        `json:"active_connections"`
	AllowedOutputFormats []string   `json:"allowed_output_formats,omitempty"`
	// Timezone is the IANA zone the provider's archive (timeshift) URLs and
	// textual guide times are expressed in.
	Timezone  string    `json:"timezone,omitempty"`
	CheckedAt time.Time `json:"checked_at"`
}

// Usable reports whether the provider will serve this subscription.
func (a ProviderAccount) Usable(now time.Time) bool {
	// Panels that omit the status field still report auth.
	if !a.Authenticated || (a.Status != "" && !strings.EqualFold(a.Status, providerStatusActive)) {
		return false
	}
	return a.ExpiresAt == nil || a.ExpiresAt.After(now)
}

// ConnectionAvailable reports whether one more stream would fit the limit.
// An unknown limit (0) is treated as unlimited, as Xtream panels report it.
func (a ProviderAccount) ConnectionAvailable() bool {
	return a.MaxConnections <= 0 || a.ActiveConnections < a.MaxConnections
}

func (a ProviderAccount) location() *time.Location {
	if a.Timezone == "" {
		return nil
	}
	location, err := time.LoadLocation(a.Timezone)
	if err != nil {
		return nil
	}
	return location
}

// SubscriptionStatus is the viewer-safe projection of ProviderAccount served
// in /v1/status. It omits the live connection count.
type SubscriptionStatus struct {
	Status         string     `json:"status"`
	Usable         bool       `json:"usable"`
	ExpiresAt      *time.Time `json:"expires_at,omitempty"`
	Trial          bool       `json:"trial"`
	MaxConnections int        `json:"max_connections"`
	CheckedAt      time.Time  `json:"checked_at"`
}

func (a ProviderAccount) subscription(now time.Time) SubscriptionStatus {
	return SubscriptionStatus{
		Status: a.Status, Usable: a.Usable(now), ExpiresAt: a.ExpiresAt, Trial: a.Trial,
		MaxConnections: a.MaxConnections, CheckedAt: a.CheckedAt,
	}
}

// AccountInfo reads the subscription description. Xtream panels answer a
// player_api.php request without an action with user_info and server_info.
func (x *XtreamClient) AccountInfo(ctx context.Context) (ProviderAccount, error) {
	root, err := x.fetchObjectURL(ctx, providerAccountAction, x.apiURL("", nil))
	if err != nil {
		return ProviderAccount{}, err
	}
	return parseProviderAccount(root, time.Now().UTC())
}

func parseProviderAccount(root map[string]any, now time.Time) (ProviderAccount, error) {
	user, _ := root["user_info"].(map[string]any)
	if user == nil {
		return ProviderAccount{}, wrapUpstreamResponseError(providerAccountAction, errors.New("response has no user_info object"))
	}
	server, _ := root["server_info"].(map[string]any)
	account := ProviderAccount{
		Authenticated:     intValue(user, "auth") == 1,
		Status:            boundedUTF8(strings.TrimSpace(text(user, "status")), 64),
		ExpiresAt:         epochMillisFromUnixSeconds(text(user, "exp_date")),
		Trial:             intValue(user, "is_trial") == 1,
		MaxConnections:    max(intValue(user, "max_connections"), 0),
		ActiveConnections: max(intValue(user, "active_cons"), 0),
		CheckedAt:         now.UTC().Truncate(time.Millisecond),
	}
	if !account.Authenticated && account.Status == "" {
		account.Status = "Unauthorized"
	}
	for _, format := range texts(user, "allowed_output_formats") {
		format = strings.ToLower(strings.TrimSpace(format))
		if format != "" && len(format) <= 16 && !slices.Contains(account.AllowedOutputFormats, format) {
			account.AllowedOutputFormats = append(account.AllowedOutputFormats, format)
		}
		if len(account.AllowedOutputFormats) == 8 {
			break
		}
	}
	if server != nil {
		zone := strings.TrimSpace(text(server, "timezone"))
		if _, err := time.LoadLocation(zone); zone != "" && len(zone) <= 64 && err == nil {
			account.Timezone = zone
		}
	}
	return account, nil
}

// fetchObjectURL is fetchObject for a prepared URL and a log/metric label.
func (x *XtreamClient) fetchObjectURL(ctx context.Context, label, rawURL string) (map[string]any, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return nil, &UpstreamError{Action: label, Kind: upstreamFailureRequest, Err: err}
	}
	x.applyRequestHeaders(req)
	resp, err := x.doRequest(req, label)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, &UpstreamError{Action: label, Kind: upstreamFailureHTTPStatus, StatusCode: resp.StatusCode}
	}
	var out map[string]any
	dec := json.NewDecoder(io.LimitReader(resp.Body, 1<<20))
	dec.UseNumber()
	if err := dec.Decode(&out); err != nil || out == nil {
		if err == nil {
			err = errors.New("response must be an object")
		}
		return nil, wrapUpstreamResponseError(label, err)
	}
	return out, nil
}

func (s *Store) ProviderAccount(ctx context.Context, providerID int64) (*ProviderAccount, error) {
	var payload string
	err := s.db.QueryRowContext(ctx,
		`SELECT payload FROM provider_account_status WHERE provider_id=?`, providerID,
	).Scan(&payload)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var account ProviderAccount
	if err := json.Unmarshal([]byte(payload), &account); err != nil {
		return nil, fmt.Errorf("decode provider account: %w", err)
	}
	return &account, nil
}

func (s *Store) PutProviderAccount(ctx context.Context, providerID int64, account ProviderAccount) error {
	payload, err := json.Marshal(account)
	if err != nil {
		return err
	}
	_, err = s.db.ExecContext(ctx, `
		INSERT INTO provider_account_status(provider_id, payload, checked_at) VALUES(?, ?, ?)
		ON CONFLICT(provider_id) DO UPDATE SET payload=excluded.payload, checked_at=excluded.checked_at`,
		providerID, string(payload), account.CheckedAt.UnixMilli(),
	)
	return err
}

// cachedProviderAccount returns the in-memory copy, loading the persisted one
// after a restart. It never calls the provider.
func (s *Service) cachedProviderAccount(ctx context.Context) *ProviderAccount {
	if account := s.providerAccount.Load(); account != nil {
		return account
	}
	stored, err := s.store.ProviderAccount(ctx, defaultProviderID)
	if err != nil {
		log.Printf("provider account read failed: %v", redactError(err))
		return nil
	}
	if stored != nil {
		s.providerAccount.CompareAndSwap(nil, stored)
	}
	return s.providerAccount.Load()
}

// ProviderAccountStatus returns an account description no older than maxAge,
// asking the provider when the cached copy is older. When the provider fails
// it returns the cached copy (if any) together with the error.
func (s *Service) ProviderAccountStatus(ctx context.Context, maxAge time.Duration) (*ProviderAccount, error) {
	cached := s.cachedProviderAccount(ctx)
	if cached != nil && time.Since(cached.CheckedAt) <= maxAge {
		return cached, nil
	}
	account, err := s.providerAccountCalls.Do(ctx, struct{}{}, providerAccountFetchTimeout,
		func(ctx context.Context) (ProviderAccount, error) {
			account, err := s.upstream.AccountInfo(ctx)
			if err != nil {
				s.reportUpstreamFailure("provider_account", "", err)
				return ProviderAccount{}, err
			}
			s.recordProviderAccount(context.WithoutCancel(ctx), account)
			return account, nil
		})
	if err != nil {
		return cached, err
	}
	return &account, nil
}

func (s *Service) recordProviderAccount(ctx context.Context, account ProviderAccount) {
	previous := s.providerAccount.Swap(&account)
	if err := s.store.PutProviderAccount(ctx, defaultProviderID, account); err != nil {
		log.Printf("provider account write failed: %v", redactError(err))
	}
	if previous == nil || previous.Status != account.Status || previous.Authenticated != account.Authenticated ||
		!equalTimePointers(previous.ExpiresAt, account.ExpiresAt) || previous.Timezone != account.Timezone ||
		!slices.Equal(previous.AllowedOutputFormats, account.AllowedOutputFormats) ||
		previous.MaxConnections != account.MaxConnections {
		expires := ""
		if account.ExpiresAt != nil {
			expires = account.ExpiresAt.Format(time.RFC3339)
		}
		log.Printf("event=provider_account status=%q authenticated=%t expires_at=%q max_connections=%d formats=%q timezone=%q",
			account.Status, account.Authenticated, expires, account.MaxConnections,
			strings.Join(account.AllowedOutputFormats, ","), account.Timezone)
	}
	s.alertProviderAccount(account, time.Now().UTC())
}

func equalTimePointers(left, right *time.Time) bool {
	if left == nil || right == nil {
		return left == right
	}
	return left.Equal(*right)
}

// alertProviderAccount sends at most one Telegram alert per condition per day:
// an unusable subscription, or one that ends within two weeks.
func (s *Service) alertProviderAccount(account ProviderAccount, now time.Time) {
	var kind, detail string
	switch {
	case !account.Usable(now):
		kind = "subscription_unusable"
		detail = fmt.Sprintf("The provider reports this subscription as %q (authenticated=%t).", account.Status, account.Authenticated)
		if account.ExpiresAt != nil && !account.ExpiresAt.After(now) {
			detail = "The provider subscription expired on " + account.ExpiresAt.Format("2006-01-02") + "."
		}
	case account.ExpiresAt != nil && account.ExpiresAt.Sub(now) <= providerAccountExpiryWarning:
		kind = "subscription_expiring"
		days := int(account.ExpiresAt.Sub(now).Hours() / 24)
		detail = fmt.Sprintf("The provider subscription expires on %s (%d days).", account.ExpiresAt.Format("2006-01-02"), days)
	default:
		return
	}
	s.providerAccountAlertMu.Lock()
	last := s.providerAccountAlerts[kind]
	if !last.IsZero() && now.Sub(last) < providerAccountAlertInterval {
		s.providerAccountAlertMu.Unlock()
		return
	}
	if s.providerAccountAlerts == nil {
		s.providerAccountAlerts = make(map[string]time.Time)
	}
	s.providerAccountAlerts[kind] = now
	s.providerAccountAlertMu.Unlock()
	s.incidents.ReportSubscription(kind, detail)
}

// syncPreflight stops a catalog sync before it downloads the full listings
// from a provider that has said it will not serve this subscription. An
// account-info failure is not conclusive and lets the sync proceed.
func (s *Service) syncPreflight(ctx context.Context) error {
	account, err := s.ProviderAccountStatus(ctx, 0)
	if err != nil || account == nil {
		return nil
	}
	if !account.Usable(time.Now().UTC()) {
		return &UpstreamError{
			Action: providerAccountAction, Kind: upstreamFailureSubscription,
			Err: fmt.Errorf("provider reports subscription status %q", account.Status),
		}
	}
	return nil
}

// streamProbeConnectionFree reports whether an automatic probe may use a
// subscription connection now. A viewer always has priority: a busy or
// unknown connection count defers the probe.
func (s *Service) streamProbeConnectionFree(ctx context.Context) bool {
	account, err := s.ProviderAccountStatus(ctx, providerAccountProbeMaxAge)
	if err != nil || account == nil {
		return false
	}
	if time.Since(account.CheckedAt) > providerAccountProbeMaxAge {
		return false
	}
	return account.Usable(time.Now().UTC()) && account.ConnectionAvailable()
}
