package com.p2pchat.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.p2pchat.app.R
import com.p2pchat.app.data.signaling.DisconnectReason
import com.p2pchat.app.data.signaling.SignalingState
import com.p2pchat.app.ui.notification.rememberNotificationPermissionRequester
import com.p2pchat.app.ui.registration.ReRegisterDialog
import com.p2pchat.app.ui.theme.P2PChatTheme

/** 設定画面の入口。接続先のサーバー（IP アドレスとポート）を入力・保存し、接続を試せる。 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val requestNotificationPermission = rememberNotificationPermissionRequester()
    SettingsContent(
        uiState = uiState,
        onBack = onBack,
        onHostChange = viewModel::onHostChange,
        onPortChange = viewModel::onPortChange,
        onSave = viewModel::save,
        onTestConnection = viewModel::testConnection,
        onReRegisterClick = viewModel::onReRegisterClick,
        onReRegisterConfirm = viewModel::onReRegisterConfirm,
        onReRegisterDismiss = viewModel::onReRegisterDismiss,
        onBackgroundCommsChange = { enabled ->
            viewModel.onBackgroundCommsChange(enabled)
            // オンにしたときに、通知の権限を求める（拒否されても動き続ける）
            if (enabled) requestNotificationPermission()
        },
        onOnlineStatusVisibleChange = viewModel::onOnlineStatusVisibleChange,
    )
}

/** ViewModel を知らない、表示だけの部分。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsContent(
    uiState: SettingsUiState,
    onBack: () -> Unit,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onSave: () -> Unit,
    onTestConnection: () -> Unit,
    onBackgroundCommsChange: (Boolean) -> Unit = {},
    onOnlineStatusVisibleChange: (Boolean) -> Unit = {},
    onReRegisterClick: () -> Unit = {},
    onReRegisterConfirm: () -> Unit = {},
    onReRegisterDismiss: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
                },
            )
        },
    ) { innerPadding ->
        if (uiState.isLoading) {
            Box(Modifier.fillMaxSize().padding(innerPadding)) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
            return@Scaffold
        }
        if (uiState.showReRegisterDialog) {
            ReRegisterDialog(onConfirm = onReRegisterConfirm, onDismiss = onReRegisterDismiss)
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.settings_server_section), style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = uiState.host,
                onValueChange = onHostChange,
                label = { Text(stringResource(R.string.settings_host_label)) },
                placeholder = { Text("192.168.1.10") },
                supportingText = {
                    Text(
                        stringResource(
                            if (uiState.hostError) R.string.settings_host_error else R.string.settings_host_hint,
                        ),
                    )
                },
                isError = uiState.hostError,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = uiState.port,
                onValueChange = onPortChange,
                label = { Text(stringResource(R.string.settings_port_label)) },
                supportingText = if (uiState.portError) {
                    { Text(stringResource(R.string.settings_port_error)) }
                } else {
                    null
                },
                isError = uiState.portError,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onSave, enabled = !uiState.isSaved) {
                    Text(stringResource(R.string.settings_save))
                }
                OutlinedButton(
                    onClick = onTestConnection,
                    enabled = uiState.connectionTest != ConnectionTestState.Running,
                ) {
                    Text(stringResource(R.string.settings_test_connection))
                }
            }
            if (uiState.isSaved) {
                Text(stringResource(R.string.settings_saved), style = MaterialTheme.typography.bodySmall)
            }
            ConnectionTestResult(uiState.connectionTest)
            Text(stringResource(R.string.settings_background_section), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.settings_background_comms),
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = uiState.backgroundCommsEnabled, onCheckedChange = onBackgroundCommsChange)
            }
            Text(stringResource(R.string.settings_background_comms_hint), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.settings_presence_section), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.settings_presence_visible),
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = uiState.onlineStatusVisible, onCheckedChange = onOnlineStatusVisibleChange)
            }
            Text(stringResource(R.string.settings_signaling_section), style = MaterialTheme.typography.titleMedium)
            SignalingStatus(uiState.signalingState)
            Text(stringResource(R.string.settings_device_section), style = MaterialTheme.typography.titleMedium)
            SelectionContainer {
                Text(
                    text = uiState.deviceId?.let { stringResource(R.string.settings_device_id_label, it) }
                        ?: stringResource(R.string.settings_device_not_registered),
                )
            }
            // 登録済みなら、認証エラーでなくても再登録できる
            if (uiState.deviceId != null) {
                OutlinedButton(onClick = onReRegisterClick) {
                    Text(stringResource(R.string.reregister_settings_button))
                }
            }
        }
    }
}

@Composable
private fun ConnectionTestResult(state: ConnectionTestState) {
    when (state) {
        ConnectionTestState.Idle -> Unit
        ConnectionTestState.Running -> Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.settings_test_running))
        }
        ConnectionTestState.Success -> Text(
            text = stringResource(R.string.settings_test_success),
            color = MaterialTheme.colorScheme.primary,
        )
        is ConnectionTestState.Failure -> Text(
            text = stringResource(R.string.settings_test_failure, state.detail),
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/** シグナリングの接続状態。ready なら主色、つながらない理由があればエラー色で出す。 */
@Composable
private fun SignalingStatus(state: SignalingState) {
    val (text, color) = when (state) {
        SignalingState.Stopped ->
            stringResource(R.string.signaling_stopped) to MaterialTheme.colorScheme.onSurfaceVariant
        SignalingState.NotConfigured ->
            stringResource(R.string.signaling_not_configured) to MaterialTheme.colorScheme.onSurfaceVariant
        is SignalingState.Connecting ->
            stringResource(R.string.signaling_connecting, state.attempt) to MaterialTheme.colorScheme.onSurfaceVariant
        is SignalingState.Ready ->
            stringResource(R.string.signaling_ready) to MaterialTheme.colorScheme.primary
        is SignalingState.WaitingToReconnect -> stringResource(
            R.string.signaling_waiting,
            // 1 秒未満でも 0 秒と出さないように切り上げる
            ((state.delayMillis + 999) / 1000).toInt(),
            disconnectReasonText(state.reason),
        ) to MaterialTheme.colorScheme.error
        SignalingState.Unauthorized ->
            stringResource(R.string.signaling_unauthorized) to MaterialTheme.colorScheme.error
    }
    Text(text = text, color = color)
}

@Composable
private fun disconnectReasonText(reason: DisconnectReason?): String = when (reason) {
    null -> stringResource(R.string.signaling_unknown_reason)
    is DisconnectReason.Closed -> stringResource(R.string.signaling_reason_closed, reason.code)
    DisconnectReason.ReadyTimeout -> stringResource(R.string.signaling_reason_ready_timeout)
    // 例外のメッセージはそのまま出す（訳せないので）
    is DisconnectReason.Failed -> reason.detail
}

@Preview(showBackground = true)
@Composable
private fun SettingsContentPreview() {
    P2PChatTheme {
        SettingsContent(
            uiState = SettingsUiState(
                isLoading = false,
                host = "192.168.1.10",
                port = "8080",
                isSaved = true,
                connectionTest = ConnectionTestState.Success,
                deviceId = "a1b2c3d4e5f60718",
                signalingState = SignalingState.Ready("a1b2c3d4e5f60718"),
            ),
            onBack = {},
            onHostChange = {},
            onPortChange = {},
            onSave = {},
            onTestConnection = {},
        )
    }
}
