package auth

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"testing"
	"time"

	"github.com/haseebicious/kinconsole/server/internal/store"
)

func TestEd25519ChallengeHandshake(t *testing.T) {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatalf("keygen: %v", err)
	}
	pubB64 := base64.StdEncoding.EncodeToString(pub)
	deviceID := DeviceIDFromPubKey(pub)

	tracker := NewNonceTracker()
	now := time.Now()
	nonceRaw, nonceB64, err := tracker.Issue(now)
	if err != nil {
		t.Fatalf("issue nonce: %v", err)
	}

	ts := now.UnixMilli()
	msg := CanonicalChallengeBytes(deviceID, nonceRaw, ts)
	sigB64 := base64.StdEncoding.EncodeToString(ed25519.Sign(priv, msg))

	consumed, err := tracker.Consume(nonceB64, now.Add(2*time.Second))
	if err != nil {
		t.Fatalf("consume nonce: %v", err)
	}
	if err := VerifyEd25519Challenge(pubB64, deviceID, consumed, ts, sigB64, now.Add(2*time.Second)); err != nil {
		t.Fatalf("expected valid signature, got: %v", err)
	}

	// Replay same nonce must fail
	if _, err := tracker.Consume(nonceB64, now.Add(3*time.Second)); !errors.Is(err, ErrStaleNonce) {
		t.Fatalf("expected ErrStaleNonce on replay, got: %v", err)
	}

	// Stale/expired nonce (>60s) must fail
	_, expiredNonceB64, _ := tracker.Issue(now)
	if _, err := tracker.Consume(expiredNonceB64, now.Add(65*time.Second)); !errors.Is(err, ErrStaleNonce) {
		t.Fatalf("expected ErrStaleNonce on expired nonce, got: %v", err)
	}

	// Timestamp skew > 60s must fail
	staleTS := now.Add(-65 * time.Second).UnixMilli()
	staleMsg := CanonicalChallengeBytes(deviceID, nonceRaw, staleTS)
	staleSig := base64.StdEncoding.EncodeToString(ed25519.Sign(priv, staleMsg))
	if err := VerifyEd25519Challenge(pubB64, deviceID, nonceRaw, staleTS, staleSig, now); !errors.Is(err, ErrExpiredTimestamp) {
		t.Fatalf("expected ErrExpiredTimestamp, got: %v", err)
	}

	// Tampered signature must fail
	if err := VerifyEd25519Challenge(pubB64, deviceID, nonceRaw, ts, sigB64, now.Add(1*time.Second)); err != nil {
		t.Fatalf("sanity check failed: %v", err)
	}
	badSig := base64.StdEncoding.EncodeToString(make([]byte, ed25519.SignatureSize))
	if err := VerifyEd25519Challenge(pubB64, deviceID, nonceRaw, ts, badSig, now); !errors.Is(err, ErrInvalidSignature) {
		t.Fatalf("expected ErrInvalidSignature, got: %v", err)
	}
}

func TestScopedAPITokenEnforcement(t *testing.T) {
	st, err := store.Open("")
	if err != nil {
		t.Fatalf("open memory store: %v", err)
	}

	rawTok, rec, err := GenerateAPIToken("home-assistant", "hh-alpha", []string{"read", "alert"})
	if err != nil {
		t.Fatalf("generate token: %v", err)
	}
	if err := st.SaveAPIToken(rec); err != nil {
		t.Fatalf("save token: %v", err)
	}

	// Allowed scope succeeds
	got, err := VerifyAPIToken(st, rawTok, "alert")
	if err != nil {
		t.Fatalf("expected alert scope allowed, got %v", err)
	}
	if got.HouseholdID != "hh-alpha" {
		t.Fatalf("expected household hh-alpha, got %s", got.HouseholdID)
	}

	// Disallowed scope fails with ErrForbiddenScope
	if _, err := VerifyAPIToken(st, rawTok, "command"); !errors.Is(err, ErrForbiddenScope) {
		t.Fatalf("expected ErrForbiddenScope for command, got %v", err)
	}

	// Invalid token fails with ErrUnauthorized
	if _, err := VerifyAPIToken(st, "kc_live_invalid", "read"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("expected ErrUnauthorized, got %v", err)
	}
}

func TestEnrollmentSingleUseAndArgon2id(t *testing.T) {
	st, _ := store.Open("")
	em := NewEnrollmentManager("super-secret-hmac-key", st)
	now := time.Now()

	tok, _, err := em.Issue("hh-1", 10*time.Minute, now)
	if err != nil {
		t.Fatalf("issue enrollment token: %v", err)
	}
	// Wrong household rejected
	if err := em.Consume(tok, "hh-2", now.Add(time.Second)); !errors.Is(err, ErrInvalidToken) {
		t.Fatalf("expected ErrInvalidToken for wrong household, got %v", err)
	}
	// First valid consumption succeeds
	if err := em.Consume(tok, "hh-1", now.Add(2*time.Second)); err != nil {
		t.Fatalf("expected valid enrollment consume, got %v", err)
	}
	// Reuse rejected
	if err := em.Consume(tok, "hh-1", now.Add(3*time.Second)); !errors.Is(err, ErrTokenReused) {
		t.Fatalf("expected ErrTokenReused, got %v", err)
	}
	// Expired token rejected
	tok2, _, _ := em.Issue("hh-1", 10*time.Minute, now)
	if err := em.Consume(tok2, "hh-1", now.Add(11*time.Minute)); !errors.Is(err, ErrTokenExpired) {
		t.Fatalf("expected ErrTokenExpired, got %v", err)
	}

	// Argon2id password check
	hash, err := HashPasswordArgon2id("Correct-Horse-Battery-42!")
	if err != nil {
		t.Fatalf("argon2id hash: %v", err)
	}
	if !VerifyPasswordArgon2id("Correct-Horse-Battery-42!", hash) {
		t.Fatal("expected valid argon2id password verification")
	}
	if VerifyPasswordArgon2id("wrong-passphrase", hash) {
		t.Fatal("expected wrong passphrase rejection")
	}
}
