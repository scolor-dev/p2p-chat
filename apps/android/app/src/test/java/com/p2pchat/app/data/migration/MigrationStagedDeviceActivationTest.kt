package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class MigrationStagedDeviceActivationTest {

    private val sessionId = "migration-session-123"

    private val oldIdentity = DeviceIdentity(
        deviceId = "old-device",
        token = "old-token"
    )

    private val newIdentity = DeviceIdentity(
        deviceId = "new-device",
        token = "new-token"
    )

    private lateinit var staging: FakeStaging
    private lateinit var apiClient: FakeApiClient
    private lateinit var serverRepository: FakeServerRepository
    private lateinit var activation: MigrationStagedDeviceActivation

    @Before
    fun setUp() {
        staging = FakeStaging(
            StagedMigrationIdentity(
                sessionId = sessionId,
                identity = newIdentity
            )
        )

        apiClient = FakeApiClient()

        serverRepository = FakeServerRepository(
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

    @Test
    fun activate_success() = runBlocking {
        apiClient.activationResult =
            Result.success(newIdentity.deviceId)

        val result = activation.activate(sessionId)

        assertTrue(result.isSuccess)
        assertEquals(1, apiClient.activateCalls)
        assertEquals(sessionId, apiClient.lastSessionId)
        assertEquals(newIdentity.token, apiClient.lastToken)
        assertEquals(
            serverRepository.settings.value,
            apiClient.lastServer
        )
    }

    @Test
    fun activate_deviceIdMismatch() = runBlocking {
        apiClient.activationResult =
            Result.success("unexpected-device")

        val result = activation.activate(sessionId)

        assertTrue(result.isFailure)
        assertEquals(1, apiClient.activateCalls)
        assertEquals(
            newIdentity.deviceId,
            staging.pendingMigrationIdentity.value?.identity?.deviceId
        )
    }

    @Test
    fun activate_sessionMismatch() = runBlocking {
        val result = activation.activate("wrong-session")

        assertTrue(result.isFailure)
        assertEquals(0, apiClient.activateCalls)
    }

    @Test
    fun activate_serverFailure() = runBlocking {
        apiClient.activationResult =
            Result.failure(IllegalStateException("server error"))

        val result = activation.activate(sessionId)

        assertTrue(result.isFailure)
        assertEquals(1, apiClient.activateCalls)
    }

    @Test
    fun verify_success() = runBlocking {
        apiClient.verificationResult = Result.success(Unit)

        val result = activation.verify(sessionId)

        assertTrue(result.isSuccess)
        assertEquals(1, apiClient.verifyCalls)
        assertEquals(newIdentity.token, apiClient.lastToken)
        assertEquals(
            serverRepository.settings.value,
            apiClient.lastServer
        )

        // 認証成功後も仮保存情報は維持される
        assertEquals(
            newIdentity,
            staging.pendingMigrationIdentity.value?.identity
        )
    }

    @Test
    fun verify_failure() = runBlocking {
        apiClient.verificationResult =
            Result.failure(IllegalStateException("unauthorized"))

        val result = activation.verify(sessionId)

        assertTrue(result.isFailure)
        assertEquals(1, apiClient.verifyCalls)
    }

    @Test
    fun verify_sessionMismatch() = runBlocking {
        val result = activation.verify("wrong-session")

        assertTrue(result.isFailure)
        assertEquals(0, apiClient.verifyCalls)
    }

    @Test
    fun missingPendingIdentity() = runBlocking {
        staging.pending.value = null

        assertTrue(activation.activate(sessionId).isFailure)
        assertTrue(activation.verify(sessionId).isFailure)

        assertEquals(0, apiClient.activateCalls)
        assertEquals(0, apiClient.verifyCalls)
    }

    @Test
    fun missingServerSettings() = runBlocking {
        serverRepository.current.value = null

        assertTrue(activation.activate(sessionId).isFailure)
        assertTrue(activation.verify(sessionId).isFailure)

        assertEquals(0, apiClient.activateCalls)
        assertEquals(0, apiClient.verifyCalls)
    }

    @Test
    fun blankSessionId() = runBlocking {
        assertTrue(activation.activate(" ").isFailure)
        assertTrue(activation.verify("").isFailure)

        assertEquals(0, apiClient.activateCalls)
        assertEquals(0, apiClient.verifyCalls)
    }

    @Test
    fun activationDoesNotCommitIdentity() = runBlocking {
        apiClient.activationResult =
            Result.success(newIdentity.deviceId)

        apiClient.verificationResult =
            Result.success(Unit)

        assertTrue(activation.activate(sessionId).isSuccess)
        assertTrue(activation.verify(sessionId).isSuccess)

        // 正式identityは変更されない
        assertEquals(oldIdentity, staging.officialIdentity)

        // 仮保存identityも残る
        assertEquals(
            newIdentity,
            staging.pendingMigrationIdentity.value?.identity
        )

        assertEquals(0, staging.commitCalls)
        assertEquals(0, staging.discardCalls)
    }

    private class FakeStaging(
        initial: StagedMigrationIdentity?
    ) : MigrationIdentityStaging {

        val pending = MutableStateFlow(initial)

        override val pendingMigrationIdentity:
                StateFlow<StagedMigrationIdentity?> = pending

        val officialIdentity = DeviceIdentity(
            deviceId = "old-device",
            token = "old-token"
        )

        var commitCalls = 0
        var discardCalls = 0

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
            commitCalls++
        }

        override suspend fun discardMigrationIdentity(
            sessionId: String
        ) {
            discardCalls++
            pending.value = null
        }
    }

    private class FakeServerRepository(
        initial: ServerSettings?
    ) : ServerSettingsRepository {

        val current = MutableStateFlow(initial)

        override val settings: StateFlow<ServerSettings?> =
            current

        override suspend fun save(settings: ServerSettings) {
            current.value = settings
        }
    }

    private class FakeApiClient : ApiClient {

        var activateCalls = 0
        var verifyCalls = 0

        var lastSessionId: String? = null
        var lastToken: String? = null
        var lastServer: ServerSettings? = null

        var activationResult: Result<String> =
            Result.success("new-device")

        var verificationResult: Result<Unit> =
            Result.success(Unit)

        override suspend fun activatePendingMigration(
            server: ServerSettings,
            sessionId: String,
            token: String
        ): Result<String> {
            activateCalls++
            lastServer = server
            lastSessionId = sessionId
            lastToken = token

            return activationResult
        }

        override suspend fun verifyDevice(
            server: ServerSettings,
            token: String
        ): Result<Unit> {
            verifyCalls++
            lastServer = server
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
