package com.p2pchat.app.data.migration

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationPendingAbortStoreTest {

    private fun createStore(
        dataStore: FakeMigrationPreferencesDataStore
    ): MigrationPendingAbortStore {
        return MigrationPendingAbortStore(dataStore)
    }

    @Test
    fun 中止要求を保存できる() = runBlocking {
        val store = createStore(
            FakeMigrationPreferencesDataStore()
        )

        assertNull(store.pendingSessionId.first())

        store.savePending("session-001")

        assertEquals(
            "session-001",
            store.pendingSessionId.first()
        )
    }

    @Test
    fun 再作成後も中止要求が残る() = runBlocking {
        val dataStore = FakeMigrationPreferencesDataStore()

        val firstStore = createStore(dataStore)
        firstStore.savePending("session-001")

        // 同じDataStoreを使ってRepositoryを再作成する。
        val restoredStore = createStore(dataStore)

        assertEquals(
            "session-001",
            restoredStore.pendingSessionId.first()
        )
    }

    @Test
    fun 中止成功後に要求を削除できる() = runBlocking {
        val store = createStore(
            FakeMigrationPreferencesDataStore()
        )

        store.savePending("session-001")

        store.clearPending("session-001")

        assertNull(store.pendingSessionId.first())
    }

    @Test
    fun 別セッションの要求では削除されない() = runBlocking {
        val store = createStore(
            FakeMigrationPreferencesDataStore()
        )

        store.savePending("session-001")

        store.clearPending("session-002")

        assertEquals(
            "session-001",
            store.pendingSessionId.first()
        )
    }

    @Test
    fun 別セッションで未処理要求を上書きできない() = runBlocking {
        val store = createStore(
            FakeMigrationPreferencesDataStore()
        )

        store.savePending("session-001")

        val result = runCatching {
            store.savePending("session-002")
        }

        assertTrue(
            result.exceptionOrNull() is IllegalStateException
        )

        assertEquals(
            "session-001",
            store.pendingSessionId.first()
        )
    }
}