package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MigrationStateStoreTest {

    private lateinit var file: File
    private lateinit var scope: CoroutineScope
    private lateinit var stateStore: MigrationStateStore

    @Before
    fun setup() {
        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        file = File(
            context.cacheDir,
            "migration_state_test_${UUID.randomUUID()}.preferences_pb"
        )

        createStore()
    }

    private fun createStore() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file }
        )

        stateStore = MigrationStateStore(dataStore)
    }

    @After
    fun cleanup() {
        runBlocking {
            scope.coroutineContext[kotlinx.coroutines.Job]
                ?.cancelAndJoin()
        }

        file.delete()
    }

    @Test
    fun saveAndReadState() = runBlocking {

        val original = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DATA_SAVED,
            updatedAt = 1000L
        )

        stateStore.save(original)

        val restored = stateStore.state.first()

        assertEquals(original, restored)
    }

    @Test
    fun updateState() = runBlocking {

        val initial = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DATA_SAVED,
            updatedAt = 1000L
        )

        stateStore.save(initial)

        val updated = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DEVICE_REGISTERED,
            newDeviceId = "new-device",
            updatedAt = 2000L
        )

        stateStore.save(updated)

        val restored = stateStore.state.first()

        assertEquals(updated, restored)
    }

    @Test
    fun clearState() = runBlocking {

        val original = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DATA_SAVED,
            updatedAt = 1000L
        )

        stateStore.save(original)

        stateStore.clear()

        assertNull(stateStore.state.first())
    }

    @Test
    fun stateSurvivesStoreRecreation() = runBlocking {

        val original = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DEVICE_VERIFIED,
            newDeviceId = "new-device",
            updatedAt = 3000L
        )

        stateStore.save(original)

        // 以前のDataStoreを停止する
        scope.coroutineContext[kotlinx.coroutines.Job]
            ?.cancelAndJoin()

        // 同じファイルを使用してDataStoreを再生成する
        createStore()

        val restored = stateStore.state.first()

        assertEquals(original, restored)
    }

    @Test
    fun migrationStageCannotMoveBackward() = runBlocking {

        val verified = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DEVICE_VERIFIED,
            newDeviceId = "new-device",
            updatedAt = 3000L
        )

        stateStore.save(verified)

        val result = runCatching {
            stateStore.save(
                MigrationState(
                    sessionId = "session-001",
                    stage = MigrationStage.DATA_SAVED,
                    updatedAt = 4000L
                )
            )
        }

        assertTrue(result.isFailure)

        assertEquals(
            verified,
            stateStore.state.first()
        )
    }

    @Test
    fun differentSessionCannotOverwriteState() = runBlocking {

        val original = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DATA_SAVED,
            updatedAt = 1000L
        )

        stateStore.save(original)

        val result = runCatching {
            stateStore.save(
                MigrationState(
                    sessionId = "session-002",
                    stage = MigrationStage.DATA_SAVED,
                    updatedAt = 2000L
                )
            )
        }

        assertTrue(result.isFailure)

        assertEquals(
            original,
            stateStore.state.first()
        )
    }

    @Test
    fun registeredDeviceIdCannotBeChanged() = runBlocking {

        val registered = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DEVICE_REGISTERED,
            newDeviceId = "new-device",
            updatedAt = 2000L
        )

        stateStore.save(registered)

        val result = runCatching {
            stateStore.save(
                MigrationState(
                    sessionId = "session-001",
                    stage = MigrationStage.DEVICE_VERIFIED,
                    newDeviceId = "another-device",
                    updatedAt = 3000L
                )
            )
        }

        assertTrue(result.isFailure)

        assertEquals(
            registered,
            stateStore.state.first()
        )
    }

    @Test
    fun migrationStageCanMoveForward() = runBlocking {

        stateStore.save(
            MigrationState(
                sessionId = "session-001",
                stage = MigrationStage.DATA_SAVED,
                updatedAt = 1000L
            )
        )

        stateStore.save(
            MigrationState(
                sessionId = "session-001",
                stage = MigrationStage.DEVICE_REGISTERED,
                newDeviceId = "new-device",
                updatedAt = 2000L
            )
        )

        val verified = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DEVICE_VERIFIED,
            newDeviceId = "new-device",
            updatedAt = 3000L
        )

        stateStore.save(verified)

        assertEquals(
            verified,
            stateStore.state.first()
        )
    }

    @Test
    fun rejectedUpdateDoesNotChangeSavedState() = runBlocking {

        val original = MigrationState(
            sessionId = "session-001",
            stage = MigrationStage.DEVICE_REGISTERED,
            newDeviceId = "new-device",
            updatedAt = 2000L
        )

        stateStore.save(original)

        val result = runCatching {
            stateStore.save(
                MigrationState(
                    sessionId = "session-001",
                    stage = MigrationStage.DEVICE_VERIFIED,
                    newDeviceId = null,
                    updatedAt = 3000L
                )
            )
        }

        assertTrue(result.isFailure)

        assertEquals(
            original,
            stateStore.state.first()
        )
    }
}