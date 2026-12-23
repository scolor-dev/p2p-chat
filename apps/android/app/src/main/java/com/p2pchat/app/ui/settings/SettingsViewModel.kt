package com.p2pchat.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.p2pchat.app.P2PChatApp
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.settings.AppPreferencesRepository
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import com.p2pchat.app.data.signaling.SignalingClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * 設定画面の ViewModel。接続先の入力・検証・保存と、接続テストを行う。
 *
 * 接続テストは、保存前の入力中の値で試せる（保存してから試す必要はない）。
 */
class SettingsViewModel(
    private val repository: ServerSettingsRepository,
    private val apiClient: ApiClient,
    private val deviceRepository: DeviceRepository,
    private val signalingClient: SignalingClient,
    private val appPreferences: AppPreferencesRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private var isReRegistering = false

    init {
        viewModelScope.launch {
            val saved = repository.settings.first()
            _uiState.update {
                it.copy(
                    isLoading = false,
                    host = saved?.host.orEmpty(),
                    port = (saved?.port ?: ServerSettings.DEFAULT_PORT).toString(),
                    isSaved = saved != null,
                )
            }
        }
    }

    init {
        // この端末の deviceId を表示する（未登録なら null）
        viewModelScope.launch {
            deviceRepository.identity.collect { identity ->
                _uiState.update { it.copy(deviceId = identity?.deviceId) }
            }
        }
    }

    init {
        // シグナリングの接続状態を表示する
        viewModelScope.launch {
            signalingClient.state.collect { state ->
                _uiState.update { it.copy(signalingState = state) }
            }
        }
    }

    init {
        viewModelScope.launch {
            appPreferences.backgroundCommsEnabled.collect { enabled ->
                _uiState.update { it.copy(backgroundCommsEnabled = enabled) }
            }
        }
    }

    init {
        viewModelScope.launch {
            appPreferences.onlineStatusVisible.collect { visible ->
                _uiState.update { it.copy(onlineStatusVisible = visible) }
            }
        }
    }

    fun onReRegisterClick() {
        _uiState.update { it.copy(showReRegisterDialog = true) }
    }

    fun onReRegisterDismiss() {
        _uiState.update { it.copy(showReRegisterDialog = false) }
    }

    /**
     * 確認ダイアログで「再登録する」を押したとき。`deviceId` と token を消す（連絡先とメッセージは消さない）。
     * 消すと identity が null になり、画面は登録画面へ戻る。ダイアログを出していないとき・二重に押されたときは何もしない。
     */
    fun onReRegisterConfirm() {
        if (!_uiState.value.showReRegisterDialog || isReRegistering) return
        isReRegistering = true
        _uiState.update { it.copy(showReRegisterDialog = false) }
        viewModelScope.launch {
            try {
                deviceRepository.clearIdentity()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 消せなかったときは、もう一度押せるようにする（メッセージは出さない）
            } finally {
                isReRegistering = false
            }
        }
    }

    fun onBackgroundCommsChange(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setBackgroundCommsEnabled(enabled) }
    }

    fun onOnlineStatusVisibleChange(visible: Boolean) {
        viewModelScope.launch { appPreferences.setOnlineStatusVisible(visible) }
    }

    fun onHostChange(host: String) {
        _uiState.update {
            it.copy(host = host, hostError = false, isSaved = false, connectionTest = ConnectionTestState.Idle)
        }
    }

    fun onPortChange(port: String) {
        _uiState.update {
            it.copy(port = port, portError = false, isSaved = false, connectionTest = ConnectionTestState.Idle)
        }
    }

    fun save() {
        val settings = validate() ?: return
        viewModelScope.launch {
            repository.save(settings)
            _uiState.update { it.copy(isSaved = true) }
        }
    }

    fun testConnection() {
        val settings = validate() ?: return
        _uiState.update { it.copy(connectionTest = ConnectionTestState.Running) }
        viewModelScope.launch {
            val state = apiClient.healthz(settings).fold(
                onSuccess = { ConnectionTestState.Success },
                onFailure = { e -> ConnectionTestState.Failure(e.message ?: e.javaClass.simpleName) },
            )
            _uiState.update { it.copy(connectionTest = state) }
        }
    }

    /** 入力が正しければ [ServerSettings] を返す。誤りがあれば、エラーを画面に出して null を返す。 */
    private fun validate(): ServerSettings? {
        val state = _uiState.value
        val host = state.host.trim()
        val port = state.port.trim().toIntOrNull()?.takeIf { it in PORT_RANGE }
        val hostValid = HOST_PATTERN.matches(host)
        _uiState.update { it.copy(hostError = !hostValid, portError = port == null) }
        return if (hostValid && port != null) ServerSettings(host, port) else null
    }

    companion object {
        /**
         * IP アドレスかホスト名だけを受け付ける。
         * `http://` やポート（`:8080`）を含めて入力されたときに、気づけるようにする。
         */
        private val HOST_PATTERN = Regex("[A-Za-z0-9.-]+")
        private val PORT_RANGE = 1..65535

        /** AppContainer から部品を取り出して ViewModel を作る。 */
        val Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as P2PChatApp
                SettingsViewModel(
                    app.container.serverSettingsRepository,
                    app.container.apiClient,
                    app.container.deviceRepository,
                    app.container.signalingClient,
                    app.container.appPreferencesRepository,
                )
            }
        }
    }
}
