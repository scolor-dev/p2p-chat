package com.p2pchat.app.data.migration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * 機種変更の中止要求を永続保存する。
 *
 * 通信切断などで中止APIが失敗した場合、
 * アプリ再起動後に再試行するために使用する。
 *
 * tokenやsecretは保存しない。
 * 旧端末の認証情報は既存のDeviceRepositoryを使用する。
 */
class MigrationPendingAbortStore(
    private val dataStore: DataStore<Preferences>
) {

    /**
     * 再試行が必要な移行セッションID。
     *
     * 保存されていなければnull。
     */
    val pendingSessionId: Flow<String?> =
        dataStore.data.map { prefs ->
            prefs[PENDING_SESSION_ID]
        }

    /**
     * 中止要求を保存する。
     *
     * 別セッションの未処理要求を上書きしない。
     */
    suspend fun savePending(sessionId: String) {

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        dataStore.edit { prefs ->

            val existing = prefs[PENDING_SESSION_ID]

            check(existing == null || existing == sessionId) {
                "別の中止要求が保存されています"
            }

            prefs[PENDING_SESSION_ID] = sessionId
        }
    }

    /**
     * 指定セッションの中止要求を削除する。
     *
     * 別セッションの要求は削除しない。
     */
    suspend fun clearPending(sessionId: String) {

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        dataStore.edit { prefs ->

            if (prefs[PENDING_SESSION_ID] == sessionId) {
                prefs.remove(PENDING_SESSION_ID)
            }
        }
    }

    companion object {

        const val FILE_NAME = "migration_pending_abort"

        private val PENDING_SESSION_ID =
            stringPreferencesKey("pending_session_id")
    }
}