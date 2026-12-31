package com.p2pchat.app.data.device

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.crypto.AesGcmTokenCipher
import com.p2pchat.app.data.crypto.AndroidKeystoreAesKey
import com.p2pchat.app.data.network.MigrationSessionInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * 正式identityとCleanupTokenの安全性テスト。
 *
 * 本番DataStore・正式identity・正式Keystore鍵には触れない。
 *
 * テスト専用DataStoreとテスト専用Keystore aliasを使用する。
 */
@RunWith(AndroidJUnit4::class)
class DataStoreDeviceIdentityStoreCleanupTest {

    private val oldDeviceId = "cleanup-test-old-device"

    private fun createSession() = MigrationSessionInfo(
        sessionId = "cleanup-test-session-001",
        oldDeviceId = oldDeviceId,
        secret = "test-migration-secret",
        expiresAt = "2099-01-01T00:00:00Z",
        cleanupToken = "test-cleanup-token-123456"
    )

    /**
     * テスト専用DataStoreを作成する。
     *
     * 各テストで異なるファイルとKeystore aliasを使用する。
     *
     * Scope停止完了後にファイルを削除する。
     */
    private suspend fun withTestStore(
        block: suspend (
            DataStoreDeviceIdentityStore,
            DataStore<Preferences>
        ) -> Unit
    ) {
        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val id = UUID.randomUUID().toString()

        val file = context.preferencesDataStoreFile(
            "cleanup_identity_test_$id"
        )

        val identityKey = AndroidKeystoreAesKey(
            alias = "p2pchat_cleanup_identity_test_$id"
        )

        val cipher = AesGcmTokenCipher(
            identityKey::getOrCreate
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file }
        )

        val store = DataStoreDeviceIdentityStore(
            dataStore = dataStore,
            cipher = cipher
        )

        try {
            block(store, dataStore)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            file.delete()
        }
    }

    /**
     * CleanupTokenと確認済み状態を保存する。
     *
     * サーバー通信は行わない。
     */
    private suspend fun prepareCleanup(
        store: DataStoreDeviceIdentityStore
    ) {
        val session = createSession()

        store.saveCleanupSession(session)

        store.markCleanupVerified(
            sessionId = session.sessionId,
            oldDeviceId = session.oldDeviceId
        )
    }

    /**
     * 既存テスト。
     *
     * CleanupTokenと確認済み状態が
     * DataStore再生成後にも復元できることを確認する。
     */
    @Test
    fun cleanupTokenAndVerifiedStateSurviveRestart() = runBlocking {

        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val id = UUID.randomUUID().toString()

        val file = context.preferencesDataStoreFile(
            "cleanup_restart_test_$id"
        )

        val identityKey = AndroidKeystoreAesKey(
            alias = "p2pchat_cleanup_restart_identity_$id"
        )

        val identityCipher = AesGcmTokenCipher(
            identityKey::getOrCreate
        )

        fun createStore(
            scope: CoroutineScope
        ): DataStoreDeviceIdentityStore {

            return DataStoreDeviceIdentityStore(
                dataStore = PreferenceDataStoreFactory.create(
                    scope = scope,
                    produceFile = { file }
                ),
                cipher = identityCipher
            )
        }

        val session = createSession()

        val firstScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        try {
            val store = createStore(firstScope)

            assertNull(store.cleanupSession.first())
            assertNull(store.cleanupVerifiedState.first())

            store.saveCleanupSession(session)

            val saved = store.cleanupSession.first()

            assertNotNull(saved)
            assertEquals(session.sessionId, saved?.sessionId)
            assertEquals(session.oldDeviceId, saved?.oldDeviceId)
            assertEquals(session.cleanupToken, saved?.cleanupToken)

            // 保存ファイルに平文Tokenが含まれない。
            val rawText = String(
                file.readBytes(),
                Charsets.ISO_8859_1
            )

            assertFalse(rawText.contains(session.cleanupToken))

            assertNull(store.cleanupVerifiedState.first())

            // 別セッションで上書きできない。
            val overwrite = runCatching {
                store.saveCleanupSession(
                    session.copy(
                        sessionId = "another-session",
                        cleanupToken = "another-token"
                    )
                )
            }

            assertTrue(overwrite.isFailure)

            // 別セッションを確認済みにできない。
            val wrongSession = runCatching {
                store.markCleanupVerified(
                    sessionId = "wrong-session",
                    oldDeviceId = session.oldDeviceId
                )
            }

            assertTrue(wrongSession.isFailure)
            assertNull(store.cleanupVerifiedState.first())

            // 別端末を確認済みにできない。
            val wrongDevice = runCatching {
                store.markCleanupVerified(
                    sessionId = session.sessionId,
                    oldDeviceId = "wrong-device"
                )
            }

            assertTrue(wrongDevice.isFailure)
            assertNull(store.cleanupVerifiedState.first())

            store.markCleanupVerified(
                sessionId = session.sessionId,
                oldDeviceId = session.oldDeviceId
            )

            val verified = store.cleanupVerifiedState.first()

            assertNotNull(verified)
            assertEquals(session.sessionId, verified?.sessionId)
            assertEquals(session.oldDeviceId, verified?.oldDeviceId)

            // 同じ情報の再保存を許可。
            store.markCleanupVerified(
                sessionId = session.sessionId,
                oldDeviceId = session.oldDeviceId
            )

            store.save(
                DeviceIdentity(
                    deviceId = session.oldDeviceId,
                    token = "test-official-token"
                )
            )

            // 既存の通常clear()を検証。
            store.clear()

            assertNull(store.identity.first())

            assertEquals(
                session.cleanupToken,
                store.cleanupSession.first()?.cleanupToken
            )

            assertEquals(
                session.sessionId,
                store.cleanupVerifiedState.first()?.sessionId
            )

        } finally {
            firstScope.coroutineContext[Job]?.cancelAndJoin()
        }

        val secondScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        try {
            val restoredStore = createStore(secondScope)

            val restoredSession =
                restoredStore.cleanupSession.first()

            assertNotNull(restoredSession)

            assertEquals(
                session.sessionId,
                restoredSession?.sessionId
            )

            assertEquals(
                session.oldDeviceId,
                restoredSession?.oldDeviceId
            )

            assertEquals(
                session.cleanupToken,
                restoredSession?.cleanupToken
            )

            val restoredVerified =
                restoredStore.cleanupVerifiedState.first()

            assertNotNull(restoredVerified)

            assertEquals(
                session.sessionId,
                restoredVerified?.sessionId
            )

            assertEquals(
                session.oldDeviceId,
                restoredVerified?.oldDeviceId
            )

            assertNull(restoredStore.identity.first())

        } finally {
            secondScope.coroutineContext[Job]?.cancelAndJoin()
            file.delete()
        }
    }

    /**
     * 正しい旧端末identityを削除できる。
     *
     * CleanupTokenと確認済み状態は保持する。
     */
    @Test
    fun cleanupDeletesOnlyExpectedOldIdentity() = runBlocking {

        withTestStore { store, _ ->

            prepareCleanup(store)

            store.save(
                DeviceIdentity(
                    deviceId = oldDeviceId,
                    token = "test-official-token"
                )
            )

            assertEquals(
                oldDeviceId,
                store.identity.first()?.deviceId
            )

            store.clearOfficialIdentityForCleanup(
                expectedOldDeviceId = oldDeviceId
            )

            assertNull(store.identity.first())

            val session = store.cleanupSession.first()
            val verified = store.cleanupVerifiedState.first()

            assertNotNull(session)
            assertNotNull(verified)

            assertEquals(
                createSession().cleanupToken,
                session?.cleanupToken
            )

            assertEquals(
                createSession().sessionId,
                verified?.sessionId
            )

            assertEquals(
                oldDeviceId,
                verified?.oldDeviceId
            )
        }
    }

    /**
     * 別端末の正式identityは削除しない。
     */
    @Test
    fun cleanupRejectsDifferentDeviceIdentity() = runBlocking {

        withTestStore { store, _ ->

            prepareCleanup(store)

            val differentIdentity = DeviceIdentity(
                deviceId = "different-device",
                token = "different-device-token"
            )

            store.save(differentIdentity)

            val result = runCatching {
                store.clearOfficialIdentityForCleanup(
                    expectedOldDeviceId = oldDeviceId
                )
            }

            assertTrue(result.isFailure)

            assertEquals(
                differentIdentity,
                store.identity.first()
            )

            assertNotNull(store.cleanupSession.first())
            assertNotNull(store.cleanupVerifiedState.first())
        }
    }

    /**
     * 削除済みidentityの再削除を許可する。
     *
     * アプリ中断後の再試行を想定する。
     */
    @Test
    fun cleanupCanBeRepeatedAfterIdentityDeletion() = runBlocking {

        withTestStore { store, _ ->

            prepareCleanup(store)

            store.save(
                DeviceIdentity(
                    deviceId = oldDeviceId,
                    token = "test-official-token"
                )
            )

            store.clearOfficialIdentityForCleanup(
                expectedOldDeviceId = oldDeviceId
            )

            assertNull(store.identity.first())

            val second = runCatching {
                store.clearOfficialIdentityForCleanup(
                    expectedOldDeviceId = oldDeviceId
                )
            }

            assertTrue(second.isSuccess)
            assertNull(store.identity.first())

            assertNotNull(store.cleanupSession.first())
            assertNotNull(store.cleanupVerifiedState.first())
        }
    }

    /**
     * deviceIdだけが残った不完全な状態を拒否する。
     *
     * このテストでは専用DataStoreにのみ
     * 不完全なデータを書き込む。
     */
    @Test
    fun cleanupRejectsIncompleteIdentity() = runBlocking {

        withTestStore { store, dataStore ->

            prepareCleanup(store)

            val deviceIdKey =
                stringPreferencesKey("device_id")

            val tokenKey =
                stringPreferencesKey("encrypted_token")

            dataStore.edit { prefs ->
                prefs[deviceIdKey] = oldDeviceId
                prefs.remove(tokenKey)
            }

            val result = runCatching {
                store.clearOfficialIdentityForCleanup(
                    expectedOldDeviceId = oldDeviceId
                )
            }

            assertTrue(result.isFailure)

            val prefs = dataStore.data.first()

            assertEquals(
                oldDeviceId,
                prefs[deviceIdKey]
            )

            assertNull(prefs[tokenKey])

            assertNotNull(store.cleanupSession.first())
            assertNotNull(store.cleanupVerifiedState.first())
        }
    }

    /**
     * tokenだけが残った不完全な状態を拒否する。
     */
    @Test
    fun cleanupRejectsIdentityWithoutDeviceId() = runBlocking {

        withTestStore { store, dataStore ->

            prepareCleanup(store)

            val deviceIdKey =
                stringPreferencesKey("device_id")

            val tokenKey =
                stringPreferencesKey("encrypted_token")

            dataStore.edit { prefs ->
                prefs.remove(deviceIdKey)
                prefs[tokenKey] = "test-encrypted-token-placeholder"
            }

            val result = runCatching {
                store.clearOfficialIdentityForCleanup(
                    expectedOldDeviceId = oldDeviceId
                )
            }

            assertTrue(result.isFailure)

            val prefs = dataStore.data.first()

            assertNull(prefs[deviceIdKey])

            assertEquals(
                "test-encrypted-token-placeholder",
                prefs[tokenKey]
            )

            assertNotNull(store.cleanupSession.first())
            assertNotNull(store.cleanupVerifiedState.first())
        }
    }

    /**
     * 空の旧端末IDによる削除要求を拒否する。
     */
    @Test
    fun cleanupRejectsBlankExpectedDeviceId() = runBlocking {

        withTestStore { store, _ ->

            store.save(
                DeviceIdentity(
                    deviceId = oldDeviceId,
                    token = "test-official-token"
                )
            )

            val result = runCatching {
                store.clearOfficialIdentityForCleanup(
                    expectedOldDeviceId = ""
                )
            }

            assertTrue(result.isFailure)

            assertEquals(
                oldDeviceId,
                store.identity.first()?.deviceId
            )
        }
    }
}