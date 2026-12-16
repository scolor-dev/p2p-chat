package turn

import (
	"sync"
	"time"
)

// Limiter は端末ごとの発行回数の上限（固定窓）。認証情報を大量に発行させて中継を悪用されるのを防ぐ。
// 状態はメモリ上にだけ持つ（サーバーを再起動すると数え直し）。
type Limiter struct {
	limit  int
	window time.Duration

	mu      sync.Mutex
	windows map[string]*fixedWindow
}

type fixedWindow struct {
	start time.Time
	count int
}

// NewLimiter は window ごとに limit 回まで許す Limiter を作る。
func NewLimiter(limit int, window time.Duration) *Limiter {
	return &Limiter{limit: limit, window: window, windows: make(map[string]*fixedWindow)}
}

// sweepThreshold を超えて端末が増えたら、終わった窓を掃除する（メモリが増え続けないように）。
const sweepThreshold = 1024

// Allow は key（deviceId）がいま 1 回使ってよいかを返し、よければ数える。
// 断ったときは、次に使えるまでの時間も返す。
func (l *Limiter) Allow(key string, now time.Time) (ok bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()

	if len(l.windows) > sweepThreshold {
		for k, w := range l.windows {
			if now.Sub(w.start) >= l.window {
				delete(l.windows, k)
			}
		}
	}
	w, found := l.windows[key]
	if !found || now.Sub(w.start) >= l.window {
		l.windows[key] = &fixedWindow{start: now, count: 1}
		return true, 0
	}
	if w.count >= l.limit {
		return false, w.start.Add(l.window).Sub(now)
	}
	w.count++
	return true, 0
}
