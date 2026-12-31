package com.p2pchat.app.data.network

import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 機種変更完了APIのHTTP通信を確認する。
 *
 * 実際のGoサーバーではなくMockWebServerを使用する。
 * 旧端末の失効やデータ削除は実行しない。
 */
class OkHttpMigrationCompletionTest {

    private val server = MockWebServer()

    private val apiClient = OkHttpApiClient(
        OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .build()
    )

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.close()

    private fun serverSettings() =
        ServerSettings(server.hostName, server.port)

    @Test
    fun completeMigrationが204なら成功() = runTest {

        server.enqueue(
            MockResponse.Builder()
                .code(204)
                .build()
        )

        val result = apiClient.completeMigration(
            server = serverSettings(),
            token = "new-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isSuccess)

        val request = server.takeRequest()

        assertEquals("POST", request.method)

        assertEquals(
            "/migration/sessions/session-001/complete",
            request.url.encodedPath
        )

        assertEquals(
            "Bearer new-device-token",
            request.headers["Authorization"]
        )
    }

    @Test
    fun completeMigrationが403なら失敗() = runTest {

        server.enqueue(
            MockResponse.Builder()
                .code(403)
                .body(
                    """{"code":"forbidden","message":"invalid migration session or device"}"""
                )
                .build()
        )

        val result = apiClient.completeMigration(
            server = serverSettings(),
            token = "new-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        val error = result.exceptionOrNull() as ApiException

        assertEquals(403, error.status)
        assertEquals("forbidden", error.code)
    }

    @Test
    fun completeMigrationが500なら失敗() = runTest {

        server.enqueue(
            MockResponse.Builder()
                .code(500)
                .body(
                    """{"code":"internal","message":"failed to complete migration"}"""
                )
                .build()
        )

        val result = apiClient.completeMigration(
            server = serverSettings(),
            token = "new-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        val error = result.exceptionOrNull() as ApiException

        assertEquals(500, error.status)
    }

    @Test
    fun completeMigrationで通信できなければ失敗() = runTest {

        val settings = serverSettings()

        server.close()

        val result = apiClient.completeMigration(
            server = settings,
            token = "new-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        assertTrue(
            result.exceptionOrNull() is IOException
        )
    }

    @Test
    fun completeMigrationは同じセッションで再送信できる() = runTest {

        server.enqueue(
            MockResponse.Builder()
                .code(204)
                .build()
        )

        server.enqueue(
            MockResponse.Builder()
                .code(204)
                .build()
        )

        val first = apiClient.completeMigration(
            server = serverSettings(),
            token = "new-device-token",
            sessionId = "session-001"
        )

        val second = apiClient.completeMigration(
            server = serverSettings(),
            token = "new-device-token",
            sessionId = "session-001"
        )

        assertTrue(first.isSuccess)
        assertTrue(second.isSuccess)

        assertEquals(2, server.requestCount)

        val firstRequest = server.takeRequest()
        val secondRequest = server.takeRequest()

        assertEquals(
            firstRequest.url.encodedPath,
            secondRequest.url.encodedPath
        )

        assertEquals(
            firstRequest.headers["Authorization"],
            secondRequest.headers["Authorization"]
        )
    }
}