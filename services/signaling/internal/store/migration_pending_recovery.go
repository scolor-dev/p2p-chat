package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

// AbortPendingMigration は旧端末の要求で
// 未完了の機種変更を中止する。
//
// oldDeviceIDには認証済み旧端末IDを渡すこと。
// active端末は削除しない。
func (s *Store) AbortPendingMigration(
	ctx context.Context,
	sessionID string,
	oldDeviceID string,
) error {

	if sessionID == "" || oldDeviceID == "" {
		return ErrNotFound
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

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
		   AND ms.old_device_id = ?
		   AND ms.status = 'claimed'
		   AND od.status = 'active'
		   AND nd.status IN ('pending', 'approved_pending')
		   AND nd.user_id = od.user_id
		   AND nd.id != od.id`,
		sessionID,
		oldDeviceID,
	).Scan(&newDeviceID)

	if errors.Is(err, sql.ErrNoRows) {
		// 同じ旧端末が既に中止したセッションなら、
		// 応答消失後の再試行として成功を返す。
		var cancelledID string

		retryErr := tx.QueryRowContext(
			ctx,
			`SELECT id
         FROM migration_sessions
         WHERE id = ?
           AND old_device_id = ?
           AND status = 'cancelled'
           AND new_device_id IS NULL`,
			sessionID,
			oldDeviceID,
		).Scan(&cancelledID)

		if retryErr == nil {
			return nil
		}

		if errors.Is(retryErr, sql.ErrNoRows) {
			return ErrNotFound
		}

		return retryErr
	}
	if err != nil {
		return err
	}

	// 仮登録端末だけを削除する。
	result, err := tx.ExecContext(
		ctx,
		`DELETE FROM devices
		 WHERE id = ?
		   AND status IN ('pending', 'approved_pending')`,
		newDeviceID,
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

	// セッションを中止する。
	result, err = tx.ExecContext(
		ctx,
		`UPDATE migration_sessions
		 SET status = 'cancelled',
		     new_device_id = NULL
		 WHERE id = ?
		   AND old_device_id = ?
		   AND status = 'claimed'
		   AND new_device_id = ?`,
		sessionID,
		oldDeviceID,
		newDeviceID,
	)
	if err != nil {
		return err
	}

	rows, err = result.RowsAffected()
	if err != nil {
		return err
	}
	if rows != 1 {
		return ErrNotFound
	}

	return tx.Commit()
}

// CleanupExpiredPendingMigrationDevices は期限切れの
// pending端末を削除する。
//
// active端末とcompletedセッションには触れない。
func (s *Store) CleanupExpiredPendingMigrationDevices(
	ctx context.Context,
) (int64, error) {

	now := time.Now().Unix()

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	// 期限切れセッションに紐付く仮登録端末を削除。
	result, err := tx.ExecContext(
		ctx,
		`DELETE FROM devices
		 WHERE status IN ('pending', 'approved_pending')
		   AND EXISTS (
		       SELECT 1
		       FROM migration_sessions ms
		       WHERE ms.new_device_id = devices.id
		         AND ms.status = 'claimed'
		         AND ms.expires_at <= ?
		   )`,
		now,
	)
	if err != nil {
		return 0, err
	}

	deleted, err := result.RowsAffected()
	if err != nil {
		return 0, err
	}

	// 削除済み端末への紐付けを解除し、
	// 期限切れセッションを終了状態にする。
	_, err = tx.ExecContext(
		ctx,
		`UPDATE migration_sessions
		 SET status = 'expired',
		     new_device_id = NULL
		 WHERE status = 'claimed'
		   AND expires_at <= ?
		   AND (
		       new_device_id IS NULL
		       OR NOT EXISTS (
		           SELECT 1
		           FROM devices d
		           WHERE d.id = migration_sessions.new_device_id
		       )
		   )`,
		now,
	)
	if err != nil {
		return 0, err
	}

	if err := tx.Commit(); err != nil {
		return 0, err
	}

	return deleted, nil
}
