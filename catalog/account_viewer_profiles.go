package main

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const viewerProfileHeader = "X-OpenIPTV-Profile-ID"
const maximumViewerProfiles = 8

var (
	ErrViewerProfileNotFound = errors.New("profile not found")
	ErrViewerProfileLimit    = errors.New("an account can have at most eight profiles")
	ErrViewerProfileName     = errors.New("profile name must contain 1 to 40 characters without control characters")
	ErrDefaultProfileDelete  = errors.New("the main profile cannot be deleted")
)

// Viewer profiles belong to the account. Providers and credentials remain shared;
// each provider's store maps the viewer to its own isolated personalization rows.
type ViewerProfile struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	IsKids    bool   `json:"is_kids"`
	IsDefault bool   `json:"is_default"`
}

func defaultViewerProfile() ViewerProfile {
	return ViewerProfile{ID: defaultProfileID, Name: "Main", IsDefault: true}
}

func normalizeViewerProfileName(name string) (string, error) {
	name = strings.TrimSpace(name)
	if !utf8.ValidString(name) || utf8.RuneCountInString(name) < 1 || utf8.RuneCountInString(name) > 40 ||
		strings.ContainsFunc(name, unicode.IsControl) {
		return "", ErrViewerProfileName
	}
	return name, nil
}

func validViewerProfileID(id string) bool {
	if id == defaultProfileID {
		return true
	}
	if len(id) != 34 || !strings.HasPrefix(id, "p_") {
		return false
	}
	_, err := hex.DecodeString(id[2:])
	return err == nil && strings.ToLower(id) == id
}

func (s *Store) ViewerProfile(ctx context.Context, subject, id string) (ViewerProfile, error) {
	if validateCatalogSubject(subject) != nil || !validViewerProfileID(id) {
		return ViewerProfile{}, ErrViewerProfileNotFound
	}
	profile := ViewerProfile{ID: id, IsDefault: id == defaultProfileID}
	var kids int
	err := s.db.QueryRowContext(ctx, `SELECT name, is_kids FROM account_viewer_profiles
		WHERE subject_id=? AND profile_id=? AND deleted_at IS NULL`, subject, id).Scan(&profile.Name, &kids)
	if errors.Is(err, sql.ErrNoRows) {
		if id == defaultProfileID {
			return defaultViewerProfile(), nil
		}
		return ViewerProfile{}, ErrViewerProfileNotFound
	}
	profile.IsKids = kids != 0
	return profile, err
}

func (s *Store) ListViewerProfiles(ctx context.Context, subject string) ([]ViewerProfile, error) {
	if _, err := s.EnsureAccountScope(ctx, subject); err != nil {
		return nil, err
	}
	primary, err := s.ViewerProfile(ctx, subject, defaultProfileID)
	if err != nil {
		return nil, err
	}
	rows, err := s.db.QueryContext(ctx, `SELECT v.profile_id, v.name, v.is_kids
		FROM account_viewer_profiles v JOIN account_profiles a
		ON a.subject_id=v.subject_id AND a.profile_id=v.profile_id
		WHERE v.subject_id=? AND v.profile_id<>? AND v.deleted_at IS NULL
		ORDER BY a.created_at, v.profile_id`, subject, defaultProfileID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	profiles := []ViewerProfile{primary}
	for rows.Next() {
		var profile ViewerProfile
		var kids int
		if err := rows.Scan(&profile.ID, &profile.Name, &kids); err != nil {
			return nil, err
		}
		profile.IsKids = kids != 0
		profiles = append(profiles, profile)
	}
	return profiles, rows.Err()
}

func (s *Store) CreateViewerProfile(ctx context.Context, subject, name string, kids bool) (ViewerProfile, error) {
	name, err := normalizeViewerProfileName(name)
	if err != nil {
		return ViewerProfile{}, err
	}
	if _, err := s.EnsureAccountScope(ctx, subject); err != nil {
		return ViewerProfile{}, err
	}
	var random [16]byte
	if _, err := rand.Read(random[:]); err != nil {
		return ViewerProfile{}, err
	}
	profile := ViewerProfile{ID: "p_" + hex.EncodeToString(random[:]), Name: name, IsKids: kids}
	err = withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		// Lock the account's primary row so concurrent creates share the same limit.
		if _, err := tx.ExecContext(ctx, `UPDATE account_profiles SET updated_at=updated_at
			WHERE subject_id=? AND profile_id=?`, subject, defaultProfileID); err != nil {
			return err
		}
		var count int
		if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM account_viewer_profiles
			WHERE subject_id=? AND profile_id<>? AND deleted_at IS NULL`, subject, defaultProfileID).Scan(&count); err != nil {
			return err
		}
		if count >= maximumViewerProfiles-1 {
			return ErrViewerProfileLimit
		}
		return insertViewerProfile(ctx, tx, subject, profile)
	})
	return profile, err
}

func insertViewerProfile(ctx context.Context, tx *sql.Tx, subject string, profile ViewerProfile) error {
	storageID := accountStorageProfileID(subject, profile.ID)
	now := time.Now().UTC().UnixMilli()
	// Deliberately create empty state: never copy a parent's events, feedback,
	// taste, progress, or recommendation snapshots into a new viewer.
	if _, err := tx.ExecContext(ctx, `INSERT INTO profiles(id, name, created_at, updated_at)
		VALUES(?, ?, ?, ?) ON CONFLICT(id) DO NOTHING`, storageID, profile.Name, now, now); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO recommendation_profile_pipeline_state(profile_id, updated_at)
		VALUES(?, ?) ON CONFLICT(profile_id) DO NOTHING`, storageID, now); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO account_profiles(subject_id, profile_id, storage_profile_id, created_at, updated_at)
		VALUES(?, ?, ?, ?, ?) ON CONFLICT(subject_id, profile_id) DO NOTHING`, subject, profile.ID, storageID, now, now); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `INSERT INTO account_viewer_profiles(subject_id, profile_id, name, is_kids)
		VALUES(?, ?, ?, ?) ON CONFLICT(subject_id, profile_id) DO NOTHING`, subject, profile.ID, profile.Name, boolInt(profile.IsKids))
	return err
}

func (s *Store) ensureViewerScope(ctx context.Context, subject string, profile ViewerProfile) (AccountScope, error) {
	if profile.ID == defaultProfileID {
		return s.EnsureAccountScope(ctx, subject)
	}
	scope := AccountScope{Subject: subject, ProfileID: profile.ID, isKids: profile.IsKids}
	err := s.db.QueryRowContext(ctx, `SELECT a.storage_profile_id FROM account_profiles a
		JOIN account_viewer_profiles v ON v.subject_id=a.subject_id AND v.profile_id=a.profile_id
		WHERE a.subject_id=? AND a.profile_id=? AND v.deleted_at IS NULL AND v.is_kids=?`,
		subject, profile.ID, boolInt(profile.IsKids)).Scan(&scope.StorageProfileID)
	if errors.Is(err, sql.ErrNoRows) {
		err = withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error { return insertViewerProfile(ctx, tx, subject, profile) })
		if err != nil {
			return AccountScope{}, err
		}
		err = s.db.QueryRowContext(ctx, `SELECT a.storage_profile_id FROM account_profiles a
			JOIN account_viewer_profiles v ON v.subject_id=a.subject_id AND v.profile_id=a.profile_id
			WHERE a.subject_id=? AND a.profile_id=? AND v.deleted_at IS NULL AND v.is_kids=?`,
			subject, profile.ID, boolInt(profile.IsKids)).Scan(&scope.StorageProfileID)
	}
	if err != nil {
		return AccountScope{}, err
	}
	if scope.StorageProfileID != accountStorageProfileID(subject, profile.ID) {
		return AccountScope{}, ErrViewerProfileNotFound
	}
	return scope, nil
}

func (s *Store) RenameViewerProfile(ctx context.Context, subject, id, name string) (ViewerProfile, error) {
	name, err := normalizeViewerProfileName(name)
	if err != nil {
		return ViewerProfile{}, err
	}
	profile, err := s.ViewerProfile(ctx, subject, id)
	if err != nil {
		return ViewerProfile{}, err
	}
	result, err := s.db.ExecContext(ctx, `INSERT INTO account_viewer_profiles(subject_id, profile_id, name, is_kids)
		VALUES(?, ?, ?, ?) ON CONFLICT(subject_id, profile_id) DO UPDATE SET name=excluded.name
		WHERE account_viewer_profiles.deleted_at IS NULL`, subject, id, name, boolInt(profile.IsKids))
	if err != nil {
		return ViewerProfile{}, err
	}
	if n, err := result.RowsAffected(); err != nil || n != 1 {
		return ViewerProfile{}, ErrViewerProfileNotFound
	}
	profile.Name = name
	return profile, nil
}

func (s *Store) DeleteViewerProfile(ctx context.Context, subject, id string) error {
	if id == defaultProfileID {
		return ErrDefaultProfileDelete
	}
	result, err := s.db.ExecContext(ctx, `UPDATE account_viewer_profiles SET deleted_at=?
		WHERE subject_id=? AND profile_id=? AND deleted_at IS NULL`, time.Now().UTC().UnixMilli(), subject, id)
	if err != nil {
		return err
	}
	if n, err := result.RowsAffected(); err != nil || n != 1 {
		return ErrViewerProfileNotFound
	}
	return nil
}

func viewerProfileIsKids(ctx context.Context, queryer sqlQueryer, storageID string) (bool, error) {
	var kids int
	err := queryer.QueryRowContext(ctx, `SELECT v.is_kids FROM account_viewer_profiles v
		JOIN account_profiles a ON a.subject_id=v.subject_id AND a.profile_id=v.profile_id
		WHERE a.storage_profile_id=?`, storageID).Scan(&kids)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	return kids != 0, err
}
