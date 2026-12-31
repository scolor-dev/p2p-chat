package com.p2pchat.app.ui.migration

import com.p2pchat.app.data.migration.MigrationRecoveryReason
import com.p2pchat.app.data.migration.MigrationRecoveryResult
import com.p2pchat.app.data.migration.MigrationRecoveryStartupState
import com.p2pchat.app.data.migration.MigrationStage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationRecoveryNoticeProviderTest {

    @Test
    fun notCheckedDoesNotProduceNotice() = runTest {
        val state = MutableStateFlow<MigrationRecoveryStartupState>(
            MigrationRecoveryStartupState.NotChecked
        )

        val provider = MigrationRecoveryNoticeProvider(state)

        assertNull(provider.notice.first())
    }

    @Test
    fun noPendingMigrationDoesNotProduceNotice() = runTest {
        val state = MutableStateFlow<MigrationRecoveryStartupState>(
            MigrationRecoveryStartupState.Finished(
                MigrationRecoveryResult.NoPendingMigration
            )
        )

        val provider = MigrationRecoveryNoticeProvider(state)

        assertNull(provider.notice.first())
    }

    @Test
    fun needsReviewProducesNotice() = runTest {
        val state = MutableStateFlow<MigrationRecoveryStartupState>(
            MigrationRecoveryStartupState.Finished(
                MigrationRecoveryResult.NeedsReview(
                    stage = MigrationStage.DATA_SAVED,
                    reason = MigrationRecoveryReason.REGISTRATION_NOT_CONFIRMED
                )
            )
        )

        val provider = MigrationRecoveryNoticeProvider(state)

        val notice = provider.notice.first()

        assertNotNull(notice)
        assertEquals(
            "機種変更が中断されています",
            notice?.title
        )
    }

    @Test
    fun stateChangeUpdatesNotice() = runTest {
        val state = MutableStateFlow<MigrationRecoveryStartupState>(
            MigrationRecoveryStartupState.Checking
        )

        val provider = MigrationRecoveryNoticeProvider(state)

        assertNull(provider.notice.first())

        state.value = MigrationRecoveryStartupState.Finished(
            MigrationRecoveryResult.DeviceVerified(
                sessionId = "session-001",
                deviceId = "device-001"
            )
        )

        val notice = provider.notice.first()

        assertNotNull(notice)
        assertTrue(
            notice!!.message.contains("正式認証")
        )
    }

    @Test
    fun verificationFailureProducesNotice() = runTest {
        val state = MutableStateFlow<MigrationRecoveryStartupState>(
            MigrationRecoveryStartupState.Finished(
                MigrationRecoveryResult.VerificationFailed(
                    stage = MigrationStage.DEVICE_REGISTERED,
                    cause = IllegalStateException("verification failed")
                )
            )
        )

        val provider = MigrationRecoveryNoticeProvider(state)

        val notice = provider.notice.first()

        assertNotNull(notice)
        assertEquals(
            "端末の認証を確認できません",
            notice?.title
        )
    }
}
