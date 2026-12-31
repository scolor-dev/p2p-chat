package com.p2pchat.app.data.migration

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MigrationCompletionRetryTest {

    private fun verifiedState() = MigrationState(
        sessionId = "session-001",
        stage = MigrationStage.DEVICE_VERIFIED,
        newDeviceId = "device-001",
        updatedAt = 1000L
    )

    @Test
    fun communicationFailureCanBeRetried() = runTest {

        val state = MutableStateFlow<MigrationState?>(
            verifiedState()
        )

        var apiCalls = 0
        var saveCalls = 0

        val step = MigrationCompletionStep(
            migrationState = state,
            completeMigration = { _, _ ->

                apiCalls++

                if (apiCalls == 1) {
                    Result.failure(
                        IOException("response lost")
                    )
                } else {
                    Result.success(Unit)
                }
            },
            saveState = { newState ->
                saveCalls++
                state.value = newState
            },
            isLocalCommitComplete = { _, _ -> true }
        )

        val first = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(first.isFailure)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            state.value?.stage
        )

        val second = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(second.isSuccess)
        assertEquals(2, apiCalls)
        assertEquals(1, saveCalls)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            state.value?.stage
        )
    }

    @Test
    fun stateSaveFailureCanBeRetried() = runTest {

        val state = MutableStateFlow<MigrationState?>(
            verifiedState()
        )

        var apiCalls = 0
        var saveCalls = 0

        val step = MigrationCompletionStep(
            migrationState = state,
            completeMigration = { _, _ ->
                apiCalls++
                Result.success(Unit)
            },
            saveState = { newState ->

                saveCalls++

                if (saveCalls == 1) {
                    throw IOException("DataStore write failed")
                }

                state.value = newState
            },
            isLocalCommitComplete = { _, _ -> true }
        )

        val first = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(first.isFailure)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            state.value?.stage
        )

        val second = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(second.isSuccess)

        assertEquals(2, apiCalls)
        assertEquals(2, saveCalls)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            state.value?.stage
        )
    }

    @Test
    fun completedMigrationDoesNotCallApiAgain() = runTest {

        val state = MutableStateFlow<MigrationState?>(
            verifiedState()
        )

        var apiCalls = 0
        var saveCalls = 0

        val step = MigrationCompletionStep(
            migrationState = state,
            completeMigration = { _, _ ->
                apiCalls++
                Result.success(Unit)
            },
            saveState = { newState ->
                saveCalls++
                state.value = newState
            },
            isLocalCommitComplete = { _, _ -> true }
        )

        val first = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(first.isSuccess)

        val second = step.execute(
            "session-001",
            "device-001",
            "token-001"
        )

        assertTrue(second.isSuccess)

        assertEquals(1, apiCalls)
        assertEquals(1, saveCalls)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            state.value?.stage
        )
    }
}