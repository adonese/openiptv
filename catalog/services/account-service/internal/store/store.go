package store

import (
	"context"
	"crypto/hmac"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"openiptv.local/account-service/internal/model"
)

var ErrNotFound = errors.New("not found")
var ErrConflict = errors.New("revision conflict")
var ErrIdempotencyConflict = errors.New("idempotency key reused with a different request")
var ErrIdempotencyResultUnavailable = errors.New("idempotent create result is no longer available")
var ErrQuota = errors.New("provider quota reached")

type Store interface {
	Ping(context.Context) error
	UpsertUser(context.Context, model.Principal) error
	CountProviders(context.Context, string) (int, error)
	ListProviders(context.Context, string) ([]model.ProviderRecord, error)
	GetProvider(context.Context, string, string) (model.ProviderRecord, error)
	CreateProvider(context.Context, model.ProviderRecord) (model.ProviderRecord, error)
	CreateProviderIdempotent(context.Context, model.ProviderRecord, string, IdempotencyFingerprints, int) (model.ProviderRecord, bool, error)
	UpdateProvider(context.Context, model.ProviderRecord, int64) (model.ProviderRecord, error)
	ReplaceEnvelope(context.Context, string, string, int64, []byte) error
	DeleteProvider(context.Context, string, string, int64) error
}

const IdempotencyMACVersion int16 = 1

type IdempotencyFingerprints struct {
	Version     int16
	ActiveKeyID string
	MACByKeyID  map[string]string
}

func (f IdempotencyFingerprints) activeMAC() (string, bool) {
	value, ok := f.MACByKeyID[f.ActiveKeyID]
	return value, ok && f.Version == IdempotencyMACVersion
}

func (f IdempotencyFingerprints) matches(version int16, keyID, stored string) (available, match bool) {
	expected, ok := f.MACByKeyID[keyID]
	if !ok || version != f.Version || f.Version != IdempotencyMACVersion {
		return false, false
	}
	return true, hmac.Equal([]byte(expected), []byte(stored))
}

type Postgres struct{ pool *pgxpool.Pool }

func OpenPostgres(ctx context.Context, url string) (*Postgres, error) {
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		return nil, err
	}
	cfg.MaxConns = 20
	cfg.MinConns = 2
	cfg.MaxConnLifetime = time.Hour
	cfg.MaxConnIdleTime = 10 * time.Minute
	p, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, err
	}
	if err = p.Ping(ctx); err != nil {
		p.Close()
		return nil, err
	}
	return &Postgres{pool: p}, nil
}
func (p *Postgres) Close()                         { p.pool.Close() }
func (p *Postgres) Ping(ctx context.Context) error { return p.pool.Ping(ctx) }
func (p *Postgres) UpsertUser(ctx context.Context, u model.Principal) error {
	_, err := p.pool.Exec(ctx, `INSERT INTO account_user(subject,email,display_name,last_seen_at) VALUES($1,$2,$3,now()) ON CONFLICT(subject) DO UPDATE SET email=excluded.email,display_name=excluded.display_name,last_seen_at=now()`, u.Subject, nullString(u.Email), nullString(u.Name))
	return err
}
func (p *Postgres) CountProviders(ctx context.Context, sub string) (int, error) {
	var n int
	err := p.pool.QueryRow(ctx, `SELECT count(*) FROM iptv_provider_profile WHERE subject=$1`, sub).Scan(&n)
	return n, err
}
func (p *Postgres) ListProviders(ctx context.Context, sub string) ([]model.ProviderRecord, error) {
	rows, err := p.pool.Query(ctx, `SELECT id,subject,display_name,provider_kind,secret_envelope,revision,created_at,updated_at FROM iptv_provider_profile WHERE subject=$1 ORDER BY created_at,id`, sub)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []model.ProviderRecord
	for rows.Next() {
		r, err := scan(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}
func (p *Postgres) GetProvider(ctx context.Context, sub, id string) (model.ProviderRecord, error) {
	r, err := scan(p.pool.QueryRow(ctx, `SELECT id,subject,display_name,provider_kind,secret_envelope,revision,created_at,updated_at FROM iptv_provider_profile WHERE subject=$1 AND id=$2`, sub, id))
	if errors.Is(err, pgx.ErrNoRows) {
		return r, ErrNotFound
	}
	return r, err
}
func (p *Postgres) CreateProvider(ctx context.Context, r model.ProviderRecord) (model.ProviderRecord, error) {
	return scan(p.pool.QueryRow(ctx, `INSERT INTO iptv_provider_profile(id,subject,display_name,provider_kind,secret_envelope) VALUES($1,$2,$3,$4,$5) RETURNING id,subject,display_name,provider_kind,secret_envelope,revision,created_at,updated_at`, r.ID, r.Subject, r.DisplayName, r.Kind, r.SecretEnvelope))
}
func (p *Postgres) CreateProviderIdempotent(ctx context.Context, r model.ProviderRecord, key string, fingerprints IdempotencyFingerprints, maxProviders int) (model.ProviderRecord, bool, error) {
	tx, err := p.pool.Begin(ctx)
	if err != nil {
		return model.ProviderRecord{}, false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	// Serialize creates per account. This makes the quota check and idempotency
	// decision one atomic operation even when different keys arrive together.
	var subject string
	if err = tx.QueryRow(ctx, `SELECT subject FROM account_user WHERE subject=$1 FOR UPDATE`, r.Subject).Scan(&subject); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return model.ProviderRecord{}, false, ErrNotFound
		}
		return model.ProviderRecord{}, false, err
	}

	var storedVersion int16
	var storedKeyID, storedMAC string
	var replayed model.ProviderRecord
	err = tx.QueryRow(ctx, `SELECT request_mac_version,request_mac_key_id,request_mac,provider_id,response_display_name,response_provider_kind,response_revision,response_created_at,response_updated_at FROM provider_create_idempotency WHERE subject=$1 AND idempotency_key=$2`, r.Subject, key).Scan(
		&storedVersion, &storedKeyID, &storedMAC, &replayed.ID, &replayed.DisplayName, &replayed.Kind,
		&replayed.Revision, &replayed.CreatedAt, &replayed.UpdatedAt,
	)
	switch {
	case err == nil:
		available, match := fingerprints.matches(storedVersion, storedKeyID, storedMAC)
		if !available {
			return model.ProviderRecord{}, false, ErrIdempotencyResultUnavailable
		}
		if !match {
			return model.ProviderRecord{}, false, ErrIdempotencyConflict
		}
		replayed.Subject = r.Subject
		if err = tx.Commit(ctx); err != nil {
			return model.ProviderRecord{}, false, err
		}
		return replayed, true, nil
	case !errors.Is(err, pgx.ErrNoRows):
		return model.ProviderRecord{}, false, err
	}

	var count int
	if err = tx.QueryRow(ctx, `SELECT count(*) FROM iptv_provider_profile WHERE subject=$1`, r.Subject).Scan(&count); err != nil {
		return model.ProviderRecord{}, false, err
	}
	if count >= maxProviders {
		return model.ProviderRecord{}, false, ErrQuota
	}
	got, err := scan(tx.QueryRow(ctx, `INSERT INTO iptv_provider_profile(id,subject,display_name,provider_kind,secret_envelope) VALUES($1,$2,$3,$4,$5) RETURNING id,subject,display_name,provider_kind,secret_envelope,revision,created_at,updated_at`, r.ID, r.Subject, r.DisplayName, r.Kind, r.SecretEnvelope))
	if err != nil {
		return model.ProviderRecord{}, false, err
	}
	activeMAC, ok := fingerprints.activeMAC()
	if !ok {
		return model.ProviderRecord{}, false, errors.New("invalid idempotency fingerprint set")
	}
	if _, err = tx.Exec(ctx, `INSERT INTO provider_create_idempotency(
		subject,idempotency_key,request_mac_version,request_mac_key_id,request_mac,
		provider_id,response_display_name,response_provider_kind,response_revision,
		response_created_at,response_updated_at
	) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)`,
		r.Subject, key, fingerprints.Version, fingerprints.ActiveKeyID, activeMAC,
		got.ID, got.DisplayName, got.Kind, got.Revision, got.CreatedAt, got.UpdatedAt,
	); err != nil {
		return model.ProviderRecord{}, false, err
	}
	if err = tx.Commit(ctx); err != nil {
		return model.ProviderRecord{}, false, err
	}
	return got, false, nil
}
func (p *Postgres) UpdateProvider(ctx context.Context, r model.ProviderRecord, expected int64) (model.ProviderRecord, error) {
	got, err := scan(p.pool.QueryRow(ctx, `UPDATE iptv_provider_profile SET display_name=$3,provider_kind=$4,secret_envelope=$5,revision=revision+1,updated_at=now() WHERE subject=$1 AND id=$2 AND revision=$6 RETURNING id,subject,display_name,provider_kind,secret_envelope,revision,created_at,updated_at`, r.Subject, r.ID, r.DisplayName, r.Kind, r.SecretEnvelope, expected))
	if errors.Is(err, pgx.ErrNoRows) {
		if _, gerr := p.GetProvider(ctx, r.Subject, r.ID); errors.Is(gerr, ErrNotFound) {
			return got, ErrNotFound
		}
		return got, ErrConflict
	}
	return got, err
}
func (p *Postgres) ReplaceEnvelope(ctx context.Context, sub, id string, revision int64, env []byte) error {
	_, err := p.pool.Exec(ctx, `UPDATE iptv_provider_profile SET secret_envelope=$4 WHERE subject=$1 AND id=$2 AND revision=$3`, sub, id, revision, env)
	return err
}
func (p *Postgres) DeleteProvider(ctx context.Context, sub, id string, expected int64) error {
	tag, err := p.pool.Exec(ctx, `DELETE FROM iptv_provider_profile WHERE subject=$1 AND id=$2 AND revision=$3`, sub, id, expected)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 1 {
		return nil
	}
	if _, gerr := p.GetProvider(ctx, sub, id); errors.Is(gerr, ErrNotFound) {
		return ErrNotFound
	}
	return ErrConflict
}

type scanner interface{ Scan(...any) error }

func scan(s scanner) (model.ProviderRecord, error) {
	var r model.ProviderRecord
	err := s.Scan(&r.ID, &r.Subject, &r.DisplayName, &r.Kind, &r.SecretEnvelope, &r.Revision, &r.CreatedAt, &r.UpdatedAt)
	return r, err
}
func nullString(v string) any {
	if v == "" {
		return nil
	}
	return v
}

var _ Store = (*Postgres)(nil)
var _ = fmt.Sprintf
