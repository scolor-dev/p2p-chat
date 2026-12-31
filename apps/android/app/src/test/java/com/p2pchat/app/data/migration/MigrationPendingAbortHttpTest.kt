package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.ApiException
import com.p2pchat.app.data.network.OkHttpApiClient
import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class MigrationPendingAbortHttpTest {

    private lateinit var mockServer: MockWebServer
    private lateinit var apiClient: OkHttpApiClient
    private lateinit var serverSettings: ServerSettings

    @Before
    fun setUp() {
        mockServer = MockWebServer()
        mockServer.start()

        apiClient = OkHttpApiClient(
            client = OkHttpClient()
        )

        serverSettings = ServerSettings(
            host = "127.0.0.1",
            port = mockServer.port
        )
    }

    @After
    fun tearDown() {
        mockServer.close()
    }

    @Test
    fun abortReturnsSuccessOn204() = runBlocking {

        mockServer.enqueue(
            MockResponse(
                code = 204
            )
        )

        val result = apiClient.abortPendingMigration(
            server = serverSettings,
            token = "test-old-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isSuccess)
        assertEquals(1, mockServer.requestCount)
    }

    @Test
    fun abortSendsCorrectRequest() = runBlocking {

        mockServer.enqueue(
            MockResponse(
                code = 204
            )
        )

        val result = apiClient.abortPendingMigration(
            server = serverSettings,
            token = "test-old-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isSuccess)

        val request = mockServer.takeRequest(
            5,
            TimeUnit.SECONDS
        )

        assertNotNull(request)

        val recorded = requireNotNull(request)

        assertEquals(
            "POST",
            recorded.method
        )

        assertEquals(
            "/migration/sessions/session-001/pending/abort",
            recorded.url.encodedPath
        )

        assertEquals(
            "Bearer test-old-device-token",
            recorded.headers["Authorization"]
        )

        assertEquals(
            0L,
            recorded.bodySize
        )
    }

    @Test
    fun abortReturnsAuthenticationErrorOn401() = runBlocking {

        mockServer.enqueue(
            MockResponse(
                code = 401,
                body = """{"code":"unauthorized","message":"Unauthorized"}"""
            )
        )

        val result = apiClient.abortPendingMigration(
            server = serverSettings,
            token = "invalid-test-token",
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        val error = result.exceptionOrNull()

        assertTrue(error is ApiException)

        val apiError = error as ApiException

        assertEquals(401, apiError.status)
        assertEquals("unauthorized", apiError.code)

        assertEquals(1, mockServer.requestCount)
    }

    @Test
    fun abortReturnsServerErrorOn500() = runBlocking {

        mockServer.enqueue(
            MockResponse(
                code = 500,
                body = """{"code":"internal_error","message":"Internal server error"}"""
            )
        )

        val result = apiClient.abortPendingMigration(
            server = serverSettings,
            token = "test-old-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        val error = result.exceptionOrNull()

        assertTrue(error is ApiException)

        val apiError = error as ApiException

        assertEquals(500, apiError.status)

        assertEquals(1, mockServer.requestCount)
    }

    @Test
    fun abortDoesNotCallCompletionEndpoint() = runBlocking {

        mockServer.enqueue(
            MockResponse(
                code = 204
            )
        )

        val result = apiClient.abortPendingMigration(
            server = serverSettings,
            token = "test-old-device-token",
            sessionId = "session-001"
        )

        assertTrue(result.isSuccess)

        val request = mockServer.takeRequest(
            5,
            TimeUnit.SECONDS
        )

        assertNotNull(request)

        val path = requireNotNull(request).url.encodedPath

        assertEquals(
            "/migration/sessions/session-001/pending/abort",
            path
        )

        assertFalse(path.contains("/complete"))
        assertFalse(path.contains("/activate"))
        assertFalse(path.contains("/register"))

        assertEquals(1, mockServer.requestCount)
    }
}