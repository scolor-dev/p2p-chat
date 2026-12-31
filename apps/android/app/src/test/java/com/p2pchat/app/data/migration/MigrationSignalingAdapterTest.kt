package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.WebSocketClient
import com.p2pchat.app.data.network.WebSocketEvent
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.signaling.OutgoingSignal
import com.p2pchat.app.data.signaling.SdpPayload
import com.p2pchat.app.data.network.WebSocketSession
import com.p2pchat.app.data.signaling.SignalingState
import com.p2pchat.app.data.signaling.IncomingSignal
import com.p2pchat.app.data.signaling.DisconnectReason
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class MigrationSignalingAdapterTest {

    private class FakeWebSocketClient(
        private val messages: List<String> = emptyList()
    ) : WebSocketClient {

        val session = FakeSession()

        override fun connect(
            url: String,
            headers: Map<String, String>
        ): Flow<WebSocketEvent> = flow {

            emit(WebSocketEvent.Opened(session))

            emit(
                WebSocketEvent.Message(
                    """{"type":"ready","deviceId":"migration:session-001"}"""
                )
            )

            for (message in messages) {
                emit(WebSocketEvent.Message(message))
            }

            awaitCancellation()
        }

        class FakeSession : WebSocketSession {

            var sentText: String? = null
            var closed = false

            override fun send(text: String): Boolean {
                sentText = text
                return true
            }

            override fun close() {
                closed = true
            }
        }
    }

    @Test
    fun cannotSendBeforeReady() {

        val fake = FakeWebSocketClient()

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings(
                host = "127.0.0.1",
                port = 8080
            ),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = CoroutineScope(
                SupervisorJob() + Dispatchers.Unconfined
            )
        )

        val result = adapter.send(
            OutgoingSignal.Offer(
                to = "old-device",
                payload = SdpPayload("test-offer")
            )
        )

        assertFalse(result)
    }

    @Test
    fun canSendAfterReady() = runBlocking {

        val fake = FakeWebSocketClient()

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            adapter.start()

            val readyState = withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.Ready
                }
            }

            assertEquals(
                SignalingState.Ready("migration:session-001"),
                readyState
            )

            val result = adapter.send(
                OutgoingSignal.Offer(
                    to = "old-device",
                    payload = SdpPayload("test-offer")
                )
            )

            assertTrue(result)
            assertTrue(fake.session.sentText != null)

        } finally {
            adapter.stop()
            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }

    @Test
    fun cannotSendToUnauthorizedDevice() = runBlocking {

        val fake = FakeWebSocketClient()

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            adapter.start()

            withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.Ready
                }
            }

            val result = adapter.send(
                OutgoingSignal.Offer(
                    to = "unknown-device",
                    payload = SdpPayload("test-offer")
                )
            )

            assertFalse(result)
            assertEquals(null, fake.session.sentText)

        } finally {
            adapter.stop()
            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }
    @Test
    fun receivesOfferFromAllowedDevice() = runBlocking {

        val fake = FakeWebSocketClient(
            messages = listOf(
                """{"type":"offer","from":"old-device","payload":{"sdp":"test-offer"}}"""
            )
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            val received = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                withTimeout(5000L) {
                    adapter.incoming.first()
                }
            }

            adapter.start()

            val signal = received.await()

            assertEquals(
                IncomingSignal.Offer(
                    from = "old-device",
                    payload = SdpPayload("test-offer")
                ),
                signal
            )

        } finally {
            adapter.stop()
            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }

    @Test
    fun ignoresOfferFromUnauthorizedDevice() = runBlocking {

        val fake = FakeWebSocketClient(
            messages = listOf(
                """{"type":"offer","from":"unknown-device","payload":{"sdp":"bad-offer"}}""",
                """{"type":"offer","from":"old-device","payload":{"sdp":"good-offer"}}"""
            )
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            val received = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                withTimeout(5000L) {
                    adapter.incoming.first()
                }
            }

            adapter.start()

            val signal = received.await()

            assertEquals(
                IncomingSignal.Offer(
                    from = "old-device",
                    payload = SdpPayload("good-offer")
                ),
                signal
            )

        } finally {
            adapter.stop()
            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }

    @Test
    fun stopClosesWebSocketSession() = runBlocking {

        val fake = FakeWebSocketClient()

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            adapter.start()

            withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.Ready
                }
            }

            adapter.stop()

            withTimeout(5000L) {
                while (!fake.session.closed) {
                    kotlinx.coroutines.delay(10)
                }
            }

            assertTrue(fake.session.closed)

            assertEquals(
                SignalingState.Stopped,
                adapter.state.value
            )

        } finally {
            adapter.stop()
            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }

    @Test
    fun connectionFailureKeepsErrorReason() = runBlocking {

        val fake = object : WebSocketClient {
            override fun connect(
                url: String,
                headers: Map<String, String>
            ): Flow<WebSocketEvent> = flow {
                throw IllegalStateException("test connection failure")
            }
        }

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            adapter.start()

            val failedState = withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.WaitingToReconnect
                }
            }

            assertEquals(
                SignalingState.WaitingToReconnect(
                    failures = 1,
                    delayMillis = 0L,
                    reason = DisconnectReason.Failed(
                        "test connection failure"
                    )
                ),
                failedState
            )

            assertFalse(
                adapter.send(
                    OutgoingSignal.Offer(
                        to = "old-device",
                        payload = SdpPayload("test-offer")
                    )
                )
            )

        } finally {
            adapter.stop()
            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }

    @Test
    fun canReconnectAfterStop() = runBlocking {

        val sessions =
            CopyOnWriteArrayList<FakeWebSocketClient.FakeSession>()

        val fake = object : WebSocketClient {

            override fun connect(
                url: String,
                headers: Map<String, String>
            ): Flow<WebSocketEvent> = flow {

                val session = FakeWebSocketClient.FakeSession()
                sessions.add(session)

                emit(WebSocketEvent.Opened(session))

                emit(
                    WebSocketEvent.Message(
                        """{"type":"ready","deviceId":"migration:session-001"}"""
                    )
                )

                awaitCancellation()
            }
        }

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            // 1回目の接続
            adapter.start()

            withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.Ready
                }
            }

            assertEquals(1, sessions.size)

            // 接続を終了
            adapter.stop()

            assertTrue(sessions[0].closed)

            assertEquals(
                SignalingState.Stopped,
                adapter.state.value
            )

            // 2回目の接続
            adapter.start()

            withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.Ready
                }
            }

            assertEquals(2, sessions.size)

            // 新しい接続で送信できるか確認
            val result = adapter.send(
                OutgoingSignal.Offer(
                    to = "old-device",
                    payload = SdpPayload("reconnect-offer")
                )
            )

            assertTrue(result)

            assertTrue(sessions[1].sentText != null)

            assertFalse(sessions[1].closed)

        } finally {
            adapter.stop()

            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }

    @Test
    fun oldConnectionDoesNotBreakNewConnection() = runBlocking {

        val connectionCount = AtomicInteger(0)
        val releaseOldConnection = CompletableDeferred<Unit>()
        val oldConnectionFinished = CompletableDeferred<Unit>()

        val sessions =
            CopyOnWriteArrayList<FakeWebSocketClient.FakeSession>()

        val fake = object : WebSocketClient {

            override fun connect(
                url: String,
                headers: Map<String, String>
            ): Flow<WebSocketEvent> = flow {

                val number = connectionCount.incrementAndGet()
                val session = FakeWebSocketClient.FakeSession()

                sessions.add(session)

                emit(WebSocketEvent.Opened(session))

                emit(
                    WebSocketEvent.Message(
                        """{"type":"ready","deviceId":"migration:session-001"}"""
                    )
                )

                try {
                    awaitCancellation()
                } finally {
                    if (number == 1) {
                        withContext(NonCancellable) {
                            releaseOldConnection.await()
                        }
                        oldConnectionFinished.complete(Unit)
                    }
                }
            }
        }

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default
        )

        val adapter = MigrationSignalingAdapter(
            migrationClient = MigrationSignalingClient(fake),
            server = ServerSettings("127.0.0.1", 8080),
            token = "test-token",
            sessionId = "session-001",
            allowedPeerId = "old-device",
            scope = scope
        )

        try {
            // 1回目の接続
            adapter.start()

            withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.Ready
                }
            }

            // 古い接続の終了を開始
            adapter.stop()

            // 新しい接続を開始
            adapter.start()

            withTimeout(5000L) {
                adapter.state.first {
                    it is SignalingState.Ready
                }
            }

            assertEquals(2, connectionCount.get())

            // 古い接続の終了処理を再開
            releaseOldConnection.complete(Unit)

            withTimeout(5000L) {
                oldConnectionFinished.await()
            }

            // 古い接続の終了後も送信できるか確認
            withTimeout(5000L) {
                repeat(20) {
                    assertEquals(
                        SignalingState.Ready("migration:session-001"),
                        adapter.state.value
                    )

                    assertTrue(
                        adapter.send(
                            OutgoingSignal.Offer(
                                to = "old-device",
                                payload = SdpPayload("new-offer")
                            )
                        )
                    )

                    delay(10)
                }
            }

            assertFalse(sessions[1].closed)

        } finally {
            releaseOldConnection.complete(Unit)
            adapter.stop()

            scope.coroutineContext[
                kotlinx.coroutines.Job
            ]?.cancel()
        }
    }
}