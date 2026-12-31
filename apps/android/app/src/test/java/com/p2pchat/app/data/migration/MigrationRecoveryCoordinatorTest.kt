package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * MigrationRecoveryCoordinatorの単体テスト。
 *
 * DEVICE_REGISTEREDでは仮保存identityが必要。
 * DEVICE_VERIFIED以降では正式identityを確認する。
 *
 * Fake DataStoreを使用し、実際の端末データは変更しない。
 */
class MigrationRecoveryCoordinatorTest {

    private fun stateStore(): MigrationStateStore {
        return MigrationStateStore(
            FakeMigrationPreferencesDataStore()
        )
    }

    private suspend fun saveState(
        store: MigrationStateStore,
        stage: MigrationStage,
        deviceId: String? = "new-device"
    ) {
        store.save(
            MigrationState(
                sessionId = "session-001",
                stage = stage,
                newDeviceId = deviceId,
                updatedAt = 2000L
            )
        )
    }

    @Test
    fun 移行状態がなければ復旧不要() = runBlocking {
        val store = stateStore()
        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(null),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.NoPendingMigration,
            coordinator.inspect()
        )

        assertEquals(0, verifyCalls)
    }

    @Test
    fun データ保存済みなら正式登録を自動実行しない() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.DATA_SAVED, null)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(null),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.NeedsReview(
                stage = MigrationStage.DATA_SAVED,
                reason = MigrationRecoveryReason.REGISTRATION_NOT_CONFIRMED
            ),
            coordinator.inspect()
        )

        assertEquals(0, verifyCalls)
    }

    @Test
    fun 仮保存identityがなければ自動復旧しない() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.DEVICE_REGISTERED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.NeedsReview(
                stage = MigrationStage.DEVICE_REGISTERED,
                reason = MigrationRecoveryReason.PENDING_IDENTITY_MISSING
            ),
            coordinator.inspect()
        )

        assertEquals(0, verifyCalls)

        assertEquals(
            MigrationStage.DEVICE_REGISTERED,
            store.state.first()?.stage
        )
    }

    @Test
    fun 認証情報がなければ自動復旧しない() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.DEVICE_VERIFIED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(null),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.NeedsReview(
                stage = MigrationStage.DEVICE_VERIFIED,
                reason = MigrationRecoveryReason.IDENTITY_MISSING
            ),
            coordinator.inspect()
        )

        assertEquals(0, verifyCalls)
    }

    @Test
    fun 端末IDが一致しなければ自動復旧しない() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.DEVICE_VERIFIED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("another-device", "token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.NeedsReview(
                stage = MigrationStage.DEVICE_VERIFIED,
                reason = MigrationRecoveryReason.DEVICE_ID_MISMATCH
            ),
            coordinator.inspect()
        )

        assertEquals(0, verifyCalls)
    }

    @Test
    fun 認証済み端末で再認証成功なら認証済みを維持する() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.DEVICE_VERIFIED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.DeviceVerified(
                sessionId = "session-001",
                deviceId = "new-device"
            ),
            coordinator.inspect()
        )

        assertEquals(1, verifyCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            store.state.first()?.stage
        )
    }

    @Test
    fun 再認証失敗時は保存済み状態を維持する() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.DEVICE_VERIFIED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.failure(IOException("通信エラー"))
            }
        )

        val result = coordinator.inspect()

        assertTrue(
            result is MigrationRecoveryResult.VerificationFailed
        )

        assertEquals(1, verifyCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            store.state.first()?.stage
        )
    }

    @Test
    fun 認証済み状態でもサーバーへ再確認する() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.DEVICE_VERIFIED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        val result = coordinator.inspect()

        assertTrue(
            result is MigrationRecoveryResult.DeviceVerified
        )

        assertEquals(1, verifyCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            store.state.first()?.stage
        )
    }

    @Test
    fun 完了済み状態を正しく認識する() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.MIGRATION_COMPLETED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.MigrationCompleted(
                sessionId = "session-001",
                deviceId = "new-device"
            ),
            coordinator.inspect()
        )

        assertEquals(1, verifyCalls)
    }

    @Test
    fun 完了済み状態では保存内容を書き換えない() = runBlocking {
        val store = stateStore()

        val originalState = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.MIGRATION_COMPLETED,
            newDeviceId = "new-device",
            updatedAt = 4000L
        )

        store.save(originalState)

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                Result.success(Unit)
            }
        )

        assertTrue(
            coordinator.inspect() is
                    MigrationRecoveryResult.MigrationCompleted
        )

        assertEquals(
            originalState,
            store.state.first()
        )
    }

    @Test
    fun 完了済みでも端末ID不一致なら成功扱いしない() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.MIGRATION_COMPLETED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("another-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.success(Unit)
            }
        )

        assertEquals(
            MigrationRecoveryResult.NeedsReview(
                stage = MigrationStage.MIGRATION_COMPLETED,
                reason = MigrationRecoveryReason.DEVICE_ID_MISMATCH
            ),
            coordinator.inspect()
        )

        assertEquals(0, verifyCalls)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            store.state.first()?.stage
        )
    }

    @Test
    fun 完了済みでもサーバー認証失敗なら成功扱いしない() = runBlocking {
        val store = stateStore()
        saveState(store, MigrationStage.MIGRATION_COMPLETED)

        var verifyCalls = 0

        val coordinator = MigrationRecoveryCoordinator(
            stateStore = store,
            identity = flowOf(
                DeviceIdentity("new-device", "new-token")
            ),
            verifyDevice = {
                verifyCalls++
                Result.failure(IOException("通信エラー"))
            }
        )

        val result = coordinator.inspect()

        assertTrue(
            result is MigrationRecoveryResult.VerificationFailed
        )

        assertFalse(
            result is MigrationRecoveryResult.MigrationCompleted
        )

        assertEquals(1, verifyCalls)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            store.state.first()?.stage
        )
    }
}