package com.p2pchat.app.data.migration

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * MigrationRecoveryCoordinatorの実機テスト。
 *
 * テスト専用DataStoreとFake APIを使用する。
 * 正式identity、通常Room、実サーバーは変更しない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationRecoveryCoordinatorTest {

    private val sessionId = "recovery-test-session"

    private val oldIdentity = DeviceIdentity(
        deviceId = "old-device",
        token = "old-token"
    )

    private val newIdentity = DeviceIdentity(
        deviceId = "new-device",
        token = "new-token"
    )

    private lateinit var testDirectory: File
    private lateinit var testScope: CoroutineScope

    private lateinit var stateStore: MigrationStateStore
    private lateinit var officialIdentity: MutableStateFlow<DeviceIdentity?>
    private lateinit var staging: FakeStaging
    private lateinit var apiClient: FakeApiClient
    private lateinit var activation: MigrationStagedDeviceActivation

    @Before
    fun setUp() {
        val context = ApplicationProvider
            .getApplicationContext<Context>()

        testDirectory = File(
            context.filesDir,
            "migration_recovery_coordinator_test"
        )

        check(
            !testDirectory.exists() ||
                    testDirectory.deleteRecursively()
        )

        check(testDirectory.mkdirs())

        testScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        val dataStore = PreferenceDataStoreFactory.create(
            scope = testScope,
            produceFile = {
                File(testDirectory, "recovery.preferences_pb")
            }
        )

        stateStore = MigrationStateStore(dataStore)

        officialIdentity = MutableStateFlow(oldIdentity)

        staging = FakeStaging(
            StagedMigrationIdentity(
                sessionId = sessionId,
                identity = newIdentity
            )
        )

        apiClient = FakeApiClient()

        val serverRepository = FakeServerRepository(
            ServerSettings(
                host = "127.0.0.1",
                port = 8080
            )
        )

        activation = MigrationStagedDeviceActivation(
            staging = staging,
            apiClient = apiClient,
            serverSettingsRepository = serverRepository
        )
    }

    @After
    fun tearDown() {
        if (::testScope.isInitialized) {
            testScope.cancel()
        }

        if (::testDirectory.isInitialized) {
            check(
                !testDirectory.exists() ||
                        testDirectory.deleteRecursively()
            )
        }
    }

    private fun coordinator(
        completionStep: MigrationCompletionStep? = null,
        verifyOfficial: suspend () -> Result<Unit> = {
            Result.success(Unit)
        }
    ) = MigrationRecoveryCoordinator(
        stateStore = stateStore,
        identity = officialIdentity,
        verifyDevice = verifyOfficial,
        identityStaging = staging,
        stagedDeviceActivation = activation,
        completionStep = completionStep
    )

    private suspend fun saveState(
        stage: MigrationStage,
        deviceId: String? = newIdentity.deviceId
    ) {
        stateStore.save(
            MigrationState(
                sessionId = sessionId,
                stage = stage,
                newDeviceId = deviceId,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    /**
     * 完了APIとローカル確定確認をFake化する。
     *
     * 実サーバーや正式Roomにはアクセスしない。
     */
    private fun completionStep(
        fake: FakeCompletion
    ): MigrationCompletionStep {

        return MigrationCompletionStep(
            migrationState = stateStore.state,

            completeMigration = { receivedSessionId, token ->
                fake.completeCalls++
                fake.lastSessionId = receivedSessionId
                fake.lastToken = token
                fake.completionResult
            },

            saveState = { state ->
                fake.saveCalls++

                if (fake.failNextSave) {
                    fake.failNextSave = false

                    throw IllegalStateException(
                        "simulated state save failure"
                    )
                }

                stateStore.save(state)
            },

            isLocalCommitComplete = { receivedSessionId, deviceId ->
                fake.localCommitChecks++

                fake.localCommitComplete &&
                        receivedSessionId == sessionId &&
                        deviceId == newIdentity.deviceId
            }
        )
    }

    /**
     * 正式identityへの切り替え完了を模擬する。
     *
     * テスト専用Flowのみ変更する。
     */
    private fun prepareOfficialIdentity() {
        staging.pending.value = null
        officialIdentity.value = newIdentity
    }

    // =========================================================
    // 既存の復旧確認テスト
    // =========================================================

    @Test
    fun noPendingMigration() = runBlocking {
        val result = coordinator().inspect()

        assertEquals(
            MigrationRecoveryResult.NoPendingMigration,
            result
        )

        assertEquals(0, apiClient.verifyCalls)
    }

    @Test
    fun dataSavedNeedsReview() = runBlocking {
        saveState(
            stage = MigrationStage.DATA_SAVED,
            deviceId = null
        )

        val result = coordinator().inspect()

        assertEquals(
            MigrationRecoveryReason.REGISTRATION_NOT_CONFIRMED,
            (result as MigrationRecoveryResult.NeedsReview).reason
        )

        assertEquals(0, apiClient.verifyCalls)
    }

    @Test
    fun registeredDeviceCanBeVerified() = runBlocking {
        saveState(MigrationStage.DEVICE_REGISTERED)

        apiClient.verificationResult = Result.success(Unit)

        val result = coordinator().inspect()

        assertTrue(
            result is MigrationRecoveryResult.DeviceVerified
        )

        assertEquals(1, apiClient.verifyCalls)
        assertEquals(newIdentity.token, apiClient.lastToken)

        // 正式identityは変更されない
        assertEquals(oldIdentity, officialIdentity.value)

        // 仮保存identityも維持される
        assertEquals(
            newIdentity,
            staging.pending.value?.identity
        )

        // 状態がDEVICE_VERIFIEDへ進んだことを確認
        val saved = stateStore.state.first()

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            saved?.stage
        )
    }

    @Test
    fun verifiedDeviceCanBeReverified() = runBlocking {
        saveState(MigrationStage.DEVICE_VERIFIED)

        apiClient.verificationResult = Result.success(Unit)

        val result = coordinator().inspect()

        assertTrue(
            result is MigrationRecoveryResult.DeviceVerified
        )

        assertEquals(1, apiClient.verifyCalls)
        assertEquals(newIdentity.token, apiClient.lastToken)
        assertEquals(oldIdentity, officialIdentity.value)
    }

    @Test
    fun sessionMismatchNeedsReview() = runBlocking {
        saveState(MigrationStage.DEVICE_REGISTERED)

        staging.pending.value = StagedMigrationIdentity(
            sessionId = "wrong-session",
            identity = newIdentity
        )

        val result = coordinator().inspect()

        assertEquals(
            MigrationRecoveryReason.PENDING_SESSION_MISMATCH,
            (result as MigrationRecoveryResult.NeedsReview).reason
        )

        assertEquals(0, apiClient.verifyCalls)
        assertEquals(oldIdentity, officialIdentity.value)
    }

    @Test
    fun deviceIdMismatchNeedsReview() = runBlocking {
        saveState(MigrationStage.DEVICE_REGISTERED)

        staging.pending.value = StagedMigrationIdentity(
            sessionId = sessionId,
            identity = DeviceIdentity(
                deviceId = "unexpected-device",
                token = "unexpected-token"
            )
        )

        val result = coordinator().inspect()

        assertEquals(
            MigrationRecoveryReason.DEVICE_ID_MISMATCH,
            (result as MigrationRecoveryResult.NeedsReview).reason
        )

        assertEquals(0, apiClient.verifyCalls)
        assertEquals(oldIdentity, officialIdentity.value)
    }

    @Test
    fun missingPendingIdentityNeedsReview() = runBlocking {
        saveState(MigrationStage.DEVICE_REGISTERED)

        staging.pending.value = null

        val result = coordinator().inspect()

        assertEquals(
            MigrationRecoveryReason.PENDING_IDENTITY_MISSING,
            (result as MigrationRecoveryResult.NeedsReview).reason
        )

        assertEquals(0, apiClient.verifyCalls)
        assertEquals(oldIdentity, officialIdentity.value)
    }

    @Test
    fun verificationFailureDoesNotAdvanceState() = runBlocking {
        saveState(MigrationStage.DEVICE_REGISTERED)

        apiClient.verificationResult = Result.failure(
            IllegalStateException("unauthorized")
        )

        val result = coordinator().inspect()

        assertTrue(
            result is MigrationRecoveryResult.VerificationFailed
        )

        assertEquals(1, apiClient.verifyCalls)
        assertEquals(oldIdentity, officialIdentity.value)

        val saved = stateStore.state.first()

        assertEquals(
            MigrationStage.DEVICE_REGISTERED,
            saved?.stage
        )
    }

    @Test
    fun completedMigrationWithPendingIdentityNeedsReview() = runBlocking {
        saveState(MigrationStage.MIGRATION_COMPLETED)

        val result = coordinator().inspect()

        assertEquals(
            MigrationRecoveryReason.PENDING_IDENTITY_REMAINS,
            (result as MigrationRecoveryResult.NeedsReview).reason
        )

        assertEquals(0, apiClient.verifyCalls)
    }

    // =========================================================
    // resumeCompletion() の追加テスト
    // =========================================================

    /**
     * 仮保存identityが残っている場合、
     * 完了APIを呼んではいけない。
     */
    @Test
    fun resumeCompletionRejectsPendingIdentity() = runBlocking {
        saveState(MigrationStage.DEVICE_VERIFIED)

        val fake = FakeCompletion()

        val result = coordinator(
            completionStep = completionStep(fake)
        ).resumeCompletion()

        assertTrue(result.isFailure)
        assertEquals(0, fake.completeCalls)
        assertEquals(0, fake.localCommitChecks)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            stateStore.state.first()?.stage
        )
    }

    /**
     * ローカル確定が未完了なら、
     * 完了APIを呼んではいけない。
     */
    @Test
    fun resumeCompletionRejectsIncompleteLocalCommit() = runBlocking {
        saveState(MigrationStage.DEVICE_VERIFIED)
        prepareOfficialIdentity()

        val fake = FakeCompletion(
            localCommitComplete = false
        )

        val result = coordinator(
            completionStep = completionStep(fake)
        ).resumeCompletion()

        assertTrue(result.isFailure)

        assertEquals(1, fake.localCommitChecks)
        assertEquals(0, fake.completeCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            stateStore.state.first()?.stage
        )
    }

    /**
     * 正式identityの認証に失敗した場合、
     * 完了APIを呼んではいけない。
     */
    @Test
    fun resumeCompletionRejectsVerificationFailure() = runBlocking {
        saveState(MigrationStage.DEVICE_VERIFIED)
        prepareOfficialIdentity()

        val fake = FakeCompletion()

        var verificationCalls = 0

        val recovery = coordinator(
            completionStep = completionStep(fake),
            verifyOfficial = {
                verificationCalls++

                Result.failure(
                    IllegalStateException("unauthorized")
                )
            }
        )

        val result = recovery.resumeCompletion()

        assertTrue(result.isFailure)

        assertEquals(1, verificationCalls)
        assertEquals(0, fake.localCommitChecks)
        assertEquals(0, fake.completeCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            stateStore.state.first()?.stage
        )
    }

    /**
     * すべての条件がそろっている場合、
     * 完了APIを実行し、完了状態を保存する。
     */
    @Test
    fun resumeCompletionSucceeds() = runBlocking {
        saveState(MigrationStage.DEVICE_VERIFIED)
        prepareOfficialIdentity()

        val fake = FakeCompletion()

        var verificationCalls = 0

        val recovery = coordinator(
            completionStep = completionStep(fake),
            verifyOfficial = {
                verificationCalls++
                Result.success(Unit)
            }
        )

        val result = recovery.resumeCompletion()

        assertTrue(result.isSuccess)

        assertEquals(1, verificationCalls)
        assertEquals(1, fake.localCommitChecks)
        assertEquals(1, fake.completeCalls)
        assertEquals(1, fake.saveCalls)

        assertEquals(sessionId, fake.lastSessionId)
        assertEquals(newIdentity.token, fake.lastToken)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            stateStore.state.first()?.stage
        )
    }

    /**
     * サーバー完了API成功後、
     * Android側の状態保存に失敗した場合を模擬する。
     *
     * 同じセッション・同じ新端末から再試行し、
     * 最終的にMIGRATION_COMPLETEDへ進めることを確認する。
     *
     * 実際のGoサーバーは呼ばない。
     */
    @Test
    fun resumeCompletionRetriesAfterStateSaveFailure() = runBlocking {
        saveState(MigrationStage.DEVICE_VERIFIED)
        prepareOfficialIdentity()

        val fake = FakeCompletion(
            failNextSave = true
        )

        val step = completionStep(fake)

        val recovery = coordinator(
            completionStep = step
        )

        // 1回目：API成功、状態保存失敗
        val firstResult = recovery.resumeCompletion()

        assertTrue(firstResult.isFailure)

        assertEquals(1, fake.completeCalls)
        assertEquals(1, fake.saveCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            stateStore.state.first()?.stage
        )

        // 2回目：同じセッションで完了APIを再実行
        val secondResult = recovery.resumeCompletion()

        assertTrue(secondResult.isSuccess)

        assertEquals(2, fake.completeCalls)
        assertEquals(2, fake.saveCalls)

        assertEquals(sessionId, fake.lastSessionId)
        assertEquals(newIdentity.token, fake.lastToken)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            stateStore.state.first()?.stage
        )
    }

    /**
     * 完了状態が保存済みなら、
     * 完了APIを重複実行しない。
     */
    @Test
    fun resumeCompletionDoesNotRepeatCompletedMigration() = runBlocking {
        saveState(MigrationStage.MIGRATION_COMPLETED)
        prepareOfficialIdentity()

        val fake = FakeCompletion()

        var verificationCalls = 0

        val recovery = coordinator(
            completionStep = completionStep(fake),
            verifyOfficial = {
                verificationCalls++
                Result.success(Unit)
            }
        )

        val result = recovery.resumeCompletion()

        assertTrue(result.isSuccess)

        assertEquals(0, verificationCalls)
        assertEquals(0, fake.localCommitChecks)
        assertEquals(0, fake.completeCalls)
        assertEquals(0, fake.saveCalls)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            stateStore.state.first()?.stage
        )
    }

    // =========================================================
    // Fake実装
    // =========================================================

    private class FakeCompletion(
        var localCommitComplete: Boolean = true,
        var completionResult: Result<Unit> = Result.success(Unit),
        var failNextSave: Boolean = false
    ) {
        var localCommitChecks = 0
        var completeCalls = 0
        var saveCalls = 0

        var lastSessionId: String? = null
        var lastToken: String? = null
    }

    private class FakeStaging(
        initial: StagedMigrationIdentity?
    ) : MigrationIdentityStaging {

        val pending = MutableStateFlow(initial)

        override val pendingMigrationIdentity:
                StateFlow<StagedMigrationIdentity?> = pending

        override suspend fun stageMigrationIdentity(
            sessionId: String,
            identity: DeviceIdentity
        ) {
            pending.value = StagedMigrationIdentity(
                sessionId = sessionId,
                identity = identity
            )
        }

        override suspend fun commitMigrationIdentity(
            sessionId: String
        ) {
            error("復旧確認中にcommitしてはいけません")
        }

        override suspend fun discardMigrationIdentity(
            sessionId: String
        ) {
            error("復旧確認中にdiscardしてはいけません")
        }
    }

    private class FakeServerRepository(
        initial: ServerSettings?
    ) : ServerSettingsRepository {

        private val current = MutableStateFlow(initial)

        override val settings: StateFlow<ServerSettings?> =
            current

        override suspend fun save(settings: ServerSettings) {
            current.value = settings
        }
    }

    private class FakeApiClient : ApiClient {

        var verifyCalls = 0
        var lastToken: String? = null

        var verificationResult: Result<Unit> =
            Result.success(Unit)

        override suspend fun verifyDevice(
            server: ServerSettings,
            token: String
        ): Result<Unit> {
            verifyCalls++
            lastToken = token
            return verificationResult
        }

        override suspend fun healthz(
            server: ServerSettings
        ): Result<Unit> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun registerDevice(
            server: ServerSettings,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun getDevice(
            server: ServerSettings,
            deviceId: String
        ): Result<RemoteDevice> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun createMigrationSession(
            server: ServerSettings,
            token: String
        ): Result<MigrationSessionInfo> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun claimMigrationSession(
            server: ServerSettings,
            sessionId: String,
            secret: String
        ): Result<ClaimedMigration> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }
    }
}