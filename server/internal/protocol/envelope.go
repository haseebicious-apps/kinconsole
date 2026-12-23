package protocol

import (
	"encoding/json"
	"fmt"
)

const ProtocolVersion = 1

const (
	TypeTelemetry        = "telemetry"
	TypeCommand          = "command"
	TypeAlert            = "alert"
	TypeAlertAck         = "alert_ack"
	TypeWebRTCSignal     = "webrtc_signal"
	TypeSnapshotRequest  = "snapshot_request"
	TypeSnapshotResponse = "snapshot_response"
	TypeTamperAlert      = "tamper_alert"
	TypeAIHook           = "ai_hook"
)

const (
	RoleParent = "parent"
	RoleAgent  = "agent"
	RoleWeb    = "web"
)

// Envelope is the unified versioned WebSocket message format shared across
// Android parent, Android agent, PC web dashboard, and AI hooks.
type Envelope struct {
	V       int             `json:"v"`
	ID      string          `json:"id"`
	TS      int64           `json:"ts"`
	From    string          `json:"from"`
	To      string          `json:"to"`
	Type    string          `json:"type"`
	Payload json.RawMessage `json:"payload"`
}

func (e Envelope) Validate() error {
	if e.V != ProtocolVersion {
		return fmt.Errorf("unsupported protocol version: %d", e.V)
	}
	if e.ID == "" {
		return fmt.Errorf("missing envelope id")
	}
	if e.Type == "" {
		return fmt.Errorf("missing envelope type")
	}
	switch e.Type {
	case TypeTelemetry, TypeCommand, TypeAlert, TypeAlertAck,
		TypeWebRTCSignal, TypeSnapshotRequest, TypeSnapshotResponse,
		TypeTamperAlert, TypeAIHook:
	default:
		return fmt.Errorf("unknown envelope type: %s", e.Type)
	}
	if len(e.Payload) == 0 {
		return fmt.Errorf("missing envelope payload")
	}
	return nil
}

// Handshake frames exchanged on WebSocket connect prior to envelope routing.
type AuthChallenge struct {
	Type  string `json:"type"` // "auth_challenge"
	Nonce string `json:"nonce"`
	TS    int64  `json:"ts"`
}

type AuthClientFrame struct {
	Type            string `json:"type"` // "auth_response" | "enroll_request"
	DeviceID        string `json:"device_id"`
	DeviceName      string `json:"device_name,omitempty"`
	Role            string `json:"role"`
	HouseholdID     string `json:"household_id"`
	PubKey          string `json:"pubkey"`
	TS              int64  `json:"ts"`
	Sig             string `json:"sig"`
	EnrollmentToken string `json:"enrollment_token,omitempty"`
}

type AuthResult struct {
	Type        string `json:"type"` // "auth_ok" | "auth_error"
	DeviceID    string `json:"device_id,omitempty"`
	HouseholdID string `json:"household_id,omitempty"`
	Role        string `json:"role,omitempty"`
	ServerTS    int64  `json:"server_ts,omitempty"`
	Code        string `json:"code,omitempty"`
	Message     string `json:"message,omitempty"`
}

// Typed Payloads matching Android :core-protocol

type TelemetryPayload struct {
	BatteryPct        int    `json:"battery_pct"`
	IsCharging        bool   `json:"is_charging"`
	ScreenOn          bool   `json:"screen_on"`
	ForegroundPkg     string `json:"foreground_pkg"`
	NetworkMode       string `json:"network_mode"`  // "cloud" | "hotspot_direct"
	ShizukuState      string `json:"shizuku_state"` // "running" | "stopped" | "denied"
	DeviceAdminActive bool   `json:"device_admin_active"`
	OverlayGranted    bool   `json:"overlay_granted"`
	UptimeSec         int64  `json:"uptime_sec"`
}

type WebRTCSignalPayload struct {
	SessionID      string `json:"session_id"`
	Kind           string `json:"kind"` // "offer" | "answer" | "ice" | "stop" | "heartbeat" | "error"
	SDP            string `json:"sdp,omitempty"`
	Candidate      string `json:"candidate,omitempty"`
	SDPMid         string `json:"sdp_mid,omitempty"`
	SDPMLineIndex  *int   `json:"sdp_mline_index,omitempty"`
	PreferredCodec string `json:"preferred_codec,omitempty"` // "H265" | "H264"
	MaxHeight      int    `json:"max_height,omitempty"`
	MaxFPS         int    `json:"max_fps,omitempty"`
	MaxBitrateKbps int    `json:"max_bitrate_kbps,omitempty"`
	Error          string `json:"error,omitempty"`
}

type AlertPayload struct {
	AlertID      string `json:"alert_id"`
	Tier         string `json:"tier"` // "soft_banner" | "hard_modal"
	Title        string `json:"title"`
	Body         string `json:"body"`
	DurationSec  int    `json:"duration_sec"`
	TTSText      string `json:"tts_text,omitempty"`
	RequireAck   bool   `json:"require_ack"`
	SoundProfile string `json:"sound_profile"` // "chime" | "urgent" | "silent"
}

type AlertAckPayload struct {
	AlertID     string `json:"alert_id"`
	AckTS       int64  `json:"ack_ts"`
	DismissedBy string `json:"dismissed_by"` // "child_button" | "timeout" | "parent_clear" | "pin"
}

type CommandPayload struct {
	Action string            `json:"action"` // "dismiss_alert|set_volume|pause_media|lock_screen|show_settings_ui|ping|restart_ws"
	Args   map[string]string `json:"args"`
}

type SnapshotRequestPayload struct {
	RequestID string `json:"request_id"`
	MaxWidth  int    `json:"max_width,omitempty"`
	Quality   int    `json:"quality,omitempty"`
}

type SnapshotResponsePayload struct {
	RequestID  string `json:"request_id"`
	Mime       string `json:"mime"`
	Width      int    `json:"width"`
	Height     int    `json:"height"`
	Base64Data string `json:"base64_data"`
	CapturedTS int64  `json:"captured_ts"`
	Error      string `json:"error,omitempty"`
}

type TamperAlertPayload struct {
	Reason string `json:"reason"` // "device_admin_disable_requested" | "shizuku_lost" | "overlay_revoked"
	Detail string `json:"detail"`
	TS     int64  `json:"ts"`
}

type AIHookPayload struct {
	HookName      string            `json:"hook_name"`
	CorrelationID string            `json:"correlation_id"`
	Params        map[string]string `json:"params"`
}
