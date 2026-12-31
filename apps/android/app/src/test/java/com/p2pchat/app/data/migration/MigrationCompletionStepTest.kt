package com.p2pchat.app.data.migration

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationCompletionStepTest {

    private fun verifiedState() = MigrationState(
        sessionId = "session-001",
        stage = MigrationStage.DEVICE_VERIFIED,
        newDeviceId = "device-001",
        updatedAt = 1000L
    )

    @Test
    fun verifiedDeviceCanCompleteMigration() = runTest {

        var calls = 0
        var savedState: MigrationState? = null

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(verifiedState()),
            completeMigration = { sessionId, token ->

                calls++

                assertEquals("session-001", sessionId)
                assertEquals("token-001", token)

                Result.success(Unit)
            },
            saveState = { state ->
                savedState = state
            },
            isLocalCommitComplete = { _, _ -> true }
        )

        val result = step.execute(
            sessionId = "session-001",
            newDeviceId = "device-001",
            newDeviceToken = "token-001"
        )

        assertTrue(result.isSuccess)
        assertEquals(1, calls)
        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            savedState?.stage
        )
        assertEquals("device-001", savedState?.newDeviceId)
    }

    @Test
    fun dataSavedCannotCompleteMigration() = runTest {

        var calls = 0

        val state = verifiedState().copy(
            stage = MigrationStage.DATA_SAVED,
            newDeviceId = null
        )

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(state),
            completeMigration = { _, _ ->
                calls++
                Result.success(Unit)
            },
            saveState = {}
        )

        val result = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(result.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun registeredDeviceCannotCompleteMigration() = runTest {

        var calls = 0

        val state = verifiedState().copy(
            stage = MigrationStage.DEVICE_REGISTERED
        )

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(state),
            completeMigration = { _, _ ->
                calls++
                Result.success(Unit)
            },
            saveState = {}
        )

        val result = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(result.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun differentSessionCannotCompleteMigration() = runTest {

        var calls = 0

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(verifiedState()),
            completeMigration = { _, _ ->
                calls++
                Result.success(Unit)
            },
            saveState = {}
        )

        val result = step.execute(
            "different-session",
            "device-001",
            "token-001"
        )

        assertTrue(result.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun differentDeviceCannotCompleteMigration() = runTest {

        var calls = 0

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(verifiedState()),
            completeMigration = { _, _ ->
                calls++
                Result.success(Unit)
            },
            saveState = {}
        )

        val result = step.execute(
            "session-001",
            "different-device",
            "token-001"
        )

        assertTrue(result.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun missingMigrationStateCannotCompleteMigration() = runTest {

        var calls = 0

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow<MigrationState?>(null),
            completeMigration = { _, _ ->
                calls++
                Result.success(Unit)
            },
            saveState = {}
        )

        val result = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(result.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun serverFailureIsReturned() = runTest {

        var saveCalls = 0

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(verifiedState()),
            completeMigration = { _, _ ->
                Result.failure(
                    IllegalStateException("server error")
                )
            },
            saveState = {
                saveCalls++
            },
            isLocalCommitComplete = { _, _ -> true }
        )

        val result = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertFalse(result.isSuccess)
        assertEquals(
            "server error",
            result.exceptionOrNull()?.message
        )
        assertEquals(0, saveCalls)
    }

    @Test
    fun completedMigrationDoesNotCallServerAgain() = runTest {

        var calls = 0
        var saveCalls = 0

        val state = verifiedState().copy(
            stage = MigrationStage.MIGRATION_COMPLETED
        )

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(state),
            completeMigration = { _, _ ->
                calls++
                Result.success(Unit)
            },
            saveState = {
                saveCalls++
            }
        )

        val result = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(result.isSuccess)
        assertEquals(0, calls)
        assertEquals(0, saveCalls)
    }

    @Test
    fun stateSaveFailureIsReturned() = runTest {

        var calls = 0

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(verifiedState()),
            completeMigration = { _, _ ->
                calls++
                Result.success(Unit)
            },
            saveState = {
                throw IllegalStateException("save failed")
            },
            isLocalCommitComplete = { _, _ -> true }
        )

        val result = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(result.isFailure)
        assertEquals(1, calls)
        assertEquals(
            "save failed",
            result.exceptionOrNull()?.message
        )
    }

    @Test
    fun completedStateIsSavedOnlyAfterServerSuccess() = runTest {

        val events = mutableListOf<String>()

        val step = MigrationCompletionStep(
            migrationState = MutableStateFlow(verifiedState()),
            completeMigration = { _, _ ->
                events.add("server")
                Result.success(Unit)
            },
            saveState = {
                events.add("save")
            },
            isLocalCommitComplete = { _, _ -> true }
        )

        val result = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(result.isSuccess)
        assertEquals(
            listOf("server", "save"),
            events
        )
    }
}