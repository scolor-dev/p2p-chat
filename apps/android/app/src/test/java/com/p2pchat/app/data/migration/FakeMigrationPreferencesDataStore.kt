package com.p2pchat.app.data.migration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * MigrationStateStoreのユニットテスト用DataStore。
 *
 * 実際のファイルには書き込まず、メモリ上に状態を保持する。
 */
class FakeMigrationPreferencesDataStore : DataStore<Preferences> {

    private val mutex = Mutex()

    private val mutableData =
        MutableStateFlow<Preferences>(emptyPreferences())

    override val data: Flow<Preferences> = mutableData

    var updateCalls = 0

    // 指定した回数目の更新で保存失敗を再現する
    var failOnUpdateCall: Int? = null

    override suspend fun updateData(
        transform: suspend (t: Preferences) -> Preferences
    ): Preferences = mutex.withLock {

        updateCalls++

        if (updateCalls == failOnUpdateCall) {
            throw IOException("移行状態の保存に失敗しました")
        }

        val updated = transform(mutableData.value)

        mutableData.value = updated

        updated
    }
}
