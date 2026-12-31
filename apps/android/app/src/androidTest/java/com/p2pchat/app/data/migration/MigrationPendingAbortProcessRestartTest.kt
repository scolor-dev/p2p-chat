package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MigrationPendingAbortProcessRestartTest {

    companion object {
        private const val TEST_FILE_NAME =
            "test_abort_process_restart.preferences_pb"

        private const val TEST_SESSION_ID =
            "test-process-restart-session"
    }

    /**
     * 第1段階。
     *
     * 中止要求を保存する。
     * 次のテスト実行までファイルを残す。
     */
    @Test
    fun step1_中止要求を保存する() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val file = File(
            context.filesDir,
            TEST_FILE_NAME
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { file }
            )

            val store = MigrationPendingAbortStore(
                dataStore
            )

            store.savePending(TEST_SESSION_ID)

            assertEquals(
                TEST_SESSION_ID,
                store.pendingSessionId.first()
            )

        } finally {
            scope.cancel()
        }
    }

    /**
     * 第2段階。
     *
     * 別のテスト実行で保存済み要求を読み、
     * 復旧処理を実行する。
     */
    @Test
    fun step2_保存済み要求を復旧する() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val file = File(
            context.filesDir,
            TEST_FILE_NAME
        )

        assertTrue(
            "第1段階の保存ファイルがありません",
            file.exists()
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { file }
            )

            val store = MigrationPendingAbortStore(
                dataStore
            )

            // 前回保存した要求を読み込む
            assertEquals(
                TEST_SESSION_ID,
                store.pendingSessionId.first()
            )

            var abortCalls = 0

            val recovery = MigrationPendingAbortRecovery(
                abortStore = store,
                abortPendingMigration = { sessionId ->

                    assertEquals(
                        TEST_SESSION_ID,
                        sessionId
                    )

                    abortCalls++

                    // 本番サーバーには通信しない
                    Result.success(Unit)
                }
            )

            // 復旧処理を実行
            val result = recovery.retryPending()

            assertTrue(result.isSuccess)

            assertEquals(1, abortCalls)

            // 成功後は保存要求が削除される
            assertNull(
                store.pendingSessionId.first()
            )

        } finally {
            scope.cancel()
            file.delete()
        }
    }
}
