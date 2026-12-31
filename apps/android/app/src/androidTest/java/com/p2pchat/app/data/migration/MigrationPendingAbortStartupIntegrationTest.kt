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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MigrationPendingAbortStartupIntegrationTest {

    @Test
    fun 起動処理から保存済み中止要求を復旧する() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val file = File(
            context.cacheDir,
            "test_abort_integration_${UUID.randomUUID()}.preferences_pb"
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { file }
            )

            val store = MigrationPendingAbortStore(dataStore)

            // 前回の起動で中止要求が残った状態を再現
            store.savePending("test-session-001")

            assertEquals(
                "test-session-001",
                store.pendingSessionId.first()
            )

            var abortCalls = 0

            val recovery = MigrationPendingAbortRecovery(
                abortStore = store,
                abortPendingMigration = { sessionId ->

                    assertEquals(
                        "test-session-001",
                        sessionId
                    )

                    abortCalls++

                    // 本番サーバーへ通信しない
                    Result.success(Unit)
                }
            )

            val startup = MigrationPendingAbortStartup(
                retryPending = recovery::retryPending
            )

            // 起動時の復旧処理を開始
            val job = startup.start(scope)

            job.join()

            assertTrue(job.isCompleted)
            assertFalse(job.isCancelled)

            assertEquals(1, abortCalls)

            // 成功後は保存済み要求を削除
            assertNull(
                store.pendingSessionId.first()
            )

        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun 通信失敗後も中止要求を保持して次の起動で復旧する() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val file = File(
            context.cacheDir,
            "test_abort_retry_${UUID.randomUUID()}.preferences_pb"
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { file }
            )

            val store = MigrationPendingAbortStore(dataStore)

            store.savePending("test-session-002")

            var abortCalls = 0

            val recovery = MigrationPendingAbortRecovery(
                abortStore = store,
                abortPendingMigration = {

                    abortCalls++

                    if (abortCalls <= 3) {
                        Result.failure(
                            IOException("通信失敗")
                        )
                    } else {
                        Result.success(Unit)
                    }
                }
            )

            val startup = MigrationPendingAbortStartup(
                retryPending = recovery::retryPending
            )

            // 1回目の起動を再現
            val firstJob = startup.start(scope)

            firstJob.join()

            assertEquals(3, abortCalls)

            // 通信失敗後も要求が残る
            assertEquals(
                "test-session-002",
                store.pendingSessionId.first()
            )

            // 2回目の起動を再現
            val secondJob = startup.start(scope)

            secondJob.join()

            assertTrue(secondJob.isCompleted)
            assertFalse(secondJob.isCancelled)

            assertEquals(4, abortCalls)

            // 通信復旧後は要求が消える
            assertNull(
                store.pendingSessionId.first()
            )

        } finally {
            scope.cancel()
            file.delete()
        }
    }
}