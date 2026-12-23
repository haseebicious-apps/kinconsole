package store

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"time"

	"github.com/haseebicious/kinconsole/server/internal/protocol"
)

const maxEvents = 500

var ErrDeviceNotFound = errors.New("device not found")

type DeviceRecord struct {
	DeviceID      string                     `json:"device_id"`
	HouseholdID   string                     `json:"household_id"`
	DeviceName    string                     `json:"device_name"`
	Role          string                     `json:"role"` // "parent" | "agent"
	PubKeyB64     string                     `json:"pubkey_b64"`
	CreatedAt     int64                      `json:"created_at"`
	LastSeenAt    int64                      `json:"last_seen_at"`
	LastTelemetry *protocol.TelemetryPayload `json:"last_telemetry,omitempty"`
	Revoked       bool                       `json:"revoked"`
}

type EventRecord struct {
	ID          string          `json:"id"`
	HouseholdID string          `json:"household_id"`
	DeviceID    string          `json:"device_id"`
	Type        string          `json:"type"`
	TS          int64           `json:"ts"`
	Summary     string          `json:"summary"`
	Detail      json.RawMessage `json:"detail,omitempty"`
}

type APITokenRecord struct {
	TokenID     string   `json:"token_id"`
	Name        string   `json:"name"`
	HouseholdID string   `json:"household_id"`
	Scopes      []string `json:"scopes"`
	TokenHash   string   `json:"token_hash"` // hex SHA-256 of raw token
	CreatedAt   int64    `json:"created_at"`
	Revoked     bool     `json:"revoked"`
}

type persistedState struct {
	Devices              map[string]*DeviceRecord   `json:"devices"`
	Events               []EventRecord              `json:"events"`
	APITokens            map[string]*APITokenRecord `json:"api_tokens"`
	UsedEnrollmentTokens map[string]int64           `json:"used_enrollment_tokens"`
}

type Store struct {
	mu       sync.RWMutex
	filePath string
	state    persistedState
}

func Open(filePath string) (*Store, error) {
	s := &Store{
		filePath: filePath,
		state: persistedState{
			Devices:              make(map[string]*DeviceRecord),
			Events:               make([]EventRecord, 0, 64),
			APITokens:            make(map[string]*APITokenRecord),
			UsedEnrollmentTokens: make(map[string]int64),
		},
	}
	if filePath == "" {
		return s, nil
	}
	if err := os.MkdirAll(filepath.Dir(filePath), 0o700); err != nil {
		return nil, err
	}
	raw, err := os.ReadFile(filePath)
	if err != nil {
		if os.IsNotExist(err) {
			return s, nil
		}
		return nil, err
	}
	if len(raw) == 0 {
		return s, nil
	}
	if err := json.Unmarshal(raw, &s.state); err != nil {
		return nil, err
	}
	if s.state.Devices == nil {
		s.state.Devices = make(map[string]*DeviceRecord)
	}
	if s.state.APITokens == nil {
		s.state.APITokens = make(map[string]*APITokenRecord)
	}
	if s.state.UsedEnrollmentTokens == nil {
		s.state.UsedEnrollmentTokens = make(map[string]int64)
	}
	return s, nil
}

func (s *Store) saveLocked() error {
	if s.filePath == "" {
		return nil
	}
	data, err := json.MarshalIndent(s.state, "", "  ")
	if err != nil {
		return err
	}
	tmp := s.filePath + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, s.filePath)
}

func (s *Store) UpsertDevice(rec DeviceRecord) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UnixMilli()
	if existing, ok := s.state.Devices[rec.DeviceID]; ok {
		existing.DeviceName = rec.DeviceName
		existing.HouseholdID = rec.HouseholdID
		existing.Role = rec.Role
		existing.PubKeyB64 = rec.PubKeyB64
		existing.Revoked = rec.Revoked
		existing.LastSeenAt = now
	} else {
		if rec.CreatedAt == 0 {
			rec.CreatedAt = now
		}
		if rec.LastSeenAt == 0 {
			rec.LastSeenAt = now
		}
		copyRec := rec
		s.state.Devices[rec.DeviceID] = &copyRec
	}
	return s.saveLocked()
}

func (s *Store) GetDevice(deviceID string) (DeviceRecord, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	rec, ok := s.state.Devices[deviceID]
	if !ok {
		return DeviceRecord{}, false
	}
	cp := *rec
	if rec.LastTelemetry != nil {
		t := *rec.LastTelemetry
		cp.LastTelemetry = &t
	}
	return cp, true
}

func (s *Store) ListDevices(householdID string) []DeviceRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]DeviceRecord, 0, len(s.state.Devices))
	for _, rec := range s.state.Devices {
		if rec.Revoked {
			continue
		}
		if householdID != "" && rec.HouseholdID != householdID {
			continue
		}
		cp := *rec
		if rec.LastTelemetry != nil {
			t := *rec.LastTelemetry
			cp.LastTelemetry = &t
		}
		out = append(out, cp)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Role != out[j].Role {
			return out[i].Role < out[j].Role
		}
		return out[i].DeviceName < out[j].DeviceName
	})
	return out
}

func (s *Store) UpdateTelemetry(deviceID string, telemetry protocol.TelemetryPayload) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.state.Devices[deviceID]
	if !ok {
		return ErrDeviceNotFound
	}
	t := telemetry
	rec.LastTelemetry = &t
	rec.LastSeenAt = time.Now().UnixMilli()
	return s.saveLocked()
}

func (s *Store) TouchDevice(deviceID string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if rec, ok := s.state.Devices[deviceID]; ok {
		rec.LastSeenAt = time.Now().UnixMilli()
	}
}

func (s *Store) RevokeDevice(householdID, deviceID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.state.Devices[deviceID]
	if !ok {
		return ErrDeviceNotFound
	}
	if householdID != "" && rec.HouseholdID != householdID {
		return ErrDeviceNotFound
	}
	rec.Revoked = true
	return s.saveLocked()
}

func (s *Store) AppendEvent(ev EventRecord) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ev.TS == 0 {
		ev.TS = time.Now().UnixMilli()
	}
	s.state.Events = append(s.state.Events, ev)
	if len(s.state.Events) > maxEvents {
		s.state.Events = s.state.Events[len(s.state.Events)-maxEvents:]
	}
	return s.saveLocked()
}

func (s *Store) ListEvents(householdID string, limit int) []EventRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if limit <= 0 || limit > maxEvents {
		limit = 100
	}
	out := make([]EventRecord, 0, limit)
	for i := len(s.state.Events) - 1; i >= 0 && len(out) < limit; i-- {
		ev := s.state.Events[i]
		if householdID != "" && ev.HouseholdID != householdID {
			continue
		}
		out = append(out, ev)
	}
	return out
}

func (s *Store) SaveAPIToken(tok APITokenRecord) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	cp := tok
	s.state.APITokens[tok.TokenID] = &cp
	return s.saveLocked()
}

func (s *Store) FindAPITokenByHash(tokenHash string) (APITokenRecord, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, tok := range s.state.APITokens {
		if !tok.Revoked && tok.TokenHash == tokenHash {
			return *tok, true
		}
	}
	return APITokenRecord{}, false
}

func (s *Store) ListAPITokens(householdID string) []APITokenRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]APITokenRecord, 0, len(s.state.APITokens))
	for _, tok := range s.state.APITokens {
		if householdID != "" && tok.HouseholdID != householdID {
			continue
		}
		cp := *tok
		cp.TokenHash = "" // never leak hash
		out = append(out, cp)
	}
	return out
}

// MarkEnrollmentTokenUsed atomically checks and records a single-use enrollment token ID.
// Returns false if already used.
func (s *Store) MarkEnrollmentTokenUsed(tokenKey string, expUnix int64, nowUnix int64) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for k, exp := range s.state.UsedEnrollmentTokens {
		if exp < nowUnix-60 {
			delete(s.state.UsedEnrollmentTokens, k)
		}
	}
	if _, exists := s.state.UsedEnrollmentTokens[tokenKey]; exists {
		return false, nil
	}
	s.state.UsedEnrollmentTokens[tokenKey] = expUnix
	return true, s.saveLocked()
}
