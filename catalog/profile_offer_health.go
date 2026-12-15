package main

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

// Only the unclaimed compatibility profile can update shared provider health.
// A completed ownership migration deliberately reuses "default", so its
// account mapping must be checked before choosing the health store.
func profileHasPersonalOfferHealth(ctx context.Context, queryer interactionEffectQueryer, profileID string) (bool, error) {
	if profileID != defaultProfileID {
		return true, nil
	}
	var count int
	err := queryer.QueryRowContext(ctx, `SELECT COUNT(*) FROM account_profiles WHERE storage_profile_id=?`, profileID).Scan(&count)
	return count > 0, err
}

func applyProfileInteractionHealthTx(ctx context.Context, tx *sql.Tx, effect *interactionEffectRecord) error {
	var exists int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM catalog_offerings WHERE offer_id=?`, effect.OfferID).Scan(&exists); err != nil {
		return err
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	if exists == 0 {
		_, err := tx.ExecContext(ctx, `
			UPDATE interaction_effects SET health_status='INVALID_OFFER', health_changed=0, updated_at=?
			WHERE profile_id=? AND event_id=? AND health_status=''
		`, now.UnixMilli(), effect.ProfileID, effect.EventID)
		if err == nil {
			effect.HealthStatus = interactionEffectHealthInvalidOffer
			effect.HealthChanged = false
		}
		return err
	}
	// Acquire this profile/offer row before folding immutable events. Concurrent
	// PostgreSQL workers must not overwrite each other's accepted outcomes.
	if _, err := tx.ExecContext(ctx, `
		INSERT INTO profile_offer_health(profile_id, offer_id, consecutive_failures, updated_at)
		VALUES(?, ?, 0, ?)
		ON CONFLICT(profile_id, offer_id) DO UPDATE SET updated_at=profile_offer_health.updated_at
	`, effect.ProfileID, effect.OfferID, now.UnixMilli()); err != nil {
		return err
	}
	var current interactionOfferHealthState
	err := tx.QueryRowContext(ctx, `
		SELECT last_success_at, last_failure_at, consecutive_failures
		FROM profile_offer_health WHERE profile_id=? AND offer_id=?
	`, effect.ProfileID, effect.OfferID).Scan(&current.LastSuccessAt, &current.LastFailureAt, &current.ConsecutiveFailures)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	result, err := tx.ExecContext(ctx, `
		UPDATE interaction_effects SET health_status='APPLIED', updated_at=?
		WHERE profile_id=? AND event_id=? AND health_status=''
	`, now.UnixMilli(), effect.ProfileID, effect.EventID)
	if err != nil {
		return err
	}
	if changed, err := result.RowsAffected(); err != nil || changed != 1 {
		if err != nil {
			return err
		}
		return errors.New("interaction health effect disappeared")
	}
	wanted, err := foldProfileInteractionOfferHealth(ctx, tx, effect.ProfileID, effect.OfferID, interactionOfferHealthState{})
	if err != nil {
		return err
	}
	healthChanged := !sameInteractionOfferHealth(current, wanted)
	_, err = tx.ExecContext(ctx, `
		INSERT INTO profile_offer_health(profile_id, offer_id, last_success_at, last_failure_at, consecutive_failures, updated_at)
		VALUES(?, ?, ?, ?, ?, ?)
		ON CONFLICT(profile_id, offer_id) DO UPDATE SET
			last_success_at=excluded.last_success_at, last_failure_at=excluded.last_failure_at,
			consecutive_failures=excluded.consecutive_failures, updated_at=excluded.updated_at
	`, effect.ProfileID, effect.OfferID, nullableNullInt64(wanted.LastSuccessAt), nullableNullInt64(wanted.LastFailureAt),
		wanted.ConsecutiveFailures, now.UnixMilli())
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `
		UPDATE interaction_effects SET health_changed=?, updated_at=?
		WHERE profile_id=? AND event_id=? AND health_status='APPLIED'
	`, boolInt(healthChanged), now.UnixMilli(), effect.ProfileID, effect.EventID)
	if err == nil {
		effect.HealthStatus = interactionEffectHealthApplied
		effect.HealthChanged = healthChanged
	}
	return err
}
