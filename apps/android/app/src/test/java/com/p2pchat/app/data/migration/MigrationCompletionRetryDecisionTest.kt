package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

class MigrationCompletionRetryDecisionTest {

    private fun identity() = DeviceIdentity(
        "device-001",
        "token-001"
    )

    private fun state(
        stage: MigrationStage
    ) = MigrationState(
        sessionId = "session-001",
        stage = stage,
        newDeviceId = if (stage == MigrationStage.DATA_SAVED) {
            null
        } else {
            "device-001"
        },
        updatedAt = 1000L
    )

    @Test
    fun noPendingMigrationDoesNotRetry() {

        val result = migrationCompletionRetryDecision(
            state = null,
            identity = identity()
        )

        assertEquals(
            MigrationCompletionRetryDecision.NO_PENDING_MIGRATION,
            result
        )
    }

    @Test
    fun dataSavedRequiresRegistration() {

        val result = migrationCompletionRetryDecision(
            state = state(MigrationStage.DATA_SAVED),
            identity = null
        )

        assertEquals(
            MigrationCompletionRetryDecision.REGISTRATION_REQUIRED,
            result
        )
    }

    @Test
    fun registeredDeviceRequiresVerification() {

        val result = migrationCompletionRetryDecision(
            state = state(MigrationStage.DEVICE_REGISTERED),
            identity = identity()
        )

        assertEquals(
            MigrationCompletionRetryDecision.VERIFICATION_REQUIRED,
            result
        )
    }

    @Test
    fun verifiedDeviceCanRetryCompletion() {

        val result = migrationCompletionRetryDecision(
            state = state(MigrationStage.DEVICE_VERIFIED),
            identity = identity()
        )

        assertEquals(
            MigrationCompletionRetryDecision.RETRY_AVAILABLE,
            result
        )
    }

    @Test
    fun completedMigrationDoesNotRetry() {

        val result = migrationCompletionRetryDecision(
            state = state(MigrationStage.MIGRATION_COMPLETED),
            identity = identity()
        )

        assertEquals(
            MigrationCompletionRetryDecision.ALREADY_COMPLETED,
            result
        )
    }

    @Test
    fun missingIdentityDoesNotRetry() {

        val result = migrationCompletionRetryDecision(
            state = state(MigrationStage.DEVICE_VERIFIED),
            identity = null
        )

        assertEquals(
            MigrationCompletionRetryDecision.IDENTITY_MISSING,
            result
        )
    }

    @Test
    fun differentDeviceDoesNotRetry() {

        val result = migrationCompletionRetryDecision(
            state = state(MigrationStage.DEVICE_VERIFIED),
            identity = DeviceIdentity(
                "another-device",
                "token-001"
            )
        )

        assertEquals(
            MigrationCompletionRetryDecision.DEVICE_ID_MISMATCH,
            result
        )
    }

    @Test
    fun completedMigrationWithDifferentDeviceIsRejected() {

        val result = migrationCompletionRetryDecision(
            state = state(MigrationStage.MIGRATION_COMPLETED),
            identity = DeviceIdentity(
                "another-device",
                "token-001"
            )
        )

        assertEquals(
            MigrationCompletionRetryDecision.DEVICE_ID_MISMATCH,
            result
        )
    }
}