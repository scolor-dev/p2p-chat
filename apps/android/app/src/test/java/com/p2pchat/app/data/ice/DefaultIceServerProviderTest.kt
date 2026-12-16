package com.p2pchat.app.data.ice

import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.FakeDeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ApiException
import com.p2pchat.app.data.network.IceServerEntry
import com.p2pchat.app.data.network.IceServersResponse
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import com.p2pchat.app.data.signaling.FakeSignalingClient
import com.p2pchat.app.data.signaling.SignalingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultIceServerProviderTest {

    private val turn = IceServerEntry(listOf("turn:turn.example.com:3478"), "1734567890:dev1", "secretcred")
    private val stunOnly = IceConfig.DEFAULT_STUN_SERVERS

    private class FakeApi : ApiClient {
        var result: Result<IceServersResponse> = Result.failure(IOException("not set"))

        /** 渡すと、それが完了するまで getIceServers が止まる。 */
        var gate: CompletableDeferred<Unit>? = null

        val calls = mutableListOf<Pair<ServerSettings, String>>()

        override suspend fun getIceServers(server: ServerSettings, token: String): Result<IceServersResponse> {
            calls += server to token
            gate?.await()
            return result
        }

        override suspend fun healthz(server: ServerSettings): Result<Unit> = error("unused")
        override suspend fun registerDevice(server: ServerSettings, name: String, publicKey: String): Result<RegisteredDevice> =
            error("unused")
        override suspend fun getDevice(server: ServerSettings, deviceId: String): Result<RemoteDevice> = error("unused")
    }

    private class FakeSettings(initial: ServerSettings?) : ServerSettingsRepository {
        override val settings = MutableStateFlow(initial)
        override suspend fun save(settings: ServerSettings) {
            this.settings.value = settings
        }
    }

    private inner class Env(scope: TestScope, forceRelay: Boolean = false, registered: Boolean = true) {
        var now = 0L
        val api = FakeApi()
        val devices = FakeDeviceRepository(initial = if (registered) DeviceIdentity("dev1", "tok1") else null)
        val settings = FakeSettings(ServerSettings("192.168.1.10"))
        val signaling = FakeSignalingClient(SignalingState.Stopped)
        val provider = DefaultIceServerProvider(
            apiClient = api,
            deviceRepository = devices,
            serverSettingsRepository = settings,
            signaling = signaling,
            scope = scope.backgroundScope,
            forceRelay = forceRelay,
            clock = { now },
        )

        fun succeedWith(servers: List<IceServerEntry>, ttlSeconds: Long = 100) {
            api.result = Result.success(IceServersResponse(servers, ttlSeconds))
        }
    }

    private fun TestScope.env(forceRelay: Boolean = false, registered: Boolean = true) =
        Env(this, forceRelay, registered).also {
            it.provider.start()
            runCurrent()
        }

    @Test
    fun `取得する前は公開 STUN だけ`() = runTest {
        val env = env()
        assertEquals(IceConfig(stunOnly), env.provider.current)
        assertTrue(env.api.calls.isEmpty())
    }

    @Test
    fun `シグナリングが ready になったら Bearer の token で先読みし、TURN を返す`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))

        env.signaling.state.value = SignalingState.Ready("dev1")
        runCurrent()

        assertEquals(listOf(ServerSettings("192.168.1.10") to "tok1"), env.api.calls)
        assertEquals(IceConfig(stunOnly + turn), env.provider.current)
    }

    @Test
    fun `ready が繰り返されても、期限の 8 割より前なら取り直さない`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))
        env.signaling.state.value = SignalingState.Ready("dev1")
        runCurrent()

        env.signaling.state.value = SignalingState.Connecting(1)
        runCurrent()
        env.now = 79_999
        env.signaling.state.value = SignalingState.Ready("dev1")
        runCurrent()

        assertEquals(1, env.api.calls.size)
    }

    @Test
    fun `期限の 8 割を過ぎたら取り直す`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn), ttlSeconds = 100)
        env.provider.refreshIfStale()

        env.now = 79_999
        env.provider.refreshIfStale()
        assertEquals(1, env.api.calls.size)

        env.now = 80_000
        env.provider.refreshIfStale()
        assertEquals(2, env.api.calls.size)
    }

    @Test
    fun `期限を過ぎたキャッシュは使わず、公開 STUN だけに戻る`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn), ttlSeconds = 100)
        env.provider.refreshIfStale()

        env.now = 99_999
        assertEquals(IceConfig(stunOnly + turn), env.provider.current)
        env.now = 100_000
        assertEquals(IceConfig(stunOnly), env.provider.current)
    }

    @Test
    fun `取得に失敗したら公開 STUN だけにフォールバックする`() = runTest {
        val env = env()
        env.api.result = Result.failure(IOException("unreachable"))

        env.provider.refreshIfStale()

        assertEquals(1, env.api.calls.size)
        assertEquals(IceConfig(stunOnly), env.provider.current)
    }

    @Test
    fun `401 や 404（古いサーバー）でも公開 STUN だけにフォールバックする`() = runTest {
        for (status in listOf(401, 404)) {
            val env = env()
            env.api.result = Result.failure(ApiException(status, null, null))

            env.provider.refreshIfStale()

            assertEquals(IceConfig(stunOnly), env.provider.current)
        }
    }

    @Test
    fun `失敗のあと 60 秒は取り直さず、過ぎたら取り直す`() = runTest {
        val env = env()
        env.api.result = Result.failure(IOException("unreachable"))
        env.provider.refreshIfStale()

        env.now = DefaultIceServerProvider.FAILURE_BACKOFF_MILLIS - 1
        env.provider.refreshIfStale()
        assertEquals(1, env.api.calls.size)

        env.now = DefaultIceServerProvider.FAILURE_BACKOFF_MILLIS
        env.succeedWith(listOf(turn))
        env.provider.refreshIfStale()
        assertEquals(2, env.api.calls.size)
        assertEquals(IceConfig(stunOnly + turn), env.provider.current)
    }

    @Test
    fun `取り直しに失敗しても、期限内のキャッシュは使い続ける`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn), ttlSeconds = 100)
        env.provider.refreshIfStale()

        env.now = 85_000
        env.api.result = Result.failure(IOException("unreachable"))
        env.provider.refreshIfStale()

        assertEquals(2, env.api.calls.size)
        assertEquals(IceConfig(stunOnly + turn), env.provider.current)
    }

    @Test
    fun `TURN 未設定で空のリストが返ったら公開 STUN を使う`() = runTest {
        val env = env()
        env.succeedWith(emptyList())

        env.provider.refreshIfStale()

        assertEquals(IceConfig(stunOnly), env.provider.current)
    }

    @Test
    fun `未登録なら問い合わせず、公開 STUN だけ`() = runTest {
        val env = env(registered = false)

        env.provider.refreshIfStale()

        assertTrue(env.api.calls.isEmpty())
        assertEquals(IceConfig(stunOnly), env.provider.current)
    }

    @Test
    fun `接続先のサーバーが変わったらキャッシュを捨てる`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))
        env.provider.refreshIfStale()

        env.settings.settings.value = ServerSettings("192.168.1.20")
        runCurrent()

        assertEquals(IceConfig(stunOnly), env.provider.current)
        env.provider.refreshIfStale()
        assertEquals(ServerSettings("192.168.1.20"), env.api.calls.last().first)
        assertEquals(IceConfig(stunOnly + turn), env.provider.current)
    }

    @Test
    fun `端末を登録し直したらキャッシュを捨てる`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))
        env.provider.refreshIfStale()

        env.devices.identity.value = DeviceIdentity("dev2", "tok2")
        runCurrent()

        assertEquals(IceConfig(stunOnly), env.provider.current)
    }

    @Test
    fun `取得の最中に接続先が変わったら、古い結果は使わない`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))
        env.api.gate = CompletableDeferred()
        launch { env.provider.refreshIfStale() }
        runCurrent()

        env.settings.settings.value = ServerSettings("192.168.1.20")
        runCurrent()
        env.api.gate!!.complete(Unit)
        runCurrent()

        assertEquals(IceConfig(stunOnly), env.provider.current)
    }

    @Test
    fun `同時に呼ばれても問い合わせは 1 回にまとめる`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))
        env.api.gate = CompletableDeferred()

        val a = launch { env.provider.refreshIfStale() }
        val b = launch { env.provider.refreshIfStale() }
        runCurrent()
        env.api.gate!!.complete(Unit)
        runCurrent()

        assertTrue(a.isCompleted && b.isCompleted)
        assertEquals(1, env.api.calls.size)
    }

    @Test
    fun `待つ側が取り消されても取得は続き、結果を残す`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))
        env.api.gate = CompletableDeferred()

        val waiter = launch { env.provider.refreshIfStale() }
        runCurrent()
        waiter.cancel()
        env.api.gate!!.complete(Unit)
        runCurrent()

        assertEquals(IceConfig(stunOnly + turn), env.provider.current)
    }

    @Test
    fun `中継の強制は relayOnly に反映される（フォールバック中も）`() = runTest {
        val env = env(forceRelay = true)
        assertTrue(env.provider.current.relayOnly)

        env.succeedWith(listOf(turn))
        env.provider.refreshIfStale()
        assertEquals(IceConfig(stunOnly + turn, relayOnly = true), env.provider.current)
    }

    @Test
    fun `既定では relayOnly にならない`() = runTest {
        assertFalse(env().provider.current.relayOnly)
    }

    @Test
    fun `IceConfig の toString に username と credential を出さない`() = runTest {
        val text = IceConfig(listOf(turn)).toString()

        assertTrue(text.contains("turn:turn.example.com:3478"))
        assertFalse(text.contains("1734567890:dev1"))
        assertFalse(text.contains("secretcred"))
    }

    @Test
    fun `サーバーが TURN だけを返しても、公開 STUN を先頭に入れる`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn))

        env.provider.refreshIfStale()

        assertEquals(stunOnly + turn, env.provider.current.servers)
    }

    // --- 開いている接続の ICE 再起動の時刻（millisUntilRefresh） ---

    @Test
    fun `TURN の認証情報が無ければ、取り直す時刻は無い（null）`() = runTest {
        val env = env()
        assertEquals(null, env.provider.millisUntilRefresh())

        env.succeedWith(listOf(IceServerEntry(listOf("stun:stun.example.com:3478")))) // STUN だけ
        env.provider.refreshIfStale()
        assertEquals(null, env.provider.millisUntilRefresh())
    }

    @Test
    fun `取り直す時刻は、期限の 8 割までの残り時間で、過ぎたら 0、期限切れで null`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn), ttlSeconds = 100)
        env.provider.refreshIfStale()

        assertEquals(80_000L, env.provider.millisUntilRefresh())
        env.now = 30_000
        assertEquals(50_000L, env.provider.millisUntilRefresh())
        env.now = 90_000
        assertEquals(0L, env.provider.millisUntilRefresh())
        env.now = 100_000
        assertEquals(null, env.provider.millisUntilRefresh())
    }

    @Test
    fun `取り直したら、取り直す時刻も先に延びる`() = runTest {
        val env = env()
        env.succeedWith(listOf(turn), ttlSeconds = 100)
        env.provider.refreshIfStale()

        env.now = 80_000
        env.provider.refreshIfStale()

        assertEquals(80_000L, env.provider.millisUntilRefresh())
    }
}
