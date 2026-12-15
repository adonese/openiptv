package webapp

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/sync/singleflight"
)

const (
	sessionCookieName = "__Host-openiptv_session"
	loginCookieName   = "__Host-openiptv_login"
)

var ErrSessionNotFound = errors.New("session not found")

type Session struct {
	ID                string    `json:"id"`
	Subject           string    `json:"subject"`
	CatalogProviderID string    `json:"catalog_provider_id,omitempty"`
	ViewerProfileID   string    `json:"viewer_profile_id,omitempty"`
	Name              string    `json:"name"`
	Email             string    `json:"email"`
	AccessToken       string    `json:"access_token"`
	RefreshToken      string    `json:"refresh_token"`
	TokenExpiresAt    time.Time `json:"token_expires_at"`
	CSRF              string    `json:"csrf"`
	ExpiresAt         time.Time `json:"expires_at"`
}

type SessionStore interface {
	Get(context.Context, string) (Session, error)
	Create(context.Context, Session) error
	Update(context.Context, Session) error
	Delete(context.Context, string) error
	Close()
}

type cachedSessionEntry struct {
	session   Session
	expiresAt time.Time
}

// CachedSessionStore removes a database read from HTMX fragments, artwork and
// HLS segment requests while preserving the durable server-side source of
// truth. Entries are short lived and explicitly invalidated on logout.
type CachedSessionStore struct {
	delegate SessionStore
	mu       sync.Mutex
	entries  map[string]cachedSessionEntry
	retired  map[string]time.Time
	retiring map[string]struct{}
	ttl      time.Duration
	max      int
	loads    singleflight.Group
	stripes  [64]sync.Mutex
}

// Session IDs are random and never reused. Keeping a bounded-in-time retirement
// marker makes logout win over requests that read or refresh the same session
// concurrently, without serializing unrelated viewers on database I/O.
const sessionRetirementTTL = 2 * time.Minute

func NewCachedSessionStore(delegate SessionStore, maximum int, ttl time.Duration) *CachedSessionStore {
	if maximum < 1 {
		maximum = 1
	}
	return &CachedSessionStore{
		delegate: delegate,
		entries:  make(map[string]cachedSessionEntry),
		retired:  make(map[string]time.Time),
		retiring: make(map[string]struct{}),
		max:      maximum,
		ttl:      ttl,
	}
}

func (s *CachedSessionStore) Get(ctx context.Context, id string) (Session, error) {
	now := time.Now()
	s.mu.Lock()
	if s.retiredLocked(id, now) {
		s.mu.Unlock()
		return Session{}, ErrSessionNotFound
	}
	if entry, ok := s.entries[id]; ok && entry.expiresAt.After(now) && entry.session.ExpiresAt.After(now) {
		s.mu.Unlock()
		return entry.session, nil
	}
	delete(s.entries, id)
	s.mu.Unlock()
	value, err, _ := s.loads.Do(id, func() (any, error) {
		stripe := s.stripe(id)
		stripe.Lock()
		defer stripe.Unlock()
		now := time.Now()
		s.mu.Lock()
		if s.retiredLocked(id, now) {
			s.mu.Unlock()
			return Session{}, ErrSessionNotFound
		}
		if entry, ok := s.entries[id]; ok && entry.expiresAt.After(now) && entry.session.ExpiresAt.After(now) {
			s.mu.Unlock()
			return entry.session, nil
		}
		delete(s.entries, id)
		s.mu.Unlock()
		session, err := s.delegate.Get(ctx, id)
		if err != nil {
			return Session{}, err
		}
		s.mu.Lock()
		if s.retiredLocked(id, time.Now()) {
			s.mu.Unlock()
			return Session{}, ErrSessionNotFound
		}
		s.rememberLocked(session, now)
		s.mu.Unlock()
		return session, nil
	})
	if err != nil {
		return Session{}, err
	}
	return value.(Session), nil
}

func (s *CachedSessionStore) Create(ctx context.Context, session Session) error {
	stripe := s.stripe(session.ID)
	stripe.Lock()
	defer stripe.Unlock()
	s.mu.Lock()
	if s.retiredLocked(session.ID, time.Now()) {
		s.mu.Unlock()
		return ErrSessionNotFound
	}
	s.mu.Unlock()
	if err := s.delegate.Create(ctx, session); err != nil {
		return err
	}
	s.remember(session, time.Now())
	return nil
}

func (s *CachedSessionStore) Update(ctx context.Context, session Session) error {
	stripe := s.stripe(session.ID)
	stripe.Lock()
	defer stripe.Unlock()
	s.mu.Lock()
	if s.retiredLocked(session.ID, time.Now()) {
		s.mu.Unlock()
		return ErrSessionNotFound
	}
	s.mu.Unlock()
	// Refresh is update-only: once durable deletion wins, a delayed token
	// refresh cannot recreate the row even after its short-lived memory marker
	// has been evicted.
	if err := s.delegate.Update(ctx, session); err != nil {
		return err
	}
	s.remember(session, time.Now())
	return nil
}

func (s *CachedSessionStore) Delete(ctx context.Context, id string) error {
	stripe := s.stripe(id)
	stripe.Lock()
	defer stripe.Unlock()

	now := time.Now()
	s.mu.Lock()
	s.pruneRetiredLocked(now)
	previousRetirement, wasRetired := s.retired[id]
	// Keep fast-path reads out while durable deletion is in flight. This set is
	// transient and proportional only to concurrent authenticated logouts.
	delete(s.retired, id)
	s.retiring[id] = struct{}{}
	delete(s.entries, id)
	s.mu.Unlock()

	err := s.delegate.Delete(ctx, id)
	completedAt := time.Now()
	s.mu.Lock()
	delete(s.retiring, id)
	if err != nil {
		// A failed durable delete remains retriable. Preserve a tombstone that
		// predated this attempt, but do not create one for a new failure.
		if wasRetired && previousRetirement.After(completedAt) {
			if len(s.retired) >= s.max {
				s.evictOldestRetirementLocked()
			}
			s.retired[id] = previousRetirement
		}
		s.mu.Unlock()
		return err
	}
	s.pruneRetiredLocked(completedAt)
	if len(s.retired) >= s.max {
		s.evictOldestRetirementLocked()
	}
	s.retired[id] = completedAt.Add(sessionRetirementTTL)
	delete(s.entries, id)
	s.mu.Unlock()
	s.loads.Forget(id)
	return nil
}

func (s *CachedSessionStore) evictOldestRetirementLocked() {
	var oldestID string
	var oldestExpiry time.Time
	for id, expiresAt := range s.retired {
		if oldestID == "" || expiresAt.Before(oldestExpiry) {
			oldestID, oldestExpiry = id, expiresAt
		}
	}
	if oldestID != "" {
		delete(s.retired, oldestID)
	}
}

func (s *CachedSessionStore) Close() { s.delegate.Close() }

func (s *CachedSessionStore) remember(session Session, now time.Time) {
	s.mu.Lock()
	if s.retiredLocked(session.ID, now) {
		s.mu.Unlock()
		return
	}
	s.rememberLocked(session, now)
	s.mu.Unlock()
}

func (s *CachedSessionStore) rememberLocked(session Session, now time.Time) {
	if len(s.entries) >= s.max {
		for id, entry := range s.entries {
			if !entry.expiresAt.After(now) {
				delete(s.entries, id)
			}
		}
		if len(s.entries) >= s.max {
			for id := range s.entries {
				delete(s.entries, id)
				break
			}
		}
	}
	expires := now.Add(s.ttl)
	if session.ExpiresAt.Before(expires) {
		expires = session.ExpiresAt
	}
	s.entries[session.ID] = cachedSessionEntry{session: session, expiresAt: expires}
}

func (s *CachedSessionStore) retiredLocked(id string, now time.Time) bool {
	if _, ok := s.retiring[id]; ok {
		return true
	}
	expiresAt, ok := s.retired[id]
	if ok && !expiresAt.After(now) {
		delete(s.retired, id)
		ok = false
	}
	return ok
}

func (s *CachedSessionStore) pruneRetiredLocked(now time.Time) {
	for id, expiresAt := range s.retired {
		if !expiresAt.After(now) {
			delete(s.retired, id)
		}
	}
}

func (s *CachedSessionStore) stripe(id string) *sync.Mutex {
	// FNV-1a is sufficient here: this is only a stable lock stripe selector.
	var hash uint64 = 1469598103934665603
	for index := 0; index < len(id); index++ {
		hash ^= uint64(id[index])
		hash *= 1099511628211
	}
	return &s.stripes[hash%uint64(len(s.stripes))]
}

type MemorySessionStore struct {
	mu       sync.RWMutex
	sessions map[string]Session
}

func NewMemorySessionStore() *MemorySessionStore {
	return &MemorySessionStore{sessions: make(map[string]Session)}
}

func (s *MemorySessionStore) Get(_ context.Context, id string) (Session, error) {
	s.mu.RLock()
	got, ok := s.sessions[id]
	s.mu.RUnlock()
	if !ok || time.Now().After(got.ExpiresAt) {
		if ok {
			s.mu.Lock()
			delete(s.sessions, id)
			s.mu.Unlock()
		}
		return Session{}, ErrSessionNotFound
	}
	return got, nil
}

func (s *MemorySessionStore) Create(_ context.Context, session Session) error {
	s.mu.Lock()
	if _, exists := s.sessions[session.ID]; exists {
		s.mu.Unlock()
		return errors.New("session already exists")
	}
	s.sessions[session.ID] = session
	s.mu.Unlock()
	return nil
}

func (s *MemorySessionStore) Update(_ context.Context, session Session) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	current, exists := s.sessions[session.ID]
	if !exists || !current.ExpiresAt.After(time.Now()) {
		delete(s.sessions, session.ID)
		return ErrSessionNotFound
	}
	s.sessions[session.ID] = session
	return nil
}

func (s *MemorySessionStore) Delete(_ context.Context, id string) error {
	s.mu.Lock()
	delete(s.sessions, id)
	s.mu.Unlock()
	return nil
}

func (s *MemorySessionStore) Close() {}

type PostgresSessionStore struct {
	pool  *pgxpool.Pool
	codec *opaqueCodec
}

func NewPostgresSessionStore(ctx context.Context, databaseURL string, key []byte) (*PostgresSessionStore, error) {
	pool, err := pgxpool.New(ctx, databaseURL)
	if err != nil {
		return nil, err
	}
	if err = pool.Ping(ctx); err != nil {
		pool.Close()
		return nil, err
	}
	codec, err := newOpaqueCodec(key)
	if err != nil {
		pool.Close()
		return nil, err
	}
	return &PostgresSessionStore{pool: pool, codec: codec}, nil
}

func (s *PostgresSessionStore) Get(ctx context.Context, id string) (Session, error) {
	var envelope []byte
	var expiresAt time.Time
	err := s.pool.QueryRow(ctx, `SELECT envelope, expires_at FROM web_sessions WHERE id=$1 AND expires_at>now()`, id).Scan(&envelope, &expiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return Session{}, ErrSessionNotFound
	}
	if err != nil {
		return Session{}, fmt.Errorf("read web session: %w", err)
	}
	var got Session
	if err := s.codec.open(string(envelope), "session:"+id, &got); err != nil {
		return Session{}, ErrSessionNotFound
	}
	got.ExpiresAt = expiresAt
	return got, nil
}

func (s *PostgresSessionStore) Create(ctx context.Context, session Session) error {
	envelope, err := s.codec.seal(session, "session:"+session.ID)
	if err != nil {
		return err
	}
	_, err = s.pool.Exec(ctx, `INSERT INTO web_sessions(id,envelope,expires_at,updated_at) VALUES($1,$2,$3,now())`,
		session.ID, []byte(envelope), session.ExpiresAt)
	return err
}

func (s *PostgresSessionStore) Update(ctx context.Context, session Session) error {
	envelope, err := s.codec.seal(session, "session:"+session.ID)
	if err != nil {
		return err
	}
	result, err := s.pool.Exec(ctx, `UPDATE web_sessions SET envelope=$2,expires_at=$3,updated_at=now() WHERE id=$1 AND expires_at>now()`,
		session.ID, []byte(envelope), session.ExpiresAt)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return ErrSessionNotFound
	}
	return nil
}

func (s *PostgresSessionStore) Delete(ctx context.Context, id string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM web_sessions WHERE id=$1`, id)
	return err
}

func (s *PostgresSessionStore) Close() { s.pool.Close() }

type opaqueCodec struct{ aead cipher.AEAD }

func newOpaqueCodec(key []byte) (*opaqueCodec, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	return &opaqueCodec{aead: aead}, nil
}

func (c *opaqueCodec) seal(value any, purpose string) (string, error) {
	plain, err := json.Marshal(value)
	if err != nil {
		return "", err
	}
	nonce := make([]byte, c.aead.NonceSize())
	if _, err = rand.Read(nonce); err != nil {
		return "", err
	}
	sealed := c.aead.Seal(nonce, nonce, plain, []byte(purpose))
	return base64.RawURLEncoding.EncodeToString(sealed), nil
}

func (c *opaqueCodec) open(raw, purpose string, destination any) error {
	sealed, err := base64.RawURLEncoding.DecodeString(raw)
	if err != nil || len(sealed) < c.aead.NonceSize()+c.aead.Overhead() {
		return errors.New("invalid envelope")
	}
	nonce := sealed[:c.aead.NonceSize()]
	plain, err := c.aead.Open(nil, nonce, sealed[c.aead.NonceSize():], []byte(purpose))
	if err != nil {
		return errors.New("invalid envelope")
	}
	if err := json.Unmarshal(plain, destination); err != nil {
		return errors.New("invalid envelope")
	}
	return nil
}

func randomToken(bytes int) (string, error) {
	value := make([]byte, bytes)
	if _, err := rand.Read(value); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(value), nil
}

func setSessionCookie(w http.ResponseWriter, id string, expires time.Time, secure bool, key []byte) {
	http.SetCookie(w, &http.Cookie{
		Name: sessionCookieName, Value: signedSessionCookieValue(id, key), Path: "/", Expires: expires,
		MaxAge: int(time.Until(expires).Seconds()), HttpOnly: true, Secure: secure,
		SameSite: http.SameSiteLaxMode,
	})
}

func clearSessionCookie(w http.ResponseWriter, secure bool) {
	http.SetCookie(w, &http.Cookie{
		Name: sessionCookieName, Value: "", Path: "/", MaxAge: -1,
		HttpOnly: true, Secure: secure, SameSite: http.SameSiteLaxMode,
	})
}

func signedSessionCookieValue(id string, key []byte) string {
	mac := hmac.New(sha256.New, key)
	_, _ = mac.Write([]byte("openiptv-web:session-cookie:v1\x00"))
	_, _ = mac.Write([]byte(id))
	return id + "." + base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

func cookieSessionID(r *http.Request, key []byte) (string, error) {
	cookie, err := r.Cookie(sessionCookieName)
	if err != nil || len(cookie.Value) < 64 || len(cookie.Value) > 128 {
		return "", ErrSessionNotFound
	}
	id, signature, found := strings.Cut(cookie.Value, ".")
	if !found || strings.Contains(signature, ".") {
		return "", ErrSessionNotFound
	}
	rawID, err := base64.RawURLEncoding.DecodeString(id)
	if err != nil || len(rawID) != 32 || base64.RawURLEncoding.EncodeToString(rawID) != id {
		return "", fmt.Errorf("%w: invalid id", ErrSessionNotFound)
	}
	rawSignature, err := base64.RawURLEncoding.DecodeString(signature)
	if err != nil || len(rawSignature) != sha256.Size || base64.RawURLEncoding.EncodeToString(rawSignature) != signature {
		return "", fmt.Errorf("%w: invalid signature", ErrSessionNotFound)
	}
	want := hmac.New(sha256.New, key)
	_, _ = want.Write([]byte("openiptv-web:session-cookie:v1\x00"))
	_, _ = want.Write([]byte(id))
	if subtle.ConstantTimeCompare(rawSignature, want.Sum(nil)) != 1 {
		return "", fmt.Errorf("%w: invalid signature", ErrSessionNotFound)
	}
	return id, nil
}
