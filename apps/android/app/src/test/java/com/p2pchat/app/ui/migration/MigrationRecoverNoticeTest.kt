package com.p2pchat.app.ui.migration

import com.p2pchat.app.data.migration.MigrationRecoveryResult
import com.p2pchat.app.data.migration.MigrationRecoveryStartupState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationCompletedNoticeTest {

    @Test
    fun completedMigrationShowsCompletedNotice() {

        val state = MigrationRecoveryStartupState.Finished(
            MigrationRecoveryResult.MigrationCompleted(
                sessionId = "session-001",
                deviceId = "device-001"
            )
        )

        val notice = migrationRecoveryNotice(state)

        assertNotNull(notice)

        assertEquals(
            "機種変更が完了しています",
            notice?.title
        )
    }

    @Test
    fun completedMigrationDoesNotClaimOldDataDeleted() {

        val state = MigrationRecoveryStartupState.Finished(
            MigrationRecoveryResult.MigrationCompleted(
                sessionId = "session-001",
                deviceId = "device-001"
            )
        )

        val notice = migrationRecoveryNotice(state)

        assertNotNull(notice)

        assertTrue(
            notice!!.message.contains(
                "データ削除はまだ確認されていません"
            )
        )
    }
}