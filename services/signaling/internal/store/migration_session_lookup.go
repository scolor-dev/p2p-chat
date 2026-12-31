package store

import (
	"context"
	"database/sql"
	"errors"
)

// GetMigrationSessionOldDeviceID は移行セッションの
// 所有者である旧端末IDを取得する。
//
// 移行が進行中で、旧端末がactiveの場合だけ取得できる。
func (s *Store) GetMigrationSessionOldDeviceID(
	ctx context.Context,
	sessionID string,
) (string, error) {

	if sessionID == "" {
		return "", ErrNotFound
	}

	var oldDeviceID string

	err := s.db.QueryRowContext(
		ctx,
		`SELECT ms.old_device_id
		 FROM migration_sessions ms
		 JOIN devices od
		   ON od.id = ms.old_device_id
		 WHERE ms.id = ?
		   AND ms.status = 'claimed'
		   AND ms.expires_at > unixepoch()
		   AND od.status = 'active'`,
		sessionID,
	).Scan(&oldDeviceID)

	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}

	if err != nil {
		return "", err
	}

	return oldDeviceID, nil
}

// GetCompletedMigrationOldDeviceID は、
// 正式に完了した移行セッションから旧端末IDを取得する。
//
// 移行完了後の旧端末WebSocket切断に使用する。
//
// 次の条件をすべて満たす場合だけ取得する。
//
// ・移行セッションがcompleted
// ・指定された新端末IDがセッションと一致
// ・旧端末がrevoked
// ・新端末がactive
// ・新旧端末が同じユーザーに所属
// ・新旧端末が異なる
// ・新端末がセッション作成以降に登録されている
//
// DBの状態は変更しない。
func (s *Store) GetCompletedMigrationOldDeviceID(
	ctx context.Context,
	sessionID string,
	newDeviceID string,
) (string, error) {

	if sessionID == "" || newDeviceID == "" {
		return "", ErrNotFound
	}

	var oldDeviceID string

	err := s.db.QueryRowContext(
		ctx,
		`SELECT ms.old_device_id
		 FROM migration_sessions ms
		 JOIN devices od
		   ON od.id = ms.old_device_id
		 JOIN devices nd
		   ON nd.id = ms.new_device_id
		 WHERE ms.id = ?
		   AND ms.status = 'completed'
		   AND ms.new_device_id = ?
		   AND od.status = 'revoked'
		   AND nd.status = 'active'
		   AND nd.user_id = od.user_id
		   AND nd.id != od.id
		   AND nd.created_at >= ms.created_at`,
		sessionID,
		newDeviceID,
	).Scan(&oldDeviceID)

	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}

	if err != nil {
		return "", err
	}

	return oldDeviceID, nil
}
