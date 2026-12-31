package com.p2pchat.app.data.migration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

/**
 * 機種変更の進行状態をDataStoreに保存する。
 *
 * アプリ再起動後に移行状態を確認するために使用する。
 * 認証トークンや移行用secretは保存しない。
 */
class MigrationStateStore(
    private val dataStore: DataStore<Preferences>
) {

    /**
     * 保存済みの移行状態。
     *
     * 保存されていない場合はnullを返す。
     */
    val state: Flow<MigrationState?> = dataStore.data
        .catch { e ->
            if (e is IOException) {
                emit(emptyPreferences())
            } else {
                throw e
            }
        }
        .map { prefs ->

            val sessionId = prefs[SESSION_ID]
                ?: return@map null

            val stageName = prefs[STAGE]
                ?: return@map null

            val updatedAt = prefs[UPDATED_AT]
                ?: return@map null

            val stage = MigrationStage.entries
                .firstOrNull { it.name == stageName }
                ?: return@map null

            MigrationState(
                sessionId = sessionId,
                stage = stage,
                newDeviceId = prefs[NEW_DEVICE_ID],
                updatedAt = updatedAt
            )
        }

    /**
     * 機種変更の進行状態を保存する。
     *
     * すべての情報を1回の書き込みで保存する。
     */
    suspend fun save(state: MigrationState) {

        require(state.sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        require(state.updatedAt > 0L) {
            "移行状態の更新日時が不正です"
        }

        require(
            state.newDeviceId == null ||
                    state.newDeviceId.isNotBlank()
        ) {
            "新端末IDが不正です"
        }

        // 正式登録以降は新端末IDが必要
        require(
            state.stage == MigrationStage.DATA_SAVED ||
                    !state.newDeviceId.isNullOrBlank()
        ) {
            "正式登録後の新端末IDがありません"
        }

        dataStore.edit { prefs ->

            val existingSessionId = prefs[SESSION_ID]
            val existingStageName = prefs[STAGE]
            val existingDeviceId = prefs[NEW_DEVICE_ID]

            // 異なる移行セッションによる上書きを防ぐ
            if (existingSessionId != null) {
                check(existingSessionId == state.sessionId) {
                    "別の移行セッションが保存されています"
                }

                val existingStage = MigrationStage.entries
                    .firstOrNull { it.name == existingStageName }

                check(existingStage != null) {
                    "保存済みの移行段階が不正です"
                }

                // 移行段階の巻き戻りを防ぐ
                check(state.stage.ordinal >= existingStage.ordinal) {
                    "移行状態を以前の段階に戻すことはできません"
                }

                // 登録済みの新端末IDを変更しない
                if (existingDeviceId != null) {
                    check(existingDeviceId == state.newDeviceId) {
                        "登録済みの新端末IDと一致しません"
                    }
                }
            }

            prefs[SESSION_ID] = state.sessionId
            prefs[STAGE] = state.stage.name
            prefs[UPDATED_AT] = state.updatedAt

            if (state.newDeviceId != null) {
                prefs[NEW_DEVICE_ID] = state.newDeviceId
            } else {
                prefs.remove(NEW_DEVICE_ID)
            }
        }
    }

    /**
     * 保存済みの移行状態を削除する。
     *
     * 端末の認証情報やRoomのデータは削除しない。
     */
    suspend fun clear() {

        dataStore.edit { prefs ->

            prefs.remove(SESSION_ID)
            prefs.remove(STAGE)
            prefs.remove(NEW_DEVICE_ID)
            prefs.remove(UPDATED_AT)
        }
    }

    companion object {

        const val FILE_NAME = "migration_state"

        private val SESSION_ID =
            stringPreferencesKey("session_id")

        private val STAGE =
            stringPreferencesKey("stage")

        private val NEW_DEVICE_ID =
            stringPreferencesKey("new_device_id")

        private val UPDATED_AT =
            longPreferencesKey("updated_at")
    }
}