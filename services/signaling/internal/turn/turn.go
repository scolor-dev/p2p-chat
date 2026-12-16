// Package turn は TURN サーバー（coturn）の一時認証情報の発行（GET /ice-servers）を提供する（#77）。
//
// 認証情報は TURN REST API 方式。coturn の use-auth-secret / static-auth-secret と同じ共有秘密で、
// username = "<期限の UNIX 秒>:<deviceId>"、credential = base64(HMAC-SHA1(秘密, username)) を作る。
// coturn は同じ計算で検証し、期限を過ぎた username を拒否する。固定のパスワードは配らない。
package turn

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"fmt"
	"strconv"
	"strings"
	"time"
)

const (
	// DefaultTTL は認証情報の有効期間の既定値（TURN_TTL）。
	DefaultTTL = 24 * time.Hour

	// disabledTTL は TURN 未設定のときに返す ttlSeconds。TURN を設定したあと、アプリが早めに取り直すように短くする。
	disabledTTL = time.Hour
)

// Config は TURN の設定。URLs と Secret の両方があるときだけ有効。
type Config struct {
	URLs   []string      // 例: turn:turn.example.com:3478?transport=udp
	Secret string        // coturn の static-auth-secret と同じ値。ログに出さない
	TTL    time.Duration // 認証情報の有効期間
}

// Enabled は TURN を配るかどうか。
func (c Config) Enabled() bool { return len(c.URLs) > 0 && c.Secret != "" }

// Partial は URLs と Secret の片方だけが設定されている（設定漏れの疑いがある）かどうか。
func (c Config) Partial() bool { return (len(c.URLs) > 0) != (c.Secret != "") }

// String は秘密を伏せた表現（ログ用）。
func (c Config) String() string {
	return fmt.Sprintf("turn.Config{URLs:%v Secret:%s TTL:%s}", c.URLs, mask(c.Secret), c.TTL)
}

func mask(s string) string {
	if s == "" {
		return `""`
	}
	return "***"
}

// LoadConfig は環境変数 TURN_URLS（カンマ区切り）、TURN_SECRET、TURN_TTL（Go の duration。既定 24h）を読む。
func LoadConfig(getenv func(string) string) (Config, error) {
	cfg := Config{Secret: getenv("TURN_SECRET"), TTL: DefaultTTL}
	for _, u := range strings.Split(getenv("TURN_URLS"), ",") {
		if u = strings.TrimSpace(u); u != "" {
			cfg.URLs = append(cfg.URLs, u)
		}
	}
	if v := getenv("TURN_TTL"); v != "" {
		ttl, err := time.ParseDuration(v)
		if err != nil || ttl < time.Minute {
			return Config{}, fmt.Errorf("TURN_TTL must be a duration of at least 1m (e.g. 24h): %q", v)
		}
		cfg.TTL = ttl
	}
	return cfg, nil
}

// Credentials は deviceID に向けた、expires まで有効な一時認証情報を作る。
func Credentials(secret, deviceID string, expires time.Time) (username, credential string) {
	username = strconv.FormatInt(expires.Unix(), 10) + ":" + deviceID
	mac := hmac.New(sha1.New, []byte(secret))
	mac.Write([]byte(username))
	return username, base64.StdEncoding.EncodeToString(mac.Sum(nil))
}
