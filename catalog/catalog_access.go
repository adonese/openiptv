package main

import (
	"context"
	"errors"
	"net/http"
	"time"
)

// Catalog access is an explicit entitlement to this deployment's provider.
// Authenticating an account or saving an unrelated IPTV provider never grants it.
var ErrAccountCatalogAccess = errors.New("account has no access to this catalog")

func catalogProviderVisible(ctx context.Context, providerID int64) bool {
	_, scoped := ctx.Value(accountScopeContextKey{}).(AccountScope)
	return !scoped || providerID == defaultProviderID
}

func (s *Store) AccountHasCatalogAccess(ctx context.Context, subject string) (bool, error) {
	if err := validateCatalogSubject(subject); err != nil {
		return false, err
	}
	var granted int
	err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM account_catalog_access WHERE subject_id=? AND provider_id=?`, subject, defaultProviderID).Scan(&granted)
	return granted == 1, err
}

func (s *Store) RequireAccountCatalogAccess(ctx context.Context, subject string) error {
	granted, err := s.AccountHasCatalogAccess(ctx, subject)
	if err != nil {
		return err
	}
	if !granted {
		return ErrAccountCatalogAccess
	}
	return nil
}

func (s *Store) SetAccountCatalogAccess(ctx context.Context, subject string, granted bool) error {
	if err := validateCatalogSubject(subject); err != nil {
		return err
	}
	if !granted {
		_, err := s.db.ExecContext(ctx, `DELETE FROM account_catalog_access WHERE subject_id=? AND provider_id=?`, subject, defaultProviderID)
		return err
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO account_catalog_access(subject_id, provider_id, granted_at)
		VALUES(?, ?, ?) ON CONFLICT(subject_id, provider_id) DO NOTHING
	`, subject, defaultProviderID, time.Now().UTC().UnixMilli())
	return err
}

func (s *Service) requireCatalogAccess(w http.ResponseWriter, r *http.Request, subject string) bool {
	if err := s.store.RequireAccountCatalogAccess(r.Context(), subject); err != nil {
		if errors.Is(err, ErrAccountCatalogAccess) {
			writeErrorCode(w, http.StatusForbidden, "catalog_access_required", "this account has no access to this catalog")
		} else {
			writeErrorMessage(w, http.StatusServiceUnavailable, "catalog access is temporarily unavailable")
		}
		return false
	}
	return true
}

func (s *Service) accountCatalogStatus(w http.ResponseWriter, r *http.Request, scope AccountScope) {
	provider, err := s.store.Provider(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	counts, health, err := s.store.Counts(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	recommendation, err := s.store.RecommendationSnapshotStatus(r.Context(), scope.StorageProfileID, time.Now().UTC())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if provider != nil {
		provider.BaseURL = statusSafeUpstreamOrigin(provider.BaseURL)
		provider.LastSyncError = ""
	}
	response := map[string]any{
		"provider": provider, "counts": counts, "health_counts": health,
		"recommendation": recommendation, "features": catalogFeatures,
	}
	if account := s.cachedProviderAccount(r.Context()); account != nil {
		response["subscription"] = account.subscription(time.Now().UTC())
	}
	writeJSON(w, http.StatusOK, response)
}
