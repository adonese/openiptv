package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"
	"strings"
)

// The allocation, salt and two model suffixes are immutable for this A/A.
// Changing the population or scoring policy requires a new experiment version.
const holdoutVersion = "profile-aa-v1"

func (s *Store) recommendationArm(ctx context.Context, q sqlQueryer, profile string) (string, error) {
	if !s.profileHoldout {
		return "baseline", nil
	}
	// A migrated owner's original tenant uses the legacy default storage ID.
	// Recover the same opaque subject/viewer key used by their other providers.
	if profile == defaultProfileID {
		var subject, id string
		err := q.QueryRowContext(ctx, "SELECT subject_id,profile_id FROM account_profiles WHERE storage_profile_id=?", profile).Scan(&subject, &id)
		if err == nil {
			profile = accountStorageProfileID(subject, id)
		} else if !errors.Is(err, sql.ErrNoRows) {
			return "", err
		}
	}
	return fixedProfileArm(profile), nil
}

func fixedProfileArm(profile string) string {
	bucket := sha256.Sum256([]byte(holdoutVersion + "\x00" + profile))
	if bucket[0] < 128 {
		return "a"
	}
	return "b"
}

func modelInArm(base, arm string) string {
	if arm == "baseline" {
		return base
	}
	return base + "~" + holdoutVersion + "-" + arm
}

func publishedArm(model string) string {
	for _, arm := range []string{"a", "b"} {
		if strings.HasSuffix(model, "~"+holdoutVersion+"-"+arm) {
			return arm
		}
	}
	if strings.Contains(model, "~profile-aa-") {
		return "unknown"
	}
	return "baseline"
}

func rankingModel(model string) string {
	arm := publishedArm(model)
	if arm == "baseline" {
		return model
	}
	return strings.TrimSuffix(model, "~"+holdoutVersion+"-"+arm)
}

// Both A/A arms use exactly the pre-experiment score/exploration seed.
func recommendationRankSalt(input recommendationBuildJobInput) string {
	input.ModelVersion = rankingModel(input.ModelVersion)
	input.ReplacesRevision = 0
	return recommendationBuildKey(input)
}
