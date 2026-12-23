package turn

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestGenerateCredentialsFormatAndExpiry(t *testing.T) {
	now := time.Unix(1766500000, 0).UTC()
	secret := "test-coturn-static-secret"
	deviceID := "abcdef0123456789"
	domain := "turn.kinconsole.example"

	resp, err := GenerateCredentials(secret, deviceID, domain, 12*time.Hour, now)
	if err != nil {
		t.Fatalf("GenerateCredentials failed: %v", err)
	}

	// Validate username format: "<expiry>:<device_id>"
	parts := strings.Split(resp.Username, ":")
	if len(parts) != 2 {
		t.Fatalf("expected '<expiry>:<device_id>', got %q", resp.Username)
	}
	exp, err := strconv.ParseInt(parts[0], 10, 64)
	if err != nil {
		t.Fatalf("invalid expiry integer: %v", err)
	}
	wantExp := now.Add(12 * time.Hour).Unix()
	if exp != wantExp || resp.ExpiresAt != wantExp {
		t.Fatalf("expected expiry %d, got username=%d resp=%d", wantExp, exp, resp.ExpiresAt)
	}
	if parts[1] != deviceID {
		t.Fatalf("expected device_id %q, got %q", deviceID, parts[1])
	}
	if resp.TTLSec != 43200 {
		t.Fatalf("expected TTL 43200s, got %d", resp.TTLSec)
	}

	// Verify HMAC-SHA1 credential matches RFC / coturn REST spec
	mac := hmac.New(sha1.New, []byte(secret))
	mac.Write([]byte(resp.Username))
	wantCred := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	if resp.Credential != wantCred {
		t.Fatalf("credential mismatch: got %q, want %q", resp.Credential, wantCred)
	}

	// Verify STUN + TURNS TCP 443 endpoints returned
	var hasStun, hasTurns443 bool
	for _, srv := range resp.ICEServers {
		for _, u := range srv.URLs {
			if u == "stun:turn.kinconsole.example:3478" {
				hasStun = true
			}
			if u == "turns:turn.kinconsole.example:443?transport=tcp" {
				hasTurns443 = true
				if srv.Username != resp.Username || srv.Credential != resp.Credential {
					t.Fatal("turns server missing matching credentials")
				}
			}
		}
	}
	if !hasStun || !hasTurns443 {
		t.Fatalf("expected stun:3478 and turns:443?transport=tcp in ICE servers, got %+v", resp.ICEServers)
	}
}
