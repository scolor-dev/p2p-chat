package com.p2pchat.app.data.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 実際のGoサーバーとのCleanup API通信テスト。
 *
 * ADB reverseでPCの8081番に接続する。
 *
 * ダミー認証情報のみ使用。
 * Room・identity・秘密鍵は変更しない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationCleanupLiveServerTest {

    @Test
    fun invalidCleanupTokenIsRejectedByRealServer() = runBlocking {

        val httpClient = OkHttpClient()

        try {
            val apiClient = OkHttpApiClient(httpClient)

            val result = apiClient.checkMigrationCleanup(
                server = ServerSettings(
                    host = "127.0.0.1",
                    port = 8081
                ),
                sessionId = "cleanup-live-test",
                oldDeviceId = "invalid-device",
                cleanupToken = "invalid-cleanup-token"
            )

            assertTrue(
                "不正なCleanupTokenが拒否されませんでした",
                result.isFailure
            )

            val error = result.exceptionOrNull()

            assertTrue(
                "HTTP認証エラーが返されませんでした: ${error?.javaClass?.simpleName}",
                error is ApiException
            )

            assertEquals(
                403,
                (error as ApiException).status
            )

        } finally {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }
}