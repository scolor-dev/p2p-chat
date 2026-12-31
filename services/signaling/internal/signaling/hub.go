package signaling

import (
	"context"
	"log/slog"
	"sync"
	"time"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

const deviceStatusCheckTimeout = time.Second

// Hub は接続中の端末を端末IDで管理し、
// 端末間でメッセージを取り次ぐ。
type Hub struct {
	mu      sync.Mutex
	clients map[string]*client // deviceID -> client

	// 通常接続の端末状態を確認するためのStore。
	// main.goから設定する。
	deviceStore *store.Store
}

func NewHub() *Hub {
	return &Hub{
		clients: make(map[string]*client),
	}
}

// SetDeviceStore は通常接続の端末状態確認に使うStoreを設定する。
//
// サーバー起動時、接続受付前に一度だけ呼び出す。
// 既存テストでは未設定のまま利用できる。
func (h *Hub) SetDeviceStore(s *store.Store) {
	h.mu.Lock()
	defer h.mu.Unlock()

	h.deviceStore = s
}

// register はcを登録する。
// 同じ端末の古い接続があれば切断する。
func (h *Hub) register(c *client) {
	h.mu.Lock()
	defer h.mu.Unlock()

	if old := h.clients[c.id]; old != nil {
		old.cancel()
	}

	h.clients[c.id] = c
}

// unregister は指定された接続の登録を解除する。
func (h *Hub) unregister(c *client) {
	h.mu.Lock()
	defer h.mu.Unlock()

	// 新しい接続に置き換え済みなら何もしない。
	if h.clients[c.id] == c {
		delete(h.clients, c.id)
	}
}

// DisconnectDevice は指定端末の接続を終了させる。
//
// DB上の端末状態は変更しない。
// 機種変更完了後、旧端末の失効が確定してから呼び出す。
func (h *Hub) DisconnectDevice(deviceID string) {
	if deviceID == "" {
		return
	}

	h.mu.Lock()
	defer h.mu.Unlock()

	c := h.clients[deviceID]
	if c == nil {
		return
	}

	// 接続の読み書きに使用するcontextをキャンセルする。
	c.cancel()

	// Hubからも登録を解除する。
	delete(h.clients, deviceID)
}

// deviceActive は通常接続の端末が現在も有効か確認する。
//
// 移行専用接続は別の認証方式を使用するため、
// ここでは判定しない。
//
// Storeが設定されていない場合は、既存のHubテストとの
// 互換性を維持する。
// 本番サーバーでは必ずSetDeviceStoreを呼び出す。
func (h *Hub) deviceActive(c *client) bool {
	// 移行専用接続はmigrationValid()で検証する。
	if c.migrationStore != nil {
		return true
	}

	h.mu.Lock()
	s := h.deviceStore
	h.mu.Unlock()

	if s == nil {
		return true
	}

	ctx, cancel := context.WithTimeout(
		context.Background(),
		deviceStatusCheckTimeout,
	)
	defer cancel()

	device, err := s.GetDevice(ctx, c.id)

	if err != nil {
		slog.Warn(
			"signaling device status check failed",
			"device", c.id,
			"err", err,
		)
		return false
	}

	if device.Status != "active" {
		slog.Warn(
			"signaling rejected inactive device",
			"device", c.id,
			"status", device.Status,
		)
		return false
	}

	return true
}

// relay はoffer / answer / candidateなどを宛先端末へ転送する。
//
// 通常接続では、送信元と宛先が現在もactiveであることを確認する。
// 移行専用接続では、既存のmigrationValidとallowedPeerを維持する。
func (h *Hub) relay(from *client, m Message) {
	if m.To == from.id {
		from.send(errorMessage(
			ErrBadMessage,
			"cannot send to self",
			m.To,
		))
		return
	}

	// 送信元が現在もHubに登録されていることを確認。
	// 切断済みの古い接続からの中継を防ぐ。
	h.mu.Lock()

	currentFrom := h.clients[from.id]
	to, ok := h.clients[m.To]

	h.mu.Unlock()

	if currentFrom != from {
		return
	}

	if !ok {
		from.send(errorMessage(
			ErrPeerOffline,
			"peer is offline: "+m.To,
			m.To,
		))
		return
	}

	// 移行専用接続の認証が有効か確認する。
	if !from.migrationValid() || !to.migrationValid() {
		from.send(errorMessage(
			ErrBadMessage,
			"migration session expired or invalid",
			m.To,
		))
		return
	}

	// 送信元が移行専用接続の場合。
	if from.allowedPeer != "" && m.To != from.allowedPeer {
		from.send(errorMessage(
			ErrBadMessage,
			"destination not allowed",
			m.To,
		))
		return
	}

	// 宛先が移行専用接続の場合。
	if to.allowedPeer != "" && from.id != to.allowedPeer {
		from.send(errorMessage(
			ErrBadMessage,
			"destination not allowed",
			m.To,
		))
		return
	}

	// 通常接続の送信元がactiveか確認する。
	if !h.deviceActive(from) {
		from.send(errorMessage(
			ErrBadMessage,
			"source device is not active",
			m.To,
		))
		return
	}

	// 通常接続の宛先がactiveか確認する。
	if !h.deviceActive(to) {
		from.send(errorMessage(
			ErrPeerOffline,
			"peer is offline: "+m.To,
			m.To,
		))
		return
	}

	// DB確認中に接続が切断・置換された可能性があるため、
	// 送信直前にHubへの登録状態を再確認する。
	h.mu.Lock()
	defer h.mu.Unlock()

	if h.clients[from.id] != from {
		return
	}

	if h.clients[m.To] != to {
		return
	}

	// 検証を通過したメッセージだけ転送する。
	to.send(Message{
		Type:    m.Type,
		From:    from.id,
		Payload: m.Payload,
	})
}
