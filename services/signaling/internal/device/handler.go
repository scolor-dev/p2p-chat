// Package device は端末登録と公開鍵配布の HTTP ハンドラーを提供する。
package device

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/httpx"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

const (
	maxBodyBytes     = 4 << 10
	maxNameRunes     = 64
	maxPublicKeySize = 256 // デコード後のバイト数。鍵の種類は未確定なので緩めに制限
)

// DeviceConnectionCloser は指定端末の接続を終了する。
type DeviceConnectionCloser interface {
	DisconnectDevice(deviceID string)
}

type Handler struct {
	Store       *store.Store
	Connections DeviceConnectionCloser
}

type registerRequest struct {
	Name      string `json:"name"`
	PublicKey string `json:"publicKey"`
}

type addDeviceRequest struct {
	Name      string `json:"name"`
	PublicKey string `json:"publicKey"`
}

type registerResponse struct {
	UserID   string `json:"userId"`
	DeviceID string `json:"deviceId"`
	Token    string `json:"token"`
}

type deviceResponse struct {
	UserID             string `json:"userId"`
	DeviceID           string `json:"deviceId"`
	Name               string `json:"name"`
	PublicKey          string `json:"publicKey"`
	PublicKeyUpdatedAt string `json:"publicKeyUpdatedAt"`
	CreatedAt          string `json:"createdAt"`
}

type migrationSessionResponse struct {
	SessionID   string `json:"sessionId"`
	OldDeviceID string `json:"oldDeviceId"`
	Secret      string `json:"secret"`
	ExpiresAt   string `json:"expiresAt"`

	// 旧端末専用の移行完了確認トークン。
	// QRコードや新端末には共有しない。
	CleanupToken string `json:"cleanupToken"`
}

type claimMigrationRequest struct {
	Secret string `json:"secret"`
}

type claimMigrationResponse struct {
	OldDeviceID string `json:"oldDeviceId"`
	Token       string `json:"token"`
}

type approveMigrationRequest struct {
	NewDeviceID string `json:"newDeviceId"`
}

// Register は POST /devices を処理する。
func (h Handler) Register(w http.ResponseWriter, r *http.Request) {
	var req registerRequest

	dec := json.NewDecoder(
		http.MaxBytesReader(w, r.Body, maxBodyBytes),
	)

	if err := dec.Decode(&req); err != nil {
		httpx.Error(w, http.StatusBadRequest, "bad-request", "invalid JSON body")
		return
	}

	req.Name = strings.TrimSpace(req.Name)

	if req.Name == "" || utf8.RuneCountInString(req.Name) > maxNameRunes {
		httpx.Error(w, http.StatusBadRequest, "bad-request", "name must be 1-64 characters")
		return
	}

	key, err := base64.StdEncoding.DecodeString(req.PublicKey)

	if err != nil || len(key) == 0 || len(key) > maxPublicKeySize {
		httpx.Error(w, http.StatusBadRequest, "bad-request", "publicKey must be base64 (1-256 bytes)")
		return
	}

	u, d, token, err := h.Store.CreateUserWithDevice(
		r.Context(),
		req.Name,
		req.PublicKey,
	)

	if err != nil {
		slog.Error("create device failed", "err", err)
		httpx.Error(w, http.StatusInternalServerError, "internal", "failed to register device")
		return
	}

	httpx.JSON(w, http.StatusCreated, registerResponse{
		UserID:   u.ID,
		DeviceID: d.ID,
		Token:    token,
	})
}

// Get は GET /devices/{id} を処理する。
func (h Handler) Get(w http.ResponseWriter, r *http.Request) {
	d, err := h.Store.GetDevice(r.Context(), r.PathValue("id"))

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(w, http.StatusNotFound, "not-found", "device not found")
		return
	}

	if err != nil {
		slog.Error("get device failed", "err", err)
		httpx.Error(w, http.StatusInternalServerError, "internal", "failed to get device")
		return
	}

	httpx.JSON(w, http.StatusOK, deviceResponse{
		UserID:             d.UserID,
		DeviceID:           d.ID,
		Name:               d.Name,
		PublicKey:          d.PublicKey,
		PublicKeyUpdatedAt: d.PublicKeyUpdatedAt.UTC().Format(time.RFC3339),
		CreatedAt:          d.CreatedAt.UTC().Format(time.RFC3339),
	})
}

// AddDevice は認証済み端末と同じユーザーに新端末を登録する。
func (h Handler) AddDevice(w http.ResponseWriter, r *http.Request) {
	oldDeviceID := auth.DeviceID(r.Context())

	if oldDeviceID == "" {
		httpx.Error(
			w,
			http.StatusUnauthorized,
			"unauthorized",
			"authentication required",
		)
		return
	}

	oldDevice, err := h.Store.GetDevice(r.Context(), oldDeviceID)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(w, http.StatusNotFound, "not-found", "device not found")
		return
	}

	if err != nil {
		slog.Error("get old device failed", "err", err)
		httpx.Error(w, http.StatusInternalServerError, "internal", "failed to get device")
		return
	}

	var req addDeviceRequest

	dec := json.NewDecoder(
		http.MaxBytesReader(w, r.Body, maxBodyBytes),
	)

	if err := dec.Decode(&req); err != nil {
		httpx.Error(w, http.StatusBadRequest, "bad-request", "invalid JSON body")
		return
	}

	req.Name = strings.TrimSpace(req.Name)

	if req.Name == "" || utf8.RuneCountInString(req.Name) > maxNameRunes {
		httpx.Error(w, http.StatusBadRequest, "bad-request", "name must be 1-64 characters")
		return
	}

	key, err := base64.StdEncoding.DecodeString(req.PublicKey)

	if err != nil || len(key) == 0 || len(key) > maxPublicKeySize {
		httpx.Error(w, http.StatusBadRequest, "bad-request", "invalid publicKey")
		return
	}

	newDevice, token, err := h.Store.AddDeviceToUser(
		r.Context(),
		oldDevice.UserID,
		req.Name,
		req.PublicKey,
	)

	if err != nil {
		slog.Error("add device failed", "err", err)
		httpx.Error(w, http.StatusInternalServerError, "internal", "failed to add device")
		return
	}

	httpx.JSON(w, http.StatusCreated, registerResponse{
		UserID:   oldDevice.UserID,
		DeviceID: newDevice.ID,
		Token:    token,
	})
}

// CreateMigrationSession は機種変更用セッションを作成する。
//
// 旧端末専用の完了確認トークンも発行する。
// このトークンは移行用Secretとは別の認証情報であり、
// QRコードや新端末には共有しない。
func (h Handler) CreateMigrationSession(
	w http.ResponseWriter,
	r *http.Request,
) {
	oldDeviceID := auth.DeviceID(r.Context())

	if oldDeviceID == "" {
		httpx.Error(
			w,
			http.StatusUnauthorized,
			"unauthorized",
			"authentication required",
		)
		return
	}

	session, secret, err := h.Store.CreateMigrationSession(
		r.Context(),
		oldDeviceID,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"device is not active",
		)
		return
	}

	if err != nil {
		slog.Error("create migration session failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to create migration session",
		)
		return
	}

	// 旧端末専用の完了確認トークンを発行する。
	//
	// Store側でセッションID・旧端末ID・端末状態を照合し、
	// トークンのハッシュのみを保存する。
	cleanupToken, err := h.Store.IssueMigrationCleanupToken(
		r.Context(),
		session.ID,
		oldDeviceID,
	)

	if err != nil {
		// セッション作成後の発行失敗。
		//
		// この場合は移行情報を返さず、失敗として扱う。
		// 作成済みセッションは有効期限によって失効する。
		// ここでは旧端末や新端末を失効させない。
		slog.Error(
			"issue migration cleanup token failed",
			"session", session.ID,
			"err", err,
		)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to prepare migration cleanup",
		)
		return
	}

	httpx.JSON(
		w,
		http.StatusCreated,
		migrationSessionResponse{
			SessionID:    session.ID,
			OldDeviceID:  session.OldDeviceID,
			Secret:       secret,
			ExpiresAt:    session.ExpiresAt.Format(time.RFC3339),
			CleanupToken: cleanupToken,
		},
	)
}

// ClaimMigrationSession は新端末からの移行セッション認証を処理する。
func (h Handler) ClaimMigrationSession(
	w http.ResponseWriter,
	r *http.Request,
) {
	sessionID := r.PathValue("id")

	var req claimMigrationRequest

	dec := json.NewDecoder(
		http.MaxBytesReader(w, r.Body, maxBodyBytes),
	)

	if err := dec.Decode(&req); err != nil {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"invalid JSON body",
		)
		return
	}

	oldDeviceID, token, err := h.Store.ClaimMigrationSession(
		r.Context(),
		sessionID,
		req.Secret,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"invalid or expired migration session",
		)
		return
	}

	if err != nil {
		slog.Error("claim migration session failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to claim migration session",
		)
		return
	}

	httpx.JSON(
		w,
		http.StatusOK,
		claimMigrationResponse{
			OldDeviceID: oldDeviceID,
			Token:       token,
		},
	)
}

// CompleteMigration は移行完了を確定し、旧端末を失効させる。
// 認証済みの新端末だけが実行できる。
//
// DB更新成功後、旧端末のWebSocket接続を終了する。
// 完了済みセッションの再試行でも切断を要求できる。
func (h Handler) CompleteMigration(
	w http.ResponseWriter,
	r *http.Request,
) {
	newDeviceID := auth.DeviceID(r.Context())

	if newDeviceID == "" {
		httpx.Error(
			w,
			http.StatusUnauthorized,
			"unauthorized",
			"authentication required",
		)
		return
	}

	sessionID := r.PathValue("id")

	if sessionID == "" {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"session ID is required",
		)
		return
	}

	// まずDB上で正式な移行完了を確定する。
	err := h.Store.CompleteMigration(
		r.Context(),
		sessionID,
		newDeviceID,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"invalid migration session or device",
		)
		return
	}

	if err != nil {
		slog.Error("complete migration failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to complete migration",
		)
		return
	}

	// DB更新が成功した場合だけ旧端末の切断を行う。
	//
	// Connectionsが未設定の場合は、既存のHandler動作を維持する。
	// 本番サーバーではmain.goからHubを設定する。
	if h.Connections != nil {
		// 完了済みセッションと認証済み新端末の対応を検証し、
		// 正しい旧端末IDを取得する。
		oldDeviceID, lookupErr :=
			h.Store.GetCompletedMigrationOldDeviceID(
				r.Context(),
				sessionID,
				newDeviceID,
			)

		if lookupErr != nil {
			// DBの移行完了自体はすでに確定している。
			// 切断できなかったことを成功扱いせず、
			// 冪等な完了APIの再試行を可能にする。
			slog.Error(
				"completed migration old device lookup failed",
				"session", sessionID,
				"err", lookupErr,
			)

			httpx.Error(
				w,
				http.StatusInternalServerError,
				"internal",
				"migration completed but connection cleanup failed",
			)
			return
		}

		// 旧端末の既存WebSocketを終了する。
		// 新端末の接続には触れない。
		h.Connections.DisconnectDevice(oldDeviceID)

		slog.Info(
			"migration old device disconnected",
			"device", oldDeviceID,
			"session", sessionID,
		)
	}

	w.WriteHeader(http.StatusNoContent)
}

// ApproveMigrationDevice は旧端末による移行先端末の承認を処理する。
func (h Handler) ApproveMigrationDevice(
	w http.ResponseWriter,
	r *http.Request,
) {
	oldDeviceID := auth.DeviceID(r.Context())

	if oldDeviceID == "" {
		httpx.Error(
			w,
			http.StatusUnauthorized,
			"unauthorized",
			"authentication required",
		)
		return
	}

	sessionID := r.PathValue("id")

	if sessionID == "" {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"session ID is required",
		)
		return
	}

	var req approveMigrationRequest

	dec := json.NewDecoder(
		http.MaxBytesReader(w, r.Body, maxBodyBytes),
	)

	if err := dec.Decode(&req); err != nil {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"invalid JSON body",
		)
		return
	}

	req.NewDeviceID = strings.TrimSpace(req.NewDeviceID)

	if req.NewDeviceID == "" {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"newDeviceId is required",
		)
		return
	}

	err := h.Store.ApproveMigrationDevice(
		r.Context(),
		sessionID,
		oldDeviceID,
		req.NewDeviceID,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"invalid migration session or device",
		)
		return
	}

	if err != nil {
		slog.Error("approve migration device failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to approve migration device",
		)
		return
	}

	w.WriteHeader(http.StatusNoContent)
}

// checkMigrationCleanupRequest は旧端末専用の
// 移行完了確認リクエスト。
type checkMigrationCleanupRequest struct {
	OldDeviceID  string `json:"oldDeviceId"`
	CleanupToken string `json:"cleanupToken"`
}

// checkMigrationCleanupResponse は正式移行の完了状態を返す。
type checkMigrationCleanupResponse struct {
	Completed bool `json:"completed"`
}

// CheckMigrationCleanup は旧端末からの正式移行完了確認を処理する。
//
// CleanupTokenによって対象セッションを認証する。
// 通常の端末認証は使用しない。
//
// このAPIは読み取り専用であり、
// 端末の失効やローカルデータ削除は行わない。
func (h Handler) CheckMigrationCleanup(
	w http.ResponseWriter,
	r *http.Request,
) {
	sessionID := r.PathValue("id")

	if sessionID == "" {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"session ID is required",
		)
		return
	}

	var req checkMigrationCleanupRequest

	dec := json.NewDecoder(
		http.MaxBytesReader(w, r.Body, maxBodyBytes),
	)

	if err := dec.Decode(&req); err != nil {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"invalid JSON body",
		)
		return
	}

	if req.OldDeviceID == "" || req.CleanupToken == "" {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"oldDeviceId and cleanupToken are required",
		)
		return
	}

	completed, err := h.Store.CheckMigrationCleanupCompletion(
		r.Context(),
		sessionID,
		req.OldDeviceID,
		req.CleanupToken,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"invalid or expired migration cleanup credentials",
		)
		return
	}

	if err != nil {
		slog.Error(
			"check migration cleanup failed",
			"err", err,
		)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to check migration completion",
		)
		return
	}

	httpx.JSON(
		w,
		http.StatusOK,
		checkMigrationCleanupResponse{
			Completed: completed,
		},
	)
}
