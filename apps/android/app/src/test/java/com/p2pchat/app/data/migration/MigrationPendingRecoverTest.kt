package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * MigrationRecoveryCoordinatorの単体テスト。
 *
 * アプリ再起動時にpending端末を勝手に有効化しないこと、
 * 認証失敗時に保存済み状態を維持することを確認する。
 *
 * Fake DataStoreを使用する。
 * 実際のRoom、identity、サーバーにはアクセスしない。
 */
class MigrationPendingRecoveryTest {

    @Test
    fun pending情報がなければ自動有効化しない() = runBlocking {

        val store = MigrationStateStore(
            FakeMigrationPreferencesDataStore()
        )

        store.save(
            MigrationState(
                sessionId = "session-001",
                stage = MigrationStage.DEVICE_REGISTERED,
                newDeviceId = "new-device",
                updatedAt = 1000L
            )
        )

        var activateCalls = 0
        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            },
            activatePendingDevice = {
                activateCalls++
                Result.success(Unit)
            }
        )

        val result = coordinator.inspect()

        assertEquals(
            MigrationRecoveryResult.NeedsReview(
                stage = MigrationStage.DEVICE_REGISTERED,
                reason = MigrationRecoveryReason.PENDING_IDENTITY_MISSING
            ),
            result
        )

        assertEquals(0, activateCalls)
        assertEquals(0, verifyCalls)

        assertEquals(
            MigrationStage.DEVICE_REGISTERED,
            store.state.first()?.stage
        )
    }

    @Test
    fun 認証済み端末ではpending有効化を再実行しない() = runBlocking {

        val store = MigrationStateStore(
            FakeMigrationPreferencesDataStore()
        )

        store.save(
            MigrationState(
                sessionId = "session-001",
                stage = MigrationStage.DEVICE_VERIFIED,
                newDeviceId = "new-device",
                updatedAt = 1000L
            )
        )

        var activateCalls = 0
        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            },
            activatePendingDevice = {
                activateCalls++
                Result.success(Unit)
            }
        )

        val result = coordinator.inspect()

        assertTrue(
            result is MigrationRecoveryResult.DeviceVerified
        )

        assertEquals(0, activateCalls)
        assertEquals(1, verifyCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            store.state.first()?.stage
        )
    }

    @Test
    fun 認証失敗時は保存済み状態を維持する() = runBlocking {

        val store = MigrationStateStore(
            FakeMigrationPreferencesDataStore()
        )

        store.save(
            MigrationState(
                sessionId = "session-001",
                stage = MigrationStage.DEVICE_VERIFIED,
                newDeviceId = "new-device",
                updatedAt = 1000L
            )
        )

        var activateCalls = 0
        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++

                Result.failure(
                    IOException("サーバーに接続できません")
                )
            },
            activatePendingDevice = {
                activateCalls++
                Result.success(Unit)
            }
        )

        val result = coordinator.inspect()

        assertTrue(
            result is MigrationRecoveryResult.VerificationFailed
        )

        assertEquals(0, activateCalls)
        assertEquals(1, verifyCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            store.state.first()?.stage
        )
    }
}