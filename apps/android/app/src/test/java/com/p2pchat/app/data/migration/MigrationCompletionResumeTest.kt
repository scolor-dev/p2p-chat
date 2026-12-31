package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationCompletionResumeTest {

    @Test
    fun savedIdentityCanResumeCompletion() = runTest {

        var calls = 0

        val resume = MigrationCompletionResume(
            identity = flowOf(
                DeviceIdentity(
                    "device-001",
                    "token-001"
                )
            ),
            complete = { sessionId, deviceId, token ->

                calls++

                assertEquals("session-001", sessionId)
                assertEquals("device-001", deviceId)
                assertEquals("token-001", token)

                Result.success(Unit)
            }
        )

        val result = resume.execute("session-001")

        assertTrue(result.isSuccess)
        assertEquals(1, calls)
    }

    @Test
    fun missingIdentityDoesNotCallCompletion() = runTest {

        var calls = 0

        val resume = MigrationCompletionResume(
            identity = flowOf(null),
            complete = { _, _, _ ->
                calls++
                Result.success(Unit)
            }
        )

        val result = resume.execute("session-001")

        assertTrue(result.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun blankSessionIdDoesNotCallCompletion() = runTest {

        var calls = 0

        val resume = MigrationCompletionResume(
            identity = flowOf(
                DeviceIdentity("device-001", "token-001")
            ),
            complete = { _, _, _ ->
                calls++
                Result.success(Unit)
            }
        )

        val result = resume.execute("")

        assertTrue(result.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun completionFailureIsReturned() = runTest {

        var calls = 0

        val resume = MigrationCompletionResume(
            identity = flowOf(
                DeviceIdentity("device-001", "token-001")
            ),
            complete = { _, _, _ ->
                calls++
                Result.failure(
                    IllegalStateException("completion failed")
                )
            }
        )

        val result = resume.execute("session-001")

        assertTrue(result.isFailure)
        assertEquals(1, calls)

        assertEquals(
            "completion failed",
            result.exceptionOrNull()?.message
        )
    }
}