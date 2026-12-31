package signaling

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
)

const (
	sendBuffer   = 32
	readLimit    = 64 << 10 // SDP は数 KB 程度なので十分
	pingInterval = 20 * time.Second
	writeTimeout = 5 * time.Second
)

type client struct {
	id          string // 認証済みの端末 ID
	out         chan Message
	cancel      context.CancelFunc
	allowedPeer string

	migrationToken string
	migrationStore *store.Store
}

// send は送信キューに積む。詰まっているクライアントへのメッセージは捨てる。
func (c *client) send(m Message) {
	select {
	case c.out <- m:
	default:
		slog.Warn("send buffer full, dropping message", "device", c.id, "type", m.Type)
	}
}

// ServeWS は WebSocket 接続を受け付けるハンドラーを返す。
// auth.Require の内側で使い、接続は認証済みの端末 ID に結びつく。
func (h *Hub) ServeWS() http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id := auth.DeviceID(r.Context())
		if id == "" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		// ネイティブアプリは Origin を送らないため、オリジン検査は既定のままで問題ない。
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			slog.Warn("websocket accept failed", "err", err)
			return
		}
		conn.SetReadLimit(readLimit)

		ctx, cancel := context.WithCancel(r.Context())
		defer cancel()
		c := &client{id: id, out: make(chan Message, sendBuffer), cancel: cancel}

		h.register(c)
		slog.Info("connected", "device", id, "remote", r.RemoteAddr)
		c.send(Message{Type: TypeReady, DeviceID: id})

		go c.writeLoop(ctx, conn)
		c.readLoop(ctx, conn, h)

		h.unregister(c)
		conn.CloseNow()
		slog.Info("disconnected", "device", id)
	}
}

// ServeMigrationWS は移行専用トークンでWebSocket接続を受け付ける。
// 移行中の新端末は、指定された旧端末とのみ通信できる。
func (h *Hub) ServeMigrationWS(s *store.Store) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		token, ok := strings.CutPrefix(
			r.Header.Get("Authorization"),
			"Bearer ",
		)

		if !ok || token == "" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}

		// 移行専用トークンを検証
		sessionID, oldDeviceID, err :=
			s.AuthenticateMigrationToken(r.Context(), token)

		if err != nil {
			if errors.Is(err, store.ErrNotFound) {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}

			slog.Error("migration authentication failed", "err", err)
			http.Error(w, "internal server error", http.StatusInternalServerError)
			return
		}

		// 正式な端末IDとは別の一時IDを使用
		temporaryID := "migration:" + sessionID

		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			slog.Warn("migration websocket accept failed", "err", err)
			return
		}

		conn.SetReadLimit(readLimit)

		// 移行用接続の最大継続時間
		ctx, cancel := context.WithTimeout(
			r.Context(),
			5*time.Minute,
		)
		defer cancel()

		c := &client{
			id:             temporaryID,
			out:            make(chan Message, sendBuffer),
			cancel:         cancel,
			allowedPeer:    oldDeviceID,
			migrationToken: token,
			migrationStore: s,
		}

		h.register(c)
		defer h.unregister(c)
		defer conn.CloseNow()

		c.send(Message{
			Type:     TypeReady,
			DeviceID: temporaryID,
		})

		go c.writeLoop(ctx, conn)
		c.readLoop(ctx, conn, h)
	}
}

func (c *client) readLoop(ctx context.Context, conn *websocket.Conn, h *Hub) {
	for {
		var m Message
		if err := wsjson.Read(ctx, conn, &m); err != nil {
			var ce websocket.CloseError
			if !errors.As(err, &ce) && ctx.Err() == nil {
				slog.Debug("read failed", "device", c.id, "err", err)
			}
			return
		}

		switch {
		case !isRelayType(m.Type):
			c.send(errorMessage(ErrBadMessage, "unknown type: "+m.Type, ""))
		case m.To == "":
			c.send(errorMessage(ErrBadMessage, "to is required", ""))
		default:
			h.relay(c, m)
		}
	}
}

func (c *client) writeLoop(ctx context.Context, conn *websocket.Conn) {
	defer c.cancel()
	ticker := time.NewTicker(pingInterval)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case m := <-c.out:
			wctx, wcancel := context.WithTimeout(ctx, writeTimeout)
			err := wsjson.Write(wctx, conn, m)
			wcancel()
			if err != nil {
				return
			}
		case <-ticker.C:
			// 応答のない接続（回線切り替えなど）を検出して切断する。
			pctx, pcancel := context.WithTimeout(ctx, writeTimeout)
			err := conn.Ping(pctx)
			pcancel()
			if err != nil {
				return
			}
		}
	}
}

// migrationValid は移行専用接続の認証状態を確認する。
// 通常の端末接続は、この関数では制限しない。
func (c *client) migrationValid() bool {
	if c.migrationStore == nil {
		return true
	}

	ctx, cancel := context.WithTimeout(
		context.Background(),
		time.Second,
	)
	defer cancel()

	sessionID, oldDeviceID, err :=
		c.migrationStore.AuthenticateMigrationToken(
			ctx,
			c.migrationToken,
		)

	return err == nil &&
		c.id == "migration:"+sessionID &&
		c.allowedPeer == oldDeviceID
}
