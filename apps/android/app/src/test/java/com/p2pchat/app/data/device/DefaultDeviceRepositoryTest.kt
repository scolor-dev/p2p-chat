package com.p2pchat.app.data.device

import com.p2pchat.app.data.crypto.DeviceKeyStore
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ApiException
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * 通常登録・機種変更・Cleanup後の再登録防止テスト。
 *
 * JVM単体テスト。
 *
 * Android Keystore、Room、実サーバーには触れない。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultDeviceRepositoryTest {

    private val pair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    private class FakeKeyStore(
        private val pair: java.security.KeyPair,
        var fail: Boolean = false
    ) : DeviceKeyStore {

        var calls = 0

        override fun getOrCreatePublicKey(): PublicKey {
            calls++

            if (fail) {
                throw IllegalStateException("鍵を作れない")
            }

            return pair.public
        }

        override fun privateKey(): PrivateKey =
            pair.private
    }

    private class FakeApiClient(
        var result: Result<RegisteredDevice> =
            Result.success(
                RegisteredDevice(
                    "dev0000000000001",
                    "tok"
                )
            ),

        var gate: CompletableDeferred<Unit>? = null
    ) : ApiClient {

        val registerCalls =
            mutableListOf<Triple<ServerSettings, String, String>>()

        override suspend fun healthz(
            server: ServerSettings
        ): Result<Unit> = Result.success(Unit)

        override suspend fun registerDevice(
            server: ServerSettings,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> {

            registerCalls += Triple(
                server,
                name,
                publicKey
            )

            gate?.await()

            return result
        }

        override suspend fun getDevice(
            server: ServerSettings,
            deviceId: String
        ): Result<RemoteDevice> =
            error("端末登録では呼ばない")

        override suspend fun createMigrationSession(
            server: ServerSettings,
            token: String
        ): Result<MigrationSessionInfo> =
            error("端末登録テストでは移行セッションを作成しない")

        override suspend fun claimMigrationSession(
            server: ServerSettings,
            sessionId: String,
            secret: String
        ): Result<ClaimedMigration> =
            error("端末登録テストでは移行セッションを取得しない")
    }

    private class FakeIdentityStore(
        initial: DeviceIdentity? = null,
        var failSave: Boolean = false,
        var saveGate: CompletableDeferred<Unit>? = null
    ) : DeviceIdentityStore {

        override val identity =
            MutableStateFlow(initial)

        override suspend fun save(
            identity: DeviceIdentity
        ) {
            saveGate?.await()

            if (failSave) {
                throw IOException("書き込めない")
            }

            this.identity.value = identity
        }

        override suspend fun clear() {
            identity.value = null
        }
    }

    private val server =
        ServerSettings("192.168.1.10", 8080)

    private fun repository(
        keyStore: FakeKeyStore = FakeKeyStore(pair),
        api: FakeApiClient = FakeApiClient(),
        store: FakeIdentityStore = FakeIdentityStore(),
        canRegisterDevice: suspend () -> Boolean = { true }
    ) = DefaultDeviceRepository(
        keyStore = keyStore,
        apiClient = api,
        identityStore = store,
        ioDispatcher = UnconfinedTestDispatcher(),
        canRegisterDevice = canRegisterDevice
    )

    // =====================================================
    // 1. 既存の通常登録テスト
    // =====================================================

    @Test
    fun 登録に成功すると公開鍵を送り身元を保存する() = runTest {

        val api = FakeApiClient()
        val store = FakeIdentityStore()

        val result = repository(
            api = api,
            store = store
        ).register(server, "Pixel 8")

        assertEquals(
            DeviceIdentity("dev0000000000001", "tok"),
            result.getOrThrow()
        )

        assertEquals(
            DeviceIdentity("dev0000000000001", "tok"),
            store.identity.value
        )

        val (sentServer, sentName, sentKey) =
            api.registerCalls.single()

        assertEquals(server, sentServer)
        assertEquals("Pixel 8", sentName)

        assertEquals(
            Base64.getEncoder().encodeToString(
                pair.public.encoded
            ),
            sentKey
        )
    }

    @Test
    fun 登録済みなら鍵も通信も使わず保存済みの身元を返す() = runTest {

        val api = FakeApiClient()
        val keyStore = FakeKeyStore(pair)

        val saved = DeviceIdentity(
            "existing00000001",
            "oldtoken"
        )

        val result = repository(
            keyStore,
            api,
            FakeIdentityStore(saved)
        ).register(server, "Pixel 8")

        assertEquals(saved, result.getOrThrow())
        assertTrue(api.registerCalls.isEmpty())
        assertEquals(0, keyStore.calls)
    }

    @Test
    fun 鍵を作れなければKeyFailedで通信しない() = runTest {

        val api = FakeApiClient()

        val result = repository(
            FakeKeyStore(pair, fail = true),
            api
        ).register(server, "Pixel 8")

        assertTrue(
            result.exceptionOrNull() is
                    RegistrationException.KeyFailed
        )

        assertTrue(api.registerCalls.isEmpty())
    }

    @Test
    fun サーバーが400ならRejectedで保存しない() = runTest {

        val store = FakeIdentityStore()

        val api = FakeApiClient(
            Result.failure(
                ApiException(
                    400,
                    "bad-request",
                    "name must be 1-64 characters"
                )
            )
        )

        val result = repository(
            api = api,
            store = store
        ).register(server, "x")

        val error =
            result.exceptionOrNull()
                    as RegistrationException.Rejected

        assertEquals(400, error.status)
        assertEquals("bad-request", error.code)
        assertNull(store.identity.value)
    }

    @Test
    fun 通信に失敗するとNetworkで保存しない() = runTest {

        val store = FakeIdentityStore()

        val api = FakeApiClient(
            Result.failure(IOException("timeout"))
        )

        val result = repository(
            api = api,
            store = store
        ).register(server, "x")

        assertTrue(
            result.exceptionOrNull() is
                    RegistrationException.Network
        )

        assertNull(store.identity.value)
    }

    @Test
    fun 保存に失敗するとStorageFailedで登録済みと見なさない() = runTest {

        val store = FakeIdentityStore(
            failSave = true
        )

        val repository = repository(store = store)

        val result = repository.register(server, "x")

        assertTrue(
            result.exceptionOrNull() is
                    RegistrationException.StorageFailed
        )

        assertNull(repository.identity.first())
    }

    @Test
    fun 例外のメッセージにtokenを含めない() = runTest {

        val store = FakeIdentityStore(
            failSave = true
        )

        val api = FakeApiClient(
            Result.success(
                RegisteredDevice(
                    "dev0000000000001",
                    "secrettoken"
                )
            )
        )

        val error = repository(
            api = api,
            store = store
        ).register(server, "x").exceptionOrNull()!!

        assertFalse(
            error.toString().contains("secrettoken")
        )

        assertFalse(
            RegisteredDevice(
                "d",
                "secrettoken"
            ).toString().contains("secrettoken")
        )
    }

    @Test
    fun 同時に2回呼んでも通信は1回で同じ身元を返す() = runTest {

        val gate = CompletableDeferred<Unit>()

        val api = FakeApiClient(
            gate = gate
        )

        val repository = repository(api = api)

        val first = async {
            repository.register(server, "Pixel 8")
        }

        val second = async {
            repository.register(server, "Pixel 8")
        }

        testScheduler.runCurrent()

        gate.complete(Unit)

        assertEquals(1, api.registerCalls.size)

        assertEquals(
            first.await().getOrThrow(),
            second.await().getOrThrow()
        )
    }

    @Test
    fun サーバー応答後に呼び出しがキャンセルされても保存は完了する() = runTest {

        val saveGate = CompletableDeferred<Unit>()

        val store = FakeIdentityStore(
            saveGate = saveGate
        )

        val repository = repository(store = store)

        val job = launch {
            repository.register(server, "Pixel 8")
        }

        testScheduler.runCurrent()

        job.cancel()
        saveGate.complete(Unit)
        job.join()

        testScheduler.advanceUntilIdle()

        assertEquals(
            DeviceIdentity(
                "dev0000000000001",
                "tok"
            ),
            store.identity.value
        )
    }

    @Test
    fun clearIdentityで身元が消え鍵ペアは作り直さず同じ公開鍵で再登録して新しいdeviceIdになる() = runTest {

        val api = FakeApiClient()
        val keys = FakeKeyStore(pair)
        val store = FakeIdentityStore()

        val repository = repository(
            keyStore = keys,
            api = api,
            store = store
        )

        repository.register(server, "Pixel 8")

        repository.clearIdentity()

        assertNull(repository.identity.first())

        api.result = Result.success(
            RegisteredDevice(
                "dev0000000000002",
                "tok2"
            )
        )

        val again = repository.register(
            server,
            "Pixel 8"
        ).getOrThrow()

        assertEquals(
            DeviceIdentity(
                "dev0000000000002",
                "tok2"
            ),
            again
        )

        assertEquals(2, api.registerCalls.size)

        assertEquals(
            api.registerCalls[0].third,
            api.registerCalls[1].third
        )
    }

    @Test
    fun 未登録でclearIdentityしても何も起きない() = runTest {

        val repository = repository()

        repository.clearIdentity()

        assertNull(repository.identity.first())
    }

    @Test
    fun 登録の最中のclearIdentityは登録が終わってから消す() = runTest {

        val gate = CompletableDeferred<Unit>()
        val store = FakeIdentityStore()

        val repository = repository(
            api = FakeApiClient(gate = gate),
            store = store
        )

        val registering = launch {
            repository.register(server, "Pixel 8")
        }

        testScheduler.runCurrent()

        val clearing = launch {
            repository.clearIdentity()
        }

        testScheduler.runCurrent()

        gate.complete(Unit)

        registering.join()
        clearing.join()

        assertNull(store.identity.value)
    }

    // =====================================================
    // 2. 既存の機種変更identityテスト
    // =====================================================

    @Test
    fun 機種変更の認証情報を初めて保存できる() = runTest {

        val store = FakeIdentityStore()
        val repository = repository(store = store)

        val result = repository.saveMigratedIdentity(
            deviceId = "new-device",
            token = "new-token"
        )

        assertTrue(result.isSuccess)

        assertEquals(
            DeviceIdentity("new-device", "new-token"),
            result.getOrThrow()
        )

        assertEquals(
            DeviceIdentity("new-device", "new-token"),
            store.identity.value
        )
    }

    @Test
    fun 機種変更で同じ認証情報を再保存しても成功する() = runTest {

        val store = FakeIdentityStore()
        val repository = repository(store = store)

        val first = repository.saveMigratedIdentity(
            deviceId = "new-device",
            token = "new-token"
        )

        val second = repository.saveMigratedIdentity(
            deviceId = "new-device",
            token = "new-token"
        )

        assertTrue(first.isSuccess)
        assertTrue(second.isSuccess)

        assertEquals(
            first.getOrThrow(),
            second.getOrThrow()
        )

        assertEquals(
            DeviceIdentity("new-device", "new-token"),
            store.identity.value
        )
    }

    @Test
    fun 機種変更で異なる認証情報は上書きしない() = runTest {

        val existing = DeviceIdentity(
            "existing-device",
            "existing-token"
        )

        val store = FakeIdentityStore(
            initial = existing
        )

        val repository = repository(store = store)

        val result = repository.saveMigratedIdentity(
            deviceId = "another-device",
            token = "another-token"
        )

        assertTrue(result.isFailure)
        assertEquals(existing, store.identity.value)
    }

    // =====================================================
    // 3. Cleanup後の再登録防止テスト5件
    // =====================================================

    /**
     * Cleanup中の旧端末では通常登録を拒否する。
     *
     * 鍵生成もサーバー通信も行わない。
     */
    @Test
    fun cleanup中の端末は通常登録を拒否する() = runTest {

        val api = FakeApiClient()
        val keys = FakeKeyStore(pair)
        val store = FakeIdentityStore()

        val repository = repository(
            keyStore = keys,
            api = api,
            store = store,
            canRegisterDevice = { false }
        )

        val result = repository.register(
            server,
            "Revoked Pixel"
        )

        assertTrue(result.isFailure)
        assertEquals(0, keys.calls)
        assertTrue(api.registerCalls.isEmpty())
        assertNull(store.identity.value)
    }

    /**
     * 既存identityが残っていても、
     * 失効済み端末を登録成功として扱わない。
     */
    @Test
    fun 失効済みidentityが残っていても登録成功を返さない() = runTest {

        val existing = DeviceIdentity(
            "revoked-device",
            "revoked-token"
        )

        val api = FakeApiClient()
        val keys = FakeKeyStore(pair)
        val store = FakeIdentityStore(existing)

        val repository = repository(
            keyStore = keys,
            api = api,
            store = store,
            canRegisterDevice = { false }
        )

        val result = repository.register(
            server,
            "Revoked Pixel"
        )

        assertTrue(result.isFailure)

        assertEquals(existing, store.identity.value)
        assertEquals(0, keys.calls)
        assertTrue(api.registerCalls.isEmpty())
    }

    /**
     * Cleanup中は機種変更用公開鍵を準備できない。
     */
    @Test
    fun cleanup中は機種変更用公開鍵を準備できない() = runTest {

        val keys = FakeKeyStore(pair)

        val repository = repository(
            keyStore = keys,
            canRegisterDevice = { false }
        )

        val result =
            repository.prepareMigrationPublicKey()

        assertTrue(result.isFailure)
        assertEquals(0, keys.calls)
    }

    /**
     * Cleanup中は新しいidentityを保存できない。
     */
    @Test
    fun cleanup中は移行先identityを保存できない() = runTest {

        val store = FakeIdentityStore()

        val repository = repository(
            store = store,
            canRegisterDevice = { false }
        )

        val result = repository.saveMigratedIdentity(
            deviceId = "new-device",
            token = "new-token"
        )

        assertTrue(result.isFailure)
        assertNull(store.identity.value)
    }

    /**
     * サーバー通信中にCleanupが開始された場合。
     *
     * サーバー応答後に登録許可を再確認し、
     * 正式identityを保存しない。
     *
     * サーバー側の登録要求自体を
     * 取り消すテストではない。
     */
    @Test
    fun 登録途中にcleanupが始まった場合はidentityを保存しない() = runTest {

        val gate = CompletableDeferred<Unit>()

        val api = FakeApiClient(
            gate = gate
        )

        val store = FakeIdentityStore()
        val keys = FakeKeyStore(pair)

        var registrationAllowed = true

        val repository = repository(
            keyStore = keys,
            api = api,
            store = store,
            canRegisterDevice = {
                registrationAllowed
            }
        )

        val registering = async {
            repository.register(
                server,
                "Pixel 8"
            )
        }

        testScheduler.runCurrent()

        // サーバーへの登録要求は開始されている。
        assertEquals(1, api.registerCalls.size)

        // 応答待ちの間にCleanupが開始されたと仮定。
        registrationAllowed = false

        gate.complete(Unit)

        val result = registering.await()

        assertTrue(result.isFailure)

        // 端末内には正式identityを保存しない。
        assertNull(store.identity.value)

        // サーバー登録要求は既に送信されている。
        assertEquals(1, api.registerCalls.size)
    }
}