package store

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
)

func TestAddPendingMigrationDevice(t *testing.T) {
	ctx := context.Background()

	dbPath := filepath.Join(t.TempDir(), "test.db")

	s, err := Open(dbPath)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	user, oldDevice, _, err := s.CreateUserWithDevice(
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

	if newDevice.Status != "pending" {
		t.Fatalf(
			"expected pending, got %s",
			newDevice.Status,
		)
	}

	if newDevice.UserID != user.ID {
		t.Fatal("user ID mismatch")
	}

	// DBにもpending状態で保存されていることを確認。
	savedDevice, err := s.GetDevice(ctx, newDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if savedDevice.Status != "pending" {
		t.Fatal("saved device is not pending")
	}

	// セッションとの紐付けを確認。
	var linkedDeviceID string

	err = s.db.QueryRowContext(
		ctx,
		`SELECT new_device_id
		 FROM migration_sessions
		 WHERE id = ?`,
		session.ID,
	).Scan(&linkedDeviceID)

	if err != nil {
		t.Fatal(err)
	}

	if linkedDeviceID != newDevice.ID {
		t.Fatal("migration session device mismatch")
	}

	// pending端末は通常認証できない。
	_, err = s.AuthenticateDevice(ctx, token)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf(
			"pending device must not authenticate: %v",
			err,
		)
	}

	// 旧端末は失効していない。
	oldAfter, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if oldAfter.Status != "active" {
		t.Fatal("old device was unexpectedly revoked")
	}
}

func TestAddPendingMigrationDeviceRejectsInvalidSession(t *testing.T) {
	ctx := context.Background()

	dbPath := filepath.Join(t.TempDir(), "test.db")

	s, err := Open(dbPath)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, _, err = s.AddPendingMigrationDevice(
		ctx,
		"invalid-session",
		"new-device",
		"new-public-key",
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf(
			"expected ErrNotFound, got %v",
			err,
		)
	}
}

func TestAddPendingMigrationDeviceRejectsDuplicate(t *testing.T) {
	ctx := context.Background()

	dbPath := filepath.Join(t.TempDir(), "test.db")

	s, err := Open(dbPath)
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

	// 1回目は成功。
	firstDevice, _, err := s.AddPendingMigrationDevice(
		ctx,
		session.ID,
		"new-device-1",
		"public-key-1",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 同じセッションで2回目の登録を試す。
	_, _, err = s.AddPendingMigrationDevice(
		ctx,
		session.ID,
		"new-device-2",
		"public-key-2",
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf(
			"duplicate registration must fail: %v",
			err,
		)
	}

	// pending端末が1件だけであることを確認。
	var count int

	err = s.db.QueryRowContext(
		ctx,
		`SELECT COUNT(*)
		 FROM devices
		 WHERE user_id = ?
		   AND status = 'pending'`,
		firstDevice.UserID,
	).Scan(&count)

	if err != nil {
		t.Fatal(err)
	}

	if count != 1 {
		t.Fatalf(
			"expected 1 pending device, got %d",
			count,
		)
	}

	// 元の紐付けが維持されていることを確認。
	var linkedDeviceID string

	err = s.db.QueryRowContext(
		ctx,
		`SELECT new_device_id
		 FROM migration_sessions
		 WHERE id = ?`,
		session.ID,
	).Scan(&linkedDeviceID)

	if err != nil {
		t.Fatal(err)
	}

	if linkedDeviceID != firstDevice.ID {
		t.Fatal("original device link was changed")
	}
}
