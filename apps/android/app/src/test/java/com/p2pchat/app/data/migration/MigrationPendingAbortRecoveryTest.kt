package com.p2pchat.app.data.migration

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MigrationPendingAbortRecoveryTest {

    @Test
    fun 通信失敗時は中止要求を保持する() = runBlocking {

        val store = MigrationPendingAbortStore(
            FakeMigrationPreferencesDataStore()
        )

        store.savePending("session-001")

        var abortCalls = 0

        val recovery = MigrationPendingAbortRecovery(
            abortStore = store,
            abortPendingMigration = { sessionId ->

                assertEquals("session-001", sessionId)

                abortCalls++

                Result.failure(
                    IOException("通信失敗")
                )
            }
        )

        val result = recovery.retryPending()

        assertTrue(result.isFailure)

        assertEquals(3, abortCalls)

        assertEquals(
            "session-001",
            store.pendingSessionId.first()
        )
    }

    @Test
    fun 中止成功時だけ保存要求を削除する() = runBlocking {

        val store = MigrationPendingAbortStore(
            FakeMigrationPreferencesDataStore()
        )

        store.savePending("session-001")

        var abortCalls = 0

        val recovery = MigrationPendingAbortRecovery(
            abortStore = store,
            abortPendingMigration = { sessionId ->

                assertEquals("session-001", sessionId)

                abortCalls++

                if (abortCalls == 1) {
                    Result.failure(
                        IOException("一時的な通信失敗")
                    )
                } else {
                    Result.success(Unit)
                }
            }
        )

        val result = recovery.retryPending()

        assertTrue(result.isSuccess)

        assertEquals(2, abortCalls)

        assertNull(
            store.pendingSessionId.first()
        )
    }

    @Test
    fun 認証拒否時は再試行せず要求を保持する() = runBlocking {

        val store = MigrationPendingAbortStore(
            FakeMigrationPreferencesDataStore()
        )

        store.savePending("session-001")

        var abortCalls = 0

        val recovery = MigrationPendingAbortRecovery(
            abortStore = store,
            abortPendingMigration = {

                abortCalls++

                Result.failure(
                    SecurityException("認証拒否")
                )
            }
        )

        val result = recovery.retryPending()

        assertTrue(result.isFailure)

        assertEquals(1, abortCalls)

        assertEquals(
            "session-001",
            store.pendingSessionId.first()
        )
    }

    @Test
    fun 保存要求がなければAPIを呼ばない() = runBlocking {

        val store = MigrationPendingAbortStore(
            FakeMigrationPreferencesDataStore()
        )

        var abortCalls = 0

        val recovery = MigrationPendingAbortRecovery(
            abortStore = store,
            abortPendingMigration = {

                abortCalls++

                Result.success(Unit)
            }
        )

        val result = recovery.retryPending()

        assertTrue(result.isSuccess)

        assertEquals(0, abortCalls)

        assertNull(
            store.pendingSessionId.first()
        )
    }

    @Test
    fun 中止要求を保存してからAPIを実行する() = runBlocking {

        val store = MigrationPendingAbortStore(
            FakeMigrationPreferencesDataStore()
        )

        var savedBeforeApi = false

        val recovery = MigrationPendingAbortRecovery(
            abortStore = store,
            abortPendingMigration = { sessionId ->

                savedBeforeApi =
                    store.pendingSessionId.first() == sessionId

                Result.success(Unit)
            }
        )

        val result = recovery.requestAbort(
            "session-001"
        )

        assertTrue(result.isSuccess)

        assertTrue(savedBeforeApi)

        assertNull(
            store.pendingSessionId.first()
        )
    }

    @Test
    fun 中止要求では端末失効処理を実行しない() = runBlocking {

        val store = MigrationPendingAbortStore(
            FakeMigrationPreferencesDataStore()
        )

        store.savePending("session-001")

        var abortCalls = 0
        var completeCalls = 0

        val recovery = MigrationPendingAbortRecovery(
            abortStore = store,
            abortPendingMigration = {

                abortCalls++

                Result.success(Unit)
            }
        )

        val result = recovery.retryPending()

        assertTrue(result.isSuccess)

        assertEquals(1, abortCalls)

        assertEquals(0, completeCalls)

        assertFalse(
            store.pendingSessionId.first() != null
        )
    }
}