package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

// AddPendingMigrationDevice は、機種変更用の新端末を
// pending 状態で仮登録する。
//
// 通常の AddDeviceToUser とは異なり、
// 登録直後には端末認証を許可しない。
//
// 認証トークンの平文はDBに保存しない。
func (s *Store) AddPendingMigrationDevice(
	ctx context.Context,
	sessionID string,
	name string,
	publicKey string,
) (Device, string, error) {

	if sessionID == "" || name == "" || publicKey == "" {
		return Device{}, "", ErrNotFound
	}

	deviceID := randomHex(8)
	token := randomHex(32)

	now := time.Now().UTC().Truncate(time.Second)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Device{}, "", err
	}
	defer tx.Rollback()

	// 有効な移行セッションの旧端末から
	// 所属ユーザーを取得する。
	var userID string

	err = tx.QueryRowContext(
		ctx,
		`SELECT od.user_id
		 FROM migration_sessions ms
		 JOIN devices od
		   ON od.id = ms.old_device_id
		 WHERE ms.id = ?
		   AND ms.status = 'claimed'
		   AND ms.expires_at > ?
		   AND ms.new_device_id IS NULL
		   AND od.status = 'active'`,
		sessionID,
		now.Unix(),
	).Scan(&userID)

	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, "", ErrNotFound
	}
	if err != nil {
		return Device{}, "", err
	}

	device := Device{
		ID:                 deviceID,
		UserID:             userID,
		Name:               name,
		PublicKey:          publicKey,
		PublicKeyUpdatedAt: now,
		Status:             "pending",
		CreatedAt:          now,
	}

	// pending 状態で端末を登録する。
	_, err = tx.ExecContext(
		ctx,
		`INSERT INTO devices (
			id,
			user_id,
			name,
			public_key,
			public_key_updated_at,
			token_hash,
			status,
			created_at
		)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
		device.ID,
		device.UserID,
		device.Name,
		device.PublicKey,
		device.PublicKeyUpdatedAt.Unix(),
		hashToken(token),
		device.Status,
		device.CreatedAt.Unix(),
	)

	if err != nil {
		return Device{}, "", err
	}

	// 移行セッションに新端末を紐付ける。
	// 既に紐付け済みなら更新しない。
	result, err := tx.ExecContext(
		ctx,
		`UPDATE migration_sessions
		 SET new_device_id = ?
		 WHERE id = ?
		   AND status = 'claimed'
		   AND expires_at > ?
		   AND new_device_id IS NULL
		   AND EXISTS (
		       SELECT 1
		       FROM devices
		       WHERE id = migration_sessions.old_device_id
		         AND status = 'active'
		   )`,
		device.ID,
		sessionID,
		now.Unix(),
	)

	if err != nil {
		return Device{}, "", err
	}

	rows, err := result.RowsAffected()
	if err != nil {
		return Device{}, "", err
	}

	if rows != 1 {
		// トランザクション全体をロールバックする。
		// pending端末も残さない。
		return Device{}, "", ErrNotFound
	}

	if err := tx.Commit(); err != nil {
		return Device{}, "", err
	}

	return device, token, nil
}
