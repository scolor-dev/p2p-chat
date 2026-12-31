package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DataStoreDevicePersistenceTest {

    private val testKey = stringPreferencesKey("test_value")

    /**
     * 実機のDataStoreで保存・更新・再読み込みを確認する。
     *
     * テスト専用ファイルを使用する。
     * 既存の端末認証情報や移行状態には触れない。
     */
    @Test
    fun saveUpdateAndReopenDataStore() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val testFile = context.cacheDir.resolve(
            "migration_datastore_test_${System.nanoTime()}.preferences_pb"
        )

        val firstJob = SupervisorJob()

        try {
            // 1回目のDataStore作成
            val firstDataStore = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + firstJob)
            ) {
                testFile
            }

            // 初回保存
            firstDataStore.edit { preferences ->
                preferences[testKey] = "first-value"
            }

            assertEquals(
                "first-value",
                firstDataStore.data.first()[testKey]
            )

            // 保存済みデータを更新
            firstDataStore.edit { preferences ->
                preferences[testKey] = "second-value"
            }

            assertEquals(
                "second-value",
                firstDataStore.data.first()[testKey]
            )

            // 最初のDataStoreを完全に終了
            firstJob.cancelAndJoin()

            // 同じファイルからDataStoreを再作成
            val secondJob = SupervisorJob()

            try {
                val secondDataStore = PreferenceDataStoreFactory.create(
                    scope = CoroutineScope(Dispatchers.IO + secondJob)
                ) {
                    testFile
                }

                // 再作成後も更新済みデータが残っている
                assertEquals(
                    "second-value",
                    secondDataStore.data.first()[testKey]
                )

                // 保存済みデータを削除
                secondDataStore.edit { preferences ->
                    preferences.remove(testKey)
                }

                assertNull(
                    secondDataStore.data.first()[testKey]
                )

            } finally {
                secondJob.cancelAndJoin()
            }

        } finally {
            firstJob.cancelAndJoin()

            // テスト専用ファイルだけを削除
            testFile.delete()
            testFile.resolveSibling(
                testFile.name + ".tmp"
            ).delete()
        }
    }
}