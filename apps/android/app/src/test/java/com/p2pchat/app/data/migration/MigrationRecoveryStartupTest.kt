package com.p2pchat.app.data.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MigrationRecoveryStartupTest {

    @Test
    fun 初期状態は未確認() = runTest {

        val startup = MigrationRecoveryStartup {
            MigrationRecoveryResult.NoPendingMigration
        }

        assertEquals(
            MigrationRecoveryStartupState.NotChecked,
            startup.state.value
        )
    }

    @Test
    fun 起動時に復旧判定を実行する() = runTest {

        var inspectCalls = 0

        val startup = MigrationRecoveryStartup {
            inspectCalls++
            MigrationRecoveryResult.NoPendingMigration
        }

        val job = startup.start(this)

        job.join()

        assertEquals(1, inspectCalls)

        assertEquals(
            MigrationRecoveryStartupState.Finished(
                MigrationRecoveryResult.NoPendingMigration
            ),
            startup.state.value
        )
    }

    @Test
    fun 復旧判定中はCheckingになる() = runTest {

        val gate = CompletableDeferred<Unit>()

        val startup = MigrationRecoveryStartup {
            gate.await()
            MigrationRecoveryResult.NoPendingMigration
        }

        val job = startup.start(this)

        runCurrent()

        assertEquals(
            MigrationRecoveryStartupState.Checking,
            startup.state.value
        )

        gate.complete(Unit)

        job.join()

        assertTrue(
            startup.state.value is
                    MigrationRecoveryStartupState.Finished
        )
    }

    @Test
    fun 復旧判定結果を保持する() = runTest {

        val expected = MigrationRecoveryResult.NeedsReview(
            stage = MigrationStage.DATA_SAVED,
            reason = MigrationRecoveryReason.REGISTRATION_NOT_CONFIRMED
        )

        val startup = MigrationRecoveryStartup {
            expected
        }

        startup.start(this).join()

        assertEquals(
            MigrationRecoveryStartupState.Finished(expected),
            startup.state.value
        )
    }

    @Test
    fun 復旧判定失敗時はFailedになる() = runTest {

        val startup = MigrationRecoveryStartup {
            throw IOException("サーバーに接続できません")
        }

        startup.start(this).join()

        val result = startup.state.value

        assertTrue(
            result is MigrationRecoveryStartupState.Failed
        )

        assertTrue(
            (result as MigrationRecoveryStartupState.Failed).cause
                    is IOException
        )
    }

    @Test
    fun キャンセル時は復旧成功として扱わない() = runTest {

        val gate = CompletableDeferred<Unit>()

        val startup = MigrationRecoveryStartup {
            gate.await()
            MigrationRecoveryResult.NoPendingMigration
        }

        val job = startup.start(this)

        runCurrent()

        job.cancel()
        job.join()

        assertEquals(
            MigrationRecoveryStartupState.Checking,
            startup.state.value
        )
    }
}