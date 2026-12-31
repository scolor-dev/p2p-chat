package com.p2pchat.app.data.migration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * 旧端末Cleanupの進行段階。
 *
 * この状態だけで実データ削除を許可してはいけない。
 *
 * 削除処理は各段階の安全確認後に実行する。
 */
enum class MigrationCleanupStage {
    VERIFIED,
    CLEANUP_STARTED,
    ROOM_CLEARED,
    KEY_CLEARED,
    IDENTITY_CLEARED,
    COMPLETED
}

/**
 * 永続保存するCleanup進行情報。
 */
data class MigrationCleanupProgress(
    val sessionId: String,
    val oldDeviceId: String,
    val stage: MigrationCleanupStage
)

/**
 * Cleanupの進行状態をDataStoreに保存する。
 *
 * このクラス自身は以下を削除しない。
 *
 * - Room
 * - 正式identity
 * - Keystore秘密鍵
 * - CleanupToken
 */
class MigrationCleanupProgressStore(
    private val dataStore: DataStore<Preferences>
) {

    val progress: Flow<MigrationCleanupProgress?> =
        dataStore.data.map { prefs ->

            val sessionId = prefs[SESSION_ID]
            val oldDeviceId = prefs[OLD_DEVICE_ID]
            val stageName = prefs[STAGE]

            if (
                sessionId == null &&
                oldDeviceId == null &&
                stageName == null
            ) {
                return@map null
            }

            check(
                !sessionId.isNullOrBlank() &&
                        !oldDeviceId.isNullOrBlank() &&
                        !stageName.isNullOrBlank()
            ) {
                "Cleanup進行状態が不完全です"
            }

            val stage = MigrationCleanupStage.valueOf(
                stageName
            )

            MigrationCleanupProgress(
                sessionId = sessionId,
                oldDeviceId = oldDeviceId,
                stage = stage
            )
        }

    /**
     * Cleanup進行状態を保存する。
     *
     * - 別セッションへの上書き禁止
     * - 段階の逆戻り禁止
     * - 段階の飛び越し禁止
     * - 同じ状態の再保存は許可
     *
     * 進行段階は名前で永続保存するため、
     * enumの追加によって既存の保存値は変わらない。
     *
     * ただし、旧バージョンでIDENTITY_CLEAREDまで
     * 到達した状態については、KEY_CLEAREDを
     * 実行済みとはみなさない。
     */
    suspend fun save(
        newProgress: MigrationCleanupProgress
    ) {
        require(
            newProgress.sessionId.isNotBlank() &&
                    newProgress.oldDeviceId.isNotBlank()
        ) {
            "Cleanup進行情報が不正です"
        }

        dataStore.edit { prefs ->

            val existingSessionId = prefs[SESSION_ID]
            val existingOldDeviceId = prefs[OLD_DEVICE_ID]
            val existingStageName = prefs[STAGE]

            val hasExisting = listOf(
                existingSessionId,
                existingOldDeviceId,
                existingStageName
            ).any { it != null }

            if (hasExisting) {

                check(
                    existingSessionId == newProgress.sessionId &&
                            existingOldDeviceId == newProgress.oldDeviceId
                ) {
                    "別のCleanupセッションが進行中です"
                }

                val existingStage =
                    MigrationCleanupStage.valueOf(
                        checkNotNull(existingStageName) {
                            "Cleanup進行段階がありません"
                        }
                    )

                check(
                    newProgress.stage == existingStage ||
                            isAllowedNextStage(
                                existingStage,
                                newProgress.stage
                            )
                ) {
                    "Cleanup進行段階の変更が不正です"
                }

            } else {

                check(
                    newProgress.stage ==
                            MigrationCleanupStage.VERIFIED
                ) {
                    "CleanupはVERIFIEDから開始してください"
                }
            }

            prefs[SESSION_ID] = newProgress.sessionId
            prefs[OLD_DEVICE_ID] = newProgress.oldDeviceId
            prefs[STAGE] = newProgress.stage.name
        }
    }

    /**
     * 許可された次の段階か確認する。
     *
     * 削除順序を明示して、
     * 意図しない段階の飛び越しを防止する。
     */
    private fun isAllowedNextStage(
        current: MigrationCleanupStage,
        next: MigrationCleanupStage
    ): Boolean {

        return when (current) {

            MigrationCleanupStage.VERIFIED ->
                next == MigrationCleanupStage.CLEANUP_STARTED

            MigrationCleanupStage.CLEANUP_STARTED ->
                next == MigrationCleanupStage.ROOM_CLEARED

            MigrationCleanupStage.ROOM_CLEARED ->
                next == MigrationCleanupStage.KEY_CLEARED

            MigrationCleanupStage.KEY_CLEARED ->
                next == MigrationCleanupStage.IDENTITY_CLEARED

            MigrationCleanupStage.IDENTITY_CLEARED ->
                next == MigrationCleanupStage.COMPLETED

            MigrationCleanupStage.COMPLETED ->
                false
        }
    }

    companion object {

        const val FILE_NAME = "migration_cleanup_progress"

        private val SESSION_ID =
            stringPreferencesKey("cleanup_progress_session_id")

        private val OLD_DEVICE_ID =
            stringPreferencesKey("cleanup_progress_old_device_id")

        private val STAGE =
            stringPreferencesKey("cleanup_progress_stage")
    }
}
