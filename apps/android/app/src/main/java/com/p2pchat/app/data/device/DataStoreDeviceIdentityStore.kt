package com.p2pchat.app.data.device

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.p2pchat.app.data.crypto.AesGcmTokenCipher
import com.p2pchat.app.data.crypto.AndroidKeystoreAesKey
import com.p2pchat.app.data.crypto.TokenCipher
import com.p2pchat.app.data.migration.MigrationIdentityStaging
import com.p2pchat.app.data.migration.StagedMigrationIdentity
import com.p2pchat.app.data.network.MigrationSessionInfo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * DataStore（Preferences）に端末認証情報を保存する。
 *
 * 正式tokenとCleanupTokenはAES-GCMで暗号化する。
 *
 * CleanupTokenには専用のAndroid Keystore鍵を使用する。
 *
 * CleanupTokenと移行完了確認済み状態は、
 * 通常のidentity.clear()では削除しない。
 */
class DataStoreDeviceIdentityStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : DeviceIdentityStore, MigrationIdentityStaging {

    /**
     * CleanupToken専用の暗号化処理。
     */
    private val cleanupCipher: TokenCipher by lazy {
        val key = AndroidKeystoreAesKey(
            alias = CLEANUP_KEY_ALIAS
        )

        AesGcmTokenCipher(key::getOrCreate)
    }

    override val identity: Flow<DeviceIdentity?> = dataStore.data
        .catch { e ->
            if (e is IOException) {
                emit(emptyPreferences())
            } else {
                throw e
            }
        }
        .map { prefs ->
            val deviceId = prefs[DEVICE_ID] ?: return@map null
            val encrypted = prefs[ENCRYPTED_TOKEN] ?: return@map null

            val token = try {
                cipher.decrypt(encrypted)
            } catch (e: Exception) {
                return@map null
            }

            DeviceIdentity(deviceId, token)
        }
        .flowOn(ioDispatcher)

    override suspend fun save(identity: DeviceIdentity) {
        val encrypted = withContext(ioDispatcher) {
            cipher.encrypt(identity.token)
        }

        dataStore.edit { prefs ->
            prefs[DEVICE_ID] = identity.deviceId
            prefs[ENCRYPTED_TOKEN] = encrypted
        }
    }

    /**
     * 正式identityだけを削除する。
     *
     * CleanupTokenと確認済み状態は保持する。
     */
    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(DEVICE_ID)
            prefs.remove(ENCRYPTED_TOKEN)
        }
    }

    /**
     * 旧端末Cleanup専用の正式identity削除。
     *
     * 必ず指定された旧端末IDだけを削除する。
     *
     * DataStoreの同一トランザクション内で
     * 端末IDを照合するため、確認後に別端末へ
     * 変更された場合の誤削除を防止する。
     *
     * 正式identityが既に存在しない場合は、
     * 再試行として正常終了する。
     *
     * ただし、端末IDとtokenの片方だけが
     * 残っている不完全な状態は拒否する。
     *
     * このメソッドは以下を削除しない。
     *
     * - CleanupToken
     * - CleanupVerifiedState
     * - CleanupToken専用Keystore鍵
     * - Roomデータ
     * - 正式Keystore秘密鍵
     *
     * サーバー確認やCleanup進行段階の確認は、
     * 呼び出し元のCoordinatorが担当する。
     */
    suspend fun clearOfficialIdentityForCleanup(
        expectedOldDeviceId: String
    ) {
        require(expectedOldDeviceId.isNotBlank()) {
            "削除対象の旧端末IDがありません"
        }

        dataStore.edit { prefs ->

            val currentDeviceId = prefs[DEVICE_ID]
            val encryptedToken = prefs[ENCRYPTED_TOKEN]

            /*
             * 正式identityが完全に存在しない場合。
             *
             * 削除直後にアプリが終了した場合など、
             * 再試行を安全に許可する。
             */
            if (
                currentDeviceId == null &&
                encryptedToken == null
            ) {
                return@edit
            }

            /*
             * 不完全なidentityは削除しない。
             *
             * 想定外のデータ破損を隠さないため。
             */
            check(
                !currentDeviceId.isNullOrBlank() &&
                        !encryptedToken.isNullOrBlank()
            ) {
                "正式identityの保存状態が不完全です"
            }

            /*
             * 削除対象の旧端末IDと一致することを
             * 同一トランザクション内で確認する。
             */
            check(currentDeviceId == expectedOldDeviceId) {
                "削除対象ではない正式identityが存在します"
            }

            /*
             * 正式identityだけを削除する。
             *
             * CleanupTokenや確認済み状態には触れない。
             */
            prefs.remove(DEVICE_ID)
            prefs.remove(ENCRYPTED_TOKEN)
        }
    }

    /**
     * 旧端末に保存するCleanupToken情報。
     */
    data class CleanupSession(
        val sessionId: String,
        val oldDeviceId: String,
        val cleanupToken: String
    ) {
        override fun toString(): String =
            "CleanupSession(sessionId=$sessionId, oldDeviceId=$oldDeviceId, cleanupToken=***)"
    }

    /**
     * サーバーによる移行完了確認が成功した記録。
     *
     * この状態だけではデータ削除を許可しない。
     */
    data class CleanupVerifiedState(
        val sessionId: String,
        val oldDeviceId: String
    )

    /**
     * 保存済みCleanupTokenを読み出す。
     *
     * 情報が存在しない場合はnull。
     *
     * 不完全な情報や復号失敗は例外にする。
     */
    val cleanupSession: Flow<CleanupSession?> = dataStore.data
        .map { prefs ->

            val sessionId = prefs[CLEANUP_SESSION_ID]
            val oldDeviceId = prefs[CLEANUP_OLD_DEVICE_ID]
            val encrypted = prefs[CLEANUP_ENCRYPTED_TOKEN]

            if (
                sessionId == null &&
                oldDeviceId == null &&
                encrypted == null
            ) {
                return@map null
            }

            check(
                !sessionId.isNullOrBlank() &&
                        !oldDeviceId.isNullOrBlank() &&
                        !encrypted.isNullOrBlank()
            ) {
                "CleanupTokenの保存情報が不完全です"
            }

            val token = cleanupCipher.decrypt(encrypted)

            check(token.isNotBlank()) {
                "CleanupTokenを復元できません"
            }

            CleanupSession(
                sessionId = sessionId,
                oldDeviceId = oldDeviceId,
                cleanupToken = token
            )
        }
        .flowOn(ioDispatcher)

    /**
     * サーバーによる移行完了確認済み状態。
     */
    val cleanupVerifiedState: Flow<CleanupVerifiedState?> =
        dataStore.data
            .map { prefs ->

                val sessionId =
                    prefs[CLEANUP_VERIFIED_SESSION_ID]

                val oldDeviceId =
                    prefs[CLEANUP_VERIFIED_OLD_DEVICE_ID]

                if (
                    sessionId == null &&
                    oldDeviceId == null
                ) {
                    return@map null
                }

                check(
                    !sessionId.isNullOrBlank() &&
                            !oldDeviceId.isNullOrBlank()
                ) {
                    "移行完了確認済み状態が不完全です"
                }

                CleanupVerifiedState(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId
                )
            }

    /**
     * 移行セッション作成直後にCleanupTokenを保存する。
     *
     * 別セッションのCleanupTokenが存在する場合は
     * 上書きしない。
     */
    suspend fun saveCleanupSession(
        session: MigrationSessionInfo
    ) {
        require(
            session.sessionId.isNotBlank() &&
                    session.oldDeviceId.isNotBlank() &&
                    session.cleanupToken.isNotBlank()
        ) {
            "CleanupTokenの保存情報が不正です"
        }

        val existing = cleanupSession.first()

        if (existing != null) {
            check(
                existing.sessionId == session.sessionId &&
                        existing.oldDeviceId == session.oldDeviceId &&
                        existing.cleanupToken == session.cleanupToken
            ) {
                "未解決のCleanupTokenが保存されています"
            }

            return
        }

        val encrypted = withContext(ioDispatcher) {
            cleanupCipher.encrypt(session.cleanupToken)
        }

        dataStore.edit { prefs ->

            check(
                prefs[CLEANUP_SESSION_ID] == null &&
                        prefs[CLEANUP_OLD_DEVICE_ID] == null &&
                        prefs[CLEANUP_ENCRYPTED_TOKEN] == null
            ) {
                "CleanupTokenが既に保存されています"
            }

            check(
                prefs[CLEANUP_VERIFIED_SESSION_ID] == null &&
                        prefs[CLEANUP_VERIFIED_OLD_DEVICE_ID] == null
            ) {
                "移行完了確認済み状態が残っています"
            }

            prefs[CLEANUP_SESSION_ID] = session.sessionId
            prefs[CLEANUP_OLD_DEVICE_ID] = session.oldDeviceId
            prefs[CLEANUP_ENCRYPTED_TOKEN] = encrypted
        }
    }

    /**
     * サーバーで正式移行完了を確認した後、
     * 確認済み状態を永続保存する。
     *
     * 呼び出し側は必ずcompleted=trueを確認すること。
     */
    suspend fun markCleanupVerified(
        sessionId: String,
        oldDeviceId: String
    ) {
        require(
            sessionId.isNotBlank() &&
                    oldDeviceId.isNotBlank()
        ) {
            "移行完了確認情報が不正です"
        }

        val saved = cleanupSession.first()

        check(
            saved != null &&
                    saved.sessionId == sessionId &&
                    saved.oldDeviceId == oldDeviceId
        ) {
            "保存済みCleanupTokenと移行情報が一致しません"
        }

        dataStore.edit { prefs ->

            check(
                prefs[CLEANUP_SESSION_ID] == sessionId &&
                        prefs[CLEANUP_OLD_DEVICE_ID] == oldDeviceId &&
                        !prefs[CLEANUP_ENCRYPTED_TOKEN].isNullOrBlank()
            ) {
                "CleanupTokenの保存情報が変更されています"
            }

            val existingSessionId =
                prefs[CLEANUP_VERIFIED_SESSION_ID]

            val existingOldDeviceId =
                prefs[CLEANUP_VERIFIED_OLD_DEVICE_ID]

            if (
                existingSessionId != null ||
                existingOldDeviceId != null
            ) {
                check(
                    existingSessionId == sessionId &&
                            existingOldDeviceId == oldDeviceId
                ) {
                    "別の移行完了確認済み状態が保存されています"
                }
            }

            prefs[CLEANUP_VERIFIED_SESSION_ID] = sessionId
            prefs[CLEANUP_VERIFIED_OLD_DEVICE_ID] = oldDeviceId
        }
    }

    /**
     * 機種変更中の仮保存情報。
     */
    override val pendingMigrationIdentity:
            Flow<StagedMigrationIdentity?> = dataStore.data
        .catch { e ->
            if (e is IOException) {
                emit(emptyPreferences())
            } else {
                throw e
            }
        }
        .map { prefs ->

            val sessionId =
                prefs[PENDING_SESSION_ID] ?: return@map null

            val deviceId =
                prefs[PENDING_DEVICE_ID] ?: return@map null

            val encrypted =
                prefs[PENDING_ENCRYPTED_TOKEN] ?: return@map null

            val token = try {
                cipher.decrypt(encrypted)
            } catch (e: Exception) {
                return@map null
            }

            StagedMigrationIdentity(
                sessionId = sessionId,
                identity = DeviceIdentity(
                    deviceId = deviceId,
                    token = token
                )
            )
        }
        .flowOn(ioDispatcher)

    /**
     * 新しい認証情報を暗号化して仮保存する。
     */
    override suspend fun stageMigrationIdentity(
        sessionId: String,
        identity: DeviceIdentity
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        require(
            identity.deviceId.isNotBlank() &&
                    identity.token.isNotBlank()
        ) {
            "移行先端末の認証情報が不正です"
        }

        val encrypted = withContext(ioDispatcher) {
            cipher.encrypt(identity.token)
        }

        dataStore.edit { prefs ->

            val existingSessionId =
                prefs[PENDING_SESSION_ID]

            check(
                existingSessionId == null ||
                        existingSessionId == sessionId
            ) {
                "別の移行セッションが仮保存されています"
            }

            val existingDeviceId =
                prefs[PENDING_DEVICE_ID]

            if (existingSessionId == sessionId) {
                check(
                    existingDeviceId == null ||
                            existingDeviceId == identity.deviceId
                ) {
                    "仮保存済みの端末IDが一致しません"
                }
            }

            prefs[PENDING_SESSION_ID] = sessionId
            prefs[PENDING_DEVICE_ID] = identity.deviceId
            prefs[PENDING_ENCRYPTED_TOKEN] = encrypted
        }
    }

    /**
     * 仮保存した認証情報を正式な認証情報へ切り替える。
     */
    override suspend fun commitMigrationIdentity(
        sessionId: String
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        val pending = pendingMigrationIdentity.first()

        check(
            pending != null &&
                    pending.sessionId == sessionId
        ) {
            "有効な仮保存認証情報がありません"
        }

        dataStore.edit { prefs ->

            check(
                prefs[PENDING_SESSION_ID] == sessionId &&
                        prefs[PENDING_DEVICE_ID] == pending.identity.deviceId
            ) {
                "仮保存された移行情報が一致しません"
            }

            val encrypted = checkNotNull(
                prefs[PENDING_ENCRYPTED_TOKEN]
            ) {
                "仮保存された認証トークンがありません"
            }

            prefs[DEVICE_ID] = pending.identity.deviceId
            prefs[ENCRYPTED_TOKEN] = encrypted

            prefs.remove(PENDING_SESSION_ID)
            prefs.remove(PENDING_DEVICE_ID)
            prefs.remove(PENDING_ENCRYPTED_TOKEN)
        }
    }

    /**
     * 指定セッションの仮保存情報だけを削除する。
     */
    override suspend fun discardMigrationIdentity(
        sessionId: String
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        dataStore.edit { prefs ->

            if (prefs[PENDING_SESSION_ID] == sessionId) {
                prefs.remove(PENDING_SESSION_ID)
                prefs.remove(PENDING_DEVICE_ID)
                prefs.remove(PENDING_ENCRYPTED_TOKEN)
            }
        }
    }

    companion object {

        const val FILE_NAME = "device_identity"

        private const val CLEANUP_KEY_ALIAS =
            "p2pchat_migration_cleanup_aes_gcm"

        private val DEVICE_ID =
            stringPreferencesKey("device_id")

        private val ENCRYPTED_TOKEN =
            stringPreferencesKey("encrypted_token")

        private val PENDING_SESSION_ID =
            stringPreferencesKey("migration_pending_session_id")

        private val PENDING_DEVICE_ID =
            stringPreferencesKey("migration_pending_device_id")

        private val PENDING_ENCRYPTED_TOKEN =
            stringPreferencesKey("migration_pending_encrypted_token")

        private val CLEANUP_SESSION_ID =
            stringPreferencesKey("migration_cleanup_session_id")

        private val CLEANUP_OLD_DEVICE_ID =
            stringPreferencesKey("migration_cleanup_old_device_id")

        private val CLEANUP_ENCRYPTED_TOKEN =
            stringPreferencesKey("migration_cleanup_encrypted_token")

        private val CLEANUP_VERIFIED_SESSION_ID =
            stringPreferencesKey("migration_cleanup_verified_session_id")

        private val CLEANUP_VERIFIED_OLD_DEVICE_ID =
            stringPreferencesKey("migration_cleanup_verified_old_device_id")
    }
}