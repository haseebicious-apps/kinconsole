package hub

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"sync"
	"time"

	"github.com/haseebicious/kinconsole/server/internal/protocol"
	"github.com/haseebicious/kinconsole/server/internal/store"
)

var (
	ErrCrossHousehold = errors.New("cross-household routing forbidden")
	ErrTargetOffline  = errors.New("target device is offline")
	ErrUnauthorized   = errors.New("sender role not allowed to issue this message")
	ErrTimeout        = errors.New("timed out waiting for device response")
)

// Client represents a connected WebSocket session (parent, agent, or PC web viewer).
type Client struct {
	ClientID    string
	DeviceID    string
	HouseholdID string
	Role        string // "parent" | "agent" | "web"
	SendCh      chan []byte
}

// Hub routes versioned envelopes strictly within each household boundary.
type Hub struct {
	mu              sync.RWMutex
	store           *store.Store
	clientsByID     map[string]*Client            // clientID -> client
	clientsByDevice map[string]map[string]*Client // deviceID -> clientID -> client
	byHousehold     map[string]map[string]*Client // householdID -> clientID -> client

	waitersMu       sync.Mutex
	snapshotWaiters map[string]chan protocol.SnapshotResponsePayload
}

func New(st *store.Store) *Hub {
	return &Hub{
		store:           st,
		clientsByID:     make(map[string]*Client),
		clientsByDevice: make(map[string]map[string]*Client),
		byHousehold:     make(map[string]map[string]*Client),
		snapshotWaiters: make(map[string]chan protocol.SnapshotResponsePayload),
	}
}

func (h *Hub) Register(c *Client) {
	h.mu.Lock()
	h.clientsByID[c.ClientID] = c
	if h.clientsByDevice[c.DeviceID] == nil {
		h.clientsByDevice[c.DeviceID] = make(map[string]*Client)
	}
	h.clientsByDevice[c.DeviceID][c.ClientID] = c
	if h.byHousehold[c.HouseholdID] == nil {
		h.byHousehold[c.HouseholdID] = make(map[string]*Client)
	}
	h.byHousehold[c.HouseholdID][c.ClientID] = c
	h.mu.Unlock()

	if h.store != nil {
		h.store.TouchDevice(c.DeviceID)
	}
}

func (h *Hub) Unregister(clientID string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	c, ok := h.clientsByID[clientID]
	if !ok {
		return
	}
	delete(h.clientsByID, clientID)
	if devMap := h.clientsByDevice[c.DeviceID]; devMap != nil {
		delete(devMap, clientID)
		if len(devMap) == 0 {
			delete(h.clientsByDevice, c.DeviceID)
		}
	}
	if hhMap := h.byHousehold[c.HouseholdID]; hhMap != nil {
		delete(hhMap, clientID)
		if len(hhMap) == 0 {
			delete(h.byHousehold, c.HouseholdID)
		}
	}
}

func (h *Hub) IsDeviceOnline(deviceID string) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.clientsByDevice[deviceID]) > 0
}

// DisconnectDevice forcefully drops all active sockets for a revoked device.
func (h *Hub) DisconnectDevice(deviceID string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	devMap := h.clientsByDevice[deviceID]
	for id, c := range devMap {
		delete(h.clientsByID, id)
		if hh := h.byHousehold[c.HouseholdID]; hh != nil {
			delete(hh, id)
		}
		close(c.SendCh)
	}
	delete(h.clientsByDevice, deviceID)
}

// Route validates household isolation and dispatches an envelope from a connected WS client.
func (h *Hub) Route(sender *Client, env protocol.Envelope) error {
	if err := env.Validate(); err != nil {
		return err
	}
	// Force authentic sender identity
	env.From = sender.DeviceID

	switch env.Type {
	case protocol.TypeTelemetry:
		var t protocol.TelemetryPayload
		if err := json.Unmarshal(env.Payload, &t); err != nil {
			return fmt.Errorf("invalid telemetry payload: %w", err)
		}
		if h.store != nil {
			_ = h.store.UpdateTelemetry(sender.DeviceID, t)
		}
		h.fanOutToObservers(sender.HouseholdID, env)
		return nil

	case protocol.TypeTamperAlert:
		var ta protocol.TamperAlertPayload
		if err := json.Unmarshal(env.Payload, &ta); err != nil {
			return fmt.Errorf("invalid tamper_alert payload: %w", err)
		}
		if h.store != nil {
			_ = h.store.AppendEvent(store.EventRecord{
				ID:          env.ID,
				HouseholdID: sender.HouseholdID,
				DeviceID:    sender.DeviceID,
				Type:        protocol.TypeTamperAlert,
				TS:          env.TS,
				Summary:     fmt.Sprintf("Tamper alert (%s): %s", ta.Reason, ta.Detail),
				Detail:      env.Payload,
			})
		}
		// Mandatory fan-out to ALL connected parents AND web sessions in the household
		h.fanOutToObservers(sender.HouseholdID, env)
		return nil

	case protocol.TypeAlertAck:
		var ack protocol.AlertAckPayload
		if err := json.Unmarshal(env.Payload, &ack); err != nil {
			return fmt.Errorf("invalid alert_ack payload: %w", err)
		}
		if h.store != nil {
			_ = h.store.AppendEvent(store.EventRecord{
				ID:          env.ID,
				HouseholdID: sender.HouseholdID,
				DeviceID:    sender.DeviceID,
				Type:        protocol.TypeAlertAck,
				TS:          env.TS,
				Summary:     fmt.Sprintf("Alert %s acknowledged (%s)", ack.AlertID, ack.DismissedBy),
				Detail:      env.Payload,
			})
		}
		h.fanOutToObservers(sender.HouseholdID, env)
		return nil

	case protocol.TypeSnapshotResponse:
		var resp protocol.SnapshotResponsePayload
		if err := json.Unmarshal(env.Payload, &resp); err != nil {
			return fmt.Errorf("invalid snapshot_response payload: %w", err)
		}
		h.resolveSnapshotWaiter(resp)
		if env.To != "" && env.To != "broadcast" && env.To != "rest_api" {
			_ = h.deliverToTarget(sender.HouseholdID, env.To, env)
		} else {
			h.fanOutToObservers(sender.HouseholdID, env)
		}
		return nil

	case protocol.TypeCommand, protocol.TypeAlert, protocol.TypeSnapshotRequest, protocol.TypeAIHook:
		if sender.Role != protocol.RoleParent && sender.Role != protocol.RoleWeb {
			return ErrUnauthorized
		}
		return h.RouteFromController(sender.HouseholdID, env)

	case protocol.TypeWebRTCSignal:
		if env.To == "" || env.To == "broadcast" {
			return fmt.Errorf("webrtc_signal requires explicit target device_id")
		}
		return h.deliverToTarget(sender.HouseholdID, env.To, env)

	default:
		return fmt.Errorf("unhandled envelope type: %s", env.Type)
	}
}

// RouteFromController routes a command, alert, snapshot_request, or ai_hook
// from an authenticated parent, web dashboard, or REST API caller.
func (h *Hub) RouteFromController(householdID string, env protocol.Envelope) error {
	if err := env.Validate(); err != nil {
		return err
	}
	if h.store != nil && (env.Type == protocol.TypeAlert || env.Type == protocol.TypeCommand || env.Type == protocol.TypeAIHook) {
		_ = h.store.AppendEvent(store.EventRecord{
			ID:          env.ID,
			HouseholdID: householdID,
			DeviceID:    env.To,
			Type:        env.Type,
			TS:          env.TS,
			Summary:     fmt.Sprintf("%s sent from %s to %s", env.Type, env.From, env.To),
			Detail:      env.Payload,
		})
	}
	if env.To == "broadcast" {
		raw, err := json.Marshal(env)
		if err != nil {
			return err
		}
		h.mu.RLock()
		defer h.mu.RUnlock()
		delivered := 0
		for _, c := range h.byHousehold[householdID] {
			if c.Role == protocol.RoleAgent {
				trySend(c, raw)
				delivered++
			}
		}
		if delivered == 0 {
			return ErrTargetOffline
		}
		return nil
	}
	return h.deliverToTarget(householdID, env.To, env)
}

// SendAndAwaitSnapshot sends a snapshot_request to targetDeviceID and awaits snapshot_response.
func (h *Hub) SendAndAwaitSnapshot(
	ctx context.Context,
	householdID, from, targetDeviceID string,
	maxWidth, quality int,
) (protocol.SnapshotResponsePayload, error) {
	reqID := newRandomID()
	ch := make(chan protocol.SnapshotResponsePayload, 1)
	h.waitersMu.Lock()
	h.snapshotWaiters[reqID] = ch
	h.waitersMu.Unlock()
	defer func() {
		h.waitersMu.Lock()
		delete(h.snapshotWaiters, reqID)
		h.waitersMu.Unlock()
	}()

	payloadBytes, _ := json.Marshal(protocol.SnapshotRequestPayload{
		RequestID: reqID,
		MaxWidth:  maxWidth,
		Quality:   quality,
	})
	env := protocol.Envelope{
		V:       protocol.ProtocolVersion,
		ID:      newRandomID(),
		TS:      time.Now().UnixMilli(),
		From:    from,
		To:      targetDeviceID,
		Type:    protocol.TypeSnapshotRequest,
		Payload: payloadBytes,
	}
	if err := h.RouteFromController(householdID, env); err != nil {
		return protocol.SnapshotResponsePayload{}, err
	}

	select {
	case resp := <-ch:
		return resp, nil
	case <-ctx.Done():
		return protocol.SnapshotResponsePayload{}, ErrTimeout
	}
}

func (h *Hub) resolveSnapshotWaiter(resp protocol.SnapshotResponsePayload) {
	h.waitersMu.Lock()
	ch, ok := h.snapshotWaiters[resp.RequestID]
	h.waitersMu.Unlock()
	if ok {
		select {
		case ch <- resp:
		default:
		}
	}
}

func (h *Hub) deliverToTarget(senderHouseholdID, targetDeviceID string, env protocol.Envelope) error {
	// Verify household ownership in store if device is registered there.
	if h.store != nil {
		if dev, ok := h.store.GetDevice(targetDeviceID); ok {
			if dev.HouseholdID != senderHouseholdID {
				return ErrCrossHousehold
			}
		}
	}

	raw, err := json.Marshal(env)
	if err != nil {
		return err
	}

	h.mu.RLock()
	defer h.mu.RUnlock()

	targets := h.clientsByDevice[targetDeviceID]
	if len(targets) == 0 {
		// Check if any connected client with that deviceID belongs to another household?
		// Already handled by store check above; if offline, report offline.
		return ErrTargetOffline
	}

	delivered := 0
	for _, c := range targets {
		if c.HouseholdID != senderHouseholdID {
			return ErrCrossHousehold
		}
		trySend(c, raw)
		delivered++
	}
	if delivered == 0 {
		return ErrTargetOffline
	}
	return nil
}

// fanOutToObservers sends an envelope to all connected parent devices and web dashboards in the household.
func (h *Hub) fanOutToObservers(householdID string, env protocol.Envelope) {
	raw, err := json.Marshal(env)
	if err != nil {
		log.Printf("hub marshal error: %v", err)
		return
	}
	h.mu.RLock()
	defer h.mu.RUnlock()
	for _, c := range h.byHousehold[householdID] {
		if c.Role == protocol.RoleParent || c.Role == protocol.RoleWeb {
			trySend(c, raw)
		}
	}
}

func trySend(c *Client, data []byte) {
	select {
	case c.SendCh <- data:
	default:
		// Drop slow consumer frame rather than deadlocking the hub
	}
}

func newRandomID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
