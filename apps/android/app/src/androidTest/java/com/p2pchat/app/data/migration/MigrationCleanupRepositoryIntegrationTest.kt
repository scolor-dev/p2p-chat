package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.OkHttpApiClient
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CleanupTokenによる完了照会と確認済み状態保存の統合テスト。
 *
 * 実際のRoom・DataStore・正式identityは変更しない。
 */
class MigrationCleanupRepositoryIntegrationTest {

    private val sessionId = "cleanup-integration-session"
    private val oldDeviceId = "cleanup-integration-old-device"
    private val cleanupToken = "cleanup-integration-token"

    private data class TestResult(
        val result: Result<Boolean>,
        val saveCount: Int,
        val requestCount: Int
    )

    /**
     * MockWebServerとテスト用Repositoryを組み立てる。
     */
    private suspend fun runScenario(
        status: Int,
        responseBody: String,
        currentDeviceId: String? = oldDeviceId,
        saveShouldFail: Boolean = false
    ): TestResult {

        val server = MockWebServer()
        val httpClient = OkHttpClient()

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

            val settingsRepository =
                FakeServerSettingsRepository(settings)

            val deviceRepository =
                FakeDeviceRepository(
                    currentDeviceId?.let {
                        DeviceIdentity(
                            deviceId = it,
                            token = "test-official-token"
                        )
                    }
                )

            val savedSession =
                DataStoreDeviceIdentityStore.CleanupSession(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId,
                    cleanupToken = cleanupToken
                )

            var saveCount = 0

            val repository = MigrationRepository(
                apiClient = OkHttpApiClient(httpClient),
                deviceRepository = deviceRepository,
                serverSettingsRepository = settingsRepository,
                cleanupSession = flowOf(savedSession),

                markCleanupVerified = { verifiedSessionId, verifiedDeviceId ->

                    assertEquals(
                        sessionId,
                        verifiedSessionId
                    )

                    assertEquals(
                        oldDeviceId,
                        verifiedDeviceId
                    )

                    if (saveShouldFail) {
                        throw IllegalStateException(
                            "テスト用の保存失敗"
                        )
                    }

                    saveCount++
                }
            )

            val result =
                repository.checkSavedMigrationCleanup()

            return TestResult(
                result = result,
                saveCount = saveCount,
                requestCount = server.requestCount
            )

        } finally {
            server.close()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    /**
     * completed=trueなら確認済み状態を保存する。
     */
    @Test
    fun completedTrueSavesVerifiedState() = runBlocking {

        val test = runScenario(
            status = 200,
            responseBody = """{"completed":true}"""
        )

        assertTrue(test.result.isSuccess)
        assertEquals(true, test.result.getOrNull())
        assertEquals(1, test.saveCount)
        assertEquals(1, test.requestCount)
    }

    /**
     * completed=falseなら保存しない。
     */
    @Test
    fun completedFalseDoesNotSave() = runBlocking {

        val test = runScenario(
            status = 200,
            responseBody = """{"completed":false}"""
        )

        assertTrue(test.result.isSuccess)
        assertEquals(false, test.result.getOrNull())
        assertEquals(0, test.saveCount)
    }

    /**
     * 認証失敗なら保存しない。
     */
    @Test
    fun forbiddenDoesNotSave() = runBlocking {

        val test = runScenario(
            status = 403,
            responseBody = """
                {
                    "code":"forbidden",
                    "message":"invalid cleanup credentials"
                }
            """.trimIndent()
        )

        assertTrue(test.result.isFailure)
        assertEquals(0, test.saveCount)
    }

    /**
     * サーバー確認成功後でも、
     * ローカル保存に失敗したら成功扱いにしない。
     */
    @Test
    fun storageFailureDoesNotReturnSuccess() = runBlocking {

        val test = runScenario(
            status = 200,
            responseBody = """{"completed":true}""",
            saveShouldFail = true
        )

        assertTrue(test.result.isFailure)
        assertEquals(0, test.saveCount)
    }

    /**
     * 現在の端末IDが保存済み旧端末IDと違う場合、
     * サーバー照会前に拒否する。
     */
    @Test
    fun differentDeviceIdIsRejected() = runBlocking {

        val test = runScenario(
            status = 200,
            responseBody = """{"completed":true}""",
            currentDeviceId = "different-device"
        )

        assertTrue(test.result.isFailure)
        assertEquals(0, test.saveCount)
        assertEquals(0, test.requestCount)
    }

    /**
     * テスト専用DeviceRepository。
     *
     * 本番の端末情報には触れない。
     */
    private class FakeDeviceRepository(
        initialIdentity: DeviceIdentity?
    ) : DeviceRepository {

        override val identity: Flow<DeviceIdentity?> =
            flowOf(initialIdentity)

        override suspend fun register(
            server: ServerSettings,
            name: String
        ): Result<DeviceIdentity> {
            return Result.failure(
                UnsupportedOperationException(
                    "テストでは端末登録しません"
                )
            )
        }

        override suspend fun clearIdentity() {
            throw UnsupportedOperationException(
                "テストではidentityを削除しません"
            )
        }
    }

    /**
     * テスト専用サーバー設定。
     */
    private class FakeServerSettingsRepository(
        initialSettings: ServerSettings
    ) : ServerSettingsRepository {

        private val current =
            MutableStateFlow<ServerSettings?>(initialSettings)

        override val settings: Flow<ServerSettings?> =
            current

        override suspend fun save(settings: ServerSettings) {
            current.value = settings
        }
    }
}