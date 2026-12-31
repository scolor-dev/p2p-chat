package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.WebSocketSession
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.signaling.DisconnectReason
import com.p2pchat.app.data.signaling.IncomingSignal
import com.p2pchat.app.data.signaling.OutgoingSignal
import com.p2pchat.app.data.signaling.SignalingClient
import com.p2pchat.app.data.signaling.SignalingCodec
import com.p2pchat.app.data.signaling.SignalingState

import java.util.concurrent.atomic.AtomicLong

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

class MigrationSignalingAdapter(
    private val migrationClient: MigrationSignalingClient,
    private val server: ServerSettings,
    private val token: String,
    private val sessionId: String,
    private val allowedPeerId: String,
    private val scope: CoroutineScope
) : SignalingClient {

    private val _state =
        MutableStateFlow<SignalingState>(SignalingState.Stopped)

    override val state: StateFlow<SignalingState> =
        _state.asStateFlow()

    private val _incoming =
        MutableSharedFlow<IncomingSignal>(
            extraBufferCapacity = 64
        )

    override val incoming: SharedFlow<IncomingSignal> =
        _incoming.asSharedFlow()

    private var connectionJob: Job? = null

    @Volatile
    private var webSocketSession: WebSocketSession? = null

    private val connectionGeneration = AtomicLong(0L)

    private val connectionLock = Any()

    override fun send(signal: OutgoingSignal): Boolean {

        // 許可された旧端末以外には送信しない
        if (signal.to != allowedPeerId) {
            return false
        }

        // シグナルをJSONに変換
        val json = SignalingCodec.encode(signal)

        return synchronized(connectionLock) {

            // 接続準備が完了していなければ送信しない
            if (_state.value !is SignalingState.Ready) {
                return@synchronized false
            }

            // 接続中のWebSocketを取得
            val session = webSocketSession
                ?: return@synchronized false

            // WebSocketで送信
            session.send(json)
        }
    }

    override fun start() {

        synchronized(connectionLock) {

            // すでに接続処理が動いている場合は何もしない
            if (connectionJob?.isActive == true) {
                return
            }

            // 新しい接続世代を取得
            val generation = connectionGeneration.incrementAndGet()

            connectionJob = scope.launch {

                synchronized(connectionLock) {
                    if (generation != connectionGeneration.get()) {
                        return@launch
                    }

                    _state.value = SignalingState.Connecting(1)
                }

                try {

                    migrationClient.connect(
                        server = server,
                        token = token,
                        sessionId = sessionId,

                        onReady = { session ->

                            val accepted = synchronized(connectionLock) {

                                if (generation != connectionGeneration.get()) {
                                    false
                                } else {
                                    webSocketSession = session

                                    _state.value = SignalingState.Ready(
                                        "migration:$sessionId"
                                    )

                                    true
                                }
                            }

                            if (!accepted) {
                                session.close()
                            }
                        },

                        onSignal = { signal ->

                            val senderId = when (signal) {
                                is IncomingSignal.Offer -> signal.from
                                is IncomingSignal.Answer -> signal.from
                                is IncomingSignal.Candidate -> signal.from
                                is IncomingSignal.Reject -> signal.from
                                else -> null
                            }

                            // 現在の接続で、許可された端末からのシグナルだけ受信
                            val shouldAccept = synchronized(connectionLock) {
                                generation == connectionGeneration.get() &&
                                        senderId == allowedPeerId &&
                                        _state.value is SignalingState.Ready
                            }

                            if (shouldAccept) {
                                _incoming.emit(signal)
                            }
                        }
                    )

                } catch (e: CancellationException) {

                    throw e

                } catch (e: Exception) {

                    synchronized(connectionLock) {

                        if (generation == connectionGeneration.get()) {

                            _state.value = SignalingState.WaitingToReconnect(
                                failures = 1,
                                delayMillis = 0L,
                                reason = DisconnectReason.Failed(
                                    e.message ?: e.javaClass.simpleName
                                )
                            )
                        }
                    }

                } finally {

                    synchronized(connectionLock) {

                        if (generation == connectionGeneration.get()) {
                            webSocketSession = null
                        }
                    }
                }
            }
        }
    }

    override fun stop() {

        val sessionToClose = synchronized(connectionLock) {

            // 現在の接続世代を無効化
            connectionGeneration.incrementAndGet()

            // 接続処理をキャンセル
            connectionJob?.cancel()
            connectionJob = null

            // WebSocketセッションを取り出す
            val session = webSocketSession
            webSocketSession = null

            // 停止状態に戻す
            _state.value = SignalingState.Stopped

            session
        }

        // ロックの外でWebSocketを閉じる
        sessionToClose?.close()
    }

}