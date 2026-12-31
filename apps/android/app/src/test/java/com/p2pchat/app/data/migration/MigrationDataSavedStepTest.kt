package com.p2pchat.app.data.migration

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MigrationDataSavedStepTest {

    @Test
    fun 状態保存成功後に次の処理を実行する() = runBlocking {

        var savedState: MigrationState? = null
        var nextCalled = false

        val step = MigrationDataSavedStep { state ->
            savedState = state
        }

        step.execute("session-001") {
            nextCalled = true
        }

        assertNotNull(savedState)
        assertEquals("session-001", savedState?.sessionId)
        assertEquals(MigrationStage.DATA_SAVED, savedState?.stage)
        assertTrue(savedState!!.updatedAt > 0L)
        assertTrue(nextCalled)
    }

    @Test
    fun 状態保存失敗時は次の処理を実行しない() = runBlocking {

        var nextCalled = false

        val step = MigrationDataSavedStep {
            throw IOException("状態の保存に失敗しました")
        }

        val result = runCatching {
            step.execute("session-001") {
                nextCalled = true
            }
        }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
        assertFalse(nextCalled)
    }

    @Test
    fun セッションIDが空なら状態を保存しない() = runBlocking {

        var saveCalled = false
        var nextCalled = false

        val step = MigrationDataSavedStep {
            saveCalled = true
        }

        val result = runCatching {
            step.execute("") {
                nextCalled = true
            }
        }

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull() is IllegalArgumentException
        )

        assertFalse(saveCalled)
        assertFalse(nextCalled)
    }
}