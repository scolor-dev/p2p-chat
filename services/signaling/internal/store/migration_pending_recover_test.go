package store

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

func TestAbortPendingMigration(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, oldDevice, oldToken, err := s.CreateUserWithDevice(
		ctx,
		"old-device",
		"old-public-key",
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

	newDevice, _, err := s.AddPendingMigrationDevice(
		ctx,
		session.ID,
		"new-device",
		"new-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 不正な旧端末による中止は禁止。
	err = s.AbortPendingMigration(
		ctx,
		session.ID,
		"wrong-device",
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("wrong device must fail: %v", err)
	}

	// 正しい旧端末で中止。
	err = s.AbortPendingMigration(
		ctx,
		session.ID,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 応答消失を想定して同じ中止要求を再試行する。
	err = s.AbortPendingMigration(
		ctx,
		session.ID,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatalf("abort retry failed: %v", err)
	}

	// pending端末は削除される。
	_, err = s.GetDevice(ctx, newDevice.ID)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("pending device must be deleted: %v", err)
	}

	// セッションはcancelledになる。
	var status string
	var linkedDeviceID *string

	err = s.db.QueryRowContext(
		ctx,
		`SELECT status, new_device_id
		 FROM migration_sessions
		 WHERE id = ?`,
		session.ID,
	).Scan(&status, &linkedDeviceID)

	if err != nil {
		t.Fatal(err)
	}

	if status != "cancelled" {
		t.Fatalf("expected cancelled, got %s", status)
	}

	if linkedDeviceID != nil {
		t.Fatal("device link must be cleared")
	}

	// 旧端末は引き続き認証可能。
	authenticatedID, err := s.AuthenticateDevice(
		ctx,
		oldToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if authenticatedID != oldDevice.ID {
		t.Fatal("old device authentication mismatch")
	}
}

func TestCleanupExpiredPendingMigrationDevices(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, oldDevice, oldToken, err := s.CreateUserWithDevice(
		ctx,
		"old-device",
		"old-public-key",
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

	newDevice, _, err := s.AddPendingMigrationDevice(
		ctx,
		session.ID,
		"new-device",
		"new-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// テスト用にセッションを期限切れにする。
	_, err = s.db.ExecContext(
		ctx,
		`UPDATE migration_sessions
		 SET expires_at = ?
		 WHERE id = ?`,
		time.Now().Add(-time.Minute).Unix(),
		session.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	deleted, err := s.CleanupExpiredPendingMigrationDevices(ctx)
	if err != nil {
		t.Fatal(err)
	}

	if deleted != 1 {
		t.Fatalf("expected 1 deletion, got %d", deleted)
	}

	// pending端末が削除されたことを確認。
	_, err = s.GetDevice(ctx, newDevice.ID)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("expired pending device must be deleted: %v", err)
	}

	// セッション状態を確認。
	var status string

	err = s.db.QueryRowContext(
		ctx,
		`SELECT status
		 FROM migration_sessions
		 WHERE id = ?`,
		session.ID,
	).Scan(&status)

	if err != nil {
		t.Fatal(err)
	}

	if status != "expired" {
		t.Fatalf("expected expired, got %s", status)
	}

	// 2回目は削除対象なし。
	deleted, err = s.CleanupExpiredPendingMigrationDevices(ctx)
	if err != nil {
		t.Fatal(err)
	}

	if deleted != 0 {
		t.Fatalf("expected 0 deletions, got %d", deleted)
	}

	// 旧端末は引き続き有効。
	authenticatedID, err := s.AuthenticateDevice(
		ctx,
		oldToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if authenticatedID != oldDevice.ID {
		t.Fatal("old device was unexpectedly revoked")
	}
}

func TestAbortPendingMigrationRejectsActiveDevice(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, oldDevice, _, err := s.CreateUserWithDevice(
		ctx,
		"old-device",
		"old-public-key",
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

	newDevice, token, err := s.AddPendingMigrationDevice(
		ctx,
		session.ID,
		"new-device",
		"new-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	err = s.ApprovePendingMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	_, err = s.ActivateApprovedMigrationDevice(
		ctx,
		session.ID,
		token,
	)
	if err != nil {
		t.Fatal(err)
	}

	// active端末は中止処理で削除できない。
	err = s.AbortPendingMigration(
		ctx,
		session.ID,
		oldDevice.ID,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("active device must be protected: %v", err)
	}

	saved, err := s.GetDevice(ctx, newDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if saved.Status != "active" {
		t.Fatal("active device was unexpectedly changed")
	}
}

// 中止済みセッションの後に、新しい移行セッションを開始できることを確認する。
func TestRestartMigrationAfterAbort(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録
	_, oldDevice, oldToken, err := s.CreateUserWithDevice(
		ctx,
		"old-device",
		"old-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// セッションAを作成
	sessionA, secretA, err := s.CreateMigrationSession(
		ctx,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// セッションAをclaim
	_, _, err = s.ClaimMigrationSession(
		ctx,
		sessionA.ID,
		secretA,
	)
	if err != nil {
		t.Fatal(err)
	}

	// pending端末を登録
	pendingDevice, _, err := s.AddPendingMigrationDevice(
		ctx,
		sessionA.ID,
		"new-device-A",
		"new-public-key-A",
	)
	if err != nil {
		t.Fatal(err)
	}

	// セッションAを中止
	err = s.AbortPendingMigration(
		ctx,
		sessionA.ID,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// pending端末が削除されていることを確認
	_, err = s.GetDevice(ctx, pendingDevice.ID)
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("pending device must be deleted: %v", err)
	}

	// 旧端末の認証が維持されていることを確認
	authenticatedID, err := s.AuthenticateDevice(
		ctx,
		oldToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if authenticatedID != oldDevice.ID {
		t.Fatal("old device authentication mismatch")
	}

	// 新しいセッションBを作成
	sessionB, secretB, err := s.CreateMigrationSession(
		ctx,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatalf("migration restart failed: %v", err)
	}

	// 古いセッションとは別のIDであることを確認
	if sessionA.ID == sessionB.ID {
		t.Fatal("new migration session must have a different ID")
	}

	// 新しいセッションを正常にclaimできることを確認
	_, _, err = s.ClaimMigrationSession(
		ctx,
		sessionB.ID,
		secretB,
	)
	if err != nil {
		t.Fatalf("new migration session claim failed: %v", err)
	}

	// セッションAは中止済みのままであることを確認
	var statusA string

	err = s.db.QueryRowContext(
		ctx,
		`SELECT status
		 FROM migration_sessions
		 WHERE id = ?`,
		sessionA.ID,
	).Scan(&statusA)

	if err != nil {
		t.Fatal(err)
	}

	if statusA != "cancelled" {
		t.Fatalf("old session must remain cancelled, got %s", statusA)
	}

	// セッションBがclaimedになっていることを確認
	var statusB string

	err = s.db.QueryRowContext(
		ctx,
		`SELECT status
		 FROM migration_sessions
		 WHERE id = ?`,
		sessionB.ID,
	).Scan(&statusB)

	if err != nil {
		t.Fatal(err)
	}

	if statusB != "claimed" {
		t.Fatalf("new session must be claimed, got %s", statusB)
	}
}
