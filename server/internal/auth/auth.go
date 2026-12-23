package auth

import (
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/haseebicious/kinconsole/server/internal/store"
	"golang.org/x/crypto/argon2"
)

const (
	MaxClockSkew      = 60 * time.Second
	ChallengeNonceLen = 32
	EnrollmentTTL     = 10 * time.Minute
	SessionTTL        = 24 * time.Hour
)

var (
	ErrInvalidSignature = errors.New("invalid ed25519 signature")
	ErrExpiredTimestamp = errors.New("timestamp outside +/-60s skew window")
	ErrDeviceIDMismatch = errors.New("device_id does not match public key")
	ErrStaleNonce       = errors.New("nonce unknown, expired, or already used")
	ErrInvalidToken     = errors.New("invalid enrollment token")
	ErrTokenExpired     = errors.New("enrollment token expired")
	ErrTokenReused      = errors.New("enrollment token already used")
	ErrUnauthorized     = errors.New("unauthorized")
	ErrForbiddenScope   = errors.New("insufficient token scope")
)

// DeviceIDFromPubKey computes the canonical 16-hex-char device ID from a raw 32-byte Ed25519 pubkey.
func DeviceIDFromPubKey(pubkey []byte) string {
	sum := sha256.Sum256(pubkey)
	return hex.EncodeToString(sum[:8])
}

// CanonicalChallengeBytes builds the exact byte sequence signed by Ed25519:
// device_id_utf8 || nonce_raw_32_bytes || timestamp_ms_uint64_big_endian.
func CanonicalChallengeBytes(deviceID string, nonce []byte, tsMillis int64) []byte {
	buf := make([]byte, 0, len(deviceID)+len(nonce)+8)
	buf = append(buf, []byte(deviceID)...)
	buf = append(buf, nonce...)
	buf = binary.BigEndian.AppendUint64(buf, uint64(tsMillis))
	return buf
}

// VerifyEd25519Challenge validates device_id binding, clock skew (+/-60s), and Ed25519 signature.
func VerifyEd25519Challenge(pubkeyB64, deviceID string, nonce []byte, tsMillis int64, sigB64 string, now time.Time) error {
	delta := now.UnixMilli() - tsMillis
	if delta < 0 {
		delta = -delta
	}
	if time.Duration(delta)*time.Millisecond > MaxClockSkew {
		return ErrExpiredTimestamp
	}

	pub, err := base64.StdEncoding.DecodeString(pubkeyB64)
	if err != nil || len(pub) != ed25519.PublicKeySize {
		return ErrInvalidSignature
	}
	expectedID := DeviceIDFromPubKey(pub)
	if subtle.ConstantTimeCompare([]byte(expectedID), []byte(deviceID)) != 1 {
		return ErrDeviceIDMismatch
	}

	sig, err := base64.StdEncoding.DecodeString(sigB64)
	if err != nil || len(sig) != ed25519.SignatureSize {
		return ErrInvalidSignature
	}

	msg := CanonicalChallengeBytes(deviceID, nonce, tsMillis)
	if !ed25519.Verify(ed25519.PublicKey(pub), msg, sig) {
		return ErrInvalidSignature
	}
	return nil
}

// NonceTracker prevents challenge replay by issuing single-use 32-byte nonces.
type NonceTracker struct {
	mu     sync.Mutex
	nonces map[string]time.Time
}

func NewNonceTracker() *NonceTracker {
	return &NonceTracker{nonces: make(map[string]time.Time)}
}

func (n *NonceTracker) Issue(now time.Time) (nonceRaw []byte, nonceB64 string, err error) {
	nonceRaw = make([]byte, ChallengeNonceLen)
	if _, err = rand.Read(nonceRaw); err != nil {
		return nil, "", err
	}
	nonceB64 = base64.StdEncoding.EncodeToString(nonceRaw)

	n.mu.Lock()
	defer n.mu.Unlock()
	for k, exp := range n.nonces {
		if now.After(exp) {
			delete(n.nonces, k)
		}
	}
	n.nonces[nonceB64] = now.Add(MaxClockSkew)
	return nonceRaw, nonceB64, nil
}

func (n *NonceTracker) Consume(nonceB64 string, now time.Time) ([]byte, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	exp, ok := n.nonces[nonceB64]
	if !ok {
		return nil, ErrStaleNonce
	}
	delete(n.nonces, nonceB64)
	if now.After(exp) {
		return nil, ErrStaleNonce
	}
	raw, err := base64.StdEncoding.DecodeString(nonceB64)
	if err != nil || len(raw) != ChallengeNonceLen {
		return nil, ErrStaleNonce
	}
	return raw, nil
}

// EnrollmentManager issues and verifies single-use 10-minute HMAC-SHA256 enrollment tokens.
// Format: <expUnix>.<nonceHex>.<householdID>.<hmacHex>
type EnrollmentManager struct {
	secret []byte
	store  *store.Store
}

func NewEnrollmentManager(secret string, st *store.Store) *EnrollmentManager {
	return &EnrollmentManager{secret: []byte(secret), store: st}
}

func (m *EnrollmentManager) Issue(householdID string, ttl time.Duration, now time.Time) (string, int64, error) {
	if householdID == "" {
		return "", 0, fmt.Errorf("household_id required")
	}
	if ttl <= 0 {
		ttl = EnrollmentTTL
	}
	nonce := make([]byte, 12)
	if _, err := rand.Read(nonce); err != nil {
		return "", 0, err
	}
	exp := now.UTC().Add(ttl).Unix()
	body := fmt.Sprintf("%d.%s.%s", exp, hex.EncodeToString(nonce), householdID)
	sig := m.sign(body)
	return body + "." + sig, exp, nil
}

func (m *EnrollmentManager) Consume(token, expectedHouseholdID string, now time.Time) error {
	parts := strings.Split(token, ".")
	if len(parts) != 4 {
		return ErrInvalidToken
	}
	expUnix, err := strconv.ParseInt(parts[0], 10, 64)
	if err != nil {
		return ErrInvalidToken
	}
	if now.UTC().Unix() > expUnix {
		return ErrTokenExpired
	}
	householdID := parts[2]
	if expectedHouseholdID != "" && householdID != expectedHouseholdID {
		return ErrInvalidToken
	}
	body := parts[0] + "." + parts[1] + "." + parts[2]
	expectedSig := m.sign(body)
	if subtle.ConstantTimeCompare([]byte(expectedSig), []byte(parts[3])) != 1 {
		return ErrInvalidToken
	}
	if m.store != nil {
		ok, err := m.store.MarkEnrollmentTokenUsed(parts[1], expUnix, now.UTC().Unix())
		if err != nil {
			return err
		}
		if !ok {
			return ErrTokenReused
		}
	}
	return nil
}

func (m *EnrollmentManager) sign(body string) string {
	mac := hmac.New(sha256.New, m.secret)
	mac.Write([]byte(body))
	return hex.EncodeToString(mac.Sum(nil))
}

// HashPasswordArgon2id creates a standard PHC-encoded Argon2id password hash.
func HashPasswordArgon2id(password string) (string, error) {
	salt := make([]byte, 16)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	const (
		timeCost = 3
		memoryKB = 64 * 1024
		threads  = 2
		keyLen   = 32
	)
	hash := argon2.IDKey([]byte(password), salt, timeCost, memoryKB, threads, keyLen)
	return fmt.Sprintf("$argon2id$v=%d$m=%d,t=%d,p=%d$%s$%s",
		argon2.Version, memoryKB, timeCost, threads,
		base64.RawStdEncoding.EncodeToString(salt),
		base64.RawStdEncoding.EncodeToString(hash),
	), nil
}

// VerifyPasswordArgon2id verifies a plaintext password against a PHC Argon2id hash string.
func VerifyPasswordArgon2id(password, encodedHash string) bool {
	parts := strings.Split(encodedHash, "$")
	if len(parts) != 6 || parts[1] != "argon2id" {
		return false
	}
	var memoryKB uint32
	var timeCost uint32
	var threads uint8
	if _, err := fmt.Sscanf(parts[3], "m=%d,t=%d,p=%d", &memoryKB, &timeCost, &threads); err != nil {
		return false
	}
	salt, err := base64.RawStdEncoding.DecodeString(parts[4])
	if err != nil {
		return false
	}
	expectedHash, err := base64.RawStdEncoding.DecodeString(parts[5])
	if err != nil || len(expectedHash) == 0 {
		return false
	}
	actualHash := argon2.IDKey([]byte(password), salt, timeCost, memoryKB, threads, uint32(len(expectedHash)))
	return subtle.ConstantTimeCompare(actualHash, expectedHash) == 1
}

// SessionManager issues and validates stateless HMAC-SHA256 web admin session tokens.
type SessionManager struct {
	secret []byte
}

func NewSessionManager(secret string) *SessionManager {
	return &SessionManager{secret: []byte(secret)}
}

func (s *SessionManager) Create(subject, householdID string, now time.Time) string {
	exp := now.UTC().Add(SessionTTL).Unix()
	nonce := make([]byte, 8)
	_, _ = rand.Read(nonce)
	payload := fmt.Sprintf("%s|%s|%d|%s", subject, householdID, exp, hex.EncodeToString(nonce))
	encoded := base64.RawURLEncoding.EncodeToString([]byte(payload))
	mac := hmac.New(sha256.New, s.secret)
	mac.Write([]byte(encoded))
	sig := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	return encoded + "." + sig
}

func (s *SessionManager) Verify(token string, now time.Time) (subject string, householdID string, ok bool) {
	parts := strings.Split(token, ".")
	if len(parts) != 2 {
		return "", "", false
	}
	mac := hmac.New(sha256.New, s.secret)
	mac.Write([]byte(parts[0]))
	expectedSig := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	if subtle.ConstantTimeCompare([]byte(expectedSig), []byte(parts[1])) != 1 {
		return "", "", false
	}
	raw, err := base64.RawURLEncoding.DecodeString(parts[0])
	if err != nil {
		return "", "", false
	}
	fields := strings.Split(string(raw), "|")
	if len(fields) != 4 {
		return "", "", false
	}
	exp, err := strconv.ParseInt(fields[2], 10, 64)
	if err != nil || now.UTC().Unix() > exp {
		return "", "", false
	}
	return fields[0], fields[1], true
}

// HashAPIToken returns the SHA-256 hex digest of a bearer API token.
func HashAPIToken(rawToken string) string {
	sum := sha256.Sum256([]byte(rawToken))
	return hex.EncodeToString(sum[:])
}

// GenerateAPIToken creates a new scoped Bearer token and returns raw token + record to persist.
func GenerateAPIToken(name, householdID string, scopes []string) (string, store.APITokenRecord, error) {
	rawBytes := make([]byte, 32)
	if _, err := rand.Read(rawBytes); err != nil {
		return "", store.APITokenRecord{}, err
	}
	idBytes := make([]byte, 6)
	if _, err := rand.Read(idBytes); err != nil {
		return "", store.APITokenRecord{}, err
	}
	raw := "kc_live_" + base64.RawURLEncoding.EncodeToString(rawBytes)
	rec := store.APITokenRecord{
		TokenID:     hex.EncodeToString(idBytes),
		Name:        name,
		HouseholdID: householdID,
		Scopes:      scopes,
		TokenHash:   HashAPIToken(raw),
		CreatedAt:   time.Now().UnixMilli(),
	}
	return raw, rec, nil
}

// VerifyAPIToken checks a raw Bearer token against the store and enforces the required scope.
func VerifyAPIToken(st *store.Store, rawToken, requiredScope string) (store.APITokenRecord, error) {
	if rawToken == "" || st == nil {
		return store.APITokenRecord{}, ErrUnauthorized
	}
	rec, ok := st.FindAPITokenByHash(HashAPIToken(rawToken))
	if !ok {
		return store.APITokenRecord{}, ErrUnauthorized
	}
	if requiredScope == "" {
		return rec, nil
	}
	for _, sc := range rec.Scopes {
		if sc == requiredScope || sc == "admin" || sc == "*" {
			return rec, nil
		}
	}
	return store.APITokenRecord{}, ErrForbiddenScope
}

// RateLimiter implements a simple per-key fixed/sliding window rate limit.
type RateLimiter struct {
	mu      sync.Mutex
	limit   int
	window  time.Duration
	entries map[string][]time.Time
}

func NewRateLimiter(limit int, window time.Duration) *RateLimiter {
	return &RateLimiter{
		limit:   limit,
		window:  window,
		entries: make(map[string][]time.Time),
	}
}

func (r *RateLimiter) Allow(key string, now time.Time) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	cutoff := now.Add(-r.window)
	hist := r.entries[key]
	kept := hist[:0]
	for _, ts := range hist {
		if ts.After(cutoff) {
			kept = append(kept, ts)
		}
	}
	if len(kept) >= r.limit {
		r.entries[key] = kept
		return false
	}
	r.entries[key] = append(kept, now)
	return true
}
