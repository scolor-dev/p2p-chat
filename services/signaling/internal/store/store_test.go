package store

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

func TestDeviceLifecycle(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "nested", "test.db")

	s, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	_, d, token, err := s.CreateUserWithDevice(ctx, "iPhone", "AQIDBA==")
	if err != nil {
		t.Fatal(err)
	}
	s.Close()

	// 再オープンしても残っている（永続化されている）
	s, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	got, err := s.GetDevice(ctx, d.ID)
	if err != nil || got.Name != "iPhone" || got.PublicKey != "AQIDBA==" {
		t.Fatalf("GetDevice = %+v, %v", got, err)
	}
	if id, err := s.AuthenticateDevice(ctx, token); err != nil || id != d.ID {
		t.Fatalf("AuthenticateDevice = %q, %v", id, err)
	}
	if _, err := s.AuthenticateDevice(ctx, "wrong"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("wrong token err = %v", err)
	}
	if _, err := s.GetDevice(ctx, "missing"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("missing err = %v", err)
	}
}

func TestCreateUserWithDevice(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	u, d, token, err := s.CreateUserWithDevice(
		ctx,
		"Alice",
		"0123456789",
	)
	if err != nil {
		t.Fatal(err)
	}

	// ユーザーIDと端末の所属ユーザーIDが一致するか
	if u.ID != d.UserID {
		t.Errorf(
			"userID mismatch: userID=%s, device_userID=%s",
			u.ID,
			d.UserID,
		)
	}

	// ユーザーIDが生成されているか
	if u.ID == "" {
		t.Error("userID is empty")
	}

	// 端末IDが生成されているか
	if d.ID == "" {
		t.Error("deviceID is empty")
	}

	// ユーザーIDと端末IDが異なるか
	if u.ID == d.ID {
		t.Error("userID and deviceID should be different")
	}

	// 認証トークンが生成されているか
	if token == "" {
		t.Error("token is empty")
	}

	got, err := s.GetDevice(ctx, d.ID)
	if err != nil {
		t.Fatal(err)
	}

	// 端末とユーザーの関連付け
	if got.UserID != u.ID {
		t.Errorf("UserID = %s, want %s", got.UserID, u.ID)
	}

	// 公開鍵の更新日時
	if !got.PublicKeyUpdatedAt.Equal(d.PublicKeyUpdatedAt) {
		t.Error("PublicKeyUpdatedAt mismatch")
	}

	// 端末の状態
	if got.Status != "active" {
		t.Errorf("Status = %s, want active", got.Status)
	}
}

func TestAddDeviceToUser(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// ① 新規ユーザーと最初の端末を作成
	u, d1, _, err := s.CreateUserWithDevice(
		ctx,
		"iPhone",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// ② AddDeviceToUser() で2台目を登録
	d2, token, err := s.AddDeviceToUser(
		ctx,
		u.ID,
		"iPad",
		"BQYHCA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	if id, err := s.AuthenticateDevice(ctx, token); err != nil || id != d2.ID {
		t.Fatalf("AuthenticateDevice = %q, %v", id, err)
	}

	// ③ 2台のUserIDが同じことを確認
	if d1.UserID != d2.UserID {
		t.Errorf("UserID mismatch: d1.UserID=%s, d2.UserID=%s", d1.UserID, d2.UserID)
	}

	// ④ 2台のDevice.IDが異なることを確認
	if d1.ID == d2.ID {
		t.Errorf("Device.ID should be different: d1.ID=%s, d2.ID=%s", d1.ID, d2.ID)
	}

	// ⑤ GetDevice()で2台目を取得できることを確認
	got, err := s.GetDevice(ctx, d2.ID)
	if err != nil {
		t.Fatal(err)
	}
	if got.Name != "iPad" {
		t.Errorf("Name = %s, want iPad", got.Name)
	}
	if got.PublicKey != "BQYHCA==" {
		t.Errorf("PublicKey = %s, want BQYHCA==", got.PublicKey)
	}
	if got.UserID != u.ID {
		t.Errorf("UserID = %s, want %s", got.UserID, u.ID)
	}
}

func TestRevokeDevice(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, d, token, err := s.CreateUserWithDevice(
		ctx,
		"iPhone",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 端末を失効させる
	if err := s.RevokeDevice(ctx, d.ID); err != nil {
		t.Fatal(err)
	}

	// 状態がrevokedになっているか
	got, err := s.GetDevice(ctx, d.ID)
	if err != nil {
		t.Fatal(err)
	}

	if got.Status != "revoked" {
		t.Errorf("Status = %s, want revoked", got.Status)
	}

	// 失効済み端末の認証を拒否するか
	_, err = s.AuthenticateDevice(ctx, token)
	if !errors.Is(err, ErrNotFound) {
		t.Errorf("expected ErrNotFound, got %v", err)
	}
}

func TestGetActiveDevicesByUserID(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	u, d1, _, err := s.CreateUserWithDevice(
		ctx,
		"iPhone",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	d2, _, err := s.AddDeviceToUser(
		ctx,
		u.ID,
		"iPad",
		"BQYHCA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 2台とも有効
	devices, err := s.GetActiveDevicesByUserID(ctx, u.ID)
	if err != nil {
		t.Fatal(err)
	}

	if len(devices) != 2 {
		t.Fatalf("devices count = %d, want 2", len(devices))
	}

	// 旧端末を失効
	if err := s.RevokeDevice(ctx, d1.ID); err != nil {
		t.Fatal(err)
	}

	// 有効な端末は1台になる
	devices, err = s.GetActiveDevicesByUserID(ctx, u.ID)
	if err != nil {
		t.Fatal(err)
	}

	if len(devices) != 1 {
		t.Fatalf("devices count = %d, want 1", len(devices))
	}

	if devices[0].ID != d2.ID {
		t.Errorf("device ID = %s, want %s", devices[0].ID, d2.ID)
	}
}

func TestCreateMigrationSession(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録
	_, d, _, err := s.CreateUserWithDevice(
		ctx,
		"iPhone",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッション作成
	session, secret, err := s.CreateMigrationSession(
		ctx,
		d.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// セッションIDの確認
	if session.ID == "" {
		t.Error("session ID is empty")
	}

	// 旧端末IDの確認
	if session.OldDeviceID != d.ID {
		t.Errorf(
			"OldDeviceID = %s, want %s",
			session.OldDeviceID,
			d.ID,
		)
	}

	// 一時認証情報の確認
	if secret == "" {
		t.Error("migration secret is empty")
	}

	// 初期状態の確認
	if session.Status != "waiting" {
		t.Errorf(
			"Status = %s, want waiting",
			session.Status,
		)
	}

	// 有効期限の確認
	if !session.ExpiresAt.After(session.CreatedAt) {
		t.Error("invalid expiration time")
	}

	// 失効済み端末はセッションを作成できない
	if err := s.RevokeDevice(ctx, d.ID); err != nil {
		t.Fatal(err)
	}

	_, _, err = s.CreateMigrationSession(ctx, d.ID)

	if !errors.Is(err, ErrNotFound) {
		t.Errorf("expected ErrNotFound, got %v", err)
	}
}

func TestClaimMigrationSession(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, d, _, err := s.CreateUserWithDevice(
		ctx,
		"iPhone",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	session, secret, err := s.CreateMigrationSession(ctx, d.ID)
	if err != nil {
		t.Fatal(err)
	}

	// 正しいシークレットなら認証成功
	oldID, token, err := s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	if oldID != d.ID {
		t.Errorf("oldDeviceID = %s, want %s", oldID, d.ID)
	}

	if token == "" {
		t.Error("temporary token is empty")
	}

	// 同じセッションを再利用できないこと
	_, _, err = s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Errorf("expected ErrNotFound, got %v", err)
	}
}

func TestAuthenticateMigrationToken(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, d, _, err := s.CreateUserWithDevice(
		ctx,
		"iPhone",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	session, secret, err := s.CreateMigrationSession(ctx, d.ID)
	if err != nil {
		t.Fatal(err)
	}

	_, token, err := s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 正しいトークン
	gotSessionID, gotDeviceID, err :=
		s.AuthenticateMigrationToken(ctx, token)

	if err != nil {
		t.Fatal(err)
	}

	if gotSessionID != session.ID {
		t.Errorf("session ID mismatch")
	}

	if gotDeviceID != d.ID {
		t.Errorf("device ID mismatch")
	}

	// 不正なトークン
	_, _, err = s.AuthenticateMigrationToken(ctx, "invalid")

	if !errors.Is(err, ErrNotFound) {
		t.Errorf("expected ErrNotFound, got %v", err)
	}

	// 旧端末の失効後は認証できない
	if err := s.RevokeDevice(ctx, d.ID); err != nil {
		t.Fatal(err)
	}

	_, _, err = s.AuthenticateMigrationToken(ctx, token)

	if !errors.Is(err, ErrNotFound) {
		t.Errorf("expected ErrNotFound after revocation, got %v", err)
	}
}

func TestCompleteMigration(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録
	user, oldDevice, oldToken, err :=
		s.CreateUserWithDevice(ctx, "Old Pixel", "AQIDBA==")
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッションを作成
	session, secret, err :=
		s.CreateMigrationSession(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末がセッションをclaim
	_, migrationToken, err :=
		s.ClaimMigrationSession(ctx, session.ID, secret)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末を同じユーザーに登録
	newDevice, newToken, err :=
		s.AddDeviceToUser(ctx, user.ID, "New Pixel", "BQYHCA==")
	if err != nil {
		t.Fatal(err)
	}

	// 旧端末が新端末を承認
	err = s.ApproveMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatalf("approve migration failed: %v", err)
	}

	// 移行を確定
	if err := s.CompleteMigration(
		ctx,
		session.ID,
		newDevice.ID,
	); err != nil {
		t.Fatal(err)
	}

	// 旧端末が失効している
	old, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "revoked" {
		t.Fatalf("old device status = %s", old.Status)
	}

	// 旧端末の認証トークンは使えない
	if _, err := s.AuthenticateDevice(ctx, oldToken); !errors.Is(err, ErrNotFound) {
		t.Fatalf("old token should be revoked: %v", err)
	}

	// 新端末の認証トークンは使える
	id, err := s.AuthenticateDevice(ctx, newToken)
	if err != nil || id != newDevice.ID {
		t.Fatalf("new device authentication failed: %v", err)
	}

	// 移行用トークンも使えなくなる
	_, _, err = s.AuthenticateMigrationToken(ctx, migrationToken)
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("migration token should be invalid: %v", err)
	}

	// 同じセッション・同じ新端末による再実行は成功する
	if err := s.CompleteMigration(
		ctx,
		session.ID,
		newDevice.ID,
	); err != nil {
		t.Fatalf("second completion should succeed: %v", err)
	}

	// 再実行後も旧端末は失効したまま
	old, err = s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "revoked" {
		t.Fatalf("old device should remain revoked: %s", old.Status)
	}

	// 再実行後も新端末は有効
	id, err = s.AuthenticateDevice(ctx, newToken)
	if err != nil || id != newDevice.ID {
		t.Fatalf("new device should remain active: %v", err)
	}

	// 同じユーザーの別端末を登録
	anotherDevice, _, err := s.AddDeviceToUser(
		ctx,
		user.ID,
		"Another Pixel",
		"CQoLDA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 完了済みセッションを別端末で再実行することは拒否する
	err = s.CompleteMigration(
		ctx,
		session.ID,
		anotherDevice.ID,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf(
			"completion by different device should fail: %v",
			err,
		)
	}

	// 不正な再実行後も旧端末は失効したまま
	old, err = s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "revoked" {
		t.Fatalf(
			"old device status changed unexpectedly: %s",
			old.Status,
		)
	}
}

func TestCompleteMigrationRejectsDifferentUser(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末
	_, oldDevice, _, err :=
		s.CreateUserWithDevice(ctx, "Old Pixel", "AQIDBA==")
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッション
	session, secret, err :=
		s.CreateMigrationSession(ctx, oldDevice.ID)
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

	// 別ユーザーの端末
	_, otherDevice, _, err :=
		s.CreateUserWithDevice(ctx, "Other Pixel", "BQYHCA==")
	if err != nil {
		t.Fatal(err)
	}

	// 移行確定は拒否される
	err = s.CompleteMigration(
		ctx,
		session.ID,
		otherDevice.ID,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound, got %v", err)
	}

	// 旧端末は失効していない
	old, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "active" {
		t.Fatalf("old device should remain active: %s", old.Status)
	}
}

func TestApproveMigrationDevice(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "migration-test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録
	user, oldDevice, _, err := s.CreateUserWithDevice(
		ctx,
		"old",
		"old-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッションを作成
	session, secret, err := s.CreateMigrationSession(
		ctx,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// セッションをclaim
	_, _, err = s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 同じユーザーに新端末を登録
	newDevice, _, err := s.AddDeviceToUser(
		ctx,
		user.ID,
		"new",
		"new-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 旧端末が承認
	err = s.ApproveMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatalf("approve failed: %v", err)
	}

	// 承認済み端末で移行完了
	err = s.CompleteMigration(
		ctx,
		session.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatalf("complete failed: %v", err)
	}

	// 旧端末が失効しているか確認
	old, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "revoked" {
		t.Fatalf("old device status = %s", old.Status)
	}
}

func TestCompleteMigrationRequiresApproval(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "migration-test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	user, oldDevice, _, err := s.CreateUserWithDevice(
		ctx,
		"old",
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

	newDevice, _, err := s.AddDeviceToUser(
		ctx,
		user.ID,
		"new",
		"new-public-key",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 承認なしで完了しようとする
	err = s.CompleteMigration(
		ctx,
		session.ID,
		newDevice.ID,
	)

	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound, got %v", err)
	}

	// 旧端末が失効していないことを確認
	old, err := s.GetDevice(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	if old.Status != "active" {
		t.Fatalf("old device unexpectedly revoked")
	}
}

func TestClaimMigrationSessionExtendsExpiration(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録
	_, oldDevice, _, err := s.CreateUserWithDevice(
		ctx,
		"Old Pixel",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッションを作成
	session, secret, err := s.CreateMigrationSession(
		ctx,
		oldDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 作成時の有効期限は5分
	initialDuration := session.ExpiresAt.Sub(session.CreatedAt)

	if initialDuration != 5*time.Minute {
		t.Fatalf(
			"initial duration = %v, want 5 minutes",
			initialDuration,
		)
	}

	// 新端末がセッションをClaim
	_, _, err = s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	// Claim後の有効期限をDBから取得
	var expiresAt int64

	err = s.db.QueryRowContext(
		ctx,
		`SELECT expires_at
         FROM migration_sessions
         WHERE id = ?`,
		session.ID,
	).Scan(&expiresAt)

	if err != nil {
		t.Fatal(err)
	}

	// Claim成功から約30分の猶予があること
	remaining := time.Until(time.Unix(expiresAt, 0))

	if remaining < 29*time.Minute {
		t.Fatalf(
			"remaining duration = %v, want at least 29 minutes",
			remaining,
		)
	}
}

func TestGetCompletedMigrationOldDeviceID(t *testing.T) {
	ctx := context.Background()

	s, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 旧端末を登録
	user, oldDevice, _, err :=
		s.CreateUserWithDevice(ctx, "Old Pixel", "AQIDBA==")
	if err != nil {
		t.Fatal(err)
	}

	// 移行セッションを作成
	session, secret, err :=
		s.CreateMigrationSession(ctx, oldDevice.ID)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末がセッションをclaim
	_, _, err = s.ClaimMigrationSession(
		ctx,
		session.ID,
		secret,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 新端末を登録
	newDevice, _, err :=
		s.AddDeviceToUser(ctx, user.ID, "New Pixel", "BQYHCA==")
	if err != nil {
		t.Fatal(err)
	}

	// 旧端末が新端末を承認
	err = s.ApproveMigrationDevice(
		ctx,
		session.ID,
		oldDevice.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 未完了セッションからは取得できない
	_, err = s.GetCompletedMigrationOldDeviceID(
		ctx,
		session.ID,
		newDevice.ID,
	)
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("unfinished migration must fail: %v", err)
	}

	// 正式に移行を完了
	err = s.CompleteMigration(
		ctx,
		session.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatal(err)
	}

	// 完了済みセッションから正しい旧端末IDを取得
	oldID, err := s.GetCompletedMigrationOldDeviceID(
		ctx,
		session.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatalf("lookup failed: %v", err)
	}

	if oldID != oldDevice.ID {
		t.Fatalf(
			"old device ID = %s, want %s",
			oldID,
			oldDevice.ID,
		)
	}

	// 別の新端末IDでは取得できない
	_, err = s.GetCompletedMigrationOldDeviceID(
		ctx,
		session.ID,
		"wrong-device",
	)
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("wrong new device must fail: %v", err)
	}

	// 存在しないセッションでは取得できない
	_, err = s.GetCompletedMigrationOldDeviceID(
		ctx,
		"unknown-session",
		newDevice.ID,
	)
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("unknown session must fail: %v", err)
	}

	// 空のIDは拒否
	_, err = s.GetCompletedMigrationOldDeviceID(
		ctx,
		"",
		newDevice.ID,
	)
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("empty session ID must fail: %v", err)
	}

	// 同じ移行完了要求を再実行
	err = s.CompleteMigration(
		ctx,
		session.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatalf("completion retry failed: %v", err)
	}

	// 再実行後も正しい旧端末IDを取得できる
	oldID, err = s.GetCompletedMigrationOldDeviceID(
		ctx,
		session.ID,
		newDevice.ID,
	)
	if err != nil {
		t.Fatalf("lookup after retry failed: %v", err)
	}

	if oldID != oldDevice.ID {
		t.Fatalf(
			"old device ID changed after retry: %s",
			oldID,
		)
	}
}

// TestMigrationCleanupSchema は、旧端末のデータ削除確認に必要な
// SQLiteカラムが安全に追加されることを確認する。
func TestMigrationCleanupSchema(t *testing.T) {
	ctx := context.Background()

	requiredColumns := map[string]bool{
		"new_device_id":            false,
		"cleanup_token_hash":       false,
		"cleanup_token_expires_at": false,
	}

	checkColumns := func(t *testing.T, s *Store) {
		t.Helper()

		columns := make(map[string]bool)

		rows, err := s.db.QueryContext(
			ctx,
			`PRAGMA table_info(migration_sessions)`,
		)
		if err != nil {
			t.Fatal(err)
		}
		defer rows.Close()

		for rows.Next() {
			var cid int
			var name, columnType string
			var notNull, primaryKey int
			var defaultValue sql.NullString

			if err := rows.Scan(
				&cid,
				&name,
				&columnType,
				&notNull,
				&defaultValue,
				&primaryKey,
			); err != nil {
				t.Fatal(err)
			}

			columns[name] = true
		}

		if err := rows.Err(); err != nil {
			t.Fatal(err)
		}

		for name := range requiredColumns {
			if !columns[name] {
				t.Errorf("required column %s is missing", name)
			}
		}
	}

	t.Run("新規DBに必要なカラムが存在する", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "new.db")

		s, err := Open(path)
		if err != nil {
			t.Fatal(err)
		}
		defer s.Close()

		checkColumns(t, s)
	})

	t.Run("旧DBを更新しても既存データが保持される", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "legacy.db")

		// 新しいカラムを持たない旧形式のDBを作成する。
		db, err := sql.Open("sqlite", path)
		if err != nil {
			t.Fatal(err)
		}

		legacySchema := `
CREATE TABLE users (
    id TEXT PRIMARY KEY,
    created_at INTEGER NOT NULL
);

CREATE TABLE devices (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    name TEXT NOT NULL,
    public_key TEXT NOT NULL,
    public_key_updated_at INTEGER NOT NULL,
    token_hash TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'active',
    created_at INTEGER NOT NULL
);

CREATE TABLE migration_sessions (
    id TEXT PRIMARY KEY,
    old_device_id TEXT NOT NULL,
    secret_hash TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'waiting',
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL
);
`

		if _, err := db.Exec(legacySchema); err != nil {
			db.Close()
			t.Fatal(err)
		}

		// 旧DBに既存データを保存する。
		_, err = db.Exec(`
INSERT INTO users (id, created_at)
VALUES ('existing-user', 1000);

INSERT INTO devices (
    id,
    user_id,
    name,
    public_key,
    public_key_updated_at,
    token_hash,
    status,
    created_at
) VALUES (
    'existing-device',
    'existing-user',
    'Old Pixel',
    'AQIDBA==',
    1000,
    'existing-token-hash',
    'active',
    1000
);

INSERT INTO migration_sessions (
    id,
    old_device_id,
    secret_hash,
    status,
    created_at,
    expires_at
) VALUES (
    'existing-session',
    'existing-device',
    'existing-secret-hash',
    'waiting',
    1000,
    2000
);
`)
		if err != nil {
			db.Close()
			t.Fatal(err)
		}

		if err := db.Close(); err != nil {
			t.Fatal(err)
		}

		// 更新後のStore.Openで不足カラムを追加する。
		s, err := Open(path)
		if err != nil {
			t.Fatalf("legacy DB migration failed: %v", err)
		}

		checkColumns(t, s)

		// 既存の端末情報が保持されていること。
		device, err := s.GetDevice(ctx, "existing-device")
		if err != nil {
			s.Close()
			t.Fatal(err)
		}

		if device.UserID != "existing-user" {
			t.Errorf(
				"UserID = %s, want existing-user",
				device.UserID,
			)
		}

		if device.Name != "Old Pixel" {
			t.Errorf(
				"Name = %s, want Old Pixel",
				device.Name,
			)
		}

		// 既存の移行セッションも保持されていること。
		var sessionID string
		var oldDeviceID string
		var secretHash string

		err = s.db.QueryRowContext(
			ctx,
			`SELECT id, old_device_id, secret_hash
			 FROM migration_sessions
			 WHERE id = ?`,
			"existing-session",
		).Scan(
			&sessionID,
			&oldDeviceID,
			&secretHash,
		)
		if err != nil {
			s.Close()
			t.Fatal(err)
		}

		if sessionID != "existing-session" ||
			oldDeviceID != "existing-device" ||
			secretHash != "existing-secret-hash" {
			t.Fatal("existing migration session was modified")
		}

		if err := s.Close(); err != nil {
			t.Fatal(err)
		}

		// 同じDBを再度開いても正常に動作すること。
		reopened, err := Open(path)
		if err != nil {
			t.Fatalf("reopening migrated DB failed: %v", err)
		}
		defer reopened.Close()

		checkColumns(t, reopened)

		// 再オープン後も既存データが保持されること。
		device, err = reopened.GetDevice(ctx, "existing-device")
		if err != nil {
			t.Fatal(err)
		}

		if device.Name != "Old Pixel" {
			t.Fatalf(
				"existing device changed after reopening: %s",
				device.Name,
			)
		}
	})
}

// TestIssueMigrationCleanupToken は、旧端末専用の
// 移行完了確認トークンが安全に発行されることを確認する。
func TestIssueMigrationCleanupToken(t *testing.T) {
	ctx := context.Background()

	// テストごとに独立したDBと移行セッションを作成する。
	setup := func(t *testing.T) (*Store, string, string) {
		t.Helper()

		s, err := Open(filepath.Join(t.TempDir(), "cleanup-token-test.db"))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if err := s.Close(); err != nil {
				t.Error(err)
			}
		})

		_, oldDevice, _, err := s.CreateUserWithDevice(
			ctx,
			"Old Pixel",
			"AQIDBA==",
		)
		if err != nil {
			t.Fatal(err)
		}

		session, _, err := s.CreateMigrationSession(
			ctx,
			oldDevice.ID,
		)
		if err != nil {
			t.Fatal(err)
		}

		return s, session.ID, oldDevice.ID
	}

	t.Run("正しい旧端末とセッションで発行できる", func(t *testing.T) {
		s, sessionID, oldDeviceID := setup(t)

		token, err := s.IssueMigrationCleanupToken(
			ctx,
			sessionID,
			oldDeviceID,
		)
		if err != nil {
			t.Fatal(err)
		}

		if token == "" {
			t.Fatal("cleanup token is empty")
		}

		// randomHex(32) は64文字の16進数文字列を返す。
		if len(token) != 64 {
			t.Fatalf(
				"token length = %d, want 64",
				len(token),
			)
		}
	})

	t.Run("DBにはハッシュだけ保存される", func(t *testing.T) {
		s, sessionID, oldDeviceID := setup(t)

		token, err := s.IssueMigrationCleanupToken(
			ctx,
			sessionID,
			oldDeviceID,
		)
		if err != nil {
			t.Fatal(err)
		}

		var storedHash string
		var expiresAt int64

		err = s.db.QueryRowContext(
			ctx,
			`SELECT
				cleanup_token_hash,
				cleanup_token_expires_at
			 FROM migration_sessions
			 WHERE id = ?`,
			sessionID,
		).Scan(
			&storedHash,
			&expiresAt,
		)
		if err != nil {
			t.Fatal(err)
		}

		if storedHash == token {
			t.Fatal("plaintext cleanup token was stored")
		}

		if storedHash != hashToken(token) {
			t.Fatal("stored cleanup token hash mismatch")
		}

		// 発行直後の有効期限が約30日であること。
		remaining := time.Until(time.Unix(expiresAt, 0))

		if remaining < 29*24*time.Hour {
			t.Fatalf(
				"cleanup token expires too early: %v",
				remaining,
			)
		}

		if remaining > 31*24*time.Hour {
			t.Fatalf(
				"cleanup token expires too late: %v",
				remaining,
			)
		}
	})

	t.Run("別の旧端末IDでは発行できない", func(t *testing.T) {
		s, sessionID, _ := setup(t)

		_, err := s.IssueMigrationCleanupToken(
			ctx,
			sessionID,
			"wrong-device",
		)

		if !errors.Is(err, ErrNotFound) {
			t.Fatalf(
				"expected ErrNotFound, got %v",
				err,
			)
		}
	})

	t.Run("同じセッションで二重発行できない", func(t *testing.T) {
		s, sessionID, oldDeviceID := setup(t)

		firstToken, err := s.IssueMigrationCleanupToken(
			ctx,
			sessionID,
			oldDeviceID,
		)
		if err != nil {
			t.Fatal(err)
		}

		_, err = s.IssueMigrationCleanupToken(
			ctx,
			sessionID,
			oldDeviceID,
		)

		if !errors.Is(err, ErrNotFound) {
			t.Fatalf(
				"duplicate issuance should fail: %v",
				err,
			)
		}

		// 二重発行を拒否したあとも、最初のハッシュが残ること。
		var storedHash string

		err = s.db.QueryRowContext(
			ctx,
			`SELECT cleanup_token_hash
			 FROM migration_sessions
			 WHERE id = ?`,
			sessionID,
		).Scan(&storedHash)
		if err != nil {
			t.Fatal(err)
		}

		if storedHash != hashToken(firstToken) {
			t.Fatal("original cleanup token hash was changed")
		}
	})

	t.Run("失効済み端末では発行できない", func(t *testing.T) {
		s, sessionID, oldDeviceID := setup(t)

		if err := s.RevokeDevice(
			ctx,
			oldDeviceID,
		); err != nil {
			t.Fatal(err)
		}

		_, err := s.IssueMigrationCleanupToken(
			ctx,
			sessionID,
			oldDeviceID,
		)

		if !errors.Is(err, ErrNotFound) {
			t.Fatalf(
				"revoked device should be rejected: %v",
				err,
			)
		}
	})

	t.Run("存在しないセッションでは発行できない", func(t *testing.T) {
		s, _, oldDeviceID := setup(t)

		_, err := s.IssueMigrationCleanupToken(
			ctx,
			"unknown-session",
			oldDeviceID,
		)

		if !errors.Is(err, ErrNotFound) {
			t.Fatalf(
				"unknown session should be rejected: %v",
				err,
			)
		}
	})

	t.Run("空のIDは拒否する", func(t *testing.T) {
		s, sessionID, oldDeviceID := setup(t)

		_, err := s.IssueMigrationCleanupToken(
			ctx,
			"",
			oldDeviceID,
		)

		if !errors.Is(err, ErrNotFound) {
			t.Fatalf(
				"empty session ID should fail: %v",
				err,
			)
		}

		_, err = s.IssueMigrationCleanupToken(
			ctx,
			sessionID,
			"",
		)

		if !errors.Is(err, ErrNotFound) {
			t.Fatalf(
				"empty device ID should fail: %v",
				err,
			)
		}
	})
}

// TestCheckMigrationCleanupCompletion は、
// 旧端末のデータ削除前に正式な移行完了を確認できることを検証する。
func TestCheckMigrationCleanupCompletion(t *testing.T) {
	ctx := context.Background()

	setup := func(t *testing.T) (*Store, string, string, string, string) {
		t.Helper()

		s, err := Open(filepath.Join(t.TempDir(), "cleanup-check.db"))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if err := s.Close(); err != nil {
				t.Error(err)
			}
		})

		user, oldDevice, _, err := s.CreateUserWithDevice(
			ctx, "Old Pixel", "AQIDBA==",
		)
		if err != nil {
			t.Fatal(err)
		}

		session, secret, err := s.CreateMigrationSession(
			ctx, oldDevice.ID,
		)
		if err != nil {
			t.Fatal(err)
		}

		cleanupToken, err := s.IssueMigrationCleanupToken(
			ctx, session.ID, oldDevice.ID,
		)
		if err != nil {
			t.Fatal(err)
		}

		_, _, err = s.ClaimMigrationSession(
			ctx, session.ID, secret,
		)
		if err != nil {
			t.Fatal(err)
		}

		newDevice, _, err := s.AddDeviceToUser(
			ctx, user.ID, "New Pixel", "BQYHCA==",
		)
		if err != nil {
			t.Fatal(err)
		}

		if err := s.ApproveMigrationDevice(
			ctx, session.ID, oldDevice.ID, newDevice.ID,
		); err != nil {
			t.Fatal(err)
		}

		return s, session.ID, oldDevice.ID, newDevice.ID, cleanupToken
	}

	t.Run("正式完了前はfalse", func(t *testing.T) {
		s, sessionID, oldID, _, token := setup(t)

		completed, err := s.CheckMigrationCleanupCompletion(
			ctx, sessionID, oldID, token,
		)

		if err != nil || completed {
			t.Fatalf("completed=%v, err=%v", completed, err)
		}
	})

	t.Run("正式完了後はtrue", func(t *testing.T) {
		s, sessionID, oldID, newID, token := setup(t)

		if err := s.CompleteMigration(
			ctx, sessionID, newID,
		); err != nil {
			t.Fatal(err)
		}

		completed, err := s.CheckMigrationCleanupCompletion(
			ctx, sessionID, oldID, token,
		)

		if err != nil || !completed {
			t.Fatalf("completed=%v, err=%v", completed, err)
		}

		old, err := s.GetDevice(ctx, oldID)
		if err != nil {
			t.Fatal(err)
		}

		if old.Status != "revoked" {
			t.Fatalf("old status=%s", old.Status)
		}
	})

	t.Run("不正トークンは拒否", func(t *testing.T) {
		s, sessionID, oldID, newID, _ := setup(t)

		if err := s.CompleteMigration(
			ctx, sessionID, newID,
		); err != nil {
			t.Fatal(err)
		}

		completed, err := s.CheckMigrationCleanupCompletion(
			ctx, sessionID, oldID, "invalid-token",
		)

		if completed || !errors.Is(err, ErrNotFound) {
			t.Fatalf("completed=%v, err=%v", completed, err)
		}
	})

	t.Run("期限切れトークンは拒否", func(t *testing.T) {
		s, sessionID, oldID, newID, token := setup(t)

		if err := s.CompleteMigration(
			ctx, sessionID, newID,
		); err != nil {
			t.Fatal(err)
		}

		_, err := s.db.ExecContext(
			ctx,
			`UPDATE migration_sessions
			 SET cleanup_token_expires_at = ?
			 WHERE id = ?`,
			time.Now().Add(-time.Hour).Unix(),
			sessionID,
		)
		if err != nil {
			t.Fatal(err)
		}

		completed, err := s.CheckMigrationCleanupCompletion(
			ctx, sessionID, oldID, token,
		)

		if completed || !errors.Is(err, ErrNotFound) {
			t.Fatalf("completed=%v, err=%v", completed, err)
		}
	})

	t.Run("中止済みセッションは拒否", func(t *testing.T) {
		s, sessionID, oldID, _, token := setup(t)

		_, err := s.db.ExecContext(
			ctx,
			`UPDATE migration_sessions
			 SET status = 'cancelled'
			 WHERE id = ?`,
			sessionID,
		)
		if err != nil {
			t.Fatal(err)
		}

		completed, err := s.CheckMigrationCleanupCompletion(
			ctx, sessionID, oldID, token,
		)

		if completed || !errors.Is(err, ErrNotFound) {
			t.Fatalf("completed=%v, err=%v", completed, err)
		}
	})
}
