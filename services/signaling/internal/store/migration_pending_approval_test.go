package store

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
)

func TestPendingMigrationApprovalAndActivation(t *testing.T) {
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

	newDevice, newToken, err := s.AddPendingMigrationDevice(
		ctx,
		session.ID,
		"new-device",
		"new-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 承認前のactive化は禁止。
	_, err = s.ActivateApprovedMigrationDevice(
		ctx,
		session.ID,
		newToken,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("activation before approval must fail: %v", err)
	}

	// 間違った旧端末IDによる承認は禁止。
	err = s.ApprovePendingMigrationDevice(
		ctx,
		session.ID,
		"wrong-old-device",
		newDevice.ID,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("wrong old device must fail: %v", err)
	}

	// 正しい旧端末による承認。
	err = s.ApprovePendingMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 同一承認の再試行。
	err = s.ApprovePendingMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatalf("approval retry failed: %v", err)
	}

	approved, err := s.GetDevice(ctx, newDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if approved.Status != "approved_pending" {
		t.Fatalf(
			"expected approved_pending, got %s",
			approved.Status,
		)
	}

	// 承認だけでは通常認証できない。
	_, err = s.AuthenticateDevice(ctx, newToken)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("approved_pending must not authenticate: %v", err)
	}

	// 不正なトークンによるactive化は禁止。
	_, err = s.ActivateApprovedMigrationDevice(
		ctx,
		session.ID,
		"wrong-token",
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("wrong token must fail: %v", err)
	}

	// 正しいトークンでactive化。
	activatedID, err := s.ActivateApprovedMigrationDevice(
		ctx,
		session.ID,
		newToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if activatedID != newDevice.ID {
		t.Fatal("activated device ID mismatch")
	}

	// active化の再試行。
	retryID, err := s.ActivateApprovedMigrationDevice(
		ctx,
		session.ID,
		newToken,
	)
	if err != nil {
		t.Fatalf("activation retry failed: %v", err)
	}

	if retryID != newDevice.ID {
		t.Fatal("activation retry device mismatch")
	}

	// 新端末が通常認証できることを確認。
	authenticatedID, err := s.AuthenticateDevice(
		ctx,
		newToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if authenticatedID != newDevice.ID {
		t.Fatal("new device authentication mismatch")
	}

	// 旧端末も引き続き認証できる。
	oldAuthenticatedID, err := s.AuthenticateDevice(
		ctx,
		oldToken,
	)
	if err != nil {
		t.Fatal(err)
	}

	if oldAuthenticatedID != oldDevice.ID {
		t.Fatal("old device was unexpectedly revoked")
	}

	// 旧端末の状態を確認。
	oldAfter, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if oldAfter.Status != "active" {
		t.Fatal("old device must remain active")
	}
}

func TestPendingMigrationApprovalRejectsDifferentDevice(t *testing.T) {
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

	newDevice, _, err := s.AddPendingMigrationDevice(
		ctx,
		session.ID,
		"new-device",
		"new-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// セッションに紐付いていない別端末を作成。
	otherDevice, _, err := s.AddDeviceToUser(
		ctx,
		oldDevice.UserID,
		"other-device",
		"other-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	err = s.ApprovePendingMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		otherDevice.ID,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("different device must be rejected: %v", err)
	}

	// 本来のpending端末が変更されていないことを確認。
	saved, err := s.GetDevice(ctx, newDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if saved.Status != "pending" {
		t.Fatal("pending device status was unexpectedly changed")
	}
}
