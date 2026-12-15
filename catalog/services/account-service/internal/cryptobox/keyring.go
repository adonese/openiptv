package cryptobox

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
)

var keyIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

type envelope struct {
	Version    int    `json:"v"`
	KeyID      string `json:"kid"`
	Nonce      string `json:"nonce"`
	Ciphertext string `json:"ciphertext"`
}

type KeyRing struct {
	active string
	keys   map[string][]byte
}

// HMACKeyRing holds a dedicated, rotation-aware keyring for irreversible
// request fingerprints. It is deliberately separate from the credential
// encryption keyring so a database copy is insufficient to test guesses for
// provider credentials.
type HMACKeyRing struct {
	active string
	keys   map[string][]byte
}

func ParseHMACKeyRing(rawJSON, active string) (*HMACKeyRing, error) {
	keys, err := parseKeys(rawJSON, active, "idempotency HMAC")
	if err != nil {
		return nil, err
	}
	return &HMACKeyRing{active: active, keys: keys}, nil
}

// Fingerprints returns a keyed digest for every retained key and identifies
// the active key used for new ledger entries. Retaining an old key permits
// safe replay across key rotation without rewriting stored fingerprints.
func (k *HMACKeyRing) Fingerprints(subject, idempotencyKey string, canonicalBody []byte) (string, map[string]string) {
	values := make(map[string]string, len(k.keys))
	for id, key := range k.keys {
		mac := hmac.New(sha256.New, key)
		mac.Write([]byte("openiptv/provider-create-idempotency/v1\x00"))
		writeMACField(mac, []byte(subject))
		writeMACField(mac, []byte(idempotencyKey))
		writeMACField(mac, canonicalBody)
		values[id] = fmt.Sprintf("%x", mac.Sum(nil))
	}
	return k.active, values
}

func writeMACField(w io.Writer, value []byte) {
	var size [8]byte
	binary.BigEndian.PutUint64(size[:], uint64(len(value)))
	_, _ = w.Write(size[:])
	_, _ = w.Write(value)
}

func ParseKeyRing(rawJSON, active string) (*KeyRing, error) {
	keys, err := parseKeys(rawJSON, active, "credential")
	if err != nil {
		return nil, err
	}
	return &KeyRing{active: active, keys: keys}, nil
}

func parseKeys(rawJSON, active, purpose string) (map[string][]byte, error) {
	var encoded map[string]string
	if err := json.Unmarshal([]byte(rawJSON), &encoded); err != nil {
		return nil, fmt.Errorf("parse %s keyring: %w", purpose, err)
	}
	keys := make(map[string][]byte, len(encoded))
	for id, raw := range encoded {
		if !keyIDPattern.MatchString(id) {
			return nil, fmt.Errorf("%s key ID must match %s", purpose, keyIDPattern.String())
		}
		key, err := base64.StdEncoding.DecodeString(raw)
		if err != nil || len(key) != 32 {
			return nil, fmt.Errorf("%s key %q must be base64 for exactly 32 bytes", purpose, id)
		}
		keys[id] = key
	}
	if _, ok := keys[active]; !ok {
		return nil, fmt.Errorf("active %s key %q is absent", purpose, active)
	}
	return keys, nil
}

// KeyMaterialOverlaps prevents accidental reuse of encryption key material as
// an idempotency HMAC key, even when it is configured under a different ID.
func KeyMaterialOverlaps(credentials *KeyRing, fingerprints *HMACKeyRing) bool {
	if credentials == nil || fingerprints == nil {
		return false
	}
	for _, credentialKey := range credentials.keys {
		for _, fingerprintKey := range fingerprints.keys {
			if hmac.Equal(credentialKey, fingerprintKey) {
				return true
			}
		}
	}
	return false
}

func (k *KeyRing) Seal(subject, profileID string, plaintext []byte) ([]byte, error) {
	aad := aadFor(subject, profileID)
	block, err := aes.NewCipher(derive(k.keys[k.active], aad))
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err = io.ReadFull(rand.Reader, nonce); err != nil {
		return nil, err
	}
	ciphertext := gcm.Seal(nil, nonce, plaintext, aad)
	return json.Marshal(envelope{Version: 1, KeyID: k.active, Nonce: base64.RawURLEncoding.EncodeToString(nonce), Ciphertext: base64.RawURLEncoding.EncodeToString(ciphertext)})
}

func (k *KeyRing) Open(subject, profileID string, encoded []byte) (plaintext []byte, needsRotation bool, err error) {
	var env envelope
	if err = json.Unmarshal(encoded, &env); err != nil {
		return nil, false, errors.New("invalid credential envelope")
	}
	if env.Version != 1 {
		return nil, false, fmt.Errorf("unsupported credential envelope version %d", env.Version)
	}
	master, ok := k.keys[env.KeyID]
	if !ok {
		return nil, false, fmt.Errorf("credential key %q is not configured", env.KeyID)
	}
	nonce, err := base64.RawURLEncoding.DecodeString(env.Nonce)
	if err != nil {
		return nil, false, errors.New("invalid credential envelope nonce")
	}
	ciphertext, err := base64.RawURLEncoding.DecodeString(env.Ciphertext)
	if err != nil {
		return nil, false, errors.New("invalid credential envelope ciphertext")
	}
	aad := aadFor(subject, profileID)
	block, err := aes.NewCipher(derive(master, aad))
	if err != nil {
		return nil, false, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, false, err
	}
	if len(nonce) != gcm.NonceSize() {
		return nil, false, errors.New("invalid credential envelope nonce size")
	}
	plaintext, err = gcm.Open(nil, nonce, ciphertext, aad)
	if err != nil {
		return nil, false, errors.New("credential envelope authentication failed")
	}
	return plaintext, env.KeyID != k.active, nil
}

func aadFor(subject, profileID string) []byte {
	return []byte("openiptv/provider/v1\x00" + subject + "\x00" + profileID)
}
func derive(master, aad []byte) []byte {
	mac := hmac.New(sha256.New, master)
	mac.Write([]byte("openiptv/provider-key/v1\x00"))
	mac.Write(aad)
	return mac.Sum(nil)
}

type OpaqueCodec struct{ aead cipher.AEAD }

func NewOpaqueCodec(key []byte) (*OpaqueCodec, error) {
	if len(key) != 32 {
		return nil, errors.New("opaque codec key must be 32 bytes")
	}
	b, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	a, err := cipher.NewGCM(b)
	if err != nil {
		return nil, err
	}
	return &OpaqueCodec{aead: a}, nil
}
func (c *OpaqueCodec) Encode(purpose string, value any) (string, error) {
	p, err := json.Marshal(value)
	if err != nil {
		return "", err
	}
	n := make([]byte, c.aead.NonceSize())
	if _, err = io.ReadFull(rand.Reader, n); err != nil {
		return "", err
	}
	out := append(n, c.aead.Seal(nil, n, p, []byte(purpose))...)
	return base64.RawURLEncoding.EncodeToString(out), nil
}
func (c *OpaqueCodec) Decode(purpose, encoded string, dst any) error {
	raw, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil {
		return errors.New("invalid opaque value")
	}
	ns := c.aead.NonceSize()
	if len(raw) <= ns {
		return errors.New("invalid opaque value")
	}
	p, err := c.aead.Open(nil, raw[:ns], raw[ns:], []byte(purpose))
	if err != nil {
		return errors.New("invalid opaque value")
	}
	return json.Unmarshal(p, dst)
}
