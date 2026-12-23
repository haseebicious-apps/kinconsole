package api

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/gorilla/websocket"
	"github.com/haseebicious/kinconsole/server/internal/auth"
	"github.com/haseebicious/kinconsole/server/internal/hub"
	"github.com/haseebicious/kinconsole/server/internal/protocol"
	"github.com/haseebicious/kinconsole/server/internal/store"
	"github.com/haseebicious/kinconsole/server/internal/turn"
	"github.com/haseebicious/kinconsole/server/internal/web"
)

const sessionCookieName = "kc_session"

type Config struct {
	HouseholdID       string
	AdminPasswordHash string // Argon2id PHC hash
	SessionSecret     string
	EnrollmentSecret  string
	TurnSecret        string
	TurnDomain        string
	TurnTTL           time.Duration
	SecureCookies     bool
}

type Server struct {
	cfg        Config
	store      *store.Store
	hub        *hub.Hub
	nonces     *auth.NonceTracker
	enrollment *auth.EnrollmentManager
	sessions   *auth.SessionManager
	loginLimit *auth.RateLimiter
	apiLimit   *auth.RateLimiter
	upgrader   websocket.Upgrader
	mux        *http.ServeMux
}

func NewServer(cfg Config, st *store.Store, h *hub.Hub) *Server {
	if cfg.HouseholdID == "" {
		cfg.HouseholdID = "home-default"
	}
	if cfg.TurnTTL <= 0 {
		cfg.TurnTTL = turn.DefaultTTL
	}
	s := &Server{
		cfg:        cfg,
		store:      st,
		hub:        h,
		nonces:     auth.NewNonceTracker(),
		enrollment: auth.NewEnrollmentManager(cfg.EnrollmentSecret, st),
		sessions:   auth.NewSessionManager(cfg.SessionSecret),
		loginLimit: auth.NewRateLimiter(10, time.Minute),
		apiLimit:   auth.NewRateLimiter(120, time.Minute),
		upgrader: websocket.Upgrader{
			ReadBufferSize:  16 * 1024,
			WriteBufferSize: 64 * 1024,
			CheckOrigin: func(r *http.Request) bool {
				origin := r.Header.Get("Origin")
				if origin == "" {
					return true // native Android clients send no Origin
				}
				host := r.Host
				return strings.Contains(origin, "://"+host)
			},
		},
		mux: http.NewServeMux(),
	}
	s.registerRoutes()
	return s
}

func (s *Server) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Referrer-Policy", "no-referrer")
		s.mux.ServeHTTP(w, r)
	})
}

func (s *Server) registerRoutes() {
	s.mux.HandleFunc("GET /healthz", s.handleHealth)
	s.mux.HandleFunc("POST /api/v1/auth/login", s.handleLogin)
	s.mux.HandleFunc("POST /api/v1/auth/logout", s.handleLogout)
	s.mux.HandleFunc("GET /api/v1/auth/me", s.handleAuthMe)

	s.mux.HandleFunc("GET /ws", s.handleWebSocket)
	s.mux.HandleFunc("GET /api/v1/turn-credentials", s.handleTurnCredentials)
	s.mux.HandleFunc("GET /api/v1/devices", s.handleListDevices)
	s.mux.HandleFunc("DELETE /api/v1/devices/{id}", s.handleRevokeDevice)
	s.mux.HandleFunc("POST /api/v1/enrollments", s.handleCreateEnrollment)
	s.mux.HandleFunc("GET /api/v1/events", s.handleListEvents)

	s.mux.HandleFunc("POST /api/v1/devices/{id}/alert", s.handleDeviceAlert)
	s.mux.HandleFunc("POST /api/v1/devices/{id}/command", s.handleDeviceCommand)
	s.mux.HandleFunc("POST /api/v1/devices/{id}/snapshot", s.handleDeviceSnapshot)
	s.mux.HandleFunc("POST /api/v1/devices/{id}/ai-hook", s.handleDeviceAIHook)

	s.mux.HandleFunc("GET /api/v1/tokens", s.handleListTokens)
	s.mux.HandleFunc("POST /api/v1/tokens", s.handleCreateToken)

	// Embedded PC Web Dashboard static SPA
	s.mux.Handle("/", web.Handler())
}

type callerIdentity struct {
	Subject     string
	HouseholdID string
	Role        string
	IsAdmin     bool
}

func (s *Server) authenticateRequest(r *http.Request, requiredScope string) (callerIdentity, error) {
	// 1. Check Web Admin Session cookie
	if cookie, err := r.Cookie(sessionCookieName); err == nil && cookie.Value != "" {
		if sub, hh, ok := s.sessions.Verify(cookie.Value, time.Now()); ok {
			return callerIdentity{
				Subject:     sub,
				HouseholdID: hh,
				Role:        protocol.RoleWeb,
				IsAdmin:     true,
			}, nil
		}
	}

	// 2. Check Bearer API Token
	authHeader := r.Header.Get("Authorization")
	if strings.HasPrefix(authHeader, "Bearer ") {
		rawTok := strings.TrimSpace(strings.TrimPrefix(authHeader, "Bearer "))
		rec, err := auth.VerifyAPIToken(s.store, rawTok, requiredScope)
		if err != nil {
			return callerIdentity{}, err
		}
		return callerIdentity{
			Subject:     "token:" + rec.TokenID,
			HouseholdID: rec.HouseholdID,
			Role:        protocol.RoleWeb,
			IsAdmin:     hasScope(rec.Scopes, "admin"),
		}, nil
	}

	// 3. Check Ed25519 signed device headers (used by Android apps calling REST endpoints like /turn-credentials or /enrollments)
	devID := r.Header.Get("X-KC-Device-Id")
	tsStr := r.Header.Get("X-KC-Timestamp")
	sigB64 := r.Header.Get("X-KC-Signature")
	if devID != "" && tsStr != "" && sigB64 != "" {
		dev, ok := s.store.GetDevice(devID)
		if !ok || dev.Revoked {
			return callerIdentity{}, auth.ErrUnauthorized
		}
		var ts int64
		if _, err := fmt.Sscanf(tsStr, "%d", &ts); err != nil {
			return callerIdentity{}, auth.ErrUnauthorized
		}
		nonceBytes := []byte(r.Method + ":" + r.URL.Path)
		if err := auth.VerifyEd25519Challenge(dev.PubKeyB64, devID, nonceBytes, ts, sigB64, time.Now()); err != nil {
			return callerIdentity{}, err
		}
		// Agents may only fetch TURN credentials (read scope)
		if dev.Role == protocol.RoleAgent && requiredScope != "turn" && requiredScope != "read" {
			return callerIdentity{}, auth.ErrForbiddenScope
		}
		return callerIdentity{
			Subject:     dev.DeviceID,
			HouseholdID: dev.HouseholdID,
			Role:        dev.Role,
			IsAdmin:     dev.Role == protocol.RoleParent,
		}, nil
	}

	return callerIdentity{}, auth.ErrUnauthorized
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"status": "ok",
		"ts":     time.Now().UnixMilli(),
	})
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	ip := clientIP(r)
	if !s.loginLimit.Allow(ip, time.Now()) {
		writeError(w, http.StatusTooManyRequests, "rate_limited", "too many login attempts")
		return
	}
	var req struct {
		Passphrase string `json:"passphrase"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid json")
		return
	}
	if !auth.VerifyPasswordArgon2id(req.Passphrase, s.cfg.AdminPasswordHash) {
		writeError(w, http.StatusUnauthorized, "invalid_credentials", "invalid passphrase")
		return
	}
	token := s.sessions.Create("web-admin", s.cfg.HouseholdID, time.Now())
	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookieName,
		Value:    token,
		Path:     "/",
		MaxAge:   int(auth.SessionTTL.Seconds()),
		HttpOnly: true,
		Secure:   s.cfg.SecureCookies,
		SameSite: http.SameSiteStrictMode,
	})
	writeJSON(w, http.StatusOK, map[string]any{
		"authenticated": true,
		"household_id":  s.cfg.HouseholdID,
	})
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookieName,
		Value:    "",
		Path:     "/",
		MaxAge:   -1,
		HttpOnly: true,
		Secure:   s.cfg.SecureCookies,
		SameSite: http.SameSiteStrictMode,
	})
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleAuthMe(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "read")
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]any{"authenticated": false})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"authenticated": true,
		"subject":       caller.Subject,
		"household_id":  caller.HouseholdID,
		"role":          caller.Role,
	})
}

func (s *Server) handleTurnCredentials(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "turn")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	creds, err := turn.GenerateCredentials(s.cfg.TurnSecret, caller.Subject, s.cfg.TurnDomain, s.cfg.TurnTTL, time.Now())
	if err != nil {
		writeError(w, http.StatusInternalServerError, "turn_error", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, creds)
}

func (s *Server) handleListDevices(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "read")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	devices := s.store.ListDevices(caller.HouseholdID)
	type deviceView struct {
		store.DeviceRecord
		Online bool `json:"online"`
	}
	out := make([]deviceView, 0, len(devices))
	for _, d := range devices {
		out = append(out, deviceView{
			DeviceRecord: d,
			Online:       s.hub.IsDeviceOnline(d.DeviceID),
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"household_id": caller.HouseholdID,
		"devices":      out,
	})
}

func (s *Server) handleRevokeDevice(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "admin")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	devID := r.PathValue("id")
	if err := s.store.RevokeDevice(caller.HouseholdID, devID); err != nil {
		writeError(w, http.StatusNotFound, "not_found", err.Error())
		return
	}
	s.hub.DisconnectDevice(devID)
	writeJSON(w, http.StatusOK, map[string]any{"revoked": devID})
}

func (s *Server) handleCreateEnrollment(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "admin")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	tok, exp, err := s.enrollment.Issue(caller.HouseholdID, auth.EnrollmentTTL, time.Now())
	if err != nil {
		writeError(w, http.StatusInternalServerError, "enrollment_error", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"household_id":     caller.HouseholdID,
		"enrollment_token": tok,
		"expires_at":       exp,
	})
}

func (s *Server) handleListEvents(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "read")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"events": s.store.ListEvents(caller.HouseholdID, 150),
	})
}

func (s *Server) handleDeviceAlert(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "alert")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	var payload protocol.AlertPayload
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32*1024)).Decode(&payload); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid alert json")
		return
	}
	if payload.AlertID == "" {
		payload.AlertID = newID()
	}
	if payload.Tier == "" {
		payload.Tier = "soft_banner"
	}
	raw, _ := json.Marshal(payload)
	env := protocol.Envelope{
		V:       protocol.ProtocolVersion,
		ID:      newID(),
		TS:      time.Now().UnixMilli(),
		From:    caller.Subject,
		To:      r.PathValue("id"),
		Type:    protocol.TypeAlert,
		Payload: raw,
	}
	if err := s.hub.RouteFromController(caller.HouseholdID, env); err != nil {
		writeHubError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"sent": true, "alert_id": payload.AlertID, "envelope_id": env.ID})
}

func (s *Server) handleDeviceCommand(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "command")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	var payload protocol.CommandPayload
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16*1024)).Decode(&payload); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid command json")
		return
	}
	if payload.Args == nil {
		payload.Args = map[string]string{}
	}
	raw, _ := json.Marshal(payload)
	env := protocol.Envelope{
		V:       protocol.ProtocolVersion,
		ID:      newID(),
		TS:      time.Now().UnixMilli(),
		From:    caller.Subject,
		To:      r.PathValue("id"),
		Type:    protocol.TypeCommand,
		Payload: raw,
	}
	if err := s.hub.RouteFromController(caller.HouseholdID, env); err != nil {
		writeHubError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"sent": true, "envelope_id": env.ID})
}

func (s *Server) handleDeviceSnapshot(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "snapshot")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	var req struct {
		MaxWidth int `json:"max_width"`
		Quality  int `json:"quality"`
	}
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req)
	if req.MaxWidth <= 0 {
		req.MaxWidth = 960
	}
	if req.Quality <= 0 {
		req.Quality = 75
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	resp, err := s.hub.SendAndAwaitSnapshot(ctx, caller.HouseholdID, caller.Subject, r.PathValue("id"), req.MaxWidth, req.Quality)
	if err != nil {
		writeHubError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleDeviceAIHook(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "ai_hook")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	var payload protocol.AIHookPayload
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32*1024)).Decode(&payload); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid ai_hook json")
		return
	}
	if payload.CorrelationID == "" {
		payload.CorrelationID = newID()
	}
	raw, _ := json.Marshal(payload)
	env := protocol.Envelope{
		V:       protocol.ProtocolVersion,
		ID:      newID(),
		TS:      time.Now().UnixMilli(),
		From:    caller.Subject,
		To:      r.PathValue("id"),
		Type:    protocol.TypeAIHook,
		Payload: raw,
	}
	if err := s.hub.RouteFromController(caller.HouseholdID, env); err != nil {
		writeHubError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"sent": true, "correlation_id": payload.CorrelationID})
}

func (s *Server) handleListTokens(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "admin")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"tokens": s.store.ListAPITokens(caller.HouseholdID),
	})
}

func (s *Server) handleCreateToken(w http.ResponseWriter, r *http.Request) {
	caller, err := s.authenticateRequest(r, "admin")
	if err != nil {
		writeAuthError(w, err)
		return
	}
	var req struct {
		Name   string   `json:"name"`
		Scopes []string `json:"scopes"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid json")
		return
	}
	if len(req.Scopes) == 0 {
		req.Scopes = []string{"read", "alert", "command", "snapshot", "ai_hook"}
	}
	rawTok, rec, err := auth.GenerateAPIToken(req.Name, caller.HouseholdID, req.Scopes)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "token_error", err.Error())
		return
	}
	if err := s.store.SaveAPIToken(rec); err != nil {
		writeError(w, http.StatusInternalServerError, "store_error", err.Error())
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"token_id": rec.TokenID,
		"name":     rec.Name,
		"scopes":   rec.Scopes,
		"token":    rawTok, // shown once
	})
}

func (s *Server) handleWebSocket(w http.ResponseWriter, r *http.Request) {
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()

	// Fast path: authenticated Web Dashboard browser session via HttpOnly cookie
	var client *hub.Client
	if cookie, err := r.Cookie(sessionCookieName); err == nil && cookie.Value != "" {
		if sub, hh, ok := s.sessions.Verify(cookie.Value, time.Now()); ok {
			clientID := "web-" + newID()[:8]
			client = &hub.Client{
				ClientID:    clientID,
				DeviceID:    clientID,
				HouseholdID: hh,
				Role:        protocol.RoleWeb,
				SendCh:      make(chan []byte, 128),
			}
			_ = conn.WriteJSON(protocol.AuthResult{
				Type:        "auth_ok",
				DeviceID:    client.DeviceID,
				HouseholdID: hh,
				Role:        protocol.RoleWeb,
				ServerTS:    time.Now().UnixMilli(),
			})
			_ = sub
		}
	}

	// Device Ed25519 challenge-response handshake
	if client == nil {
		client, err = s.performDeviceHandshake(conn)
		if err != nil {
			log.Printf("ws handshake failed from %s: %v", clientIP(r), err)
			return
		}
	}

	s.hub.Register(client)
	defer s.hub.Unregister(client.ClientID)

	// Writer goroutine
	done := make(chan struct{})
	go func() {
		defer close(done)
		pingTicker := time.NewTicker(25 * time.Second)
		defer pingTicker.Stop()
		for {
			select {
			case msg, ok := <-client.SendCh:
				_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
				if !ok {
					_ = conn.WriteMessage(websocket.CloseMessage, []byte{})
					return
				}
				if err := conn.WriteMessage(websocket.TextMessage, msg); err != nil {
					return
				}
			case <-pingTicker.C:
				_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
				if err := conn.WriteMessage(websocket.PingMessage, nil); err != nil {
					return
				}
			}
		}
	}()

	conn.SetReadLimit(512 * 1024)
	_ = conn.SetReadDeadline(time.Now().Add(70 * time.Second))
	conn.SetPongHandler(func(string) error {
		_ = conn.SetReadDeadline(time.Now().Add(70 * time.Second))
		return nil
	})

	for {
		_, data, err := conn.ReadMessage()
		if err != nil {
			break
		}
		_ = conn.SetReadDeadline(time.Now().Add(70 * time.Second))
		var env protocol.Envelope
		if err := json.Unmarshal(data, &env); err != nil {
			continue
		}
		if err := s.hub.Route(client, env); err != nil {
			log.Printf("ws route error from %s (%s): %v", client.DeviceID, env.Type, err)
		}
	}
	close(client.SendCh)
	<-done
}

func (s *Server) performDeviceHandshake(conn *websocket.Conn) (*hub.Client, error) {
	now := time.Now()
	_, nonceB64, err := s.nonces.Issue(now)
	if err != nil {
		return nil, err
	}
	_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	if err := conn.WriteJSON(protocol.AuthChallenge{
		Type:  "auth_challenge",
		Nonce: nonceB64,
		TS:    now.UnixMilli(),
	}); err != nil {
		return nil, err
	}

	_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	var resp protocol.AuthClientFrame
	if err := conn.ReadJSON(&resp); err != nil {
		return nil, err
	}

	nonceRaw, err := s.nonces.Consume(nonceB64, time.Now())
	if err != nil {
		_ = conn.WriteJSON(protocol.AuthResult{Type: "auth_error", Code: "stale_nonce", Message: err.Error()})
		return nil, err
	}

	switch resp.Type {
	case "enroll_request":
		if resp.Role != protocol.RoleAgent && resp.Role != protocol.RoleParent {
			_ = conn.WriteJSON(protocol.AuthResult{Type: "auth_error", Code: "invalid_role", Message: "invalid role"})
			return nil, errors.New("invalid role")
		}
		if err := s.enrollment.Consume(resp.EnrollmentToken, resp.HouseholdID, time.Now()); err != nil {
			_ = conn.WriteJSON(protocol.AuthResult{Type: "auth_error", Code: "invalid_token", Message: err.Error()})
			return nil, err
		}
		if err := auth.VerifyEd25519Challenge(resp.PubKey, resp.DeviceID, nonceRaw, resp.TS, resp.Sig, time.Now()); err != nil {
			_ = conn.WriteJSON(protocol.AuthResult{Type: "auth_error", Code: "invalid_signature", Message: err.Error()})
			return nil, err
		}
		name := resp.DeviceName
		if name == "" {
			name = resp.Role + "-" + resp.DeviceID[:6]
		}
		hh := resp.HouseholdID
		if hh == "" {
			hh = s.cfg.HouseholdID
		}
		if err := s.store.UpsertDevice(store.DeviceRecord{
			DeviceID:    resp.DeviceID,
			HouseholdID: hh,
			DeviceName:  name,
			Role:        resp.Role,
			PubKeyB64:   resp.PubKey,
		}); err != nil {
			return nil, err
		}
		_ = s.store.AppendEvent(store.EventRecord{
			ID:          newID(),
			HouseholdID: hh,
			DeviceID:    resp.DeviceID,
			Type:        "enrollment",
			TS:          time.Now().UnixMilli(),
			Summary:     fmt.Sprintf("Enrolled %s (%s)", name, resp.Role),
		})
		_ = conn.WriteJSON(protocol.AuthResult{
			Type:        "auth_ok",
			DeviceID:    resp.DeviceID,
			HouseholdID: hh,
			Role:        resp.Role,
			ServerTS:    time.Now().UnixMilli(),
		})
		return &hub.Client{
			ClientID:    resp.DeviceID + "-" + newID()[:6],
			DeviceID:    resp.DeviceID,
			HouseholdID: hh,
			Role:        resp.Role,
			SendCh:      make(chan []byte, 128),
		}, nil

	case "auth_response":
		dev, ok := s.store.GetDevice(resp.DeviceID)
		if !ok || dev.Revoked {
			_ = conn.WriteJSON(protocol.AuthResult{Type: "auth_error", Code: "unknown_device", Message: "device not enrolled or revoked"})
			return nil, errors.New("unknown device")
		}
		if err := auth.VerifyEd25519Challenge(dev.PubKeyB64, dev.DeviceID, nonceRaw, resp.TS, resp.Sig, time.Now()); err != nil {
			code := "invalid_signature"
			if errors.Is(err, auth.ErrExpiredTimestamp) {
				code = "expired_timestamp"
			}
			_ = conn.WriteJSON(protocol.AuthResult{Type: "auth_error", Code: code, Message: err.Error()})
			return nil, err
		}
		_ = conn.WriteJSON(protocol.AuthResult{
			Type:        "auth_ok",
			DeviceID:    dev.DeviceID,
			HouseholdID: dev.HouseholdID,
			Role:        dev.Role,
			ServerTS:    time.Now().UnixMilli(),
		})
		return &hub.Client{
			ClientID:    dev.DeviceID + "-" + newID()[:6],
			DeviceID:    dev.DeviceID,
			HouseholdID: dev.HouseholdID,
			Role:        dev.Role,
			SendCh:      make(chan []byte, 128),
		}, nil

	default:
		_ = conn.WriteJSON(protocol.AuthResult{Type: "auth_error", Code: "bad_handshake", Message: "expected auth_response or enroll_request"})
		return nil, errors.New("unexpected handshake frame type")
	}
}

func hasScope(scopes []string, want string) bool {
	for _, sc := range scopes {
		if sc == want || sc == "*" {
			return true
		}
	}
	return false
}

func clientIP(r *http.Request) string {
	if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
		return strings.TrimSpace(strings.Split(xff, ",")[0])
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, code, msg string) {
	writeJSON(w, status, map[string]any{"error": code, "message": msg})
}

func writeAuthError(w http.ResponseWriter, err error) {
	if errors.Is(err, auth.ErrForbiddenScope) {
		writeError(w, http.StatusForbidden, "forbidden", err.Error())
		return
	}
	writeError(w, http.StatusUnauthorized, "unauthorized", err.Error())
}

func writeHubError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, hub.ErrCrossHousehold):
		writeError(w, http.StatusForbidden, "cross_household", err.Error())
	case errors.Is(err, hub.ErrTargetOffline):
		writeError(w, http.StatusServiceUnavailable, "device_offline", err.Error())
	case errors.Is(err, hub.ErrTimeout):
		writeError(w, http.StatusGatewayTimeout, "timeout", err.Error())
	default:
		writeError(w, http.StatusBadRequest, "route_error", err.Error())
	}
}

func newID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
