package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.WebSocketClient
import com.p2pchat.app.data.network.WebSocketEvent
import com.p2pchat.app.data.network.WebSocketSession
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.signaling.IncomingSignal
import com.p2pchat.app.data.signaling.SdpPayload
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationSignalingClientTest {

    private class FakeSession : WebSocketSession {
        var closed = false

        override fun send(text: String): Boolean = true

        override fun close() {
            closed = true
        }
    }

    private class FakeWebSocketClient(
        private val messages: List<String>
    ) : WebSocketClient {

        val session = FakeSession()

        var connectedUrl: String? = null
        var connectedHeaders: Map<String, String>? = null

        override fun connect(
            url: String,
            headers: Map<String, String>
        ): Flow<WebSocketEvent> = flow {

            connectedUrl = url
            connectedHeaders = headers

            emit(WebSocketEvent.Opened(session))

            for (message in messages) {
                emit(WebSocketEvent.Message(message))
            }
        }
    }

    @Test
    fun connectsWithMigrationToken() {
        runBlocking {

            val fake = FakeWebSocketClient(
                messages = listOf(
                    """{"type":"ready","deviceId":"migration:session-001"}""",
                    """{"type":"offer","from":"old-device","payload":{"sdp":"test-offer"}}"""
                )
            )

            val client = MigrationSignalingClient(fake)

            var readyCalled = false
            val received = mutableListOf<IncomingSignal>()

            client.connect(
                server = ServerSettings("192.168.1.10", 8080),
                token = "temporary-token",
                sessionId = "session-001",
                onReady = {
                    readyCalled = true
                },
                onSignal = {
                    received.add(it)
                }
            )

            assertEquals(
                "ws://192.168.1.10:8080/migration/ws",
                fake.connectedUrl
            )

            assertEquals(
                "Bearer temporary-token",
                fake.connectedHeaders?.get("Authorization")
            )

            assertTrue(readyCalled)

            assertEquals(
                listOf(
                    IncomingSignal.Offer(
                        from = "old-device",
                        payload = SdpPayload("test-offer")
                    )
                ),
                received
            )

            assertTrue(fake.session.closed)
        }
    }

    @Test
    fun rejectsWrongMigrationSession() {
        runBlocking {

            val fake = FakeWebSocketClient(
                messages = listOf(
                    """{"type":"ready","deviceId":"migration:wrong-session"}"""
                )
            )

            val client = MigrationSignalingClient(fake)

            var readyCalled = false

            val result = runCatching {
                client.connect(
                    server = ServerSettings("192.168.1.10", 8080),
                    token = "temporary-token",
                    sessionId = "session-001",
                    onReady = {
                        readyCalled = true
                    },
                    onSignal = {}
                )
            }

            assertTrue(result.isFailure)
            assertTrue(!readyCalled)
            assertTrue(fake.session.closed)
        }
    }
}