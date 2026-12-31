package device

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

type pendingTestEnvironment struct {
	store       *store.Store
	handler     http.Handler
	oldDeviceID string
	oldToken    string
	sessionID   string
}

func newPendingTestEnvironment(t *testing.T) *pendingTestEnvironment {
	t.Helper()

	ctx := context.Background()

	s, err := store.Open(
		filepath.Join(t.TempDir(), "test.db"),
	)
	if err != nil {
		t.Fatal(err)
	}

	t.Cleanup(func() {
		s.Close()
	})

	_, oldDevice, oldToken, err := s.CreateUserWithDevice(
		ctx,
		"old-device",
		base64.StdEncoding.EncodeToString([]byte("old-key")),
	)
	if err != nil {
		t.Fatal(err)
	}

	session, secret, err := s.CreateMigrationSession(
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

	h := Handler{Store: s}

	mux := http.NewServeMux()

	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/register",
		auth.Require(s, h.RegisterPendingMigrationDevice),
	)

	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/approve",
		auth.Require(s, h.ApprovePendingMigration),
	)

	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/activate",
		h.ActivatePendingMigration,
	)

	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/abort",
		auth.Require(s, h.AbortPendingMigration),
	)

	return &pendingTestEnvironment{
		store:       s,
		handler:     mux,
		oldDeviceID: oldDevice.ID,
		oldToken:    oldToken,
		sessionID:   session.ID,
	}
}

func (e *pendingTestEnvironment) request(
	t *testing.T,
	action string,
	body any,
	token string,
) *httptest.ResponseRecorder {
	t.Helper()

	data, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}

	url := "/migration/sessions/" + e.sessionID + "/pending/" + action

	req := httptest.NewRequest(
		http.MethodPost,
		url,
		bytes.NewReader(data),
	)

	req.Header.Set("Content-Type", "application/json")

	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}

	rec := httptest.NewRecorder()

	e.handler.ServeHTTP(rec, req)

	return rec
}

func (e *pendingTestEnvironment) register(
	t *testing.T,
) (string, string) {
	t.Helper()

	rec := e.request(
		t,
		"register",
		map[string]string{
			"name": "new-device",
			"publicKey": base64.StdEncoding.EncodeToString(
				[]byte("new-public-key"),
			),
		},
		e.oldToken,
	)

	if rec.Code != http.StatusCreated {
		t.Fatalf(
			"register: expected 201, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}

	var result struct {
		DeviceID string `json:"deviceId"`
		Token    string `json:"token"`
		Status   string `json:"status"`
	}

	if err := json.Unmarshal(rec.Body.Bytes(), &result); err != nil {
		t.Fatal(err)
	}

	if result.DeviceID == "" || result.Token == "" {
		t.Fatal("missing device ID or token")
	}

	if result.Status != "pending" {
		t.Fatalf("expected pending, got %s", result.Status)
	}

	return result.DeviceID, result.Token
}

// 未認証の仮登録は禁止。
func TestPendingHTTPRegisterRequiresAuthentication(t *testing.T) {
	e := newPendingTestEnvironment(t)

	rec := e.request(
		t,
		"register",
		map[string]string{
			"name": "new-device",
			"publicKey": base64.StdEncoding.EncodeToString(
				[]byte("new-public-key"),
			),
		},
		"",
	)

	if rec.Code != http.StatusUnauthorized {
		t.Fatalf(
			"expected 401, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}
}

// 別の旧端末による仮登録は禁止。
func TestPendingHTTPRegisterRejectsDifferentOwner(t *testing.T) {
	e := newPendingTestEnvironment(t)

	_, _, otherToken, err := e.store.CreateUserWithDevice(
		context.Background(),
		"other-device",
		"other-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	rec := e.request(
		t,
		"register",
		map[string]string{
			"name": "new-device",
			"publicKey": base64.StdEncoding.EncodeToString(
				[]byte("new-public-key"),
			),
		},
		otherToken,
	)

	if rec.Code != http.StatusForbidden {
		t.Fatalf(
			"expected 403, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}
}

// 別の旧端末による承認は禁止。
func TestPendingHTTPApproveRejectsDifferentOwner(t *testing.T) {
	e := newPendingTestEnvironment(t)

	newDeviceID, _ := e.register(t)

	_, _, otherToken, err := e.store.CreateUserWithDevice(
		context.Background(),
		"other-device",
		"other-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	rec := e.request(
		t,
		"approve",
		map[string]string{
			"newDeviceId": newDeviceID,
		},
		otherToken,
	)

	if rec.Code != http.StatusForbidden {
		t.Fatalf(
			"expected 403, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}
}

// 承認前のactive化は禁止。
func TestPendingHTTPActivateBeforeApproval(t *testing.T) {
	e := newPendingTestEnvironment(t)

	_, newToken := e.register(t)

	rec := e.request(
		t,
		"activate",
		map[string]string{
			"token": newToken,
		},
		"",
	)

	if rec.Code != http.StatusForbidden {
		t.Fatalf(
			"expected 403, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}
}

// 不正トークンによるactive化は禁止。
func TestPendingHTTPActivateRejectsInvalidToken(t *testing.T) {
	e := newPendingTestEnvironment(t)

	newDeviceID, _ := e.register(t)

	rec := e.request(
		t,
		"approve",
		map[string]string{
			"newDeviceId": newDeviceID,
		},
		e.oldToken,
	)

	if rec.Code != http.StatusNoContent {
		t.Fatalf("approve failed: %d", rec.Code)
	}

	rec = e.request(
		t,
		"activate",
		map[string]string{
			"token": "invalid-token",
		},
		"",
	)

	if rec.Code != http.StatusForbidden {
		t.Fatalf(
			"expected 403, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}
}

// 正常な仮登録、承認、active化を確認。
func TestPendingHTTPApprovalAndActivation(t *testing.T) {
	e := newPendingTestEnvironment(t)

	newDeviceID, newToken := e.register(t)

	// 承認する。
	rec := e.request(
		t,
		"approve",
		map[string]string{
			"newDeviceId": newDeviceID,
		},
		e.oldToken,
	)

	if rec.Code != http.StatusNoContent {
		t.Fatalf(
			"approve: expected 204, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}

	// active化する。
	rec = e.request(
		t,
		"activate",
		map[string]string{
			"token": newToken,
		},
		"",
	)

	if rec.Code != http.StatusOK {
		t.Fatalf(
			"activate: expected 200, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}

	// 再試行も成功する。
	rec = e.request(
		t,
		"activate",
		map[string]string{
			"token": newToken,
		},
		"",
	)

	if rec.Code != http.StatusOK {
		t.Fatalf(
			"activation retry failed: %d",
			rec.Code,
		)
	}

	// 新端末の通常認証を確認。
	authenticatedID, err := e.store.AuthenticateDevice(
		context.Background(),
		newToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if authenticatedID != newDeviceID {
		t.Fatal("new device authentication mismatch")
	}

	// 旧端末は失効していない。
	oldID, err := e.store.AuthenticateDevice(
		context.Background(),
		e.oldToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if oldID != e.oldDeviceID {
		t.Fatal("old device was unexpectedly revoked")
	}
}

// 旧端末による仮登録の中止を確認。
func TestPendingHTTPAbort(t *testing.T) {
	e := newPendingTestEnvironment(t)

	newDeviceID, _ := e.register(t)

	rec := e.request(
		t,
		"abort",
		map[string]string{},
		e.oldToken,
	)

	if rec.Code != http.StatusNoContent {
		t.Fatalf(
			"abort: expected 204, got %d: %s",
			rec.Code,
			rec.Body.String(),
		)
	}

	// 中止された端末が削除されていることを確認。
	_, err := e.store.GetDevice(
		context.Background(),
		newDeviceID,
	)

	if !errors.Is(err, store.ErrNotFound) {
		t.Fatalf(
			"aborted pending device must be deleted: %v",
			err,
		)
	}
}
