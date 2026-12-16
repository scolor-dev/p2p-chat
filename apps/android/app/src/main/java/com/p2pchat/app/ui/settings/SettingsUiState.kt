package com.p2pchat.app.ui.settings

import com.p2pchat.app.data.signaling.SignalingState

/** 設定画面が表示に使う状態。 */
data class SettingsUiState(
    /** 保存済みの値を読み込み終わるまで true（入力欄がちらつかないように、読み込み中は表示しない）。 */
    val isLoading: Boolean = true,
    val host: String = "",
    /** 入力途中の値も持つので、文字列のまま持つ。 */
    val port: String = "",
    val hostError: Boolean = false,
    val portError: Boolean = false,
    /** 入力中の値が保存済みの値と同じなら true。 */
    val isSaved: Boolean = false,
    val connectionTest: ConnectionTestState = ConnectionTestState.Idle,
    /** この端末の `deviceId`。未登録なら null。 */
    val deviceId: String? = null,
    /** シグナリングサーバーとの接続状態。 */
    val signalingState: SignalingState = SignalingState.Stopped,
    /** 「バックグラウンドでも通信する」。既定はオン。 */
    val backgroundCommsEnabled: Boolean = true,
    /** 自分のオンライン状態を相手へ見せるか。既定はオン。 */
    val onlineStatusVisible: Boolean = true,
    /** 「この端末を再登録する」の確認ダイアログを出している。 */
    val showReRegisterDialog: Boolean = false,
)

/** 接続テスト（`GET /healthz`）の状態。 */
sealed interface ConnectionTestState {
    data object Idle : ConnectionTestState
    data object Running : ConnectionTestState
    data object Success : ConnectionTestState

    /** [detail] は例外のメッセージなど、原因の手がかり。 */
    data class Failure(val detail: String) : ConnectionTestState
}
