package com.p2pchat.app.data.network

import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CleanupTokenによる移行完了照会のHTTPテスト。
 *
 * MockWebServerを使用するため、
 * 実際のシグナリングサーバーには接続しない。
 *
 * Room・identity・秘密鍵は変更しない。
 */
class OkHttpMigrationCleanupTest {

    private val sessionId = "cleanup-test-session"
    private val oldDeviceId = "cleanup-test-old-device"
    private val cleanupToken = "cleanup-test-secret-token"

    /**
     * HTTPレスポンスを指定して照会する。
     */
    private suspend fun checkWithResponse(
        status: Int,
        responseBody: String
    ): Result<Boolean> {

        val server = MockWebServer()
        val client = OkHttpClient()

        try {
            server.start()

            server.enqueue(
                MockResponse.Builder()
                    .code(status)
                    .addHeader(
                        "Content-Type",
                        "application/json"
                    )
                    .body(responseBody)
                    .build()
            )

            val settings = ServerSettings(
                host = server.url("/").host,
                port = server.port
            )

            val apiClient = OkHttpApiClient(client)

            return apiClient.checkMigrationCleanup(
                server = settings,
                sessionId = sessionId,
                oldDeviceId = oldDeviceId,
                cleanupToken = cleanupToken
            )

        } finally {
            server.close()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    /**
     * 正式移行完了ならtrue。
     */
    @Test
    fun completedMigrationReturnsTrue() = runBlocking {

        val result = checkWithResponse(
            status = 200,
            responseBody = """{"completed":true}"""
        )

        assertTrue(result.isSuccess)
        assertEquals(true, result.getOrNull())
    }

    /**
     * 移行未完了ならfalse。
     */
    @Test
    fun incompleteMigrationReturnsFalse() = runBlocking {

        val result = checkWithResponse(
            status = 200,
            responseBody = """{"completed":false}"""
        )

        assertTrue(result.isSuccess)
        assertEquals(false, result.getOrNull())
    }

    /**
     * 不正なCleanupTokenは403。
     */
    @Test
    fun invalidCleanupTokenIsRejected() = runBlocking {

        val result = checkWithResponse(
            status = 403,
            responseBody = """
                {
                    "code":"forbidden",
                    "message":"invalid or expired migration cleanup credentials"
                }
            """.trimIndent()
        )

        assertTrue(result.isFailure)

        val error = result.exceptionOrNull()

        assertTrue(error is ApiException)

        assertEquals(
            403,
            (error as ApiException).status
        )
    }

    /**
     * サーバー内部エラーは完了扱いにしない。
     */
    @Test
    fun serverErrorIsRejected() = runBlocking {

        val result = checkWithResponse(
            status = 500,
            responseBody = """
                {
                    "code":"internal",
                    "message":"failed to check migration completion"
                }
            """.trimIndent()
        )

        assertTrue(result.isFailure)

        val error = result.exceptionOrNull()

        assertTrue(error is ApiException)

        assertEquals(
            500,
            (error as ApiException).status
        )
    }

    /**
     * 不正なJSONは失敗扱い。
     */
    @Test
    fun invalidJsonIsRejected() = runBlocking {

        val result = checkWithResponse(
            status = 200,
            responseBody = """{"completed":"invalid"}"""
        )

        assertTrue(result.isFailure)
    }

    /**
     * 空のCleanupTokenは通信前に拒否する。
     */
    @Test
    fun emptyCleanupTokenIsRejected() = runBlocking {

        val httpClient = OkHttpClient()

        try {
            val client = OkHttpApiClient(httpClient)

            val result = client.checkMigrationCleanup(
                server = ServerSettings(
                    host = "127.0.0.1",
                    port = 8080
                ),
                sessionId = sessionId,
                oldDeviceId = oldDeviceId,
                cleanupToken = ""
            )

            assertTrue(result.isFailure)

            assertFalse(
                result.getOrNull() == true
            )

        } finally {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    /**
     * HTTPリクエストの内容を確認する。
     *
     * MockWebServer 3のRecordedRequest APIを使用。
     */
    @Test
    fun requestContainsCorrectCleanupCredentials() = runBlocking {

        val server = MockWebServer()
        val httpClient = OkHttpClient()

        try {
            server.start()

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader(
                        "Content-Type",
                        "application/json"
                    )
                    .body("""{"completed":false}""")
                    .build()
            )

            val settings = ServerSettings(
                host = server.url("/").host,
                port = server.port
            )

            val client = OkHttpApiClient(httpClient)

            val result = client.checkMigrationCleanup(
                server = settings,
                sessionId = sessionId,
                oldDeviceId = oldDeviceId,
                cleanupToken = cleanupToken
            )

            assertTrue(result.isSuccess)

            val request = server.takeRequest()

            assertEquals(
                "POST",
                request.method
            )

            // MockWebServer 3ではurlからパスを取得する。
            assertEquals(
                "/migration/sessions/$sessionId/cleanup/check",
                request.url.encodedPath
            )

            // 本文はByteString?なのでutf8()で変換する。
            val body = request.body?.utf8().orEmpty()

            assertTrue(
                body.contains(
                    """"oldDeviceId":"$oldDeviceId""""
                )
            )

            assertTrue(
                body.contains(
                    """"cleanupToken":"$cleanupToken""""
                )
            )

        } finally {
            server.close()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }
}