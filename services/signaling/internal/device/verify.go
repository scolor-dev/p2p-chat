package device

import (
	"net/http"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/httpx"
)

// VerifyDevice は正式認証済み端末であることを確認する。
// 認証トークンは auth.Require で検証する。
func (h Handler) VerifyDevice(
	w http.ResponseWriter,
	r *http.Request,
) {
	deviceID := auth.DeviceID(r.Context())

	if deviceID == "" {
		httpx.Error(
			w,
			http.StatusUnauthorized,
			"unauthorized",
			"authentication required",
		)
		return
	}

	w.WriteHeader(http.StatusNoContent)
}
