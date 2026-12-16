package turn

import (
	"math"
	"net/http"
	"strconv"
	"time"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/httpx"
)

const (
	// DefaultRateLimit と DefaultRateWindow は、端末ごとの発行回数の上限の既定値（1 分に 10 回）。
	// アプリは期限の約 8 割で取り直すので、通常は 1 日に数回しか呼ばない。
	DefaultRateLimit  = 10
	DefaultRateWindow = time.Minute
)

// Handler は GET /ice-servers を処理する。auth.Require の後ろに置く。
type Handler struct {
	Config  Config
	Limiter *Limiter
	Now     func() time.Time // テスト用。nil なら time.Now
}

// NewHandler は既定の発行回数の上限を持つ Handler を作る。
func NewHandler(cfg Config) *Handler {
	return &Handler{Config: cfg, Limiter: NewLimiter(DefaultRateLimit, DefaultRateWindow)}
}

type iceServer struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

type iceServersResponse struct {
	ICEServers []iceServer `json:"iceServers"`
	TTLSeconds int64       `json:"ttlSeconds"`
}

// ServeICEServers は、認証済みの端末に ICE サーバーの設定を返す。
// TURN が未設定なら iceServers は空（アプリは公開 STUN だけで動く）。認証情報はログに出さない。
func (h *Handler) ServeICEServers(w http.ResponseWriter, r *http.Request) {
	deviceID := auth.DeviceID(r.Context())
	if deviceID == "" {
		httpx.Error(w, http.StatusUnauthorized, "unauthorized", "Authorization: Bearer <token> is required")
		return
	}
	now := time.Now()
	if h.Now != nil {
		now = h.Now()
	}
	if h.Limiter != nil {
		if ok, retryAfter := h.Limiter.Allow(deviceID, now); !ok {
			w.Header().Set("Retry-After", strconv.Itoa(int(math.Ceil(retryAfter.Seconds()))))
			httpx.Error(w, http.StatusTooManyRequests, "rate-limited", "too many requests for ICE servers")
			return
		}
	}

	resp := iceServersResponse{ICEServers: []iceServer{}, TTLSeconds: int64(disabledTTL / time.Second)}
	if h.Config.Enabled() {
		username, credential := Credentials(h.Config.Secret, deviceID, now.Add(h.Config.TTL))
		resp.ICEServers = append(resp.ICEServers, iceServer{
			URLs:       h.Config.URLs,
			Username:   username,
			Credential: credential,
		})
		resp.TTLSeconds = int64(h.Config.TTL / time.Second)
	}
	httpx.JSON(w, http.StatusOK, resp) // Cache-Control: no-store も付く
}
