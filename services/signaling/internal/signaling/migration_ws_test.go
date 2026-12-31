package signaling

import (
	"context"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

func TestMigrationWebSocket(t *testing.T) {
	ctx := context.Background()

	s, err := store.Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録
	_, oldDevice, oldToken, err := s.CreateUserWithDevice(
		ctx,
		"iPhone",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッション作成
	session, secret, err := s.CreateMigrationSession(
		ctx,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末が移行セッションを認証
	_, migrationToken, err := s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	hub := NewHub()

	mux := http.NewServeMux()
	mux.HandleFunc("GET /ws", auth.Require(s, hub.ServeWS()))
	mux.HandleFunc("GET /migration/ws", hub.ServeMigrationWS(s))

	server := httptest.NewServer(mux)
	defer server.Close()

	wsURL := "ws" + server.URL[len("http"):]

	// 旧端末のWebSocket接続
	oldHeader := http.Header{}
	oldHeader.Set("Authorization", "Bearer "+oldToken)

	oldConn, _, err := websocket.Dial(
		ctx,
		wsURL+"/ws",
		&websocket.DialOptions{
			HTTPHeader: oldHeader,
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	defer oldConn.CloseNow()

	// 新端末の移行専用WebSocket接続
	migrationHeader := http.Header{}
	migrationHeader.Set(
		"Authorization",
		"Bearer "+migrationToken,
	)

	migrationConn, _, err := websocket.Dial(
		ctx,
		wsURL+"/migration/ws",
		&websocket.DialOptions{
			HTTPHeader: migrationHeader,
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	defer migrationConn.CloseNow()

	readCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()

	// 旧端末のready
	var oldReady Message
	if err := wsjson.Read(readCtx, oldConn, &oldReady); err != nil {
		t.Fatal(err)
	}

	if oldReady.DeviceID != oldDevice.ID {
		t.Errorf("old device ID mismatch")
	}

	// 新端末のready
	var migrationReady Message
	if err := wsjson.Read(readCtx, migrationConn, &migrationReady); err != nil {
		t.Fatal(err)
	}

	expectedID := "migration:" + session.ID

	if migrationReady.DeviceID != expectedID {
		t.Errorf(
			"migration ID = %s, want %s",
			migrationReady.DeviceID,
			expectedID,
		)
	}

	// 新端末から旧端末へシグナリング
	err = wsjson.Write(ctx, migrationConn, Message{
		Type: TypeOffer,
		To:   oldDevice.ID,
	})
	if err != nil {
		t.Fatal(err)
	}

	var received Message
	if err := wsjson.Read(readCtx, oldConn, &received); err != nil {
		t.Fatal(err)
	}

	if received.Type != TypeOffer {
		t.Errorf("Type = %s, want offer", received.Type)
	}

	if received.From != expectedID {
		t.Errorf(
			"From = %s, want %s",
			received.From,
			expectedID,
		)
	}

	// 旧端末を失効
	if err := s.RevokeDevice(ctx, oldDevice.ID); err != nil {
		t.Fatal(err)
	}

	// 失効後の移行通信は拒否される
	err = wsjson.Write(ctx, migrationConn, Message{
		Type: TypeOffer,
		To:   oldDevice.ID,
	})
	if err != nil {
		t.Fatal(err)
	}

	var response Message
	if err := wsjson.Read(readCtx, migrationConn, &response); err != nil {
		t.Fatal(err)
	}

	if response.Type != TypeError {
		t.Errorf(
			"Type = %s, want error",
			response.Type,
		)
	}
}
