package com.p2pchat.app.ui.settings

import com.p2pchat.app.MainDispatcherRule
import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.FakeDeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.settings.FakeAppPreferencesRepository
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import com.p2pchat.app.data.signaling.FakeSignalingClient
import com.p2pchat.app.data.signaling.SignalingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class SettingsViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private class FakeServerSettingsRepository(initial: ServerSettings? = null) : ServerSettingsRepository {
        override val settings = MutableStateFlow(initial)
        override suspend fun save(settings: ServerSettings) {
            this.settings.value = settings
        }
    }

    private class FakeApiClient(var result: Result<Unit> = Result.success(Unit)) : ApiClient {
        val calledWith = mutableListOf<ServerSettings>()
        override suspend fun healthz(server: ServerSettings): Result<Unit> {
            calledWith += server
            return result
        }

        override suspend fun registerDevice(
            server: ServerSettings,
            name: String,
            publicKey: String,
        ): Result<RegisteredDevice> = error("設定画面では呼ばない")

        override suspend fun getDevice(server: ServerSettings, deviceId: String): Result<RemoteDevice> =
            error("設定画面では呼ばない")

        override suspend fun createMigrationSession(
            server: ServerSettings,
            token: String
        ): Result<MigrationSessionInfo> {
            error("設定画面テストでは移行セッションを作成しない")
        }

        override suspend fun claimMigrationSession(
            server: ServerSettings,
            sessionId: String,
            secret: String
        ): Result<ClaimedMigration> {
            error("設定画面テストでは移行セッションを取得しない")
        }

    }

    @Test
    fun 登録済みならdeviceIdが表示され未登録ならnull() = runTest {
        val registered = SettingsViewModel(
            FakeServerSettingsRepository(),
            FakeApiClient(),
            FakeDeviceRepository(DeviceIdentity("a1b2c3d4e5f60718", "tok")),
            FakeSignalingClient(),
            FakeAppPreferencesRepository(),
        )
        val unregistered = SettingsViewModel(FakeServerSettingsRepository(), FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        assertEquals("a1b2c3d4e5f60718", registered.uiState.value.deviceId)
        assertNull(unregistered.uiState.value.deviceId)
    }

    @Test
    fun 未保存なら空欄と既定のポートが表示される() = runTest {
        val viewModel = SettingsViewModel(FakeServerSettingsRepository(), FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        val state = viewModel.uiState.value

        assertFalse(state.isLoading)
        assertEquals("", state.host)
        assertEquals("8080", state.port)
        assertFalse(state.isSaved)
    }

    @Test
    fun 保存済みの値が入力欄に読み込まれる() = runTest {
        val repository = FakeServerSettingsRepository(ServerSettings("192.168.1.10", 9000))
        val viewModel = SettingsViewModel(repository, FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        val state = viewModel.uiState.value

        assertEquals("192.168.1.10", state.host)
        assertEquals("9000", state.port)
        assertTrue(state.isSaved)
    }

    @Test
    fun 正しい入力を保存するとRepositoryに保存される() = runTest {
        val repository = FakeServerSettingsRepository()
        val viewModel = SettingsViewModel(repository, FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        viewModel.onHostChange(" 192.168.1.10 ")
        viewModel.onPortChange("8081")
        viewModel.save()

        assertEquals(ServerSettings("192.168.1.10", 8081), repository.settings.value)
        assertTrue(viewModel.uiState.value.isSaved)
    }

    @Test
    fun スキームやポート付きのホストはエラーになり保存されない() = runTest {
        val repository = FakeServerSettingsRepository()
        val viewModel = SettingsViewModel(repository, FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        viewModel.onHostChange("http://192.168.1.10:8080")
        viewModel.save()

        assertTrue(viewModel.uiState.value.hostError)
        assertNull(repository.settings.value)
    }

    @Test
    fun 範囲外のポートはエラーになり保存されない() = runTest {
        val repository = FakeServerSettingsRepository()
        val viewModel = SettingsViewModel(repository, FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        viewModel.onHostChange("192.168.1.10")
        viewModel.onPortChange("70000")
        viewModel.save()

        assertTrue(viewModel.uiState.value.portError)
        assertNull(repository.settings.value)
    }

    @Test
    fun 接続テストは保存前の入力値で行い成功を表示する() = runTest {
        val repository = FakeServerSettingsRepository()
        val apiClient = FakeApiClient()
        val viewModel = SettingsViewModel(repository, apiClient, FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        viewModel.onHostChange("10.0.2.2")
        viewModel.testConnection()

        assertEquals(listOf(ServerSettings("10.0.2.2", 8080)), apiClient.calledWith)
        assertEquals(ConnectionTestState.Success, viewModel.uiState.value.connectionTest)
        assertNull(repository.settings.value)
    }

    @Test
    fun 接続テストに失敗すると理由を表示する() = runTest {
        val apiClient = FakeApiClient(Result.failure(IOException("HTTP 500")))
        val viewModel = SettingsViewModel(FakeServerSettingsRepository(), apiClient, FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        viewModel.onHostChange("192.168.1.10")
        viewModel.testConnection()

        assertEquals(ConnectionTestState.Failure("HTTP 500"), viewModel.uiState.value.connectionTest)
    }

    @Test
    fun 入力が誤っていれば接続テストを行わない() = runTest {
        val apiClient = FakeApiClient()
        val viewModel = SettingsViewModel(FakeServerSettingsRepository(), apiClient, FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())

        viewModel.testConnection()

        assertTrue(viewModel.uiState.value.hostError)
        assertTrue(apiClient.calledWith.isEmpty())
        assertEquals(ConnectionTestState.Idle, viewModel.uiState.value.connectionTest)
    }

    @Test
    fun 入力を変えると保存済みと接続テストの結果が消える() = runTest {
        val repository = FakeServerSettingsRepository(ServerSettings("192.168.1.10"))
        val viewModel = SettingsViewModel(repository, FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), FakeAppPreferencesRepository())
        viewModel.testConnection()

        viewModel.onPortChange("9000")

        val state = viewModel.uiState.value
        assertFalse(state.isSaved)
        assertEquals(ConnectionTestState.Idle, state.connectionTest)
    }

    @Test
    fun シグナリングの接続状態が表示に反映される() = runTest {
        val signaling = FakeSignalingClient(SignalingState.Connecting(attempt = 1))
        val viewModel = SettingsViewModel(FakeServerSettingsRepository(), FakeApiClient(), FakeDeviceRepository(), signaling, FakeAppPreferencesRepository())
        assertEquals(SignalingState.Connecting(1), viewModel.uiState.value.signalingState)

        signaling.state.value = SignalingState.Ready("a1b2c3d4e5f60718")

        assertEquals(SignalingState.Ready("a1b2c3d4e5f60718"), viewModel.uiState.value.signalingState)
    }

    @Test
    fun 背面での通信は既定でオンで切り替えが保存される() = runTest {
        val preferences = FakeAppPreferencesRepository()
        val viewModel = SettingsViewModel(
            FakeServerSettingsRepository(), FakeApiClient(), FakeDeviceRepository(), FakeSignalingClient(), preferences,
        )
        assertTrue(viewModel.uiState.value.backgroundCommsEnabled)

        viewModel.onBackgroundCommsChange(false)

        assertFalse(preferences.backgroundCommsEnabled.value)
        assertFalse(viewModel.uiState.value.backgroundCommsEnabled)
    }

    private fun reRegisterViewModel(device: FakeDeviceRepository) = SettingsViewModel(
        FakeServerSettingsRepository(ServerSettings("192.168.1.10", 8080)),
        FakeApiClient(), device, FakeSignalingClient(), FakeAppPreferencesRepository(),
    )

    @Test
    fun 再登録は確認ダイアログを経ないと身元を消さない() = runTest {
        val device = FakeDeviceRepository(DeviceIdentity("a1b2c3d4e5f60718", "tok"))
        val viewModel = reRegisterViewModel(device)

        viewModel.onReRegisterConfirm()
        assertEquals(0, device.clearCalls)

        viewModel.onReRegisterClick()
        assertTrue(viewModel.uiState.value.showReRegisterDialog)
        assertEquals(0, device.clearCalls)

        viewModel.onReRegisterDismiss()
        assertFalse(viewModel.uiState.value.showReRegisterDialog)
        viewModel.onReRegisterConfirm()
        assertEquals(0, device.clearCalls)

        viewModel.onReRegisterClick()
        viewModel.onReRegisterConfirm()
        assertEquals(1, device.clearCalls)
        assertNull(device.identity.value)
        assertNull(viewModel.uiState.value.deviceId)
        assertFalse(viewModel.uiState.value.showReRegisterDialog)
    }

    @Test
    fun 再登録の確定を続けて押しても身元を消すのは1回() = runTest {
        val device = FakeDeviceRepository(DeviceIdentity("a1b2c3d4e5f60718", "tok"))
        val viewModel = reRegisterViewModel(device)

        viewModel.onReRegisterClick()
        viewModel.onReRegisterConfirm()
        viewModel.onReRegisterConfirm()

        assertEquals(1, device.clearCalls)
    }

    @Test
    fun 認証エラーでなくても再登録のダイアログを出せる() = runTest {
        val viewModel = reRegisterViewModel(FakeDeviceRepository(DeviceIdentity("a1b2c3d4e5f60718", "tok")))
        assertEquals(SignalingState.Stopped, viewModel.uiState.value.signalingState)

        viewModel.onReRegisterClick()

        assertTrue(viewModel.uiState.value.showReRegisterDialog)
    }
}
