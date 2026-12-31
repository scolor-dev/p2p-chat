package device

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/signaling"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

func newMux(t *testing.T) *http.ServeMux {
	t.Helper()

	s, err := store.Open(t.TempDir() + "/test.db")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })

	h := Handler{Store: s}

	mux := http.NewServeMux()
	mux.HandleFunc("POST /devices", h.Register)
	mux.HandleFunc("GET /devices/{id}", h.Get)
	mux.HandleFunc("POST /devices/add", auth.Require(s, h.AddDevice))

	return mux
}

func do(
	mux http.Handler,
	method string,
	path string,
	body string,
) *httptest.ResponseRecorder {
	rec := httptest.NewRecorder()

	mux.ServeHTTP(
		rec,
		httptest.NewRequest(
			method,
			path,
			strings.NewReader(body),
		),
	)

	return rec
}

func TestRegisterAndGet(t *testing.T) {
	mux := newMux(t)

	rec := do(
		mux,
		"POST",
		"/devices",
		`{"name":"Pixel","publicKey":"AQIDBA=="}`,
	)

	if rec.Code != http.StatusCreated {
		t.Fatalf(
			"register status = %d, body = %s",
			rec.Code,
			rec.Body,
		)
	}

	var reg registerResponse

	if err := json.Unmarshal(rec.Body.Bytes(), &reg); err != nil ||
		reg.DeviceID == "" ||
		reg.Token == "" {
		t.Fatalf("register response = %s", rec.Body)
	}

	rec = do(mux, "GET", "/devices/"+reg.DeviceID, "")

	if rec.Code != http.StatusOK {
		t.Fatalf("get status = %d", rec.Code)
	}

	var got deviceResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &got)

	if got.Name != "Pixel" ||
		got.PublicKey != "AQIDBA==" ||
		got.DeviceID != reg.DeviceID {
		t.Fatalf("get response = %+v", got)
	}

	if strings.Contains(rec.Body.String(), reg.Token) {
		t.Fatal("token must not be returned by GET")
	}
}

func TestRegisterValidation(t *testing.T) {
	mux := newMux(t)

	for name, body := range map[string]string{
		"invalid json":  `{`,
		"empty name":    `{"name":" ","publicKey":"AQIDBA=="}`,
		"bad base64":    `{"name":"a","publicKey":"!!!"}`,
		"empty key":     `{"name":"a","publicKey":""}`,
		"key too large": `{"name":"a","publicKey":"` + strings.Repeat("QUFB", 100) + `"}`,
	} {
		if rec := do(mux, "POST", "/devices", body); rec.Code != http.StatusBadRequest {
			t.Errorf(
				"%s: status = %d, want 400",
				name,
				rec.Code,
			)
		}
	}
}

func TestGetNotFound(t *testing.T) {
	if rec := do(newMux(t), "GET", "/devices/nope", ""); rec.Code != http.StatusNotFound {
		t.Fatalf("status = %d, want 404", rec.Code)
	}
}

func TestAddDevice(t *testing.T) {
	mux := newMux(t)

	rec := do(
		mux,
		"POST",
		"/devices",
		`{"name":"iPhone","publicKey":"AQIDBA=="}`,
	)

	if rec.Code != http.StatusCreated {
		t.Fatalf("register status = %d", rec.Code)
	}

	var oldDevice registerResponse

	if err := json.Unmarshal(rec.Body.Bytes(), &oldDevice); err != nil {
		t.Fatal(err)
	}

	req := httptest.NewRequest(
		"POST",
		"/devices/add",
		strings.NewReader(
			`{"name":"iPad","publicKey":"BQYHCA=="}`,
		),
	)

	req.Header.Set(
		"Authorization",
		"Bearer "+oldDevice.Token,
	)

	rec = httptest.NewRecorder()
	mux.ServeHTTP(rec, req)

	if rec.Code != http.StatusCreated {
		t.Fatalf(
			"add device status = %d, body = %s",
			rec.Code,
			rec.Body.String(),
		)
	}

	var newDevice registerResponse

	if err := json.Unmarshal(rec.Body.Bytes(), &newDevice); err != nil {
		t.Fatal(err)
	}

	if newDevice.UserID != oldDevice.UserID {
		t.Errorf(
			"UserID mismatch: old=%s, new=%s",
			oldDevice.UserID,
			newDevice.UserID,
		)
	}

	if newDevice.DeviceID == oldDevice.DeviceID {
		t.Error("new device must have a different DeviceID")
	}

	if newDevice.Token == "" {
		t.Error("new device token is empty")
	}

	rec = do(
		mux,
		"GET",
		"/devices/"+newDevice.DeviceID,
		"",
	)

	if rec.Code != http.StatusOK {
		t.Fatalf("get new device status = %d", rec.Code)
	}

	var got deviceResponse

	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatal(err)
	}

	if got.UserID != oldDevice.UserID {
		t.Errorf(
			"UserID = %s, want %s",
			got.UserID,
			oldDevice.UserID,
		)
	}

	if got.PublicKey != "BQYHCA==" {
		t.Errorf(
			"PublicKey = %s, want BQYHCA==",
			got.PublicKey,
		)
	}
}

func TestAddDeviceUnauthorized(t *testing.T) {
	mux := newMux(t)

	tests := []struct {
		name  string
		token string
	}{
		{
			name:  "missing token",
			token: "",
		},
		{
			name:  "invalid token",
			token: "invalid-token",
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			req := httptest.NewRequest(
				"POST",
				"/devices/add",
				strings.NewReader(
					`{"name":"iPad","publicKey":"BQYHCA=="}`,
				),
			)

			if tt.token != "" {
				req.Header.Set(
					"Authorization",
					"Bearer "+tt.token,
				)
			}

			rec := httptest.NewRecorder()
			mux.ServeHTTP(rec, req)

			if rec.Code != http.StatusUnauthorized {
				t.Errorf(
					"status = %d, want 401",
					rec.Code,
				)
			}
		})
	}
}

func TestAddDeviceInvalidPublicKey(t *testing.T) {
	mux := newMux(t)

	rec := do(
		mux,
		"POST",
		"/devices",
		`{"name":"iPhone","publicKey":"AQIDBA=="}`,
	)

	if rec.Code != http.StatusCreated {
		t.Fatalf("register status = %d", rec.Code)
	}

	var oldDevice registerResponse

	if err := json.Unmarshal(rec.Body.Bytes(), &oldDevice); err != nil {
		t.Fatal(err)
	}

	req := httptest.NewRequest(
		"POST",
		"/devices/add",
		strings.NewReader(
			`{"name":"iPad","publicKey":"invalid!!!"}`,
		),
	)

	req.Header.Set(
		"Authorization",
		"Bearer "+oldDevice.Token,
	)

	rec = httptest.NewRecorder()
	mux.ServeHTTP(rec, req)

	if rec.Code != http.StatusBadRequest {
		t.Errorf(
			"status = %d, want 400",
			rec.Code,
		)
	}
}

// fakeConnectionCloser は切断通知を記録する。
type fakeConnectionCloser struct {
	disconnected []string
}

func (f *fakeConnectionCloser) DisconnectDevice(deviceID string) {
	f.disconnected = append(f.disconnected, deviceID)
}

// TestCompleteMigrationDisconnectsOldDevice は、
// 移行完了APIが正しい旧端末だけに切断通知することを確認する。
func TestCompleteMigrationDisconnectsOldDevice(t *testing.T) {
	ctx := context.Background()

	s, err := store.Open(t.TempDir() + "/test.db")
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	user, oldDevice, oldToken, err :=
		s.CreateUserWithDevice(
			ctx,
			"Old Pixel",
			"AQIDBA==",
		)
	if err != nil {
		t.Fatal(err)
	}

	session, secret, err :=
		s.CreateMigrationSession(
			ctx,
			oldDevice.ID,
		)
	if err != nil {
		t.Fatal(err)
	}

	_, _, err = s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	newDevice, newToken, err :=
		s.AddDeviceToUser(
			ctx,
			user.ID,
			"New Pixel",
			"BQYHCA==",
		)
	if err != nil {
		t.Fatal(err)
	}

	err = s.ApproveMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	closer := &fakeConnectionCloser{}

	h := Handler{
		Store:       s,
		Connections: closer,
	}

	mux := http.NewServeMux()

	mux.HandleFunc(
		"POST /migration/sessions/{id}/complete",
		auth.Require(s, h.CompleteMigration),
	)

	complete := func(token string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(
			http.MethodPost,
			"/migration/sessions/"+session.ID+"/complete",
			nil,
		)

		if token != "" {
			req.Header.Set(
				"Authorization",
				"Bearer "+token,
			)
		}

		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)

		return rec
	}

	rec := complete("")

	if rec.Code != http.StatusUnauthorized {
		t.Fatalf(
			"unauthorized status = %d, want 401",
			rec.Code,
		)
	}

	if len(closer.disconnected) != 0 {
		t.Fatal("unauthorized request must not disconnect devices")
	}

	rec = complete(newToken)

	if rec.Code != http.StatusNoContent {
		t.Fatalf(
			"complete status = %d, body = %s",
			rec.Code,
			rec.Body.String(),
		)
	}

	if len(closer.disconnected) != 1 {
		t.Fatalf(
			"disconnect count = %d, want 1",
			len(closer.disconnected),
		)
	}

	if closer.disconnected[0] != oldDevice.ID {
		t.Fatalf(
			"disconnected device = %s, want %s",
			closer.disconnected[0],
			oldDevice.ID,
		)
	}

	old, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "revoked" {
		t.Fatalf(
			"old device status = %s, want revoked",
			old.Status,
		)
	}

	_, err = s.AuthenticateDevice(ctx, oldToken)

	if !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("old device must not authenticate: %v", err)
	}

	authenticatedID, err := s.AuthenticateDevice(
		ctx,
		newToken,
	)

	if err != nil || authenticatedID != newDevice.ID {
		t.Fatalf(
			"new device authentication failed: %v",
			err,
		)
	}

	rec = complete(newToken)

	if rec.Code != http.StatusNoContent {
		t.Fatalf(
			"completion retry status = %d",
			rec.Code,
		)
	}

	if len(closer.disconnected) != 2 {
		t.Fatalf(
			"disconnect count after retry = %d, want 2",
			len(closer.disconnected),
		)
	}

	for _, id := range closer.disconnected {
		if id != oldDevice.ID {
			t.Fatalf(
				"unexpected disconnected device: %s",
				id,
			)
		}
	}

	rec = complete("invalid-token")

	if rec.Code != http.StatusUnauthorized {
		t.Fatalf(
			"invalid token status = %d, want 401",
			rec.Code,
		)
	}

	if len(closer.disconnected) != 2 {
		t.Fatal("invalid token must not trigger disconnect")
	}

	_, anotherToken, err := s.AddDeviceToUser(
		ctx,
		user.ID,
		"Another Pixel",
		"CQoLDA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	rec = complete(anotherToken)

	if rec.Code != http.StatusForbidden {
		t.Fatalf(
			"wrong device status = %d, want 403",
			rec.Code,
		)
	}

	if len(closer.disconnected) != 2 {
		t.Fatal("wrong device must not trigger disconnect")
	}

	authenticatedID, err = s.AuthenticateDevice(
		ctx,
		newToken,
	)

	if err != nil || authenticatedID != newDevice.ID {
		t.Fatalf(
			"new device must remain active: %v",
			err,
		)
	}
}

// TestCompleteMigrationDisconnectsRealWebSocket は、
// 実際のHub・WebSocket・SQLite・HTTP APIを組み合わせる。
//
// 正式移行完了後に旧端末だけが切断され、
// 旧端末の再接続がHTTP 401で拒否されることを確認する。
func TestCompleteMigrationDisconnectsRealWebSocket(t *testing.T) {
	ctx := context.Background()

	// 実際のサーバーDBは使用しない。
	s, err := store.Open(t.TempDir() + "/integration.db")
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録。
	user, oldDevice, oldToken, err :=
		s.CreateUserWithDevice(
			ctx,
			"Old Pixel",
			"AQIDBA==",
		)
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッションを作成。
	session, secret, err := s.CreateMigrationSession(
		ctx,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末がclaim。
	_, _, err = s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末を登録。
	newDevice, newToken, err :=
		s.AddDeviceToUser(
			ctx,
			user.ID,
			"New Pixel",
			"BQYHCA==",
		)
	if err != nil {
		t.Fatal(err)
	}

	// 旧端末が移行先を承認。
	err = s.ApproveMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 本物のHubを作成。
	hub := signaling.NewHub()
	hub.SetDeviceStore(s)

	// Handlerにも同じHubを渡す。
	h := Handler{
		Store:       s,
		Connections: hub,
	}

	mux := http.NewServeMux()

	mux.HandleFunc(
		"GET /ws",
		auth.Require(s, hub.ServeWS()),
	)

	mux.HandleFunc(
		"POST /migration/sessions/{id}/complete",
		auth.Require(s, h.CompleteMigration),
	)

	// テスト専用HTTPサーバー。
	srv := httptest.NewServer(mux)
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/ws"

	// WebSocket接続用の補助関数。
	dialDevice := func(token string) (*websocket.Conn, *http.Response, error) {
		dialCtx, cancel := context.WithTimeout(
			context.Background(),
			3*time.Second,
		)
		defer cancel()

		return websocket.Dial(
			dialCtx,
			wsURL,
			&websocket.DialOptions{
				HTTPHeader: http.Header{
					"Authorization": {"Bearer " + token},
				},
			},
		)
	}

	// readyメッセージを確認する。
	readReady := func(
		conn *websocket.Conn,
		wantDeviceID string,
	) {
		t.Helper()

		readCtx, cancel := context.WithTimeout(
			context.Background(),
			3*time.Second,
		)
		defer cancel()

		var msg struct {
			Type     string `json:"type"`
			DeviceID string `json:"deviceId"`
		}

		if err := wsjson.Read(readCtx, conn, &msg); err != nil {
			t.Fatalf("read ready failed: %v", err)
		}

		if msg.Type != "ready" ||
			msg.DeviceID != wantDeviceID {
			t.Fatalf(
				"unexpected ready: %+v, want device %s",
				msg,
				wantDeviceID,
			)
		}
	}

	// 旧端末が接続。
	oldConn, _, err := dialDevice(oldToken)
	if err != nil {
		t.Fatalf("old device connection failed: %v", err)
	}
	defer oldConn.CloseNow()

	readReady(oldConn, oldDevice.ID)

	// 新端末も接続。
	newConn, _, err := dialDevice(newToken)
	if err != nil {
		t.Fatalf("new device connection failed: %v", err)
	}
	defer newConn.CloseNow()

	readReady(newConn, newDevice.ID)

	// 新端末の正式トークンで移行完了APIを実行。
	completeURL := srv.URL +
		"/migration/sessions/" +
		session.ID +
		"/complete"

	complete := func() int {
		t.Helper()

		req, err := http.NewRequest(
			http.MethodPost,
			completeURL,
			nil,
		)
		if err != nil {
			t.Fatal(err)
		}

		req.Header.Set(
			"Authorization",
			"Bearer "+newToken,
		)

		resp, err := srv.Client().Do(req)
		if err != nil {
			t.Fatalf("complete request failed: %v", err)
		}
		defer resp.Body.Close()

		return resp.StatusCode
	}

	if status := complete(); status != http.StatusNoContent {
		t.Fatalf(
			"complete status = %d, want 204",
			status,
		)
	}

	// DBで旧端末が失効したことを確認。
	old, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "revoked" {
		t.Fatalf(
			"old status = %s, want revoked",
			old.Status,
		)
	}

	// 新端末はactiveのまま。
	newState, err := s.GetDevice(ctx, newDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if newState.Status != "active" {
		t.Fatalf(
			"new status = %s, want active",
			newState.Status,
		)
	}

	// 旧端末のWebSocketが自動切断される。
	readCtx, cancel := context.WithTimeout(
		context.Background(),
		3*time.Second,
	)
	defer cancel()

	var oldMessage json.RawMessage

	err = wsjson.Read(readCtx, oldConn, &oldMessage)

	if err == nil {
		t.Fatalf(
			"old WebSocket must be disconnected, got %s",
			oldMessage,
		)
	}

	if readCtx.Err() != nil {
		t.Fatalf(
			"old WebSocket did not disconnect within timeout: %v",
			err,
		)
	}

	// 旧端末の再接続はHTTP 401で拒否される。
	reconnected, resp, err := dialDevice(oldToken)

	if reconnected != nil {
		reconnected.CloseNow()
		t.Fatal("revoked old device reconnected unexpectedly")
	}

	if err == nil {
		t.Fatal("revoked old device connection must fail")
	}

	if resp == nil || resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf(
			"old reconnect response = %v, want HTTP 401",
			resp,
		)
	}

	if resp.Body != nil {
		resp.Body.Close()
	}

	// 新端末のWebSocketは引き続き利用できる。
	//
	// 切断済み旧端末に送信すると、
	// peer-offlineが返ることを確認する。
	writeCtx, writeCancel := context.WithTimeout(
		context.Background(),
		3*time.Second,
	)
	defer writeCancel()

	err = wsjson.Write(
		writeCtx,
		newConn,
		map[string]interface{}{
			"type": "offer",
			"to":   oldDevice.ID,
		},
	)

	if err != nil {
		t.Fatalf(
			"new device WebSocket is not writable: %v",
			err,
		)
	}

	responseCtx, responseCancel := context.WithTimeout(
		context.Background(),
		3*time.Second,
	)
	defer responseCancel()

	var response struct {
		Type string `json:"type"`
		Code string `json:"code"`
	}

	if err := wsjson.Read(
		responseCtx,
		newConn,
		&response,
	); err != nil {
		t.Fatalf(
			"new device WebSocket response failed: %v",
			err,
		)
	}

	if response.Type != "error" ||
		response.Code != "peer-offline" {
		t.Fatalf(
			"unexpected response from new device: %+v",
			response,
		)
	}

	// 完了APIを再試行しても成功する。
	if status := complete(); status != http.StatusNoContent {
		t.Fatalf(
			"completion retry status = %d, want 204",
			status,
		)
	}

	// 再試行後も新端末の正式認証は維持される。
	authenticatedID, err := s.AuthenticateDevice(
		ctx,
		newToken,
	)

	if err != nil || authenticatedID != newDevice.ID {
		t.Fatalf(
			"new device authentication after retry failed: %v",
			err,
		)
	}
}

// TestCreateMigrationSessionReturnsCleanupToken は、
// 移行セッション作成時に旧端末専用の完了確認トークンが
// 正しく返されることを確認する。
//
// 実際のサーバーDBは使用しない。
func TestCreateMigrationSessionReturnsCleanupToken(t *testing.T) {
	ctx := context.Background()

	s, err := store.Open(t.TempDir() + "/cleanup-http-test.db")
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録する。
	_, oldDevice, oldToken, err := s.CreateUserWithDevice(
		ctx,
		"Old Pixel",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	h := Handler{Store: s}

	mux := http.NewServeMux()

	mux.HandleFunc(
		"POST /migration/sessions",
		auth.Require(s, h.CreateMigrationSession),
	)

	createSession := func(token string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(
			http.MethodPost,
			"/migration/sessions",
			nil,
		)

		if token != "" {
			req.Header.Set(
				"Authorization",
				"Bearer "+token,
			)
		}

		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)

		return rec
	}

	// 認証情報なしでは作成できない。
	t.Run("認証なしでは作成できない", func(t *testing.T) {
		rec := createSession("")

		if rec.Code != http.StatusUnauthorized {
			t.Fatalf(
				"status = %d, want 401",
				rec.Code,
			)
		}
	})

	// 不正なトークンでも作成できない。
	t.Run("不正な認証情報では作成できない", func(t *testing.T) {
		rec := createSession("invalid-token")

		if rec.Code != http.StatusUnauthorized {
			t.Fatalf(
				"status = %d, want 401",
				rec.Code,
			)
		}
	})

	// 正式な旧端末トークンで作成する。
	rec := createSession(oldToken)

	if rec.Code != http.StatusCreated {
		t.Fatalf(
			"create session status = %d, body = %s",
			rec.Code,
			rec.Body.String(),
		)
	}

	var response migrationSessionResponse

	if err := json.Unmarshal(
		rec.Body.Bytes(),
		&response,
	); err != nil {
		t.Fatal(err)
	}

	t.Run("セッションIDが返される", func(t *testing.T) {
		if response.SessionID == "" {
			t.Fatal("session ID is empty")
		}
	})

	t.Run("旧端末IDが一致する", func(t *testing.T) {
		if response.OldDeviceID != oldDevice.ID {
			t.Fatalf(
				"old device ID = %s, want %s",
				response.OldDeviceID,
				oldDevice.ID,
			)
		}
	})

	t.Run("移行用Secretが返される", func(t *testing.T) {
		if response.Secret == "" {
			t.Fatal("migration secret is empty")
		}
	})

	t.Run("CleanupTokenが返される", func(t *testing.T) {
		if response.CleanupToken == "" {
			t.Fatal("cleanup token is empty")
		}

		if len(response.CleanupToken) != 64 {
			t.Fatalf(
				"cleanup token length = %d, want 64",
				len(response.CleanupToken),
			)
		}
	})

	t.Run("SecretとCleanupTokenが異なる", func(t *testing.T) {
		if response.Secret == response.CleanupToken {
			t.Fatal(
				"cleanup token must differ from migration secret",
			)
		}
	})

	t.Run("有効期限が返される", func(t *testing.T) {
		if response.ExpiresAt == "" {
			t.Fatal("expiration time is empty")
		}

		if _, err := time.Parse(
			time.RFC3339,
			response.ExpiresAt,
		); err != nil {
			t.Fatalf(
				"invalid expiration time: %v",
				err,
			)
		}
	})

	t.Run("CleanupTokenがDBに登録されている", func(t *testing.T) {
		// 同じセッションへの二重発行が拒否されることで、
		// 最初の発行情報が保存されたことを確認する。
		//
		// ハッシュ値そのものの検証は
		// Store側の専用テストで行う。
		_, err := s.IssueMigrationCleanupToken(
			ctx,
			response.SessionID,
			oldDevice.ID,
		)

		if !errors.Is(err, store.ErrNotFound) {
			t.Fatalf(
				"duplicate cleanup token issuance must fail: %v",
				err,
			)
		}
	})

	t.Run("旧端末は引き続き有効", func(t *testing.T) {
		device, err := s.GetDevice(
			ctx,
			oldDevice.ID,
		)
		if err != nil {
			t.Fatal(err)
		}

		if device.Status != "active" {
			t.Fatalf(
				"old device status = %s, want active",
				device.Status,
			)
		}
	})
}

// TestCheckMigrationCleanupHTTP は、
// 旧端末専用CleanupTokenによる正式移行完了照会を
// 実際のHTTP Handlerとテスト用SQLiteで確認する。
//
// 本番DBや実機の端末状態は変更しない。
func TestCheckMigrationCleanupHTTP(t *testing.T) {
	ctx := context.Background()

	s, err := store.Open(t.TempDir() + "/cleanup-check-http-test.db")
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録する。
	user, oldDevice, _, err := s.CreateUserWithDevice(
		ctx,
		"Old Pixel",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッションを作成する。
	session, secret, err := s.CreateMigrationSession(
		ctx,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 旧端末専用CleanupTokenを発行する。
	cleanupToken, err := s.IssueMigrationCleanupToken(
		ctx,
		session.ID,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	if cleanupToken == "" {
		t.Fatal("cleanup token is empty")
	}

	closer := &fakeConnectionCloser{}

	h := Handler{
		Store:       s,
		Connections: closer,
	}

	mux := http.NewServeMux()

	// CleanupTokenによる完了照会。
	// 通常の端末認証は使用しない。
	mux.HandleFunc(
		"POST /migration/sessions/{id}/cleanup/check",
		h.CheckMigrationCleanup,
	)

	// 正式な移行完了。
	mux.HandleFunc(
		"POST /migration/sessions/{id}/complete",
		auth.Require(s, h.CompleteMigration),
	)

	// 完了照会用のHTTPリクエスト。
	checkCleanup := func(
		oldDeviceID string,
		token string,
	) *httptest.ResponseRecorder {

		body, err := json.Marshal(map[string]string{
			"oldDeviceId":  oldDeviceID,
			"cleanupToken": token,
		})
		if err != nil {
			t.Fatal(err)
		}

		req := httptest.NewRequest(
			http.MethodPost,
			"/migration/sessions/"+session.ID+"/cleanup/check",
			strings.NewReader(string(body)),
		)

		req.Header.Set(
			"Content-Type",
			"application/json",
		)

		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)

		return rec
	}

	// 完了状態を検証する。
	assertCompleted := func(
		t *testing.T,
		rec *httptest.ResponseRecorder,
		want bool,
	) {
		t.Helper()

		if rec.Code != http.StatusOK {
			t.Fatalf(
				"status = %d, want 200, body = %s",
				rec.Code,
				rec.Body.String(),
			)
		}

		var response struct {
			Completed bool `json:"completed"`
		}

		if err := json.Unmarshal(
			rec.Body.Bytes(),
			&response,
		); err != nil {
			t.Fatal(err)
		}

		if response.Completed != want {
			t.Fatalf(
				"completed = %v, want %v",
				response.Completed,
				want,
			)
		}
	}

	// 1. 正式完了前はfalse。
	t.Run("正式完了前はfalse", func(t *testing.T) {
		rec := checkCleanup(
			oldDevice.ID,
			cleanupToken,
		)

		assertCompleted(t, rec, false)
	})

	// 2. 不正なCleanupTokenは拒否する。
	t.Run("不正CleanupTokenは403", func(t *testing.T) {
		rec := checkCleanup(
			oldDevice.ID,
			"invalid-cleanup-token",
		)

		if rec.Code != http.StatusForbidden {
			t.Fatalf(
				"status = %d, want 403",
				rec.Code,
			)
		}
	})

	// 3. 不正な旧端末IDは拒否する。
	t.Run("不正旧端末IDは403", func(t *testing.T) {
		rec := checkCleanup(
			"wrong-old-device",
			cleanupToken,
		)

		if rec.Code != http.StatusForbidden {
			t.Fatalf(
				"status = %d, want 403",
				rec.Code,
			)
		}
	})

	// 4. 不正なJSONは拒否する。
	t.Run("不正JSONは400", func(t *testing.T) {
		req := httptest.NewRequest(
			http.MethodPost,
			"/migration/sessions/"+session.ID+"/cleanup/check",
			strings.NewReader("{invalid-json"),
		)

		req.Header.Set(
			"Content-Type",
			"application/json",
		)

		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusBadRequest {
			t.Fatalf(
				"status = %d, want 400",
				rec.Code,
			)
		}
	})

	// 新端末が移行セッションをclaimする。
	_, _, err = s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末を登録する。
	newDevice, newToken, err := s.AddDeviceToUser(
		ctx,
		user.ID,
		"New Pixel",
		"BQYHCA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 旧端末が新端末を承認する。
	err = s.ApproveMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 正式な移行完了APIを実行する。
	completeRequest := httptest.NewRequest(
		http.MethodPost,
		"/migration/sessions/"+session.ID+"/complete",
		nil,
	)

	completeRequest.Header.Set(
		"Authorization",
		"Bearer "+newToken,
	)

	completeRecorder := httptest.NewRecorder()

	mux.ServeHTTP(
		completeRecorder,
		completeRequest,
	)

	if completeRecorder.Code != http.StatusNoContent {
		t.Fatalf(
			"complete status = %d, want 204, body = %s",
			completeRecorder.Code,
			completeRecorder.Body.String(),
		)
	}

	// 5. 正式完了後はtrue。
	t.Run("正式完了後はtrue", func(t *testing.T) {
		rec := checkCleanup(
			oldDevice.ID,
			cleanupToken,
		)

		assertCompleted(t, rec, true)
	})
}
