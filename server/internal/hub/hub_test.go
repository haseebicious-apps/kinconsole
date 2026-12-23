package hub

import (
	"encoding/json"
	"errors"
	"testing"
	"time"

	"github.com/haseebicious/kinconsole/server/internal/protocol"
	"github.com/haseebicious/kinconsole/server/internal/store"
)

func TestParentToAgentCommandRoutingAndHouseholdIsolation(t *testing.T) {
	st, err := store.Open("")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	_ = st.UpsertDevice(store.DeviceRecord{DeviceID: "parent-a", HouseholdID: "hh-a", Role: protocol.RoleParent})
	_ = st.UpsertDevice(store.DeviceRecord{DeviceID: "agent-a", HouseholdID: "hh-a", Role: protocol.RoleAgent})
	_ = st.UpsertDevice(store.DeviceRecord{DeviceID: "agent-b", HouseholdID: "hh-b", Role: protocol.RoleAgent})

	h := New(st)

	parentA := &Client{ClientID: "c-pa", DeviceID: "parent-a", HouseholdID: "hh-a", Role: protocol.RoleParent, SendCh: make(chan []byte, 8)}
	agentA := &Client{ClientID: "c-aa", DeviceID: "agent-a", HouseholdID: "hh-a", Role: protocol.RoleAgent, SendCh: make(chan []byte, 8)}
	agentB := &Client{ClientID: "c-ab", DeviceID: "agent-b", HouseholdID: "hh-b", Role: protocol.RoleAgent, SendCh: make(chan []byte, 8)}

	h.Register(parentA)
	h.Register(agentA)
	h.Register(agentB)

	cmdPayload, _ := json.Marshal(protocol.CommandPayload{Action: "pause_media", Args: map[string]string{}})

	// 1. Same-household command routes cleanly to agent-a
	err = h.Route(parentA, protocol.Envelope{
		V:       1,
		ID:      "env-1",
		TS:      time.Now().UnixMilli(),
		From:    "parent-a",
		To:      "agent-a",
		Type:    protocol.TypeCommand,
		Payload: cmdPayload,
	})
	if err != nil {
		t.Fatalf("expected same-household command to route, got: %v", err)
	}
	select {
	case raw := <-agentA.SendCh:
		var got protocol.Envelope
		if err := json.Unmarshal(raw, &got); err != nil {
			t.Fatalf("unmarshal received envelope: %v", err)
		}
		if got.Type != protocol.TypeCommand || got.From != "parent-a" {
			t.Fatalf("unexpected envelope received by agent-a: %+v", got)
		}
	default:
		t.Fatal("agent-a did not receive routed command")
	}

	// 2. Cross-household command MUST be rejected
	err = h.Route(parentA, protocol.Envelope{
		V:       1,
		ID:      "env-2",
		TS:      time.Now().UnixMilli(),
		From:    "parent-a",
		To:      "agent-b",
		Type:    protocol.TypeCommand,
		Payload: cmdPayload,
	})
	if !errors.Is(err, ErrCrossHousehold) {
		t.Fatalf("expected ErrCrossHousehold, got: %v", err)
	}
	select {
	case msg := <-agentB.SendCh:
		t.Fatalf("agent-b in another household should NEVER receive message, got: %s", string(msg))
	default:
	}
}

func TestTamperAlertFanOutToParentsAndWebSessions(t *testing.T) {
	st, _ := store.Open("")
	h := New(st)

	agentA := &Client{ClientID: "c-aa", DeviceID: "agent-a", HouseholdID: "hh-a", Role: protocol.RoleAgent, SendCh: make(chan []byte, 8)}
	parent1 := &Client{ClientID: "c-p1", DeviceID: "parent-1", HouseholdID: "hh-a", Role: protocol.RoleParent, SendCh: make(chan []byte, 8)}
	parent2 := &Client{ClientID: "c-p2", DeviceID: "parent-2", HouseholdID: "hh-a", Role: protocol.RoleParent, SendCh: make(chan []byte, 8)}
	web1 := &Client{ClientID: "c-w1", DeviceID: "web-1", HouseholdID: "hh-a", Role: protocol.RoleWeb, SendCh: make(chan []byte, 8)}
	otherParent := &Client{ClientID: "c-pb", DeviceID: "parent-b", HouseholdID: "hh-b", Role: protocol.RoleParent, SendCh: make(chan []byte, 8)}

	for _, c := range []*Client{agentA, parent1, parent2, web1, otherParent} {
		h.Register(c)
	}

	tamperPayload, _ := json.Marshal(protocol.TamperAlertPayload{
		Reason: "device_admin_disable_requested",
		Detail: "User tapped Deactivate Device Admin in Settings",
		TS:     time.Now().UnixMilli(),
	})

	err := h.Route(agentA, protocol.Envelope{
		V:       1,
		ID:      "tamper-1",
		TS:      time.Now().UnixMilli(),
		From:    "agent-a",
		To:      "broadcast",
		Type:    protocol.TypeTamperAlert,
		Payload: tamperPayload,
	})
	if err != nil {
		t.Fatalf("tamper route error: %v", err)
	}

	// All parents and web sessions in hh-a MUST receive it
	for name, ch := range map[string]chan []byte{
		"parent-1": parent1.SendCh,
		"parent-2": parent2.SendCh,
		"web-1":    web1.SendCh,
	} {
		select {
		case raw := <-ch:
			var got protocol.Envelope
			if err := json.Unmarshal(raw, &got); err != nil {
				t.Fatalf("%s unmarshal error: %v", name, err)
			}
			if got.Type != protocol.TypeTamperAlert || got.From != "agent-a" {
				t.Fatalf("%s got unexpected envelope: %+v", name, got)
			}
		default:
			t.Fatalf("%s did not receive tamper_alert fan-out", name)
		}
	}

	// Other household parent MUST NOT receive it
	select {
	case msg := <-otherParent.SendCh:
		t.Fatalf("other household parent received tamper_alert leak: %s", string(msg))
	default:
	}

	// Event log should record tamper alert
	events := st.ListEvents("hh-a", 10)
	if len(events) != 1 || events[0].Type != protocol.TypeTamperAlert {
		t.Fatalf("expected 1 tamper_alert in event log, got %+v", events)
	}
}
