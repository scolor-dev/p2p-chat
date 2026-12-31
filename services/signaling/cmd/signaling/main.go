package main

import (
	"context"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/device"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/signaling"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

func main() {
	addr := env("SIGNALING_ADDR", ":8080")

	// SQLiteデータベースを開く。
	db, err := store.Open(env("DB_PATH", "data/p2p-chat.db"))
	if err != nil {
		slog.Error("open database failed", "err", err)
		os.Exit(1)
	}
	defer db.Close()

	// WebSocket接続を管理するHubを生成。
	hub := signaling.NewHub()

	// 通常接続の端末状態を確認できるようにする。
	//
	// 失効済み端末によるメッセージ中継を拒否するため、
	// 既存のStoreをHubへ渡す。
	//
	// WebSocket接続の受付開始前に設定する。
	hub.SetDeviceStore(db)

	// 端末登録・機種変更APIのHandler。
	//
	// 機種変更完了後、旧端末のWebSocketを
	// 自動切断できるようにHubを渡す。
	devices := device.Handler{
		Store:       db,
		Connections: hub,
	}

	mux := http.NewServeMux()

	// ヘルスチェック
	mux.HandleFunc(
		"GET /healthz",
		func(w http.ResponseWriter, _ *http.Request) {
			_, _ = w.Write([]byte("ok"))
		},
	)

	// 端末登録・情報取得
	mux.HandleFunc("POST /devices", devices.Register)
	mux.HandleFunc("GET /devices/{id}", devices.Get)

	// 通常のWebSocket接続
	mux.HandleFunc(
		"GET /ws",
		auth.Require(db, hub.ServeWS()),
	)

	// 機種変更専用WebSocket接続
	mux.HandleFunc(
		"GET /migration/ws",
		hub.ServeMigrationWS(db),
	)

	// 端末追加
	mux.HandleFunc(
		"POST /devices/add",
		auth.Require(db, devices.AddDevice),
	)

	// 機種変更セッション作成
	mux.HandleFunc(
		"POST /migration/sessions",
		auth.Require(db, devices.CreateMigrationSession),
	)

	// 機種変更セッションのclaim
	mux.HandleFunc(
		"POST /migration/sessions/{id}/claim",
		devices.ClaimMigrationSession,
	)

	// 正式な機種変更完了
	//
	// DB更新成功後、HandlerからHubへ
	// 旧端末の切断通知を送る。
	mux.HandleFunc(
		"POST /migration/sessions/{id}/complete",
		auth.Require(db, devices.CompleteMigration),
	)

	// 旧端末専用の正式移行完了確認
	//
	// CleanupTokenで認証するため、
	// 通常の端末認証ミドルウェアは使用しない。
	//
	// 失効済み旧端末でも完了状態を確認できる。
	// このAPIは読み取り専用。
	mux.HandleFunc(
		"POST /migration/sessions/{id}/cleanup/check",
		devices.CheckMigrationCleanup,
	)

	// 移行先端末の承認
	mux.HandleFunc(
		"POST /migration/sessions/{id}/approve",
		auth.Require(db, devices.ApproveMigrationDevice),
	)

	// 正式端末認証の確認
	mux.HandleFunc(
		"GET /devices/me/verify",
		auth.Require(db, devices.VerifyDevice),
	)

	// pending端末登録
	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/register",
		auth.Require(db, devices.RegisterPendingMigrationDevice),
	)

	// pending端末承認
	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/approve",
		auth.Require(db, devices.ApprovePendingMigration),
	)

	// pending端末有効化
	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/activate",
		devices.ActivatePendingMigration,
	)

	// pending登録中止
	mux.HandleFunc(
		"POST /migration/sessions/{id}/pending/abort",
		auth.Require(db, devices.AbortPendingMigration),
	)

	srv := &http.Server{
		Addr:              addr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}

	// OSからの終了通知を受け取る。
	ctx, stop := signal.NotifyContext(
		context.Background(),
		os.Interrupt,
		syscall.SIGTERM,
	)
	defer stop()

	// 安全なサーバー終了処理
	go func() {
		<-ctx.Done()

		shutdownCtx, cancel := context.WithTimeout(
			context.Background(),
			5*time.Second,
		)
		defer cancel()

		_ = srv.Shutdown(shutdownCtx)
	}()

	_, port, _ := net.SplitHostPort(addr)

	lanIP := detectLANIP()

	slog.Info(
		"signaling server started",
		"http", "http://"+lanIP+":"+port,
		"ws", "ws://"+lanIP+":"+port+"/ws",
	)

	if err := srv.ListenAndServe(); err != nil &&
		!errors.Is(err, http.ErrServerClosed) {

		slog.Error(
			"server stopped",
			"err", err,
		)

		db.Close()
		os.Exit(1)
	}
}

// detectLANIP はスマホから到達できそうな
// プライベートIPv4アドレスを返す。
func detectLANIP() string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return "127.0.0.1"
	}

	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 ||
			iface.Flags&net.FlagLoopback != 0 {
			continue
		}

		addrs, _ := iface.Addrs()

		for _, a := range addrs {
			ipnet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}

			if ip := ipnet.IP.To4(); ip != nil && ip.IsPrivate() {
				return ip.String()
			}
		}
	}

	return "127.0.0.1"
}

// env は環境変数を取得する。
// 未設定の場合はデフォルト値を返す。
func env(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}

	return def
}
