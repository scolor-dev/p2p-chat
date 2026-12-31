package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.crypto.TokenCipher
import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MigrationIdentityStagingTest {

    private lateinit var file: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: DataStoreDeviceIdentityStore

    private val testCipher = object : TokenCipher {

        override fun encrypt(plainText: String): String {
            return "encrypted:$plainText"
        }

        override fun decrypt(cipherText: String): String {
            require(cipherText.startsWith("encrypted:"))
            return cipherText.removePrefix("encrypted:")
        }
    }

    @Before
    fun setUp() {
        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        file = File(
            context.cacheDir,
            "test_identity_staging_${UUID.randomUUID()}.preferences_pb"
        )

        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        store = createStore()
    }

    private fun createStore(): DataStoreDeviceIdentityStore {

        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file }
        )

        return DataStoreDeviceIdentityStore(
            dataStore = dataStore,
            cipher = testCipher
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        file.delete()
    }

    @Test
    fun stagingKeepsExistingIdentity() = runBlocking {

        val oldIdentity = DeviceIdentity(
            "old-device",
            "old-token"
        )

        val newIdentity = DeviceIdentity(
            "new-device",
            "new-token"
        )

        store.save(oldIdentity)

        store.stageMigrationIdentity(
            sessionId = "session-001",
            identity = newIdentity
        )

        assertEquals(
            oldIdentity,
            store.identity.first()
        )

        assertEquals(
            newIdentity,
            store.pendingMigrationIdentity.first()?.identity
        )
    }

    @Test
    fun stagedIdentityCanBeRead() = runBlocking {

        val newIdentity = DeviceIdentity(
            "new-device",
            "new-token"
        )

        store.stageMigrationIdentity(
            sessionId = "session-001",
            identity = newIdentity
        )

        val pending = store.pendingMigrationIdentity.first()

        assertEquals(
            "session-001",
            pending?.sessionId
        )

        assertEquals(
            newIdentity,
            pending?.identity
        )

        assertNull(store.identity.first())
    }

    @Test
    fun differentSessionCannotOverwriteStagedIdentity() = runBlocking {

        val firstIdentity = DeviceIdentity(
            "new-device-001",
            "token-001"
        )

        store.stageMigrationIdentity(
            sessionId = "session-001",
            identity = firstIdentity
        )

        var rejected = false

        try {
            store.stageMigrationIdentity(
                sessionId = "session-002",
                identity = DeviceIdentity(
                    "new-device-002",
                    "token-002"
                )
            )
        } catch (_: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)

        assertEquals(
            "session-001",
            store.pendingMigrationIdentity.first()?.sessionId
        )

        assertEquals(
            firstIdentity,
            store.pendingMigrationIdentity.first()?.identity
        )
    }

    @Test
    fun discardKeepsExistingIdentity() = runBlocking {

        val oldIdentity = DeviceIdentity(
            "old-device",
            "old-token"
        )

        store.save(oldIdentity)

        store.stageMigrationIdentity(
            sessionId = "session-001",
            identity = DeviceIdentity(
                "new-device",
                "new-token"
            )
        )

        store.discardMigrationIdentity(
            sessionId = "session-001"
        )

        assertEquals(
            oldIdentity,
            store.identity.first()
        )

        assertNull(
            store.pendingMigrationIdentity.first()
        )
    }

    @Test
    fun commitReplacesExistingIdentity() = runBlocking {

        store.save(
            DeviceIdentity(
                "old-device",
                "old-token"
            )
        )

        val newIdentity = DeviceIdentity(
            "new-device",
            "new-token"
        )

        store.stageMigrationIdentity(
            sessionId = "session-001",
            identity = newIdentity
        )

        store.commitMigrationIdentity(
            sessionId = "session-001"
        )

        assertEquals(
            newIdentity,
            store.identity.first()
        )

        assertNull(
            store.pendingMigrationIdentity.first()
        )
    }

    @Test
    fun stagedIdentitySurvivesDataStoreRecreation() = runBlocking {

        val newIdentity = DeviceIdentity(
            "new-device",
            "new-token"
        )

        store.stageMigrationIdentity(
            sessionId = "session-001",
            identity = newIdentity
        )

        // 以前のDataStoreを停止する
        scope.cancel()

        // 新しいDataStoreインスタンスを作成
        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        store = createStore()

        val restored = store.pendingMigrationIdentity.first()

        assertEquals(
            "session-001",
            restored?.sessionId
        )

        assertEquals(
            newIdentity,
            restored?.identity
        )
    }
}