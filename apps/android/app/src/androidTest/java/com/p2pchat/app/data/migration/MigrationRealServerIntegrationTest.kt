package com.p2pchat.app.data.migration

import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.network.OkHttpWebSocketClient
import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationRealServerIntegrationTest {

    @Test
    fun connectsToRealMigrationServer() = runBlocking {

        // テスト実行時に渡された情報を取得
        val args = InstrumentationRegistry.getArguments()

        val host = requireNotNull(args.getString("serverHost")) {
            "serverHostが指定されていません"
        }

        val sessionId = requireNotNull(args.getString("sessionId")) {
            "sessionIdが指定されていません"
        }

        val token = requireNotNull(args.getString("migrationToken")) {
            "migrationTokenが指定されていません"
        }

        val httpClient = OkHttpClient()

        val webSocketClient = OkHttpWebSocketClient(httpClient)
        val migrationClient = MigrationSignalingClient(webSocketClient)

        val ready = CompletableDeferred<Unit>()

        try {
            val job = launch {
                migrationClient.connect(
                    server = ServerSettings(
                        host = host,
                        port = 8080
                    ),
                    token = token,
                    sessionId = sessionId,
                    onReady = {
                        ready.complete(Unit)
                    },
                    onSignal = {}
                )
            }

            try {
                // Goサーバーからreadyが届くまで待つ
                withTimeout(10000L) {
                    ready.await()
                }

                // readyを受信できたことを確認
                assertTrue(ready.isCompleted)

            } finally {
                // テスト終了時に接続をキャンセル
                job.cancelAndJoin()
            }

        } finally {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }
}