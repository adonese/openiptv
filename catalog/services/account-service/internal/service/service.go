package service

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"openiptv.local/account-service/internal/cryptobox"
	"openiptv.local/account-service/internal/model"
	"openiptv.local/account-service/internal/store"
)

var idempotencyKeyPattern = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

type Options struct {
	MaxProvidersPerAccount int
	IdempotencyKeys        *cryptobox.HMACKeyRing
}
type Service struct {
	s               store.Store
	keys            *cryptobox.KeyRing
	idempotencyKeys *cryptobox.HMACKeyRing
	max             int

	touchMu sync.Mutex
	touched map[string]touchRecord
	now     func() time.Time
}

// The account database is a cross-region round trip from the catalog host, and
// every authenticated API call used to upsert the caller. last_seen_at is
// informational, so a user is written at most once per touchInterval unless
// their email or display name changes. The first call after a restart always
// writes, so a new account exists before it can create providers.
const (
	touchInterval   = 5 * time.Minute
	maxTouchRecords = 10000
)

type touchRecord struct {
	email, name string
	at          time.Time
}

func New(s store.Store, keys *cryptobox.KeyRing, o Options) *Service {
	if o.MaxProvidersPerAccount <= 0 {
		o.MaxProvidersPerAccount = 20
	}
	return &Service{s: s, keys: keys, idempotencyKeys: o.IdempotencyKeys, max: o.MaxProvidersPerAccount,
		touched: make(map[string]touchRecord), now: time.Now}
}
func (s *Service) TouchUser(ctx context.Context, p model.Principal) error {
	now := s.clock()
	s.touchMu.Lock()
	last, seen := s.touched[p.Subject]
	s.touchMu.Unlock()
	if seen && last.email == p.Email && last.name == p.Name && now.Sub(last.at) >= 0 && now.Sub(last.at) < touchInterval {
		return nil
	}
	if err := s.s.UpsertUser(ctx, p); err != nil {
		return err
	}
	s.touchMu.Lock()
	defer s.touchMu.Unlock()
	if s.touched == nil {
		s.touched = make(map[string]touchRecord)
	}
	if len(s.touched) >= maxTouchRecords {
		for subject, record := range s.touched {
			if now.Sub(record.at) >= touchInterval {
				delete(s.touched, subject)
			}
		}
		if len(s.touched) >= maxTouchRecords {
			clear(s.touched)
		}
	}
	s.touched[p.Subject] = touchRecord{email: p.Email, name: p.Name, at: now}
	return nil
}
func (s *Service) clock() time.Time {
	if s.now != nil {
		return s.now()
	}
	return time.Now()
}
func (s *Service) List(ctx context.Context, sub string) ([]model.Provider, error) {
	rows, err := s.s.ListProviders(ctx, sub)
	if err != nil {
		return nil, err
	}
	out := make([]model.Provider, 0, len(rows))
	for _, r := range rows {
		p, err := s.decode(ctx, r)
		if err != nil {
			return nil, fmt.Errorf("decode provider %s: %w", r.ID, err)
		}
		out = append(out, p)
	}
	return out, nil
}
func (s *Service) Get(ctx context.Context, sub, id string) (model.Provider, error) {
	r, err := s.s.GetProvider(ctx, sub, id)
	if err != nil {
		return model.Provider{}, err
	}
	return s.decode(ctx, r)
}
func (s *Service) Create(ctx context.Context, sub, name, kind string, secret model.ProviderSecret) (model.Provider, error) {
	name, secret, err := normalizeAndValidate(name, kind, secret)
	if err != nil {
		return model.Provider{}, err
	}
	n, err := s.s.CountProviders(ctx, sub)
	if err != nil {
		return model.Provider{}, err
	}
	if n >= s.max {
		return model.Provider{}, ErrQuota
	}
	id, err := uuidV4()
	if err != nil {
		return model.Provider{}, err
	}
	payload, _ := json.Marshal(secret)
	env, err := s.keys.Seal(sub, id, payload)
	if err != nil {
		return model.Provider{}, err
	}
	r, err := s.s.CreateProvider(ctx, model.ProviderRecord{ID: id, Subject: sub, DisplayName: name, Kind: kind, SecretEnvelope: env})
	if err != nil {
		return model.Provider{}, err
	}
	return s.decode(ctx, r)
}

// CreateIdempotent atomically binds a canonical UUID idempotency key to the
// authenticated subject, normalized request, and created provider. Replays do
// not consume quota or create a second encrypted provider row.
func (s *Service) CreateIdempotent(ctx context.Context, sub, key, name, kind string, secret model.ProviderSecret) (model.Provider, bool, error) {
	if strings.TrimSpace(key) != key || !idempotencyKeyPattern.MatchString(key) {
		return model.Provider{}, false, ErrInvalidIdempotencyKey
	}
	name, secret, err := normalizeAndValidate(name, kind, secret)
	if err != nil {
		return model.Provider{}, false, err
	}
	fingerprintBody, err := json.Marshal(struct {
		DisplayName   string               `json:"display_name"`
		Kind          string               `json:"kind"`
		Configuration model.ProviderSecret `json:"configuration"`
	}{DisplayName: name, Kind: kind, Configuration: secret})
	if err != nil {
		return model.Provider{}, false, err
	}
	defer clear(fingerprintBody)
	if s.idempotencyKeys == nil {
		return model.Provider{}, false, errors.New("idempotency HMAC keyring is unavailable")
	}
	activeKeyID, macs := s.idempotencyKeys.Fingerprints(sub, key, fingerprintBody)
	fingerprints := store.IdempotencyFingerprints{
		Version:     store.IdempotencyMACVersion,
		ActiveKeyID: activeKeyID,
		MACByKeyID:  macs,
	}
	id, err := uuidV4()
	if err != nil {
		return model.Provider{}, false, err
	}
	payload, err := json.Marshal(secret)
	if err != nil {
		return model.Provider{}, false, err
	}
	env, err := s.keys.Seal(sub, id, payload)
	if err != nil {
		return model.Provider{}, false, err
	}
	r, replay, err := s.s.CreateProviderIdempotent(ctx, model.ProviderRecord{ID: id, Subject: sub, DisplayName: name, Kind: kind, SecretEnvelope: env}, key, fingerprints, s.max)
	if errors.Is(err, store.ErrQuota) {
		return model.Provider{}, false, ErrQuota
	}
	if err != nil {
		return model.Provider{}, false, err
	}
	if replay {
		if r.DisplayName != name || r.Kind != kind {
			return model.Provider{}, false, errors.New("idempotency ledger response metadata does not match authenticated request")
		}
		// The ledger stores immutable non-secret response metadata only. Its
		// keyed request fingerprint authenticates this exact normalized request,
		// so reconstruct the original response without retaining a second
		// credential ciphertext or consulting a later-edited provider row.
		return model.Provider{
			ID: r.ID, DisplayName: r.DisplayName, Kind: r.Kind, Secret: secret,
			Revision: r.Revision, CreatedAt: r.CreatedAt, UpdatedAt: r.UpdatedAt,
		}, true, nil
	}
	got, err := s.decode(ctx, r)
	return got, replay, err
}
func (s *Service) Update(ctx context.Context, sub, id, name, kind string, secret model.ProviderSecret, expected int64, preserveBlankPassword bool) (model.Provider, error) {
	if preserveBlankPassword && secret.Password == "" {
		old, err := s.Get(ctx, sub, id)
		if err != nil {
			return model.Provider{}, err
		}
		secret.Password = old.Secret.Password
	}
	name, secret, err := normalizeAndValidate(name, kind, secret)
	if err != nil {
		return model.Provider{}, err
	}
	payload, _ := json.Marshal(secret)
	env, err := s.keys.Seal(sub, id, payload)
	if err != nil {
		return model.Provider{}, err
	}
	r, err := s.s.UpdateProvider(ctx, model.ProviderRecord{ID: id, Subject: sub, DisplayName: name, Kind: kind, SecretEnvelope: env}, expected)
	if err != nil {
		return model.Provider{}, err
	}
	return s.decode(ctx, r)
}
func (s *Service) Delete(ctx context.Context, sub, id string, expected int64) error {
	return s.s.DeleteProvider(ctx, sub, id, expected)
}
func (s *Service) decode(ctx context.Context, r model.ProviderRecord) (model.Provider, error) {
	plain, rotate, err := s.keys.Open(r.Subject, r.ID, r.SecretEnvelope)
	if err != nil {
		return model.Provider{}, err
	}
	var secret model.ProviderSecret
	if err = json.Unmarshal(plain, &secret); err != nil {
		return model.Provider{}, errors.New("invalid encrypted provider configuration")
	}
	if rotate {
		if next, e := s.keys.Seal(r.Subject, r.ID, plain); e == nil {
			_ = s.s.ReplaceEnvelope(ctx, r.Subject, r.ID, r.Revision, next)
		}
	}
	return model.Provider{ID: r.ID, DisplayName: r.DisplayName, Kind: r.Kind, Secret: secret, Revision: r.Revision, CreatedAt: r.CreatedAt, UpdatedAt: r.UpdatedAt}, nil
}

var ErrInvalid = errors.New("invalid provider configuration")
var ErrQuota = errors.New("provider quota reached")
var ErrInvalidIdempotencyKey = errors.New("a canonical UUID v4 Idempotency-Key is required")

func normalizeAndValidate(name, kind string, c model.ProviderSecret) (string, model.ProviderSecret, error) {
	name = strings.TrimSpace(name)
	c.Endpoint = strings.TrimSpace(c.Endpoint)
	if len(c.Extra) == 0 {
		c.Extra = nil
	}
	if err := validate(name, kind, c); err != nil {
		return "", model.ProviderSecret{}, err
	}
	return name, c, nil
}

func validate(name, kind string, c model.ProviderSecret) error {
	name = strings.TrimSpace(name)
	if name == "" || utf8.RuneCountInString(name) > 80 {
		return fmt.Errorf("%w: display_name must be 1-80 characters", ErrInvalid)
	}
	switch kind {
	case "xtream", "m3u", "stalker", "jellyfin", "emby", "generic", "catalog_server":
	default:
		return fmt.Errorf("%w: unsupported provider kind", ErrInvalid)
	}
	if utf8.RuneCountInString(c.Endpoint) > 2048 || utf8.RuneCountInString(c.Username) > 512 || utf8.RuneCountInString(c.Password) > 2048 {
		return fmt.Errorf("%w: a field is too long", ErrInvalid)
	}
	u, err := url.Parse(strings.TrimSpace(c.Endpoint))
	if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
		return fmt.Errorf("%w: endpoint must be an absolute HTTP(S) URL", ErrInvalid)
	}
	if u.User != nil {
		return fmt.Errorf("%w: credentials must not be embedded in endpoint URL", ErrInvalid)
	}
	if len(c.Extra) > 16 {
		return fmt.Errorf("%w: too many extra fields", ErrInvalid)
	}
	for k, v := range c.Extra {
		if k == "" || utf8.RuneCountInString(k) > 80 || utf8.RuneCountInString(v) > 2048 || strings.TrimSpace(k) != k || strings.ContainsAny(k, "\r\n\x00") || strings.ContainsAny(v, "\r\n\x00") {
			return fmt.Errorf("%w: invalid extra field", ErrInvalid)
		}
	}
	return nil
}
func uuidV4() (string, error) {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	dst := make([]byte, 36)
	hex.Encode(dst[0:8], b[0:4])
	dst[8] = '-'
	hex.Encode(dst[9:13], b[4:6])
	dst[13] = '-'
	hex.Encode(dst[14:18], b[6:8])
	dst[18] = '-'
	hex.Encode(dst[19:23], b[8:10])
	dst[23] = '-'
	hex.Encode(dst[24:36], b[10:16])
	return string(dst), nil
}
