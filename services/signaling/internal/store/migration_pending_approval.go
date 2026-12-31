package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

// ApprovePendingMigrationDevice は旧端末による
// pending端末の承認を記録する。
//
// oldDeviceID は認証済みの旧端末IDを渡すこと。
// この処理では新端末をactiveにしない。
func (s *Store) ApprovePendingMigrationDevice(
	ctx context.Context,
	sessionID string,
	oldDeviceID string,
	newDeviceID string,
) error {

	if sessionID == "" || oldDeviceID == "" || newDeviceID == "" {
		return ErrNotFound
	}

	now := time.Now().Unix()

	// セッション所有者、紐付け、新旧端末の状態を確認する。
	// 承認済みの同一端末への再試行も成功として扱う。
	result, err := s.db.ExecContext(
		ctx,
		`UPDATE devices
		 SET status = 'approved_pending'
		 WHERE id = ?
		   AND status IN ('pending', 'approved_pending')
		   AND EXISTS (
		       SELECT 1
		       FROM migration_sessions ms
		       JOIN devices od
		         ON od.id = ms.old_device_id
		       WHERE ms.id = ?
		         AND ms.old_device_id = ?
		         AND ms.new_device_id = devices.id
		         AND ms.status = 'claimed'
		         AND ms.expires_at > ?
		         AND od.status = 'active'
		         AND od.user_id = devices.user_id
		         AND od.id != devices.id
		   )`,
		newDeviceID,
		sessionID,
		oldDeviceID,
		now,
	)

	if err != nil {
		return err
	}

	rows, err := result.RowsAffected()
	if err != nil {
		return err
	}

	if rows != 1 {
		return ErrNotFound
	}

	return nil
}

// ActivateApprovedMigrationDevice は、承認済みの新端末を
// トークン確認後にactiveへ変更する。
//
// sessionIDとtokenは新端末から受け取る。
// この処理では旧端末を失効させない。
func (s *Store) ActivateApprovedMigrationDevice(
	ctx context.Context,
	sessionID string,
	token string,
) (string, error) {

	if sessionID == "" || token == "" {
		return "", ErrNotFound
	}

	now := time.Now().Unix()

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()

	// 承認済み端末とトークンの一致を確認する。
	// active化済みの同一端末への再試行も許可する。
	var newDeviceID string

	err = tx.QueryRowContext(
		ctx,
		`SELECT nd.id
		 FROM migration_sessions ms
		 JOIN devices od
		   ON od.id = ms.old_device_id
		 JOIN devices nd
		   ON nd.id = ms.new_device_id
		 WHERE ms.id = ?
		   AND ms.status = 'claimed'
		   AND ms.expires_at > ?
		   AND od.status = 'active'
		   AND nd.status IN ('approved_pending', 'active')
		   AND nd.user_id = od.user_id
		   AND nd.id != od.id
		   AND nd.token_hash = ?`,
		sessionID,
		now,
		hashToken(token),
	).Scan(&newDeviceID)

	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}

	if err != nil {
		return "", err
	}

	// 条件を再確認してactive化する。
	result, err := tx.ExecContext(
		ctx,
		`UPDATE devices
		 SET status = 'active'
		 WHERE id = ?
		   AND status IN ('approved_pending', 'active')
		   AND token_hash = ?
		   AND EXISTS (
		       SELECT 1
		       FROM migration_sessions ms
		       JOIN devices od
		         ON od.id = ms.old_device_id
		       WHERE ms.id = ?
		         AND ms.new_device_id = devices.id
		         AND ms.status = 'claimed'
		         AND ms.expires_at > ?
		         AND od.status = 'active'
		         AND od.user_id = devices.user_id
		         AND od.id != devices.id
		   )`,
		newDeviceID,
		hashToken(token),
		sessionID,
		now,
	)

	if err != nil {
		return "", err
	}

	rows, err := result.RowsAffected()
	if err != nil {
		return "", err
	}

	if rows != 1 {
		return "", ErrNotFound
	}

	if err := tx.Commit(); err != nil {
		return "", err
	}

	return newDeviceID, nil
}
