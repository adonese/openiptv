package main

import (
	"context"
	"errors"
	"log"
	"time"
)

// Warm recently active viewers after catalog changes, including progress
// reconciliation and the rendered Home variants their clients request.
const (
	homePrewarmActiveWindow = 14 * 24 * time.Hour
	homePrewarmTimeout      = 10 * time.Minute
	homePrewarmFeedLimit    = 30
)

// recentlyActiveAccountScopes lists account profiles whose progress changed since
// the given time.
func (s *Store) recentlyActiveAccountScopes(ctx context.Context, since time.Time) ([]AccountScope, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT ap.subject_id, ap.profile_id, ap.storage_profile_id FROM account_profiles ap
		WHERE EXISTS (
			SELECT 1 FROM account_playback_progress pp
			WHERE pp.subject_id=ap.subject_id AND pp.profile_id=ap.profile_id AND pp.updated_at>=?
		)
		ORDER BY ap.subject_id, ap.profile_id
	`, since.UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var scopes []AccountScope
	for rows.Next() {
		var scope AccountScope
		if err := rows.Scan(&scope.Subject, &scope.ProfileID, &scope.StorageProfileID); err != nil {
			return nil, err
		}
		scopes = append(scopes, scope)
	}
	return scopes, rows.Err()
}

// PrewarmAccountHomes fills the response cache after reconciling progress.
// With onlyStale, skip accounts whose cached catalog version is still current.
func (s *Service) PrewarmAccountHomes(ctx context.Context, now time.Time, onlyStale bool) (int, error) {
	scopes, err := s.store.recentlyActiveAccountScopes(ctx, now.Add(-homePrewarmActiveWindow))
	if err != nil {
		return 0, err
	}
	warmed := 0
	for _, scope := range scopes {
		if err := ctx.Err(); err != nil {
			return warmed, err
		}
		if onlyStale {
			keys := s.accountHomes.prewarmKeys(scope, now)
			version, err := s.accountHomeVersion(ctx, keys[0])
			if err != nil {
				return warmed, err
			}
			reconciled, err := s.store.progressReconciledAt(ctx, accountProgressCursorScope(scope), version.IdentityEpoch)
			if err != nil {
				return warmed, err
			}
			changed := false
			for _, key := range keys {
				changed = changed || s.accountHomes.catalogChanged(key, version)
			}
			if reconciled && !changed {
				continue
			}
		}
		if err := s.prewarmAccountHome(ctx, scope); err != nil {
			if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
				return warmed, err
			}
			log.Printf("event=home_prewarm_skipped error=%q", redactError(err))
			continue
		}
		warmed++
	}
	return warmed, nil
}

func (s *Service) prewarmAccountHome(ctx context.Context, scope AccountScope) error {
	if err := s.store.validateAccountScope(ctx, scope); err != nil {
		return err
	}
	scoped := context.WithValue(ctx, accountScopeContextKey{}, scope)
	if err := s.store.reconcileSharedProgressWithin(scoped, &scope, 0); err != nil {
		return err
	}
	for _, key := range s.accountHomes.prewarmKeys(scope, time.Now()) {
		if _, _, err := s.loadAccountHome(ctx, key); err != nil {
			return err
		}
	}
	return nil
}

// prewarmAccountHomes runs one prewarm at a time, detached from the caller.
// After a publish every recent account is warmed; the periodic check warms only
// accounts whose reconcile is behind the epoch and waits out a running sync.
func (s *Service) prewarmAccountHomes(reason string, onlyStale bool) {
	if s == nil || s.store == nil || (onlyStale && s.syncRunning.Load()) ||
		!s.homePrewarmRunning.CompareAndSwap(false, true) {
		return
	}
	go func() {
		defer s.homePrewarmRunning.Store(false)
		s.runHomePrewarm(context.Background(), reason, onlyStale)
	}()
}

func (s *Service) runHomePrewarm(ctx context.Context, reason string, onlyStale bool) {
	ctx, cancel := context.WithTimeout(ctx, homePrewarmTimeout)
	defer cancel()
	started := time.Now()
	warmed, err := s.PrewarmAccountHomes(ctx, started, onlyStale)
	if err != nil {
		log.Printf("event=home_prewarm reason=%s warmed=%d duration=%q error=%q",
			reason, warmed, time.Since(started).Round(time.Millisecond), redactError(err))
		return
	}
	if warmed > 0 || !onlyStale {
		log.Printf("event=home_prewarm reason=%s warmed=%d duration=%q",
			reason, warmed, time.Since(started).Round(time.Millisecond))
	}
}
