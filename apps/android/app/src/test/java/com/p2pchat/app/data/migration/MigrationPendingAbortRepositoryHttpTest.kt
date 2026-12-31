package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.ApiException
import com.p2pchat.app.data.network.OkHttpApiClient
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.flow.flowOf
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
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

class MigrationPendingAbortRepositoryHttpTest {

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

    private fun fakeDeviceRepository(
        identity: DeviceIdentity?
    ): DeviceRepository {

        val identityFlow = flowOf(identity)

        return Proxy.newProxyInstance(
            DeviceRepository::class.java.classLoader,
            arrayOf(DeviceRepository::class.java)
        ) { _, method, _ ->

            when (method.name) {
                "getIdentity" -> identityFlow
                else -> throw UnsupportedOperationException(
                    "Unexpected DeviceRepository call: ${method.name}"
                )
            }

        } as DeviceRepository
    }

    private fun fakeServerSettingsRepository(
        settings: ServerSettings?
    ): ServerSettingsRepository {

        val settingsFlow = flowOf(settings)

        return Proxy.newProxyInstance(
            ServerSettingsRepository::class.java.classLoader,
            arrayOf(ServerSettingsRepository::class.java)
        ) { _, method, _ ->

            when (method.name) {
                "getSettings" -> settingsFlow
                else -> throw UnsupportedOperationException(
                    "Unexpected ServerSettingsRepository call: ${method.name}"
                )
            }

        } as ServerSettingsRepository
    }

    private fun createRepository(
        identity: DeviceIdentity? = DeviceIdentity(
            deviceId = "old-device-001",
            token = "test-old-device-token"
        ),
        settings: ServerSettings? = serverSettings
    ): MigrationRepository {

        return MigrationRepository(
            apiClient = apiClient,
            deviceRepository = fakeDeviceRepository(identity),
            serverSettingsRepository =
                fakeServerSettingsRepository(settings)
        )
    }

    @Test
    fun abortSendsOldDeviceTokenAndSessionId() = runBlocking {

        mockServer.enqueue(
            MockResponse(code = 204)
        )

        val repository = createRepository()

        val result = repository.abortPendingMigration(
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

        assertEquals(1, mockServer.requestCount)
    }

    @Test
    fun abortReturnsAuthenticationFailureOn401() = runBlocking {

        mockServer.enqueue(
            MockResponse(
                code = 401,
                body = """{"code":"unauthorized","message":"Unauthorized"}"""
            )
        )

        val repository = createRepository()

        val result = repository.abortPendingMigration(
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        val error = result.exceptionOrNull()

        assertTrue(error is ApiException)

        assertEquals(
            401,
            (error as ApiException).status
        )

        assertEquals(1, mockServer.requestCount)
    }

    @Test
    fun abortDoesNotSendRequestWithoutIdentity() = runBlocking {

        val repository = createRepository(
            identity = null
        )

        val result = repository.abortPendingMigration(
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        assertEquals(
            0,
            mockServer.requestCount
        )
    }

    @Test
    fun abortDoesNotSendRequestWithoutServerSettings() = runBlocking {

        val repository = createRepository(
            settings = null
        )

        val result = repository.abortPendingMigration(
            sessionId = "session-001"
        )

        assertTrue(result.isFailure)

        assertEquals(
            0,
            mockServer.requestCount
        )
    }

    @Test
    fun abortDoesNotCallCompletionEndpoint() = runBlocking {

        mockServer.enqueue(
            MockResponse(code = 204)
        )

        val repository = createRepository()

        val result = repository.abortPendingMigration(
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