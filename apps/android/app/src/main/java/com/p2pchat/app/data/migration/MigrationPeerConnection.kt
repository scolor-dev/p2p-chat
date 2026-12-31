package com.p2pchat.app.data.migration

import com.p2pchat.app.data.contact.ContactRepository
import com.p2pchat.app.data.network.WebSocketClient
import com.p2pchat.app.data.peer.DefaultPeerConnector
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import com.p2pchat.app.data.peer.RtcPeerConnectionFactory
import com.p2pchat.app.data.settings.ServerSettingsRepository
import com.p2pchat.app.data.signaling.SignalingState

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class MigrationPeerConnection(
    private val repository: MigrationRepository,
    private val serverSettingsRepository: ServerSettingsRepository,
    private val webSocketClient: WebSocketClient,
    private val contactRepository: ContactRepository,
    private val rtcFactory: RtcPeerConnectionFactory,
    private val scope: CoroutineScope
) {

    private var activeAdapter: MigrationSignalingAdapter? = null
    private var activeSession: PeerSession? = null

    suspend fun connect(
        sessionId: String,
        secret: String
    ): PeerSession {

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        require(secret.isNotBlank()) {
            "移行用secretがありません"
        }

        check(activeAdapter == null) {
            "移行接続がすでに開始されています"
        }

        // 新端末で移行セッションを認証
        val claimed = repository.claimSession(
            sessionId = sessionId,
            secret = secret
        ).getOrThrow()

        // サーバー設定を取得
        val server = serverSettingsRepository.settings.first()
            ?: error("サーバーが設定されていません")

        // 移行専用WebSocketを準備
        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(
                webSocketClient
            ),
            server = server,
            token = claimed.token,
            sessionId = sessionId,
            allowedPeerId = claimed.oldDeviceId,
            scope = scope
        )

        activeAdapter = adapter

        try {
            // WebSocket接続開始
            adapter.start()

            // readyを待つ
            withTimeout(10_000L) {
                adapter.state.first {
                    it is SignalingState.Ready ||
                            it is SignalingState.Unauthorized ||
                            it is SignalingState.WaitingToReconnect
                }
            }.also { state ->
                check(state is SignalingState.Ready) {
                    "移行用WebSocketの接続に失敗しました: $state"
                }
            }

            // 既存のWebRTC接続処理を再利用
            val connector = DefaultPeerConnector(
                signaling = adapter,
                contactRepository = contactRepository,
                factory = rtcFactory,
                scope = scope
            )

            connector.start()

            // シグナル受信処理の開始機会を与える
            yield()

            // 旧端末へWebRTC接続開始
            val session = connector.connect(
                claimed.oldDeviceId
            )

            activeSession = session

            // DataChannelのOpenを待つ
            val state = withTimeout(65_000L) {
                session.state.first {
                    it is PeerState.Open ||
                            it is PeerState.Failed ||
                            it is PeerState.Disconnected
                }
            }

            check(state is PeerState.Open) {
                "WebRTC接続に失敗しました: $state"
            }

            return session

        } catch (e: Exception) {
            disconnect()
            throw e
        }
    }

    fun disconnect() {
        activeSession?.close()
        activeSession = null

        activeAdapter?.stop()
        activeAdapter = null
    }
}