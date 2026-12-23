package turn

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"fmt"
	"time"
)

const DefaultTTL = 12 * time.Hour

type ICEServer struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

type CredentialsResponse struct {
	Username   string      `json:"username"`
	Credential string      `json:"credential"`
	TTLSec     int64       `json:"ttl_sec"`
	ExpiresAt  int64       `json:"expires_at"`
	ICEServers []ICEServer `json:"ice_servers"`
}

// GenerateCredentials creates ephemeral coturn REST API HMAC-SHA1 credentials:
//   username   = "<expiry_unix>:<device_id>"
//   credential = base64(hmac_sha1(secret, username))
func GenerateCredentials(secret, deviceID, domain string, ttl time.Duration, now time.Time) (CredentialsResponse, error) {
	if secret == "" {
		return CredentialsResponse{}, fmt.Errorf("turn secret is empty")
	}
	if deviceID == "" {
		return CredentialsResponse{}, fmt.Errorf("device_id is empty")
	}
	if domain == "" {
		return CredentialsResponse{}, fmt.Errorf("turn domain is empty")
	}
	if ttl <= 0 {
		ttl = DefaultTTL
	}

	expiresAt := now.UTC().Add(ttl).Unix()
	username := fmt.Sprintf("%d:%s", expiresAt, deviceID)

	mac := hmac.New(sha1.New, []byte(secret))
	mac.Write([]byte(username))
	credential := base64.StdEncoding.EncodeToString(mac.Sum(nil))

	iceServers := []ICEServer{
		{
			URLs: []string{fmt.Sprintf("stun:%s:3478", domain)},
		},
		{
			URLs: []string{
				fmt.Sprintf("turns:%s:443?transport=tcp", domain),
				fmt.Sprintf("turns:%s:5349?transport=tcp", domain),
				fmt.Sprintf("turn:%s:3478?transport=udp", domain),
			},
			Username:   username,
			Credential: credential,
		},
	}

	return CredentialsResponse{
		Username:   username,
		Credential: credential,
		TTLSec:     int64(ttl.Seconds()),
		ExpiresAt:  expiresAt,
		ICEServers: iceServers,
	}, nil
}
