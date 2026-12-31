package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.crypto.AesGcmTokenCipher
import com.p2pchat.app.data.crypto.AndroidKeystoreAesKey
import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.OkHttpApiClient
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * 実GoサーバーとAndroidのCleanup統合テスト。
 *
 * 8081番のテスト専用サーバーだけを使用する。
 * 実際のアプリのRoom・identity・秘密鍵は変更しない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationCleanupLiveIntegrationTest {

    @Test
    fun completedMigrationIsVerifiedAndPersisted() = runBlocking {

        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val file = context.preferencesDataStoreFile(
            "cleanup_live_${UUID.randomUUID()}"
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        val httpClient = OkHttpClient()

        try {
            val server = ServerSettings(
                host = "127.0.0.1",
                port = 8081
            )

            val api = OkHttpApiClient(httpClient)

            // テスト専用DataStore。
            val identityKey = AndroidKeystoreAesKey(
                alias = "p2pchat_cleanup_live_test_identity"
            )

            val store = DataStoreDeviceIdentityStore(
                dataStore = PreferenceDataStoreFactory.create(
                    scope = scope,
                    produceFile = { file }
                ),
                cipher = AesGcmTokenCipher(
                    identityKey::getOrCreate
                )
            )

            val suffix = UUID.randomUUID().toString().take(8)

            // テスト用旧端末を登録する。
            val old = api.registerDevice(
                server = server,
                name = "Cleanup Live Old $suffix",
                publicKey = "AQIDBA=="
            ).getOrThrow()

            val oldIdentity = DeviceIdentity(
                deviceId = old.deviceId,
                token = old.token
            )

            // 正規の移行セッションを作成する。
            val session = api.createMigrationSession(
                server = server,
                token = old.token
            ).getOrThrow()

            assertEquals(
                old.deviceId,
                session.oldDeviceId
            )

            // CleanupTokenを暗号化保存。
            store.saveCleanupSession(session)

            val deviceRepository = object : DeviceRepository {

                override val identity: Flow<DeviceIdentity?> =
                    MutableStateFlow(oldIdentity)

                override suspend fun register(
                    server: ServerSettings,
                    name: String
                ): Result<DeviceIdentity> =
                    Result.failure(
                        UnsupportedOperationException()
                    )

                override suspend fun clearIdentity() {
                    error("実際のidentity削除は禁止")
                }
            }

            val settingsRepository =
                object : ServerSettingsRepository {

                    override val settings: Flow<ServerSettings?> =
                        MutableStateFlow(server)

                    override suspend fun save(settings: ServerSettings) {
                        error("サーバー設定の変更は禁止")
                    }
                }

            val repository = MigrationRepository(
                apiClient = api,
                deviceRepository = deviceRepository,
                serverSettingsRepository = settingsRepository,
                cleanupSession = store.cleanupSession,
                markCleanupVerified = store::markCleanupVerified
            )

            // 正式移行完了前はfalse。
            val before =
                repository.checkSavedMigrationCleanup()

            assertTrue(before.isSuccess)
            assertEquals(false, before.getOrNull())

            assertNull(
                store.cleanupVerifiedState.first()
            )

            // 新端末がセッションをclaimする。
            api.claimMigrationSession(
                server = server,
                sessionId = session.sessionId,
                secret = session.secret
            ).getOrThrow()

            // テスト用新端末を登録する。
            val newDevice = api.addDevice(
                server = server,
                token = old.token,
                name = "Cleanup Live New $suffix",
                publicKey = "BQYHCA=="
            ).getOrThrow()

            // 旧端末が新端末を承認する。
            api.approveMigrationDevice(
                server = server,
                token = old.token,
                sessionId = session.sessionId,
                newDeviceId = newDevice.deviceId
            ).getOrThrow()

            // 正式移行完了。
            api.completeMigration(
                server = server,
                token = newDevice.token,
                sessionId = session.sessionId
            ).getOrThrow()

            // 正式移行完了後はtrue。
            val after =
                repository.checkSavedMigrationCleanup()

            assertTrue(after.isSuccess)
            assertEquals(true, after.getOrNull())

            // 確認済み状態が永続保存されている。
            val verified =
                store.cleanupVerifiedState.first()

            assertNotNull(verified)

            assertEquals(
                session.sessionId,
                verified?.sessionId
            )

            assertEquals(
                old.deviceId,
                verified?.oldDeviceId
            )

            // CleanupTokenも保持されている。
            assertEquals(
                session.cleanupToken,
                store.cleanupSession.first()?.cleanupToken
            )

        } finally {
            scope.cancel()
            scope.coroutineContext[Job]?.join()

            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()

            // テスト専用DataStoreだけ削除する。
            file.delete()
        }
    }
}