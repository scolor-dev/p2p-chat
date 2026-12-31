package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ApiException
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/**
 * 機種変更時の端末登録・承認・認証確認テスト。
 *
 * 正式identityへの直接保存は行わない。
 * 仮保存、pending有効化、認証確認、ACKの順序を検証する。
 *
 * Fake APIとFake DataStoreを使用する。
 * 実サーバー、通常Room、正式identityは変更しない。
 */
class MigrationRegistrationExchangeTest {

    private val server = ServerSettings(
        "192.168.1.10",
        8080
    )

    private val sessionId = "session-001"

    private val newIdentity = DeviceIdentity(
        "new-device",
        "new-token"
    )

    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        lateinit var remote: FakePeerSession

        private val messages =
            Channel<String>(Channel.UNLIMITED)

        val sentMessages = mutableListOf<String>()

        override val incoming: Flow<String> =
            messages.receiveAsFlow()

        private val mutableState =
            MutableStateFlow<PeerState>(PeerState.Open)

        override val state: StateFlow<PeerState> =
            mutableState

        override fun send(text: String): Boolean {
            if (state.value !is PeerState.Open) {
                return false
            }

            val sent =
                remote.messages.trySend(text).isSuccess

            if (sent) {
                sentMessages.add(text)
            }

            return sent
        }

        override fun close() {
            mutableState.value = PeerState.Disconnected
            messages.close()
        }
    }

    private class FakeDeviceRepository(
        initialIdentity: DeviceIdentity? = null,
        private val publicKey: String = "test-public-key"
    ) : DeviceRepository {

        private val mutableIdentity =
            MutableStateFlow(initialIdentity)

        override val identity: Flow<DeviceIdentity?> =
            mutableIdentity

        var savedIdentity: DeviceIdentity? = null

        override suspend fun register(
            server: ServerSettings,
            name: String
        ): Result<DeviceIdentity> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun clearIdentity() {
            mutableIdentity.value = null
        }

        override suspend fun prepareMigrationPublicKey():
                Result<String> {
            return Result.success(publicKey)
        }

        override suspend fun saveMigratedIdentity(
            deviceId: String,
            token: String
        ): Result<DeviceIdentity> {

            val identity = DeviceIdentity(
                deviceId,
                token
            )

            savedIdentity = identity
            mutableIdentity.value = identity

            return Result.success(identity)
        }
    }

    private class FakeStaging(
        var failStage: Boolean = false
    ) : MigrationIdentityStaging {

        private val mutablePending =
            MutableStateFlow<StagedMigrationIdentity?>(null)

        override val pendingMigrationIdentity:
                StateFlow<StagedMigrationIdentity?> =
            mutablePending

        var stageCalls = 0
        var commitCalls = 0
        var discardCalls = 0

        override suspend fun stageMigrationIdentity(
            sessionId: String,
            identity: DeviceIdentity
        ) {
            stageCalls++

            if (failStage) {
                throw IOException(
                    "仮保存に失敗しました"
                )
            }

            mutablePending.value =
                StagedMigrationIdentity(
                    sessionId = sessionId,
                    identity = identity
                )
        }

        override suspend fun commitMigrationIdentity(
            sessionId: String
        ) {
            commitCalls++
            error("登録段階で正式確定してはいけません")
        }

        override suspend fun discardMigrationIdentity(
            sessionId: String
        ) {
            discardCalls++
            error("登録段階で仮保存情報を削除してはいけません")
        }
    }

    private class FakeServerRepository(
        initial: ServerSettings
    ) : ServerSettingsRepository {

        private val current = MutableStateFlow(initial)

        override val settings: StateFlow<ServerSettings?> =
            current

        override suspend fun save(settings: ServerSettings) {
            current.value = settings
        }
    }

    private class FakeApiClient : ApiClient {

        var addResult: Result<RegisteredDevice> =
            Result.success(
                RegisteredDevice(
                    "new-device",
                    "new-token"
                )
            )

        var approveResult: Result<Unit> =
            Result.success(Unit)

        var activateResult: Result<String> =
            Result.success("new-device")

        var verifyResult: Result<Unit> =
            Result.success(Unit)

        val verifyResults =
            ArrayDeque<Result<Unit>>()

        var addCalls = 0
        var approveCalls = 0
        var activateCalls = 0
        var verifyCalls = 0
        var completeCalls = 0

        var receivedPublicKey: String? = null
        var receivedOldToken: String? = null
        var approvedDeviceId: String? = null
        var receivedVerifyToken: String? = null
        var receivedActivationToken: String? = null

        override suspend fun healthz(
            server: ServerSettings
        ): Result<Unit> =
            Result.success(Unit)

        override suspend fun registerDevice(
            server: ServerSettings,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> =
            Result.failure(
                UnsupportedOperationException()
            )

        override suspend fun getDevice(
            server: ServerSettings,
            deviceId: String
        ): Result<RemoteDevice> =
            Result.failure(
                UnsupportedOperationException()
            )

        override suspend fun createMigrationSession(
            server: ServerSettings,
            token: String
        ): Result<MigrationSessionInfo> =
            Result.failure(
                UnsupportedOperationException()
            )

        override suspend fun claimMigrationSession(
            server: ServerSettings,
            sessionId: String,
            secret: String
        ): Result<ClaimedMigration> =
            Result.failure(
                UnsupportedOperationException()
            )

        override suspend fun addDevice(
            server: ServerSettings,
            token: String,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> {

            addCalls++
            receivedPublicKey = publicKey
            receivedOldToken = token

            return addResult
        }

        override suspend fun approveMigrationDevice(
            server: ServerSettings,
            token: String,
            sessionId: String,
            newDeviceId: String
        ): Result<Unit> {

            approveCalls++
            approvedDeviceId = newDeviceId

            return approveResult
        }

        override suspend fun registerPendingMigrationDevice(
            server: ServerSettings,
            token: String,
            sessionId: String,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> {

            return addDevice(
                server,
                token,
                name,
                publicKey
            )
        }

        override suspend fun approvePendingMigration(
            server: ServerSettings,
            token: String,
            sessionId: String,
            newDeviceId: String
        ): Result<Unit> {

            return approveMigrationDevice(
                server,
                token,
                sessionId,
                newDeviceId
            )
        }

        override suspend fun activatePendingMigration(
            server: ServerSettings,
            sessionId: String,
            token: String
        ): Result<String> {

            activateCalls++
            receivedActivationToken = token

            return activateResult
        }

        override suspend fun verifyDevice(
            server: ServerSettings,
            token: String
        ): Result<Unit> {

            verifyCalls++
            receivedVerifyToken = token

            if (verifyResults.isNotEmpty()) {
                return verifyResults.removeFirst()
            }

            return verifyResult
        }

        override suspend fun completeMigration(
            server: ServerSettings,
            token: String,
            sessionId: String
        ): Result<Unit> {

            completeCalls++

            return Result.failure(
                UnsupportedOperationException()
            )
        }
    }

    private fun exchange(
        api: FakeApiClient,
        deviceRepository: FakeDeviceRepository,
        stateStore: MigrationStateStore =
            MigrationStateStore(
                FakeMigrationPreferencesDataStore()
            ),
        staging: FakeStaging = FakeStaging()
    ): MigrationRegistrationExchange {

        val serverRepository =
            FakeServerRepository(server)

        val migrationRepository =
            MigrationRepository(
                apiClient = api,
                deviceRepository = deviceRepository,
                serverSettingsRepository = serverRepository
            )

        val activation =
            MigrationStagedDeviceActivation(
                staging = staging,
                apiClient = api,
                serverSettingsRepository = serverRepository
            )

        return MigrationRegistrationExchange(
            migrationRepository = migrationRepository,
            deviceRepository = deviceRepository,
            migrationStateStore = stateStore,
            identityStaging = staging,
            stagedDeviceActivation = activation
        )
    }

    private fun sessions():
            Pair<FakePeerSession, FakePeerSession> {

        val oldSession =
            FakePeerSession("new-device")

        val newSession =
            FakePeerSession("old-device")

        oldSession.remote = newSession
        newSession.remote = oldSession

        return oldSession to newSession
    }

    private fun oldRepository() =
        FakeDeviceRepository(
            initialIdentity = DeviceIdentity(
                "old-device",
                "old-token"
            )
        )

    private fun newRepository() =
        FakeDeviceRepository(
            publicKey = "new-public-key"
        )

    private fun hasAck(
        session: FakePeerSession
    ): Boolean {
        return session.sentMessages.any {
            it.contains("\"type\":\"REGISTER_ACK\"")
        }
    }

    /**
     * 正常登録。
     *
     * 正式identityは変更せず、
     * 仮保存identityと認証状態を確認する。
     */
    @Test
    fun 正常な登録と承認で認証情報が仮保存される() =
        runBlocking {

            val api = FakeApiClient()
            val oldRepository = oldRepository()
            val newRepository = newRepository()

            val staging = FakeStaging()

            val stateStore =
                MigrationStateStore(
                    FakeMigrationPreferencesDataStore()
                )

            val oldExchange =
                exchange(api, oldRepository)

            val newExchange =
                exchange(
                    api,
                    newRepository,
                    stateStore,
                    staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    oldExchange.registerFromOldDevice(
                        oldSession,
                        sessionId
                    )
                }

                val newJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                oldJob.await()

                assertEquals(
                    newIdentity,
                    newJob.await()
                )
            }

            assertEquals(
                newIdentity,
                staging.pendingMigrationIdentity
                    .value?.identity
            )

            assertEquals(
                sessionId,
                staging.pendingMigrationIdentity
                    .value?.sessionId
            )

            assertNull(newRepository.identity.first())
            assertNull(newRepository.savedIdentity)

            assertEquals(1, staging.stageCalls)
            assertEquals(0, staging.commitCalls)
            assertEquals(0, staging.discardCalls)

            assertEquals(1, api.addCalls)
            assertEquals(1, api.approveCalls)
            assertEquals(1, api.activateCalls)
            assertEquals(1, api.verifyCalls)

            assertEquals(
                "new-public-key",
                api.receivedPublicKey
            )

            assertEquals(
                "old-token",
                api.receivedOldToken
            )

            assertEquals(
                "new-device",
                api.approvedDeviceId
            )

            assertEquals(
                "new-token",
                api.receivedActivationToken
            )

            assertEquals(
                "new-token",
                api.receivedVerifyToken
            )

            assertEquals(
                MigrationStage.DEVICE_VERIFIED,
                stateStore.state.first()?.stage
            )

            assertTrue(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun セッションIDが一致しない登録要求を拒否する() =
        runBlocking {

            val api = FakeApiClient()

            val oldExchange =
                exchange(api, oldRepository())

            val (oldSession, newSession) = sessions()

            val result = withTimeout(5_000L) {

                val receiving = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                newSession.send(
                    """{"type":"REGISTER_REQUEST","sessionId":"wrong-session","name":"New Pixel","publicKey":"new-public-key"}"""
                )

                receiving.await()
            }

            assertTrue(result.isFailure)
            assertEquals(0, api.addCalls)
            assertEquals(0, api.approveCalls)
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 登録失敗時は認証情報を送信しない() =
        runBlocking {

            val api = FakeApiClient().apply {
                addResult = Result.failure(
                    IOException("登録に失敗しました")
                )
            }

            val oldExchange =
                exchange(api, oldRepository())

            val (oldSession, newSession) = sessions()

            val result = withTimeout(5_000L) {

                val receiving = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                newSession.send(
                    """{"type":"REGISTER_REQUEST","sessionId":"session-001","name":"New Pixel","publicKey":"new-public-key"}"""
                )

                receiving.await()
            }

            assertTrue(result.isFailure)
            assertEquals(1, api.addCalls)
            assertEquals(0, api.approveCalls)
            assertTrue(oldSession.sentMessages.isEmpty())
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 仮保存失敗時はACKを送信しない() =
        runBlocking {

            val api = FakeApiClient()
            val newRepository = newRepository()

            val staging = FakeStaging(
                failStage = true
            )

            val oldExchange =
                exchange(api, oldRepository())

            val newExchange =
                exchange(
                    api,
                    newRepository,
                    staging = staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                val result = runCatching {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                assertTrue(result.isFailure)

                oldJob.cancel()
                oldJob.join()
            }

            assertEquals(1, staging.stageCalls)

            assertNull(
                staging.pendingMigrationIdentity.value
            )

            assertNull(newRepository.identity.first())
            assertNull(newRepository.savedIdentity)

            assertEquals(0, api.activateCalls)
            assertEquals(0, api.verifyCalls)

            assertFalse(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 正式認証失敗時はACKを送信しない() =
        runBlocking {

            val api = FakeApiClient().apply {
                verifyResult = Result.failure(
                    IOException("正式認証に失敗しました")
                )
            }

            val staging = FakeStaging()
            val newRepository = newRepository()

            val stateStore =
                MigrationStateStore(
                    FakeMigrationPreferencesDataStore()
                )

            val oldExchange =
                exchange(api, oldRepository())

            val newExchange =
                exchange(
                    api,
                    newRepository,
                    stateStore,
                    staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                val result = runCatching {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                assertTrue(result.isFailure)

                oldJob.cancel()
                oldJob.join()
            }

            assertEquals(1, api.addCalls)
            assertEquals(1, api.approveCalls)
            assertEquals(1, api.activateCalls)
            assertEquals(2, api.verifyCalls)

            assertEquals(
                newIdentity,
                staging.pendingMigrationIdentity
                    .value?.identity
            )

            assertNull(newRepository.identity.first())

            assertEquals(
                MigrationStage.DEVICE_REGISTERED,
                stateStore.state.first()?.stage
            )

            assertFalse(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 通信エラー後の再試行で認証成功するとACKを送信する() =
        runBlocking {

            val api = FakeApiClient().apply {
                verifyResults.add(
                    Result.failure(
                        IOException("一時的な通信エラー")
                    )
                )

                verifyResults.add(
                    Result.success(Unit)
                )
            }

            val staging = FakeStaging()

            val stateStore =
                MigrationStateStore(
                    FakeMigrationPreferencesDataStore()
                )

            val oldExchange =
                exchange(api, oldRepository())

            val newExchange =
                exchange(
                    api,
                    newRepository(),
                    stateStore,
                    staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    oldExchange.registerFromOldDevice(
                        oldSession,
                        sessionId
                    )
                }

                val newJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                oldJob.await()
                newJob.await()
            }

            assertEquals(2, api.verifyCalls)

            assertEquals(
                "new-token",
                api.receivedVerifyToken
            )

            assertEquals(
                newIdentity,
                staging.pendingMigrationIdentity
                    .value?.identity
            )

            assertEquals(
                MigrationStage.DEVICE_VERIFIED,
                stateStore.state.first()?.stage
            )

            assertTrue(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 通信エラーが続く場合はACKを送信しない() =
        runBlocking {

            val api = FakeApiClient().apply {
                verifyResult = Result.failure(
                    IOException("通信エラーが継続しています")
                )
            }

            val staging = FakeStaging()

            val oldExchange =
                exchange(api, oldRepository())

            val newExchange =
                exchange(
                    api,
                    newRepository(),
                    staging = staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                val result = runCatching {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                assertTrue(result.isFailure)

                oldJob.cancel()
                oldJob.join()
            }

            assertEquals(2, api.verifyCalls)

            assertEquals(
                newIdentity,
                staging.pendingMigrationIdentity
                    .value?.identity
            )

            assertFalse(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 認証拒否の場合は再試行せずACKを送信しない() =
        runBlocking {

            val api = FakeApiClient().apply {
                verifyResult = Result.failure(
                    ApiException(
                        401,
                        "unauthorized",
                        "認証されていません"
                    )
                )
            }

            val staging = FakeStaging()

            val oldExchange =
                exchange(api, oldRepository())

            val newExchange =
                exchange(
                    api,
                    newRepository(),
                    staging = staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                val result = runCatching {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                assertTrue(result.isFailure)

                oldJob.cancel()
                oldJob.join()
            }

            assertEquals(1, api.verifyCalls)

            assertEquals(
                newIdentity,
                staging.pendingMigrationIdentity
                    .value?.identity
            )

            assertFalse(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 登録状態の保存失敗時は認証確認とACKを実行しない() =
        runBlocking {

            val api = FakeApiClient()
            val staging = FakeStaging()

            val fakeDataStore =
                FakeMigrationPreferencesDataStore().apply {
                    failOnUpdateCall = 1
                }

            val stateStore =
                MigrationStateStore(fakeDataStore)

            val oldExchange =
                exchange(api, oldRepository())

            val newExchange =
                exchange(
                    api,
                    newRepository(),
                    stateStore,
                    staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                val result = runCatching {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                assertTrue(result.isFailure)

                oldJob.cancel()
                oldJob.join()
            }

            assertEquals(1, fakeDataStore.updateCalls)

            assertEquals(
                newIdentity,
                staging.pendingMigrationIdentity
                    .value?.identity
            )

            assertEquals(0, api.activateCalls)
            assertEquals(0, api.verifyCalls)

            assertNull(stateStore.state.first())

            assertFalse(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }

    @Test
    fun 認証成功状態の保存失敗時はACKを送信しない() =
        runBlocking {

            val api = FakeApiClient()
            val staging = FakeStaging()

            val fakeDataStore =
                FakeMigrationPreferencesDataStore().apply {
                    failOnUpdateCall = 2
                }

            val stateStore =
                MigrationStateStore(fakeDataStore)

            val oldExchange =
                exchange(api, oldRepository())

            val newExchange =
                exchange(
                    api,
                    newRepository(),
                    stateStore,
                    staging
                )

            val (oldSession, newSession) = sessions()

            withTimeout(5_000L) {

                val oldJob = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldExchange.registerFromOldDevice(
                            oldSession,
                            sessionId
                        )
                    }
                }

                val result = runCatching {
                    newExchange.registerOnNewDevice(
                        newSession,
                        sessionId,
                        "New Pixel"
                    )
                }

                assertTrue(result.isFailure)

                oldJob.cancel()
                oldJob.join()
            }

            assertEquals(2, fakeDataStore.updateCalls)
            assertEquals(1, api.activateCalls)
            assertEquals(1, api.verifyCalls)

            assertEquals(
                newIdentity,
                staging.pendingMigrationIdentity
                    .value?.identity
            )

            assertEquals(
                MigrationStage.DEVICE_REGISTERED,
                stateStore.state.first()?.stage
            )

            assertFalse(hasAck(newSession))
            assertEquals(0, api.completeCalls)
        }
}