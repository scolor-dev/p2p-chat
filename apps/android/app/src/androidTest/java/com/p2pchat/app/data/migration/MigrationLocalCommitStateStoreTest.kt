package com.p2pchat.app.data.migration

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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

/**
 * ローカル確定状態の実機テスト。
 *
 * テスト専用DataStoreを使用する。
 * 通常のRoomデータや正式identityは変更しない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationLocalCommitStateStoreTest {

    private val sessionId = "local-commit-test-session"
    private val deviceId = "new-device-test"

    private lateinit var testDirectory: File
    private lateinit var testScope: CoroutineScope
    private lateinit var store: MigrationLocalCommitStateStore

    @Before
    fun setUp() {
        val context = ApplicationProvider
            .getApplicationContext<Context>()

        testDirectory = File(
            context.filesDir,
            "migration_local_commit_android_test"
        )

        check(
            !testDirectory.exists() ||
                    testDirectory.deleteRecursively()
        )

        check(testDirectory.mkdirs())

        createStore()
    }

    private fun createStore() {
        testScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        val dataStore = PreferenceDataStoreFactory.create(
            scope = testScope,
            produceFile = {
                File(
                    testDirectory,
                    "local_commit.preferences_pb"
                )
            }
        )

        store = MigrationLocalCommitStateStore(dataStore)
    }

    @After
    fun tearDown() {
        if (::testScope.isInitialized) {
            testScope.cancel()
        }

        if (::testDirectory.isInitialized) {
            check(
                !testDirectory.exists() ||
                        testDirectory.deleteRecursively()
            )
        }
    }

    private fun state(
        stage: MigrationLocalCommitStage,
        session: String = sessionId,
        device: String = deviceId
    ) = MigrationLocalCommitState(
        sessionId = session,
        newDeviceId = device,
        stage = stage
    )

    @Test
    fun initialStateIsNull() = runBlocking {
        assertNull(store.state.first())
    }

    @Test
    fun saveAndLoad() = runBlocking {
        val expected = state(
            MigrationLocalCommitStage.PREPARED
        )

        store.save(expected)

        assertEquals(
            expected,
            store.state.first()
        )
    }

    @Test
    fun stageCanAdvance() = runBlocking {
        store.save(
            state(MigrationLocalCommitStage.PREPARED)
        )

        store.save(
            state(MigrationLocalCommitStage.ROOM_APPLYING)
        )

        store.save(
            state(MigrationLocalCommitStage.ROOM_APPLIED)
        )

        store.save(
            state(MigrationLocalCommitStage.IDENTITY_COMMITTED)
        )

        assertEquals(
            MigrationLocalCommitStage.IDENTITY_COMMITTED,
            store.state.first()?.stage
        )
    }

    @Test
    fun stageCannotRollback() = runBlocking {
        store.save(
            state(MigrationLocalCommitStage.ROOM_APPLIED)
        )

        var rejected = false

        try {
            store.save(
                state(MigrationLocalCommitStage.PREPARED)
            )
        } catch (e: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)

        assertEquals(
            MigrationLocalCommitStage.ROOM_APPLIED,
            store.state.first()?.stage
        )
    }

    @Test
    fun differentSessionCannotOverwrite() = runBlocking {
        store.save(
            state(MigrationLocalCommitStage.PREPARED)
        )

        var rejected = false

        try {
            store.save(
                state(
                    stage = MigrationLocalCommitStage.ROOM_APPLYING,
                    session = "another-session"
                )
            )
        } catch (e: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)

        assertEquals(
            sessionId,
            store.state.first()?.sessionId
        )
    }

    @Test
    fun differentDeviceCannotOverwrite() = runBlocking {
        store.save(
            state(MigrationLocalCommitStage.PREPARED)
        )

        var rejected = false

        try {
            store.save(
                state(
                    stage = MigrationLocalCommitStage.ROOM_APPLYING,
                    device = "another-device"
                )
            )
        } catch (e: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)

        assertEquals(
            deviceId,
            store.state.first()?.newDeviceId
        )
    }

    @Test
    fun sameStageCanBeSavedAgain() = runBlocking {
        val expected = state(
            MigrationLocalCommitStage.ROOM_APPLYING
        )

        store.save(expected)
        store.save(expected)

        assertEquals(
            expected,
            store.state.first()
        )
    }

    @Test
    fun stateSurvivesInstanceRecreation() = runBlocking {
        val expected = state(
            MigrationLocalCommitStage.ROOM_APPLIED
        )

        store.save(expected)

        // DataStoreのスコープを終了
        testScope.cancel()

        // 同じファイルから新しいインスタンスを作成
        createStore()

        assertEquals(
            expected,
            store.state.first()
        )
    }

    @Test
    fun clearRemovesState() = runBlocking {
        store.save(
            state(MigrationLocalCommitStage.PREPARED)
        )

        store.clear(sessionId)

        assertNull(store.state.first())
    }

    @Test
    fun differentSessionCannotClear() = runBlocking {
        val expected = state(
            MigrationLocalCommitStage.PREPARED
        )

        store.save(expected)

        var rejected = false

        try {
            store.clear("wrong-session")
        } catch (e: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)

        assertEquals(
            expected,
            store.state.first()
        )
    }
}