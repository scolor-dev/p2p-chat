package device

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/httpx"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

type pendingMigrationRegisterRequest struct {
	Name      string `json:"name"`
	PublicKey string `json:"publicKey"`
}

type pendingMigrationActivateRequest struct {
	Token string `json:"token"`
}

type pendingMigrationRegisterResponse struct {
	UserID   string `json:"userId"`
	DeviceID string `json:"deviceId"`
	Token    string `json:"token"`
	Status   string `json:"status"`
}

type pendingMigrationActivateResponse struct {
	DeviceID string `json:"deviceId"`
	Status   string `json:"status"`
}

// RegisterPendingMigrationDevice は旧端末の認証を確認して
// 機種変更用の新端末をpending登録する。
func (h Handler) RegisterPendingMigrationDevice(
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

	var req pendingMigrationRegisterRequest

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

	req.Name = strings.TrimSpace(req.Name)

	if req.Name == "" || utf8.RuneCountInString(req.Name) > maxNameRunes {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"name must be 1-64 characters",
		)
		return
	}

	key, err := base64.StdEncoding.DecodeString(req.PublicKey)

	if err != nil || len(key) == 0 || len(key) > maxPublicKeySize {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"invalid publicKey",
		)
		return
	}

	// 認証済み旧端末が、このセッションの所有者であることを確認。
	// 仮登録を行う前に検証する。
	sessionOldDeviceID, err := h.Store.GetMigrationSessionOldDeviceID(
		r.Context(),
		sessionID,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"invalid migration session",
		)
		return
	}

	if err != nil {
		slog.Error("get migration session owner failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to verify migration session",
		)
		return
	}

	if sessionOldDeviceID != oldDeviceID {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"migration session owner mismatch",
		)
		return
	}

	newDevice, token, err := h.Store.AddPendingMigrationDevice(
		r.Context(),
		sessionID,
		req.Name,
		req.PublicKey,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"invalid or already registered migration session",
		)
		return
	}

	if err != nil {
		slog.Error("register pending device failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to register pending device",
		)
		return
	}

	httpx.JSON(
		w,
		http.StatusCreated,
		pendingMigrationRegisterResponse{
			UserID:   newDevice.UserID,
			DeviceID: newDevice.ID,
			Token:    token,
			Status:   newDevice.Status,
		},
	)
}

// ApprovePendingMigration は認証済み旧端末による
// pending端末の承認を処理する。
func (h Handler) ApprovePendingMigration(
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

	if sessionID == "" || req.NewDeviceID == "" {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"sessionId and newDeviceId are required",
		)
		return
	}

	err := h.Store.ApprovePendingMigrationDevice(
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
		slog.Error("approve pending migration failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to approve pending migration",
		)
		return
	}

	w.WriteHeader(http.StatusNoContent)
}

// ActivatePendingMigration は新端末のトークンを検証し、
// 承認済み端末をactive化する。
func (h Handler) ActivatePendingMigration(
	w http.ResponseWriter,
	r *http.Request,
) {
	sessionID := r.PathValue("id")

	var req pendingMigrationActivateRequest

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

	if sessionID == "" || req.Token == "" {
		httpx.Error(
			w,
			http.StatusBadRequest,
			"bad-request",
			"sessionId and token are required",
		)
		return
	}

	newDeviceID, err := h.Store.ActivateApprovedMigrationDevice(
		r.Context(),
		sessionID,
		req.Token,
	)

	if errors.Is(err, store.ErrNotFound) {
		httpx.Error(
			w,
			http.StatusForbidden,
			"forbidden",
			"invalid migration session or token",
		)
		return
	}

	if err != nil {
		slog.Error("activate pending migration failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to activate pending migration",
		)
		return
	}

	httpx.JSON(
		w,
		http.StatusOK,
		pendingMigrationActivateResponse{
			DeviceID: newDeviceID,
			Status:   "active",
		},
	)
}

// AbortPendingMigration は認証済み旧端末による
// 未完了の仮登録の中止を処理する。
func (h Handler) AbortPendingMigration(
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

	err := h.Store.AbortPendingMigration(
		r.Context(),
		sessionID,
		oldDeviceID,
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
		slog.Error("abort pending migration failed", "err", err)

		httpx.Error(
			w,
			http.StatusInternalServerError,
			"internal",
			"failed to abort pending migration",
		)
		return
	}

	w.WriteHeader(http.StatusNoContent)
}
