// Package store は SQLite による端末と公開鍵の永続化を担当する。
package store

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"
)

var ErrNotFound = errors.New("not found")

const schema = `
CREATE TABLE IF NOT EXISTS users (
    id TEXT PRIMARY KEY,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    name TEXT NOT NULL,
    public_key TEXT NOT NULL,
    public_key_updated_at INTEGER NOT NULL,
    token_hash TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'active',
    created_at INTEGER NOT NULL,

    FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_devices_token
ON devices(token_hash);

CREATE INDEX IF NOT EXISTS idx_devices_users
ON devices(user_id);

CREATE TABLE IF NOT EXISTS migration_sessions (
    id TEXT PRIMARY KEY,
    old_device_id TEXT NOT NULL,
    new_device_id TEXT,
    secret_hash TEXT NOT NULL,
    cleanup_token_hash TEXT,
    cleanup_token_expires_at INTEGER,
    status TEXT NOT NULL DEFAULT 'waiting',
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,

    FOREIGN KEY (old_device_id) REFERENCES devices(id)
);

CREATE INDEX IF NOT EXISTS idx_migration_old_device
ON migration_sessions(old_device_id);

CREATE TABLE IF NOT EXISTS migration_claims (
    session_id TEXT PRIMARY KEY,
    token_hash TEXT NOT NULL UNIQUE,
    expires_at INTEGER NOT NULL,

    FOREIGN KEY (session_id)
        REFERENCES migration_sessions(id)
);
`

type User struct {
	ID        string
	CreatedAt time.Time
}

type Device struct {
	ID                 string
	UserID             string
	Name               string
	PublicKey          string
	PublicKeyUpdatedAt time.Time
	Status             string
	CreatedAt          time.Time
}

type MigrationSession struct {
	ID          string
	OldDeviceID string
	NewDeviceID string
	Status      string
	CreatedAt   time.Time
	ExpiresAt   time.Time
}

type Store struct {
	db *sql.DB
}

// Open は path の SQLite ファイルを開き（なければ作り）、スキーマを適用する。
func Open(path string) (*Store, error) {
	if path != ":memory:" {
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			return nil, err
		}
	}

	q := url.Values{}
	q.Add("_pragma", "busy_timeout(5000)")
	q.Add("_pragma", "journal_mode(WAL)")
	q.Add("_pragma", "foreign_keys(1)")

	db, err := sql.Open("sqlite", "file:"+path+"?"+q.Encode())
	if err != nil {
		return nil, err
	}

	// SQLite は書き込みが直列なので、接続を1本にする。
	db.SetMaxOpenConns(1)

	if _, err := db.Exec(schema); err != nil {
		db.Close()
		return nil, fmt.Errorf("apply schema: %w", err)
	}

	// 既存DBのカラムを確認する。
	rows, err := db.Query(`PRAGMA table_info(migration_sessions)`)
	if err != nil {
		db.Close()
		return nil, err
	}

	columns := make(map[string]bool)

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
			rows.Close()
			db.Close()
			return nil, err
		}

		columns[name] = true
	}

	if err := rows.Err(); err != nil {
		rows.Close()
		db.Close()
		return nil, err
	}

	rows.Close()

	// 既存DBへのカラム追加をトランザクションで実行する。
	tx, err := db.Begin()
	if err != nil {
		db.Close()
		return nil, err
	}
	defer tx.Rollback()

	migrations := []struct {
		name string
		sql  string
	}{
		{
			name: "new_device_id",
			sql:  `ALTER TABLE migration_sessions ADD COLUMN new_device_id TEXT`,
		},
		{
			name: "cleanup_token_hash",
			sql:  `ALTER TABLE migration_sessions ADD COLUMN cleanup_token_hash TEXT`,
		},
		{
			name: "cleanup_token_expires_at",
			sql:  `ALTER TABLE migration_sessions ADD COLUMN cleanup_token_expires_at INTEGER`,
		},
	}

	for _, migration := range migrations {
		if columns[migration.name] {
			continue
		}

		if _, err := tx.Exec(migration.sql); err != nil {
			db.Close()
			return nil, fmt.Errorf(
				"migrate migration_sessions (%s): %w",
				migration.name,
				err,
			)
		}
	}

	if err := tx.Commit(); err != nil {
		db.Close()
		return nil, fmt.Errorf("commit migration schema: %w", err)
	}

	return &Store{db: db}, nil
}

func (s *Store) Close() error {
	return s.db.Close()
}

// CreateUserWithDevice は新規ユーザーと最初の端末を登録し、認証トークンを返す。
// トークンは再取得できない。
func (s *Store) CreateUserWithDevice(
	ctx context.Context,
	name, publicKey string,
) (User, Device, string, error) {

	userID, deviceID, token := randomHex(8), randomHex(8), randomHex(32)
	now := time.Now().Truncate(time.Second)

	u := User{
		ID:        userID,
		CreatedAt: now,
	}

	d := Device{
		ID:                 deviceID,
		UserID:             u.ID,
		Name:               name,
		PublicKey:          publicKey,
		PublicKeyUpdatedAt: now,
		Status:             "active",
		CreatedAt:          now,
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return User{}, Device{}, "", err
	}
	defer tx.Rollback()

	_, err = tx.ExecContext(ctx,
		`INSERT INTO users (id, created_at)
         VALUES (?, ?)`,
		u.ID,
		u.CreatedAt.Unix(),
	)
	if err != nil {
		return User{}, Device{}, "", err
	}

	_, err = tx.ExecContext(ctx,
		`INSERT INTO devices (
            id,
            user_id,
            name,
            public_key,
            public_key_updated_at,
            token_hash,
            created_at
        )
         VALUES (?, ?, ?, ?, ?, ?, ?)`,
		d.ID,
		d.UserID,
		d.Name,
		d.PublicKey,
		d.PublicKeyUpdatedAt.Unix(),
		hashToken(token),
		d.CreatedAt.Unix(),
	)
	if err != nil {
		return User{}, Device{}, "", err
	}

	if err := tx.Commit(); err != nil {
		return User{}, Device{}, "", err
	}

	return u, d, token, nil
}

// AddDeviceToUser は既存ユーザーに端末を追加する。
func (s *Store) AddDeviceToUser(
	ctx context.Context,
	userID, name, publicKey string,
) (Device, string, error) {

	deviceID, token := randomHex(8), randomHex(32)
	now := time.Now().Truncate(time.Second)

	d := Device{
		ID:                 deviceID,
		UserID:             userID,
		Name:               name,
		PublicKey:          publicKey,
		PublicKeyUpdatedAt: now,
		Status:             "active",
		CreatedAt:          now,
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Device{}, "", err
	}
	defer tx.Rollback()

	_, err = tx.ExecContext(ctx,
		`INSERT INTO devices (
            id,
            user_id,
            name,
            public_key,
            public_key_updated_at,
            token_hash,
            created_at
        )
         VALUES (?, ?, ?, ?, ?, ?, ?)`,
		d.ID,
		d.UserID,
		d.Name,
		d.PublicKey,
		d.PublicKeyUpdatedAt.Unix(),
		hashToken(token),
		d.CreatedAt.Unix(),
	)
	if err != nil {
		return Device{}, "", err
	}

	if err := tx.Commit(); err != nil {
		return Device{}, "", err
	}

	return d, token, nil
}

func (s *Store) GetDevice(
	ctx context.Context,
	id string,
) (Device, error) {

	var d Device
	var publicKeyUpdatedAt int64
	var created int64

	err := s.db.QueryRowContext(ctx,
		`SELECT
            id,
            user_id,
            name,
            public_key,
            public_key_updated_at,
            status,
            created_at
         FROM devices
         WHERE id = ?`,
		id,
	).Scan(
		&d.ID,
		&d.UserID,
		&d.Name,
		&d.PublicKey,
		&publicKeyUpdatedAt,
		&d.Status,
		&created,
	)

	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, ErrNotFound
	}
	if err != nil {
		return Device{}, err
	}

	d.PublicKeyUpdatedAt = time.Unix(publicKeyUpdatedAt, 0)
	d.CreatedAt = time.Unix(created, 0)

	return d, nil
}

// AuthenticateDevice はトークンに対応する端末IDを返す。
func (s *Store) AuthenticateDevice(
	ctx context.Context,
	token string,
) (string, error) {

	var id string

	err := s.db.QueryRowContext(ctx,
		`SELECT id
         FROM devices
         WHERE token_hash = ?
           AND status = 'active'`,
		hashToken(token),
	).Scan(&id)

	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}

	return id, err
}

// RevokeDevice は指定された端末を失効させる。
func (s *Store) RevokeDevice(
	ctx context.Context,
	deviceID string,
) error {

	result, err := s.db.ExecContext(ctx,
		`UPDATE devices
         SET status = 'revoked'
         WHERE id = ?
           AND status = 'active'`,
		deviceID,
	)
	if err != nil {
		return err
	}

	rows, err := result.RowsAffected()
	if err != nil {
		return err
	}

	if rows == 0 {
		return ErrNotFound
	}

	return nil
}

// GetActiveDevicesByUserID は指定ユーザーの有効な端末を取得する。
func (s *Store) GetActiveDevicesByUserID(
	ctx context.Context,
	userID string,
) ([]Device, error) {

	rows, err := s.db.QueryContext(ctx,
		`SELECT
            id,
            user_id,
            name,
            public_key,
            public_key_updated_at,
            status,
            created_at
         FROM devices
         WHERE user_id = ?
           AND status = 'active'
         ORDER BY created_at, id`,
		userID,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	devices := []Device{}

	for rows.Next() {
		var d Device
		var updatedAt int64
		var createdAt int64

		err := rows.Scan(
			&d.ID,
			&d.UserID,
			&d.Name,
			&d.PublicKey,
			&updatedAt,
			&d.Status,
			&createdAt,
		)
		if err != nil {
			return nil, err
		}

		d.PublicKeyUpdatedAt = time.Unix(updatedAt, 0)
		d.CreatedAt = time.Unix(createdAt, 0)

		devices = append(devices, d)
	}

	if err := rows.Err(); err != nil {
		return nil, err
	}

	return devices, nil
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func hashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

// CreateMigrationSession は旧端末の移行セッションを作成する。
// secret は生成時にだけ返し、DBにはハッシュ値を保存する。
func (s *Store) CreateMigrationSession(
	ctx context.Context,
	oldDeviceID string,
) (MigrationSession, string, error) {

	oldDevice, err := s.GetDevice(ctx, oldDeviceID)
	if err != nil {
		return MigrationSession{}, "", err
	}

	if oldDevice.Status != "active" {
		return MigrationSession{}, "", ErrNotFound
	}

	sessionID := randomHex(16)
	secret := randomHex(32)

	now := time.Now().UTC().Truncate(time.Second)

	session := MigrationSession{
		ID:          sessionID,
		OldDeviceID: oldDeviceID,
		Status:      "waiting",
		CreatedAt:   now,
		ExpiresAt:   now.Add(5 * time.Minute),
	}

	_, err = s.db.ExecContext(
		ctx,
		`INSERT INTO migration_sessions (
            id,
            old_device_id,
            secret_hash,
            status,
            created_at,
            expires_at
        ) VALUES (?, ?, ?, ?, ?, ?)`,
		session.ID,
		session.OldDeviceID,
		hashToken(secret),
		session.Status,
		session.CreatedAt.Unix(),
		session.ExpiresAt.Unix(),
	)

	if err != nil {
		return MigrationSession{}, "", err
	}

	return session, secret, nil
}

// ClaimMigrationSession は移行セッションの認証を行い、
// 一度だけ利用できる移行専用トークンを発行する。
func (s *Store) ClaimMigrationSession(
	ctx context.Context,
	sessionID string,
	secret string,
) (string, string, error) {

	if sessionID == "" || secret == "" {
		return "", "", ErrNotFound
	}

	now := time.Now().Unix()
	token := randomHex(32)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return "", "", err
	}
	defer tx.Rollback()

	var oldDeviceID string

	err = tx.QueryRowContext(
		ctx,
		`UPDATE migration_sessions
         SET status = 'claimed',
             expires_at = ?
         WHERE id = ?
           AND secret_hash = ?
           AND status = 'waiting'
           AND expires_at > ?
           AND EXISTS (
               SELECT 1 FROM devices
               WHERE devices.id = migration_sessions.old_device_id
                 AND devices.status = 'active'
           )
         RETURNING old_device_id`,
		now+int64((30*time.Minute)/time.Second),
		sessionID,
		hashToken(secret),
		now,
	).Scan(&oldDeviceID)

	if errors.Is(err, sql.ErrNoRows) {
		return "", "", ErrNotFound
	}
	if err != nil {
		return "", "", err
	}

	_, err = tx.ExecContext(
		ctx,
		`INSERT INTO migration_claims (
            session_id,
            token_hash,
            expires_at
        )
        VALUES (?, ?, ?)`,
		sessionID,
		hashToken(token),
		now+300,
	)

	if err != nil {
		return "", "", err
	}

	if err := tx.Commit(); err != nil {
		return "", "", err
	}

	return oldDeviceID, token, nil
}

// AuthenticateMigrationToken は移行専用トークンを検証する。
// 認証成功時はセッションIDと接続先の旧端末IDを返す。
func (s *Store) AuthenticateMigrationToken(
	ctx context.Context,
	token string,
) (string, string, error) {

	if token == "" {
		return "", "", ErrNotFound
	}

	var sessionID string
	var oldDeviceID string

	now := time.Now().Unix()

	err := s.db.QueryRowContext(
		ctx,
		`SELECT
            ms.id,
            ms.old_device_id
         FROM migration_claims mc
         JOIN migration_sessions ms
           ON mc.session_id = ms.id
         JOIN devices d
           ON ms.old_device_id = d.id
         WHERE mc.token_hash = ?
           AND mc.expires_at > ?
           AND ms.expires_at > ?
           AND ms.status = 'claimed'
           AND d.status = 'active'`,
		hashToken(token),
		now,
		now,
	).Scan(&sessionID, &oldDeviceID)

	if errors.Is(err, sql.ErrNoRows) {
		return "", "", ErrNotFound
	}
	if err != nil {
		return "", "", err
	}

	return sessionID, oldDeviceID, nil
}

// CompleteMigration は移行セッションを完了し、旧端末を失効させる。
// newDeviceID は認証済みの新端末IDを渡すこと。
func (s *Store) CompleteMigration(
	ctx context.Context,
	sessionID string,
	newDeviceID string,
) error {

	if sessionID == "" || newDeviceID == "" {
		return ErrNotFound
	}

	now := time.Now().Unix()

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	var completedSessionID string

	err = tx.QueryRowContext(
		ctx,
		`SELECT ms.id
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
	).Scan(&completedSessionID)

	if err == nil {
		return nil
	}

	if !errors.Is(err, sql.ErrNoRows) {
		return err
	}

	var oldDeviceID string

	err = tx.QueryRowContext(
		ctx,
		`SELECT ms.old_device_id
         FROM migration_sessions ms
         JOIN devices od
           ON ms.old_device_id = od.id
         JOIN devices nd
           ON nd.user_id = od.user_id
         WHERE ms.id = ?
           AND ms.status = 'claimed'
           AND ms.expires_at > ?
           AND od.status = 'active'
           AND nd.id = ?
           AND ms.new_device_id = nd.id
           AND nd.status = 'active'
           AND nd.id != od.id
           AND nd.created_at >= ms.created_at`,
		sessionID,
		now,
		newDeviceID,
	).Scan(&oldDeviceID)

	if errors.Is(err, sql.ErrNoRows) {
		return ErrNotFound
	}
	if err != nil {
		return err
	}

	result, err := tx.ExecContext(
		ctx,
		`UPDATE devices
         SET status = 'revoked'
         WHERE id = ?
           AND status = 'active'`,
		oldDeviceID,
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

	result, err = tx.ExecContext(
		ctx,
		`UPDATE migration_sessions
         SET status = 'completed'
         WHERE id = ?
           AND status = 'claimed'
           AND expires_at > ?`,
		sessionID,
		now,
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

// ApproveMigrationDevice は旧端末が新端末を移行先として承認する。
func (s *Store) ApproveMigrationDevice(
	ctx context.Context,
	sessionID string,
	oldDeviceID string,
	newDeviceID string,
) error {

	if sessionID == "" || oldDeviceID == "" || newDeviceID == "" {
		return ErrNotFound
	}

	now := time.Now().Unix()

	result, err := s.db.ExecContext(
		ctx,
		`UPDATE migration_sessions
         SET new_device_id = ?
         WHERE id = ?
           AND old_device_id = ?
           AND status = 'claimed'
           AND expires_at > ?
           AND new_device_id IS NULL
           AND EXISTS (
               SELECT 1
               FROM devices od
               JOIN devices nd
                 ON nd.user_id = od.user_id
               WHERE od.id = migration_sessions.old_device_id
                 AND od.status = 'active'
                 AND nd.id = ?
                 AND nd.id != od.id
                 AND nd.status = 'active'
                 AND nd.created_at >= migration_sessions.created_at
           )`,
		newDeviceID,
		sessionID,
		oldDeviceID,
		now,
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

	return nil
}

// IssueMigrationCleanupToken は旧端末専用の
// 移行完了確認トークンを発行する。
//
// 移行セッションを作成した旧端末だけを対象とする。
// トークンの平文はDBに保存しない。
//
// このトークンは移行完了状態の照会専用であり、
// 端末認証や移行完了操作には使用しない。
func (s *Store) IssueMigrationCleanupToken(
	ctx context.Context,
	sessionID string,
	oldDeviceID string,
) (string, error) {

	if sessionID == "" || oldDeviceID == "" {
		return "", ErrNotFound
	}

	// 256ビットのランダムなトークンを生成する。
	token := randomHex(32)

	// 旧端末が後から再起動しても確認できるようにする。
	expiresAt := time.Now().Add(30 * 24 * time.Hour).Unix()

	// セッション所有者と端末状態を照合して保存する。
	//
	// waiting状態で、旧端末がactiveの場合だけ発行する。
	// 既存のトークンを上書きしない。
	result, err := s.db.ExecContext(
		ctx,
		`UPDATE migration_sessions
		 SET cleanup_token_hash = ?,
		     cleanup_token_expires_at = ?
		 WHERE id = ?
		   AND old_device_id = ?
		   AND status = 'waiting'
		   AND expires_at > unixepoch()
		   AND cleanup_token_hash IS NULL
		   AND EXISTS (
		       SELECT 1
		       FROM devices
		       WHERE devices.id = migration_sessions.old_device_id
		         AND devices.status = 'active'
		   )`,
		hashToken(token),
		expiresAt,
		sessionID,
		oldDeviceID,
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

	return token, nil
}

// CheckMigrationCleanupCompletion は、旧端末専用の
// 完了確認トークンを使用して正式な移行完了を確認する。
//
// 戻り値:
//
//	true  : 正式移行完了と旧端末失効を確認できた
//	false : 正当なセッションだが、まだ移行が完了していない
//	error : 認証情報が不正、期限切れ、またはDBエラー
//
// このメソッドは読み取り専用。
// 端末状態や移行セッションを変更しない。
func (s *Store) CheckMigrationCleanupCompletion(
	ctx context.Context,
	sessionID string,
	oldDeviceID string,
	cleanupToken string,
) (bool, error) {

	if sessionID == "" ||
		oldDeviceID == "" ||
		cleanupToken == "" {
		return false, ErrNotFound
	}

	now := time.Now().Unix()

	var sessionStatus string
	var oldDeviceStatus string
	var newDeviceStatus sql.NullString
	var oldUserID string
	var newUserID sql.NullString
	var newDeviceID sql.NullString
	var newDeviceCreatedAt sql.NullInt64
	var sessionCreatedAt int64

	// CleanupTokenのハッシュと期限を検証する。
	//
	// 旧端末がrevokedになっていても照会できるようにする。
	// ただし通常の端末認証には使用しない。
	err := s.db.QueryRowContext(
		ctx,
		`SELECT
			ms.status,
			od.status,
			nd.status,
			od.user_id,
			nd.user_id,
			ms.new_device_id,
			nd.created_at,
			ms.created_at
		 FROM migration_sessions ms
		 JOIN devices od
		   ON od.id = ms.old_device_id
		 LEFT JOIN devices nd
		   ON nd.id = ms.new_device_id
		 WHERE ms.id = ?
		   AND ms.old_device_id = ?
		   AND ms.cleanup_token_hash = ?
		   AND ms.cleanup_token_expires_at > ?`,
		sessionID,
		oldDeviceID,
		hashToken(cleanupToken),
		now,
	).Scan(
		&sessionStatus,
		&oldDeviceStatus,
		&newDeviceStatus,
		&oldUserID,
		&newUserID,
		&newDeviceID,
		&newDeviceCreatedAt,
		&sessionCreatedAt,
	)

	if errors.Is(err, sql.ErrNoRows) {
		return false, ErrNotFound
	}

	if err != nil {
		return false, err
	}

	// 中止されたセッションは削除許可の対象外。
	if sessionStatus == "cancelled" {
		return false, ErrNotFound
	}

	// 正式完了前は旧端末のデータを削除しない。
	if sessionStatus == "waiting" ||
		sessionStatus == "claimed" {
		return false, nil
	}

	// 未知の状態や不正な状態は拒否する。
	if sessionStatus != "completed" {
		return false, ErrNotFound
	}

	// 正式完了後は旧端末が失効していること。
	if oldDeviceStatus != "revoked" {
		return false, ErrNotFound
	}

	// 新端末が存在し、activeであること。
	if !newDeviceID.Valid ||
		newDeviceID.String == "" ||
		!newDeviceStatus.Valid ||
		newDeviceStatus.String != "active" {
		return false, ErrNotFound
	}

	// 新旧端末が同じユーザーに所属していること。
	if !newUserID.Valid ||
		newUserID.String != oldUserID {
		return false, ErrNotFound
	}

	// 新旧端末が異なること。
	if newDeviceID.String == oldDeviceID {
		return false, ErrNotFound
	}

	// 新端末がセッション作成以降に登録されていること。
	if !newDeviceCreatedAt.Valid ||
		newDeviceCreatedAt.Int64 < sessionCreatedAt {
		return false, ErrNotFound
	}

	return true, nil
}
