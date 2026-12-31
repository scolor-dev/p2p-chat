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
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MigrationPendingAbortStartupTest {

    @Test
    fun 起動時復旧で保存済み中止要求を処理する() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val file = File(
            context.cacheDir,
            "test_abort_startup_${UUID.randomUUID()}.preferences_pb"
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

                    Result.success(Unit)
                }
            )

            // アプリ起動時に実行される復旧処理を再現
            val result = recovery.retryPending()

            assertTrue(result.isSuccess)

            assertEquals(1, abortCalls)

            // 成功後は保存済み要求が消える
            assertNull(
                store.pendingSessionId.first()
            )

        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun 起動時復旧で通信失敗した場合は要求を保持する() = runBlocking {

        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        val file = File(
            context.cacheDir,
            "test_abort_failure_${UUID.randomUUID()}.preferences_pb"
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

                    Result.failure(
                        IOException("通信失敗")
                    )
                }
            )

            val result = recovery.retryPending()

            assertTrue(result.isFailure)

            assertEquals(3, abortCalls)

            // 通信失敗時は要求を削除しない
            assertEquals(
                "test-session-002",
                store.pendingSessionId.first()
            )

        } finally {
            scope.cancel()
            file.delete()
        }
    }
}