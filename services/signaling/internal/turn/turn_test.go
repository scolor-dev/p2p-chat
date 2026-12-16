package turn

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

// 期待値は openssl で別に計算した値:
//
//	printf '%s' '1734567890:a1b2c3d4e5f60718' | openssl dgst -sha1 -hmac 'north' -binary | base64
func TestCredentialsKnownValue(t *testing.T) {
	username, credential := Credentials("north", "a1b2c3d4e5f60718", time.Unix(1734567890, 0))

	if username != "1734567890:a1b2c3d4e5f60718" {
		t.Errorf("username = %q", username)
	}
	if credential != "9KwZgnYKw96DqPrM8fS71kumNv8=" {
		t.Errorf("credential = %q", credential)
	}
}

func TestLoadConfig(t *testing.T) {
	env := func(m map[string]string) func(string) string { return func(k string) string { return m[k] } }

	cfg, err := LoadConfig(env(nil))
	if err != nil || cfg.Enabled() || cfg.Partial() || cfg.TTL != DefaultTTL {
		t.Fatalf("empty env: cfg = %v, err = %v", cfg, err)
	}

	cfg, err = LoadConfig(env(map[string]string{
		"TURN_URLS":   " turn:a.example:3478?transport=udp , turns:a.example:5349 ,",
		"TURN_SECRET": "s3cret",
		"TURN_TTL":    "6h",
	}))
	if err != nil || !cfg.Enabled() || cfg.TTL != 6*time.Hour {
		t.Fatalf("full env: cfg = %v, err = %v", cfg, err)
	}
	if want := []string{"turn:a.example:3478?transport=udp", "turns:a.example:5349"}; strings.Join(cfg.URLs, "|") != strings.Join(want, "|") {
		t.Errorf("URLs = %v", cfg.URLs)
	}
	if strings.Contains(cfg.String(), "s3cret") {
		t.Errorf("String() must not contain the secret: %s", cfg)
	}

	if cfg, _ := LoadConfig(env(map[string]string{"TURN_URLS": "turn:a.example"})); !cfg.Partial() || cfg.Enabled() {
		t.Errorf("urls only: Partial = %v, Enabled = %v", cfg.Partial(), cfg.Enabled())
	}
	for _, bad := range []string{"abc", "10s", "-1h"} {
		if _, err := LoadConfig(env(map[string]string{"TURN_TTL": bad})); err == nil {
			t.Errorf("TURN_TTL=%q: want error", bad)
		}
	}
}

func TestLimiter(t *testing.T) {
	l := NewLimiter(2, time.Minute)
	t0 := time.Unix(1000, 0)

	if ok, _ := l.Allow("a", t0); !ok {
		t.Fatal("1st must be allowed")
	}
	if ok, _ := l.Allow("a", t0.Add(time.Second)); !ok {
		t.Fatal("2nd must be allowed")
	}
	ok, retry := l.Allow("a", t0.Add(10*time.Second))
	if ok || retry != 50*time.Second {
		t.Fatalf("3rd: ok = %v, retry = %v", ok, retry)
	}
	if ok, _ := l.Allow("b", t0.Add(10*time.Second)); !ok {
		t.Fatal("another device must have its own window")
	}
	if ok, _ := l.Allow("a", t0.Add(time.Minute)); !ok {
		t.Fatal("must be allowed again in the next window")
	}
}

// fakeAuth は token をそのまま deviceId として通す（"bad" は無効）。
type fakeAuth struct{}

func (fakeAuth) AuthenticateDevice(_ context.Context, token string) (string, error) {
	if token == "bad" {
		return "", store.ErrNotFound
	}
	return token, nil
}

func serve(h *Handler, token string) *httptest.ResponseRecorder {
	req := httptest.NewRequest("GET", "/ice-servers", nil)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	auth.Require(fakeAuth{}, h.ServeICEServers)(rec, req)
	return rec
}

func decode(t *testing.T, rec *httptest.ResponseRecorder) iceServersResponse {
	t.Helper()
	var resp iceServersResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatalf("body = %s: %v", rec.Body, err)
	}
	return resp
}

var fixedNow = time.Unix(1734481490, 0)

func TestICEServersRequiresAuth(t *testing.T) {
	h := NewHandler(Config{})
	for _, token := range []string{"", "bad"} {
		if rec := serve(h, token); rec.Code != http.StatusUnauthorized {
			t.Errorf("token %q: status = %d, want 401", token, rec.Code)
		}
	}
}

func TestICEServersWithoutTURN(t *testing.T) {
	h := NewHandler(Config{TTL: DefaultTTL})
	rec := serve(h, "dev1")

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d", rec.Code)
	}
	if got := rec.Header().Get("Cache-Control"); got != "no-store" {
		t.Errorf("Cache-Control = %q", got)
	}
	if !strings.Contains(rec.Body.String(), `"iceServers":[]`) {
		t.Errorf("iceServers must be an empty array: %s", rec.Body)
	}
	if resp := decode(t, rec); resp.TTLSeconds != 3600 {
		t.Errorf("ttlSeconds = %d, want 3600", resp.TTLSeconds)
	}
}

func TestICEServersWithTURN(t *testing.T) {
	cfg := Config{URLs: []string{"turn:a.example:3478?transport=udp", "turns:a.example:5349"}, Secret: "north", TTL: DefaultTTL}
	h := NewHandler(cfg)
	h.Now = func() time.Time { return fixedNow }

	rec := serve(h, "a1b2c3d4e5f60718")

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d", rec.Code)
	}
	resp := decode(t, rec)
	if resp.TTLSeconds != 86400 || len(resp.ICEServers) != 1 {
		t.Fatalf("resp = %+v", resp)
	}
	got := resp.ICEServers[0]
	// fixedNow + 24h = 1734567890 なので、既知の値と同じになる
	if got.Username != "1734567890:a1b2c3d4e5f60718" || got.Credential != "9KwZgnYKw96DqPrM8fS71kumNv8=" {
		t.Errorf("username = %q, credential = %q", got.Username, got.Credential)
	}
	if strings.Join(got.URLs, "|") != strings.Join(cfg.URLs, "|") {
		t.Errorf("urls = %v", got.URLs)
	}
	if strings.Contains(rec.Body.String(), "north") {
		t.Error("the shared secret must not be returned")
	}
}

func TestICEServersRateLimit(t *testing.T) {
	h := &Handler{Config: Config{TTL: DefaultTTL}, Limiter: NewLimiter(2, time.Minute), Now: func() time.Time { return fixedNow }}

	for i := 0; i < 2; i++ {
		if rec := serve(h, "dev1"); rec.Code != http.StatusOK {
			t.Fatalf("request %d: status = %d", i+1, rec.Code)
		}
	}
	rec := serve(h, "dev1")
	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("status = %d, want 429", rec.Code)
	}
	if rec.Header().Get("Retry-After") != "60" {
		t.Errorf("Retry-After = %q", rec.Header().Get("Retry-After"))
	}
	if !strings.Contains(rec.Body.String(), `"rate-limited"`) {
		t.Errorf("body = %s", rec.Body)
	}
	if rec := serve(h, "dev2"); rec.Code != http.StatusOK {
		t.Errorf("another device: status = %d", rec.Code)
	}
}
