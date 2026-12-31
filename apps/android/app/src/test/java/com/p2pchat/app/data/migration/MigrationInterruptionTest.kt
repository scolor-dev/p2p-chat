package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class MigrationRegistrationInterruptionTest {

    private val server = ServerSettings("192.168.1.10", 8080)

    private val sessionId = "session-001"

    /**
     * テスト用P2P通信。
     *
     * REGISTER_RESULTの送信時だけ失敗させる。
     */
    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        lateinit var remote: FakePeerSession

        private val messages = Channel<String>(Channel.UNLIMITED)

        override val incoming: Flow<String> =
            messages.receiveAsFlow()

        private val mutableState =
            MutableStateFlow<PeerState>(PeerState.Open)

        override val state: StateFlow<PeerState> = mutableState

        var failRegisterResult = false

        var failureTriggered = false
            private set

        val sentMessages = mutableListOf<String>()

        override fun send(text: String): Boolean {
            if (state.value !is PeerState.Open) {
                return false
            }

            if (
                failRegisterResult &&
                text.contains("\"type\":\"REGISTER_RESULT\"")
            ) {
                failureTriggered = true

                // 登録結果を送信する直前に通信失敗を再現
                close()
                return false
            }

            val sent = remote.messages.trySend(text).isSuccess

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

    /**
     * 旧端末の認証情報を保持するテスト用Repository。
     */
    private class FakeDeviceRepository : DeviceRepository {

        override val identity: Flow<DeviceIdentity?> =
            flowOf(
                DeviceIdentity(
                    deviceId = "old-device",
                    token = "old-token"
                )
            )

        override suspend fun register(
            server: ServerSettings,
            name: String
        ): Result<DeviceIdentity> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun clearIdentity() {
        }

        override suspend fun prepareMigrationPublicKey(): Result<String> {
            return Result.success("test-public-key")
        }

        override suspend fun saveMigratedIdentity(
            deviceId: String,
            token: String
        ): Result<DeviceIdentity> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }
    }

    /**
     * 登録・承認の成功を再現するテスト用API。
     *
     * 実際のHTTP通信は行わない。
     */
    private class FakeApiClient : ApiClient {

        var addCalls = 0
        var approveCalls = 0
        var completeCalls = 0

        override suspend fun healthz(
            server: ServerSettings
        ): Result<Unit> = Result.success(Unit)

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

        override suspend fun addDevice(
            server: ServerSettings,
            token: String,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> {

            addCalls++

            return Result.success(
                RegisteredDevice(
                    "new-device",
                    "new-token"
                )
            )
        }

        override suspend fun approveMigrationDevice(
            server: ServerSettings,
            token: String,
            sessionId: String,
            newDeviceId: String
        ): Result<Unit> {

            approveCalls++

            return Result.success(Unit)
        }

        // pending登録の成功を再現する
        override suspend fun registerPendingMigrationDevice(
            server: ServerSettings,
            token: String,
            sessionId: String,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> {

            return addDevice(
                server = server,
                token = token,
                name = name,
                publicKey = publicKey
            )
        }

        // pending端末の承認成功を再現する
        override suspend fun approvePendingMigration(
            server: ServerSettings,
            token: String,
            sessionId: String,
            newDeviceId: String
        ): Result<Unit> {

            return approveMigrationDevice(
                server = server,
                token = token,
                sessionId = sessionId,
                newDeviceId = newDeviceId
            )
        }

        override suspend fun verifyDevice(
            server: ServerSettings,
            token: String
        ): Result<Unit> {
            return Result.success(Unit)
        }

        override suspend fun completeMigration(
            server: ServerSettings,
            token: String,
            sessionId: String
        ): Result<Unit> {

            completeCalls++

            return Result.failure(
                UnsupportedOperationException(
                    "移行完了は実行しません"
                )
            )
        }

        var abortCalls = 0
        var abortResult: Result<Unit> = Result.success(Unit)

        // 中止APIの応答を順番に返す
        val abortResults = ArrayDeque<Result<Unit>>()

        override suspend fun abortPendingMigration(
            server: ServerSettings,
            token: String,
            sessionId: String
        ): Result<Unit> {

            abortCalls++

            if (token != "old-token" || sessionId != "session-001") {
                return Result.failure(
                    IllegalArgumentException("中止要求が不正です")
                )
            }

            if (abortResults.isNotEmpty()) {
                return abortResults.removeFirst()
            }

            return abortResult
        }
    }

    private fun fakeServerSettingsRepository():
            ServerSettingsRepository {

        val settings = flowOf(server)

        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            ServerSettingsRepository::class.java.classLoader,
            arrayOf(ServerSettingsRepository::class.java)
        ) { _, method, _ ->

            when (method.name) {
                "getSettings" -> settings
                "toString" -> "FakeServerSettingsRepository"
                else -> error(
                    "このテストでは ${method.name} を使用しません"
                )
            }
        } as ServerSettingsRepository
    }

    /**
     * 登録・承認成功後にREGISTER_RESULTの送信が失敗した場合、
     * 移行完了処理へ進まないことを確認する。
     */
    @Test
    fun disconnectionAfterApprovalPreventsCompletion() = runBlocking {

        val api = FakeApiClient()

        val deviceRepository = FakeDeviceRepository()

        val migrationRepository = MigrationRepository(
            apiClient = api,
            deviceRepository = deviceRepository,
            serverSettingsRepository = fakeServerSettingsRepository()
        )

        val exchange = MigrationRegistrationExchange(
            migrationRepository = migrationRepository,
            deviceRepository = deviceRepository,
            migrationStateStore = MigrationStateStore(
                FakeMigrationPreferencesDataStore()
            )
        )

        val oldSession = FakePeerSession("new-device")
        val newSession = FakePeerSession("old-device")

        oldSession.remote = newSession
        newSession.remote = oldSession

        // 登録結果の送信時だけ通信失敗を再現
        oldSession.failRegisterResult = true

        try {
            withTimeout(5000L) {

                // 新端末から登録要求を送信
                val requestSent = newSession.send(
                    """{"type":"REGISTER_REQUEST","sessionId":"session-001","name":"New Pixel","publicKey":"new-public-key"}"""
                )

                assertTrue(
                    "登録要求を送信できませんでした",
                    requestSent
                )

                // 旧端末で登録・承認処理を実行
                val result = runCatching {
                    exchange.registerFromOldDevice(
                        session = oldSession,
                        sessionId = sessionId
                    )
                }

                assertTrue(
                    "通信失敗が検出されませんでした",
                    result.isFailure
                )
            }

            assertTrue(
                "REGISTER_RESULTの送信失敗を再現できていません",
                oldSession.failureTriggered
            )

            // 登録と承認は成功している
            assertEquals(1, api.addCalls)
            assertEquals(1, api.approveCalls)

            // 登録結果は新端末へ送信されていない
            assertFalse(
                oldSession.sentMessages.any {
                    it.contains("\"type\":\"REGISTER_RESULT\"")
                }
            )

            // 移行完了APIは実行されない
            assertEquals(0, api.completeCalls)

            // 旧端末側の接続は終了している
            assertTrue(
                oldSession.state.value is PeerState.Disconnected
            )

        } finally {
            oldSession.close()
            newSession.close()
        }
    }

    @Test
    fun pending登録中止が成功する() = runBlocking {

        val api = FakeApiClient()

        val repository = MigrationRepository(
            apiClient = api,
            deviceRepository = FakeDeviceRepository(),
            serverSettingsRepository = fakeServerSettingsRepository()
        )

        val result = repository.abortPendingMigration(
            sessionId = sessionId
        )

        assertTrue(result.isSuccess)
        assertEquals(1, api.abortCalls)
        assertEquals(0, api.completeCalls)
    }

    @Test
    fun pending登録中止失敗を成功扱いしない() = runBlocking {

        val api = FakeApiClient().apply {
            abortResult = Result.failure(
                java.io.IOException("通信エラー")
            )
        }

        val repository = MigrationRepository(
            apiClient = api,
            deviceRepository = FakeDeviceRepository(),
            serverSettingsRepository = fakeServerSettingsRepository()
        )

        val result = repository.abortPendingMigration(
            sessionId = sessionId
        )

        assertTrue(result.isFailure)
        // REGISTER_RESULT送信失敗後にpending登録を中止する
        assertEquals(1, api.abortCalls)
        assertEquals(0, api.completeCalls)
    }

    @Test
    fun pending中止は通信エラー後に再試行する() = runBlocking {

        val api = FakeApiClient().apply {
            abortResults.add(
                Result.failure(java.io.IOException("一時的な通信エラー"))
            )
            abortResults.add(
                Result.success(Unit)
            )
        }

        val deviceRepository = FakeDeviceRepository()

        val migrationRepository = MigrationRepository(
            apiClient = api,
            deviceRepository = deviceRepository,
            serverSettingsRepository = fakeServerSettingsRepository()
        )

        val exchange = MigrationRegistrationExchange(
            migrationRepository = migrationRepository,
            deviceRepository = deviceRepository,
            migrationStateStore = MigrationStateStore(
                FakeMigrationPreferencesDataStore()
            )
        )

        val oldSession = FakePeerSession("new-device")
        val newSession = FakePeerSession("old-device")

        oldSession.remote = newSession
        newSession.remote = oldSession

        oldSession.failRegisterResult = true

        try {
            withTimeout(5_000L) {

                assertTrue(
                    newSession.send(
                        """{"type":"REGISTER_REQUEST","sessionId":"session-001","name":"New Pixel","publicKey":"new-public-key"}"""
                    )
                )

                val result = runCatching {
                    exchange.registerFromOldDevice(
                        session = oldSession,
                        sessionId = sessionId
                    )
                }

                assertTrue(result.isFailure)
            }

            assertTrue(oldSession.failureTriggered)

            // 1回目は通信エラー、2回目で中止成功
            assertEquals(2, api.abortCalls)

            // 移行完了処理には進まない
            assertEquals(0, api.completeCalls)

            // 登録結果は送信されていない
            assertFalse(
                oldSession.sentMessages.any {
                    it.contains("\"type\":\"REGISTER_RESULT\"")
                }
            )

        } finally {
            oldSession.close()
            newSession.close()
        }
    }

    @Test
    fun pending中止の通信エラーが続く場合は3回で停止する() = runBlocking {

        val api = FakeApiClient().apply {
            abortResult = Result.failure(
                java.io.IOException("通信エラーが継続しています")
            )
        }

        val deviceRepository = FakeDeviceRepository()

        val migrationRepository = MigrationRepository(
            apiClient = api,
            deviceRepository = deviceRepository,
            serverSettingsRepository = fakeServerSettingsRepository()
        )

        val exchange = MigrationRegistrationExchange(
            migrationRepository = migrationRepository,
            deviceRepository = deviceRepository,
            migrationStateStore = MigrationStateStore(
                FakeMigrationPreferencesDataStore()
            )
        )

        val oldSession = FakePeerSession("new-device")
        val newSession = FakePeerSession("old-device")

        oldSession.remote = newSession
        newSession.remote = oldSession

        oldSession.failRegisterResult = true

        try {
            withTimeout(5_000L) {

                assertTrue(
                    newSession.send(
                        """{"type":"REGISTER_REQUEST","sessionId":"session-001","name":"New Pixel","publicKey":"new-public-key"}"""
                    )
                )

                val result = runCatching {
                    exchange.registerFromOldDevice(
                        session = oldSession,
                        sessionId = sessionId
                    )
                }

                assertTrue(result.isFailure)
            }

            // 最大3回で停止
            assertEquals(3, api.abortCalls)

            // 旧端末の失効につながる完了処理は禁止
            assertEquals(0, api.completeCalls)

        } finally {
            oldSession.close()
            newSession.close()
        }
    }
}
