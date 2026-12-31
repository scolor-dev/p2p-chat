package com.p2pchat.app.data.migration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MigrationPendingAbortStartupLauncherTest {

    @Test
    fun 起動時に復旧処理を実行する() = runBlocking {

        val scope = CoroutineScope(
            coroutineContext + SupervisorJob()
        )

        try {
            var retryCalls = 0

            val startup = MigrationPendingAbortStartup(
                retryPending = {
                    retryCalls++
                    Result.success(Unit)
                }
            )

            val job = startup.start(scope)

            job.join()

            assertEquals(1, retryCalls)
            assertTrue(job.isCompleted)
            assertFalse(job.isCancelled)

        } finally {
            scope.cancel()
        }
    }

    @Test
    fun 復旧失敗でも起動処理は異常終了しない() = runBlocking {

        val scope = CoroutineScope(
            coroutineContext + SupervisorJob()
        )

        try {
            var retryCalls = 0

            val startup = MigrationPendingAbortStartup(
                retryPending = {
                    retryCalls++

                    Result.failure(
                        IOException("通信失敗")
                    )
                }
            )

            val job = startup.start(scope)

            job.join()

            assertEquals(1, retryCalls)
            assertTrue(job.isCompleted)
            assertFalse(job.isCancelled)

        } finally {
            scope.cancel()
        }
    }

    @Test
    fun 復旧処理の例外を捕捉する() = runBlocking {

        val scope = CoroutineScope(
            coroutineContext + SupervisorJob()
        )

        try {
            var retryCalls = 0

            val startup = MigrationPendingAbortStartup(
                retryPending = {
                    retryCalls++
                    throw IOException("通信例外")
                }
            )

            val job = startup.start(scope)

            job.join()

            assertEquals(1, retryCalls)
            assertTrue(job.isCompleted)
            assertFalse(job.isCancelled)

        } finally {
            scope.cancel()
        }
    }
}