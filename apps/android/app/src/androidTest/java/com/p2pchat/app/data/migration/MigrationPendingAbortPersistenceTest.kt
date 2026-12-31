package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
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
class MigrationPendingAbortPersistenceTest {

    /**
     * 中止要求がDataStore再作成後も残り、
     * 正しいセッションIDでのみ削除できることを確認する。
     *
     * テスト専用ファイルを使用する。
     * 実際の機種変更セッションには触れない。
     */
    @Test
    fun pendingAbortSurvivesStoreRecreation() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val testFile = context.cacheDir.resolve(
            "migration_abort_test_${System.nanoTime()}.preferences_pb"
        )

        val firstJob = SupervisorJob()

        try {
            // 最初のDataStoreを作成
            val firstDataStore = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + firstJob)
            ) {
                testFile
            }

            val firstStore = MigrationPendingAbortStore(
                firstDataStore
            )

            // 中止要求を保存
            firstStore.savePending("test-session-001")

            assertEquals(
                "test-session-001",
                firstStore.pendingSessionId.first()
            )

            // 最初のDataStoreを終了
            firstJob.cancelAndJoin()

            // 同じファイルから再作成
            val secondJob = SupervisorJob()

            try {
                val secondDataStore = PreferenceDataStoreFactory.create(
                    scope = CoroutineScope(Dispatchers.IO + secondJob)
                ) {
                    testFile
                }

                val restoredStore = MigrationPendingAbortStore(
                    secondDataStore
                )

                // 再作成後も中止要求が残っている
                assertEquals(
                    "test-session-001",
                    restoredStore.pendingSessionId.first()
                )

                // 別セッションIDでは削除できない
                restoredStore.clearPending("wrong-session")

                assertEquals(
                    "test-session-001",
                    restoredStore.pendingSessionId.first()
                )

                // 正しいセッションIDで削除
                restoredStore.clearPending("test-session-001")

                assertNull(
                    restoredStore.pendingSessionId.first()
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