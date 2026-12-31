package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.OkHttpWebSocketClient
import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class MigrationWebSocketIntegrationTest {

    @Test
    fun connectsToMigrationWebSocket() = runBlocking {

        val server = MockWebServer()
        val httpClient = OkHttpClient()

        val serverClosed = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()

        try {
            server.enqueue(
                MockResponse.Builder()
                    .webSocketUpgrade(
                        object : WebSocketListener() {

                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response
                            ) {
                                webSocket.send(
                                    """{"type":"ready","deviceId":"migration:session-001"}"""
                                )
                            }

                            override fun onClosing(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String
                            ) {
                                // クライアントからの切断要求に応答する
                                webSocket.close(1000, null)
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String
                            ) {
                                serverClosed.complete(Unit)
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?
                            ) {
                                serverClosed.completeExceptionally(t)
                            }
                        }
                    )
                    .build()
            )

            server.start()

            val webSocketClient = OkHttpWebSocketClient(httpClient)
            val migrationClient = MigrationSignalingClient(webSocketClient)

            val job = launch {
                migrationClient.connect(
                    server = ServerSettings(
                        host = server.hostName,
                        port = server.port
                    ),
                    token = "test-migration-token",
                    sessionId = "session-001",
                    onReady = {
                        ready.complete(Unit)
                    },
                    onSignal = {}
                )
            }

            try {
                // readyの受信を待つ
                try {
                    withTimeout(5000L) {
                        ready.await()
                    }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    throw AssertionError(
                        "readyの受信待ちでタイムアウトしました",
                        e
                    )
                }

                // サーバーが受信したリクエストを取得
                val request = server.takeRequest(
                    5,
                    TimeUnit.SECONDS
                )

                // 移行専用URLを確認
                assertEquals(
                    "/migration/ws",
                    request?.url?.encodedPath
                )

                // Bearer認証を確認
                assertEquals(
                    "Bearer test-migration-token",
                    request?.headers?.get("Authorization")
                )

                // readyを受信できたことを確認
                assertTrue(ready.isCompleted)

            } finally {
                // 先にクライアントの処理をキャンセルする
                // 意図的な切断を接続異常として扱わせない
                job.cancelAndJoin()

                // サーバー側で切断が完了するのを待つ
                try {
                    withTimeout(5000L) {
                        serverClosed.await()
                    }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    throw AssertionError(
                        "サーバー側WebSocketの終了待ちでタイムアウトしました",
                        e
                    )
                }
            }

        } finally {
            // HTTPクライアントのリソースを解放
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()

            // MockWebServerを終了
            server.close()
        }
    }
}
