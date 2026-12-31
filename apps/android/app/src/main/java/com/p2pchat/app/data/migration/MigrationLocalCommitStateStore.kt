package com.p2pchat.app.data.migration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * 機種変更時のローカルデータ確定状態。
 *
 * RoomとDataStoreは別々の保存領域なので、
 * 途中終了から復旧できるよう進行状態を記録する。
 */
enum class MigrationLocalCommitStage {

    // 確定処理の準備が完了
    PREPARED,

    // Roomデータの置換を開始
    ROOM_APPLYING,

    // Roomデータの置換が完了
    ROOM_APPLIED,

    // 正式identityへの切り替えが完了
    IDENTITY_COMMITTED
}

/**
 * ローカル確定処理の進行状態。
 *
 * 認証トークンや移行用secretは保存しない。
 *
 * tokenSha256は再起動後のidentity照合に使用する。
 * tokenそのものは保存しない。
 */
data class MigrationLocalCommitState(
    val sessionId: String,
    val newDeviceId: String,
    val stage: MigrationLocalCommitStage,
    val tokenSha256: String? = null
)

/**
 * ローカル確定状態をDataStoreに保存する。
 *
 * 異なるセッションによる上書きや、
 * 移行段階の巻き戻りを防ぐ。
 *
 * Roomデータや正式identityは変更しない。
 */
class MigrationLocalCommitStateStore(
    private val dataStore: DataStore<Preferences>
) {

    companion object {
        const val FILE_NAME = "migration_local_commit"

        private val SESSION_ID =
            stringPreferencesKey("session_id")

        private val NEW_DEVICE_ID =
            stringPreferencesKey("new_device_id")

        private val STAGE =
            stringPreferencesKey("stage")

        private val TOKEN_SHA256 =
            stringPreferencesKey("token_sha256")

        private val SHA256_PATTERN =
            Regex("[0-9a-f]{64}")
    }

    /**
     * 保存済みのローカル確定状態。
     *
     * 状態が存在しない場合はnull。
     *
     * 不完全・不正な状態は例外にする。
     * 不正な状態を未処理として扱わない。
     */
    val state: Flow<MigrationLocalCommitState?> =
        dataStore.data.map { prefs ->

            val sessionId = prefs[SESSION_ID]
            val deviceId = prefs[NEW_DEVICE_ID]
            val stageName = prefs[STAGE]
            val tokenSha256 = prefs[TOKEN_SHA256]

            if (
                sessionId == null &&
                deviceId == null &&
                stageName == null &&
                tokenSha256 == null
            ) {
                return@map null
            }

            check(
                !sessionId.isNullOrBlank() &&
                        !deviceId.isNullOrBlank() &&
                        stageName != null
            ) {
                "ローカル確定状態が不完全です"
            }

            if (tokenSha256 != null) {
                check(SHA256_PATTERN.matches(tokenSha256)) {
                    "保存済みtoken照合値が不正です"
                }
            }

            val stage = MigrationLocalCommitStage.entries
                .firstOrNull { it.name == stageName }
                ?: error("ローカル確定段階が不正です")

            MigrationLocalCommitState(
                sessionId = sessionId,
                newDeviceId = deviceId,
                stage = stage,
                tokenSha256 = tokenSha256
            )
        }

    /**
     * ローカル確定状態を保存する。
     *
     * 同一セッション・同一端末IDのみ更新できる。
     * 移行段階の巻き戻りは禁止する。
     *
     * 一度記録したtoken照合値は変更・削除できない。
     */
    suspend fun save(
        state: MigrationLocalCommitState
    ) {
        require(state.sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        require(state.newDeviceId.isNotBlank()) {
            "新端末IDがありません"
        }

        if (state.tokenSha256 != null) {
            require(SHA256_PATTERN.matches(state.tokenSha256)) {
                "token照合値が不正です"
            }
        }

        dataStore.edit { prefs ->

            val existingSessionId = prefs[SESSION_ID]
            val existingDeviceId = prefs[NEW_DEVICE_ID]
            val existingStageName = prefs[STAGE]
            val existingTokenSha256 = prefs[TOKEN_SHA256]

            val hasExistingState =
                existingSessionId != null ||
                        existingDeviceId != null ||
                        existingStageName != null ||
                        existingTokenSha256 != null

            if (hasExistingState) {

                check(
                    !existingSessionId.isNullOrBlank() &&
                            !existingDeviceId.isNullOrBlank() &&
                            existingStageName != null
                ) {
                    "保存済みのローカル確定状態が不完全です"
                }

                check(existingSessionId == state.sessionId) {
                    "別の移行セッションが保存されています"
                }

                check(existingDeviceId == state.newDeviceId) {
                    "登録済みの新端末IDと一致しません"
                }

                val existingStage =
                    MigrationLocalCommitStage.entries
                        .firstOrNull {
                            it.name == existingStageName
                        }
                        ?: error(
                            "保存済みのローカル確定段階が不正です"
                        )

                check(
                    state.stage.ordinal >= existingStage.ordinal
                ) {
                    "ローカル確定段階を巻き戻すことはできません"
                }

                // 一度保存した照合値を変更・削除させない
                if (existingTokenSha256 != null) {
                    check(
                        existingTokenSha256 == state.tokenSha256
                    ) {
                        "保存済みtoken照合値と一致しません"
                    }
                }
            }

            prefs[SESSION_ID] = state.sessionId
            prefs[NEW_DEVICE_ID] = state.newDeviceId
            prefs[STAGE] = state.stage.name

            if (state.tokenSha256 != null) {
                prefs[TOKEN_SHA256] = state.tokenSha256
            } else {
                prefs.remove(TOKEN_SHA256)
            }
        }
    }

    /**
     * 指定セッションの状態を削除する。
     *
     * 別セッションの状態は削除しない。
     *
     * Roomデータ、認証情報、一時保存データは削除しない。
     *
     * 呼び出し側で移行完了と後片付けの安全性を
     * 確認した場合だけ使用する。
     */
    suspend fun clear(
        sessionId: String
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        dataStore.edit { prefs ->

            val existingSessionId = prefs[SESSION_ID]

            if (existingSessionId == null) {
                check(
                    prefs[NEW_DEVICE_ID] == null &&
                            prefs[STAGE] == null &&
                            prefs[TOKEN_SHA256] == null
                ) {
                    "保存済みのローカル確定状態が不完全です"
                }

                return@edit
            }

            check(existingSessionId == sessionId) {
                "移行セッションIDが一致しません"
            }

            prefs.remove(SESSION_ID)
            prefs.remove(NEW_DEVICE_ID)
            prefs.remove(STAGE)
            prefs.remove(TOKEN_SHA256)
        }
    }
}