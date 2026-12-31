package signaling

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

type fakeAuth map[string]string // token -> deviceID

func (f fakeAuth) AuthenticateDevice(
	_ context.Context,
	token string,
) (string, error) {
	if id, ok := f[token]; ok {
		return id, nil
	}
	return "", store.ErrNotFound
}

func newServer(t *testing.T) *httptest.Server {
	t.Helper()

	hub := NewHub()

	srv := httptest.NewServer(
		auth.Require(
			fakeAuth{
				"tokA": "A",
				"tokB": "B",
			},
			hub.ServeWS(),
		),
	)

	t.Cleanup(srv.Close)
	return srv
}

func dial(
	t *testing.T,
	srv *httptest.Server,
	token string,
) *websocket.Conn {
	t.Helper()

	ctx, cancel := context.WithTimeout(
		context.Background(),
		2*time.Second,
	)
	defer cancel()

	conn, _, err := websocket.Dial(
		ctx,
		"ws"+strings.TrimPrefix(srv.URL, "http"),
		&websocket.DialOptions{
			HTTPHeader: http.Header{
				"Authorization": {"Bearer " + token},
			},
		},
	)

	if err != nil {
		t.Fatalf("dial: %v", err)
	}

	t.Cleanup(func() {
		conn.CloseNow()
	})

	return conn
}

// connect は接続してreadyを受け取るところまで進める。
func connect(
	t *testing.T,
	srv *httptest.Server,
	token string,
	wantID string,
) *websocket.Conn {
	t.Helper()

	c := dial(t, srv, token)

	if m := read(t, c); m.Type != TypeReady || m.DeviceID != wantID {
		t.Fatalf("got %+v, want ready for %s", m, wantID)
	}

	return c
}

func write(t *testing.T, c *websocket.Conn, m Message) {
	t.Helper()

	ctx, cancel := context.WithTimeout(
		context.Background(),
		2*time.Second,
	)
	defer cancel()

	if err := wsjson.Write(ctx, c, m); err != nil {
		t.Fatalf("write: %v", err)
	}
}

func read(t *testing.T, c *websocket.Conn) Message {
	t.Helper()

	ctx, cancel := context.WithTimeout(
		context.Background(),
		2*time.Second,
	)
	defer cancel()

	var m Message

	if err := wsjson.Read(ctx, c, &m); err != nil {
		t.Fatalf("read: %v", err)
	}

	return m
}

func TestRelay(t *testing.T) {
	srv := newServer(t)

	a := connect(t, srv, "tokA", "A")
	b := connect(t, srv, "tokB", "B")

	payload := json.RawMessage(`{"sdp":"v=0..."}`)

	write(t, a, Message{
		Type:    TypeOffer,
		To:      "B",
		Payload: payload,
	})

	got := read(t, b)

	if got.Type != TypeOffer ||
		got.From != "A" ||
		string(got.Payload) != string(payload) {
		t.Fatalf("b got %+v", got)
	}

	write(t, b, Message{
		Type:    TypeAnswer,
		To:      "A",
		Payload: payload,
	})

	if got := read(t, a); got.Type != TypeAnswer || got.From != "B" {
		t.Fatalf("a got %+v", got)
	}

	write(t, a, Message{
		Type: TypeCandidate,
		To:   "B",
		Payload: json.RawMessage(
			`{"candidate":"x"}`,
		),
	})

	if got := read(t, b); got.Type != TypeCandidate || got.From != "A" {
		t.Fatalf("b got %+v", got)
	}

	write(t, b, Message{
		Type: TypeReject,
		To:   "A",
	})

	if got := read(t, a); got.Type != TypeReject ||
		got.From != "B" ||
		got.Payload != nil {
		t.Fatalf("a got %+v", got)
	}
}

func TestPeerOffline(t *testing.T) {
	srv := newServer(t)

	a := connect(t, srv, "tokA", "A")

	write(t, a, Message{
		Type:    TypeOffer,
		To:      "B",
		Payload: json.RawMessage(`{}`),
	})

	if m := read(t, a); m.Type != TypeError ||
		m.Code != ErrPeerOffline ||
		m.To != "B" {
		t.Fatalf("got %+v, want peer-offline for B", m)
	}
}

func TestBadMessages(t *testing.T) {
	srv := newServer(t)

	a := connect(t, srv, "tokA", "A")

	for name, m := range map[string]Message{
		"unknown type": {Type: "join"},
		"missing to":   {Type: TypeOffer},
		"send to self": {Type: TypeOffer, To: "A"},
	} {
		write(t, a, m)

		if got := read(t, a); got.Type != TypeError ||
			got.Code != ErrBadMessage {
			t.Errorf(
				"%s: got %+v, want bad-message",
				name,
				got,
			)
		}
	}
}

func TestReconnectReplacesOldConnection(t *testing.T) {
	srv := newServer(t)

	old := connect(t, srv, "tokA", "A")
	b := connect(t, srv, "tokB", "B")
	fresh := connect(t, srv, "tokA", "A")

	ctx, cancel := context.WithTimeout(
		context.Background(),
		2*time.Second,
	)
	defer cancel()

	var m Message

	if err := wsjson.Read(ctx, old, &m); err == nil {
		t.Fatalf(
			"old connection still alive, got %+v",
			m,
		)
	}

	write(t, b, Message{
		Type:    TypeOffer,
		To:      "A",
		Payload: json.RawMessage(`{}`),
	})

	if got := read(t, fresh); got.Type != TypeOffer ||
		got.From != "B" {
		t.Fatalf("fresh got %+v", got)
	}
}

func TestUnauthenticatedRejected(t *testing.T) {
	srv := newServer(t)

	ctx, cancel := context.WithTimeout(
		context.Background(),
		2*time.Second,
	)
	defer cancel()

	for name, opts := range map[string]*websocket.DialOptions{
		"no header": nil,
		"bad token": {
			HTTPHeader: http.Header{
				"Authorization": {"Bearer nope"},
			},
		},
	} {
		_, resp, err := websocket.Dial(
			ctx,
			"ws"+strings.TrimPrefix(srv.URL, "http"),
			opts,
		)

		if err == nil ||
			resp == nil ||
			resp.StatusCode != http.StatusUnauthorized {
			t.Errorf(
				"%s: err = %v, resp = %v, want 401",
				name,
				err,
				resp,
			)
		}
	}
}

func TestMigrationRelayRestriction(t *testing.T) {
	hub := NewHub()

	old := &client{
		id:  "old-device",
		out: make(chan Message, 10),
	}

	other := &client{
		id:  "other-device",
		out: make(chan Message, 10),
	}

	migration := &client{
		id:          "migration:session001",
		allowedPeer: "old-device",
		out:         make(chan Message, 10),
	}

	hub.clients[old.id] = old
	hub.clients[other.id] = other
	hub.clients[migration.id] = migration

	// 許可された旧端末への送信。
	hub.relay(migration, Message{
		Type: TypeOffer,
		To:   old.id,
	})

	select {
	case msg := <-old.out:
		if msg.From != migration.id {
			t.Errorf(
				"From = %s, want %s",
				msg.From,
				migration.id,
			)
		}
	default:
		t.Fatal("message was not delivered to old device")
	}

	// 許可されていない端末への送信。
	hub.relay(migration, Message{
		Type: TypeOffer,
		To:   other.id,
	})

	select {
	case <-other.out:
		t.Fatal("migration client must not send to other devices")
	default:
	}

	select {
	case msg := <-migration.out:
		if msg.Type != TypeError || msg.Code != ErrBadMessage {
			t.Fatalf("unexpected response: %+v", msg)
		}
	default:
		t.Fatal("expected destination not allowed error")
	}

	// 他の端末から移行専用接続への送信。
	hub.relay(other, Message{
		Type: TypeOffer,
		To:   migration.id,
	})

	select {
	case <-migration.out:
		t.Fatal("other devices must not reach migration client")
	default:
	}

	// 旧端末から移行専用接続への送信。
	hub.relay(old, Message{
		Type: TypeAnswer,
		To:   migration.id,
	})

	select {
	case msg := <-migration.out:
		if msg.From != old.id {
			t.Errorf(
				"From = %s, want %s",
				msg.From,
				old.id,
			)
		}
	default:
		t.Fatal("old device could not reach migration client")
	}
}

// TestDisconnectDevice は指定端末だけを切断できることを確認する。
func TestDisconnectDevice(t *testing.T) {
	hub := NewHub()

	srv := httptest.NewServer(
		auth.Require(
			fakeAuth{
				"tokA": "A",
				"tokB": "B",
			},
			hub.ServeWS(),
		),
	)
	defer srv.Close()

	old := connect(t, srv, "tokA", "A")
	newDevice := connect(t, srv, "tokB", "B")

	hub.mu.Lock()
	_, oldExists := hub.clients["A"]
	_, newExists := hub.clients["B"]
	hub.mu.Unlock()

	if !oldExists || !newExists {
		t.Fatal("both devices must be connected before disconnect")
	}

	hub.DisconnectDevice("A")

	ctx, cancel := context.WithTimeout(
		context.Background(),
		2*time.Second,
	)
	defer cancel()

	var m Message

	if err := wsjson.Read(ctx, old, &m); err == nil {
		t.Fatalf(
			"old device must be disconnected, got %+v",
			m,
		)
	} else if ctx.Err() != nil {
		t.Fatalf(
			"old device did not disconnect within timeout: %v",
			err,
		)
	}

	hub.mu.Lock()
	_, oldExists = hub.clients["A"]
	_, newExists = hub.clients["B"]
	hub.mu.Unlock()

	if oldExists {
		t.Fatal("old device must be removed from hub")
	}

	if !newExists {
		t.Fatal("new device must remain connected")
	}

	write(t, newDevice, Message{
		Type:    TypeOffer,
		To:      "A",
		Payload: json.RawMessage(`{}`),
	})

	got := read(t, newDevice)

	if got.Type != TypeError ||
		got.Code != ErrPeerOffline ||
		got.To != "A" {
		t.Fatalf(
			"expected peer-offline for old device, got %+v",
			got,
		)
	}

	hub.DisconnectDevice("A")
	hub.DisconnectDevice("unknown-device")
	hub.DisconnectDevice("")

	hub.mu.Lock()
	_, newExists = hub.clients["B"]
	hub.mu.Unlock()

	if !newExists {
		t.Fatal("new device must remain connected after repeated disconnect")
	}
}

// TestRelayRejectsRevokedDevices は、
// 失効済み端末からの送信と失効済み端末への送信を拒否することを確認する。
//
// 一時SQLite DBを使用するため、実際の端末データは変更しない。
func TestRelayRejectsRevokedDevices(t *testing.T) {
	ctx := context.Background()

	s, err := store.Open(
		filepath.Join(t.TempDir(), "test.db"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 2台の有効な端末を作成する。
	_, deviceA, _, err := s.CreateUserWithDevice(
		ctx,
		"Device A",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	_, deviceB, _, err := s.CreateUserWithDevice(
		ctx,
		"Device B",
		"BQYHCA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	hub := NewHub()
	hub.SetDeviceStore(s)

	a := &client{
		id:  deviceA.ID,
		out: make(chan Message, 10),
	}

	b := &client{
		id:  deviceB.ID,
		out: make(chan Message, 10),
	}

	hub.clients[a.id] = a
	hub.clients[b.id] = b

	// 両方activeなら中継できる。
	hub.relay(a, Message{
		Type: TypeOffer,
		To:   b.id,
	})

	select {
	case msg := <-b.out:
		if msg.Type != TypeOffer || msg.From != a.id {
			t.Fatalf("unexpected relay: %+v", msg)
		}
	default:
		t.Fatal("active devices must be able to relay")
	}

	// Aを失効させる。
	if err := s.RevokeDevice(ctx, deviceA.ID); err != nil {
		t.Fatal(err)
	}

	// AからBへの送信は拒否される。
	hub.relay(a, Message{
		Type: TypeOffer,
		To:   b.id,
	})

	select {
	case msg := <-b.out:
		t.Fatalf(
			"revoked source must not relay, got %+v",
			msg,
		)
	default:
	}

	// Aには拒否エラーが返る。
	select {
	case msg := <-a.out:
		if msg.Type != TypeError || msg.Code != ErrBadMessage {
			t.Fatalf(
				"unexpected revoked source response: %+v",
				msg,
			)
		}
	default:
		t.Fatal("expected revoked source error")
	}

	// Bから失効済みAへの送信も拒否される。
	hub.relay(b, Message{
		Type: TypeOffer,
		To:   a.id,
	})

	select {
	case msg := <-a.out:
		t.Fatalf(
			"revoked destination must not receive messages: %+v",
			msg,
		)
	default:
	}

	select {
	case msg := <-b.out:
		if msg.Type != TypeError || msg.Code != ErrPeerOffline {
			t.Fatalf(
				"unexpected revoked destination response: %+v",
				msg,
			)
		}
	default:
		t.Fatal("expected peer-offline for revoked destination")
	}

	// Hubから削除された古い接続は中継できない。
	hub.mu.Lock()
	delete(hub.clients, a.id)
	hub.mu.Unlock()

	hub.relay(a, Message{
		Type: TypeOffer,
		To:   b.id,
	})

	select {
	case msg := <-b.out:
		t.Fatalf(
			"disconnected client must not relay, got %+v",
			msg,
		)
	default:
	}

	// Bは引き続きactiveである。
	gotB, err := s.GetDevice(ctx, deviceB.ID)
	if err != nil {
		t.Fatal(err)
	}

	if gotB.Status != "active" {
		t.Fatalf(
			"device B status = %s, want active",
			gotB.Status,
		)
	}
}
