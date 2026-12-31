package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.WebSocketClient
import com.p2pchat.app.data.network.WebSocketEvent
import com.p2pchat.app.data.network.WebSocketSession
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.signaling.IncomingSignal
import com.p2pchat.app.data.signaling.SignalingCodec
import kotlinx.coroutines.flow.collect

class MigrationSignalingClient(
    private val webSocketClient: WebSocketClient
) {

    suspend fun connect(
        server: ServerSettings,
        token: String,
        sessionId: String,
        onReady: suspend (WebSocketSession) -> Unit,
        onSignal: suspend (IncomingSignal) -> Unit
    ) {
        require(token.isNotBlank()) {
            "移行トークンがありません"
        }

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        val url = "ws://${server.host}:${server.port}/migration/ws"

        val headers = mapOf(
            "Authorization" to "Bearer $token"
        )

        var openedSession: WebSocketSession? = null
        var isReady = false

        try {
            webSocketClient.connect(url, headers).collect { event ->

                when (event) {

                    is WebSocketEvent.Opened -> {
                        openedSession = event.session
                    }

                    is WebSocketEvent.Message -> {
                        val signal = SignalingCodec.decode(event.text)

                        when (signal) {

                            is IncomingSignal.Ready -> {
                                check(
                                    signal.deviceId == "migration:$sessionId"
                                ) {
                                    "移行セッションIDが一致しません"
                                }

                                check(!isReady) {
                                    "readyを重複受信しました"
                                }

                                val session = checkNotNull(openedSession) {
                                    "WebSocketが開いていません"
                                }

                                isReady = true
                                onReady(session)
                            }

                            null -> Unit

                            else -> {
                                if (isReady) {
                                    onSignal(signal)
                                }
                            }
                        }
                    }

                    is WebSocketEvent.Closed -> {
                        throw IllegalStateException(
                            "移行用WebSocketが切断されました"
                        )
                    }

                    is WebSocketEvent.Failure -> {
                        throw IllegalStateException(
                            "移行用WebSocketの接続に失敗しました",
                            event.error
                        )
                    }
                }
            }
        } finally {
            openedSession?.close()
        }
    }
}