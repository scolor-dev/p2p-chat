package com.p2pchat.app.data.migration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * 旧端末Room Cleanup統合テスト。
 *
 * メモリ内Roomとテスト専用DataStoreを使用する。
 *
 * 本番Room、正式identity、Keystore、
 * Goサーバーには触れない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationRoomCleanupTest {

    private val sessionId = "test-cleanup-session"
    private val oldDeviceId = "test-old-device"

    /**
     * DataStoreへの書き込み失敗を再現する。
     *
     * 通常時は本物のDataStoreへ処理を委譲する。
     *
     * failWrites=trueの場合だけ、
     * updateDataを失敗させる。
     *
     * 保存済みデータは変更しない。
     */
    private class FailingDataStore(
        private val delegate: DataStore<Preferences>
    ) : DataStore<Preferences> {

        var failWrites: Boolean = false

        override val data: Flow<Preferences>
            get() = delegate.data

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences
        ): Preferences {

            if (failWrites) {
                throw IOException(
                    "Simulated DataStore write failure"
                )
            }

            return delegate.updateData(transform)
        }
    }

    private data class TestEnvironment(
        val roomStore: MigrationDataStore,
        val progressStore: MigrationCleanupProgressStore,
        val database: AppDatabase,
        val failingDataStore: FailingDataStore
    )

    private fun createTestData() = MigrationData(
        contacts = listOf(
            MigrationContact(
                deviceId = "test-contact-001",
                name = "Cleanup Test Contact",
                publicKey = "AQIDBA==",
                createdAt = 1000L
            )
        ),
        messages = listOf(
            MigrationMessage(
                id = "test-message-001",
                deviceId = "test-contact-001",
                direction = "OUTGOING",
                body = "Cleanup test message",
                status = "SENT",
                sentAt = 2000L
            )
        ),
        readStates = listOf(
            MigrationReadState(
                deviceId = "test-contact-001",
                readUpTo = 2000L
            )
        )
    )

    private fun progress(stage: MigrationCleanupStage) =
        MigrationCleanupProgress(
            sessionId = sessionId,
            oldDeviceId = oldDeviceId,
            stage = stage
        )

    /**
     * テスト専用環境を生成する。
     *
     * Roomはメモリ内DB。
     *
     * DataStoreはUUID付きの専用ファイル。
     */
    private suspend fun withTestEnvironment(
        block: suspend (TestEnvironment) -> Unit
    ) {
        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val database = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        val file = File(
            context.cacheDir,
            "cleanup-room-${UUID.randomUUID()}.preferences_pb"
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        try {
            val realDataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { file }
            )

            val failingDataStore = FailingDataStore(
                realDataStore
            )

            val environment = TestEnvironment(
                roomStore = MigrationDataStore(database),
                progressStore = MigrationCleanupProgressStore(
                    failingDataStore
                ),
                database = database,
                failingDataStore = failingDataStore
            )

            block(environment)

        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            database.close()
            file.delete()
        }
    }

    private suspend fun prepareStartedState(
        store: MigrationCleanupProgressStore
    ) {
        store.save(
            progress(MigrationCleanupStage.VERIFIED)
        )

        store.save(
            progress(MigrationCleanupStage.CLEANUP_STARTED)
        )
    }

    private suspend fun assertRoomEmpty(
        store: MigrationDataStore
    ) {
        val data = store.exportData()

        assertTrue(data.contacts.isEmpty())
        assertTrue(data.messages.isEmpty())
        assertTrue(data.readStates.isEmpty())
    }

    /**
     * テスト専用Coordinatorを作成する。
     *
     * サーバー通信は行わない。
     */
    private fun createCoordinator(
        progressStore: MigrationCleanupProgressStore,
        clearRoomData: (suspend () -> Unit)?,
        serverCompleted: Boolean = true
    ): MigrationCleanupCoordinator {

        val session =
            DataStoreDeviceIdentityStore.CleanupSession(
                sessionId = sessionId,
                oldDeviceId = oldDeviceId,
                cleanupToken = "test-cleanup-token"
            )

        val verified =
            DataStoreDeviceIdentityStore.CleanupVerifiedState(
                sessionId = sessionId,
                oldDeviceId = oldDeviceId
            )

        val identity = DeviceIdentity(
            deviceId = oldDeviceId,
            token = "test-device-token"
        )

        return MigrationCleanupCoordinator(
            cleanupSession = MutableStateFlow(session),
            cleanupVerifiedState = MutableStateFlow(verified),
            officialIdentity = MutableStateFlow(identity),
            checkMigrationCompleted = {
                Result.success(serverCompleted)
            },
            progressStore = progressStore,
            clearRoomData = clearRoomData
        )
    }

    // =====================================================
    // 1. Room正常削除
    // =====================================================

    @Test
    fun clearOldDeviceRoomDataRemovesAllData() = runBlocking {

        withTestEnvironment { env ->

            env.roomStore.importData(createTestData())

            val before = env.roomStore.exportData()

            assertEquals(1, before.contacts.size)
            assertEquals(1, before.messages.size)
            assertEquals(1, before.readStates.size)

            env.roomStore.clearOldDeviceRoomData()

            assertRoomEmpty(env.roomStore)

            env.roomStore.clearOldDeviceRoomData()

            assertRoomEmpty(env.roomStore)
        }
    }

    // =====================================================
    // 2. Roomロールバック
    // =====================================================

    @Test
    fun roomTransactionRollsBackWhenCleanupFails() = runBlocking {

        withTestEnvironment { env ->

            env.roomStore.importData(createTestData())

            val before = env.roomStore.exportData()

            var exceptionCaught = false

            try {
                env.database.withTransaction {

                    env.database.contactDao().deleteAll()
                    env.database.messageDao().deleteAll()

                    throw IllegalStateException(
                        "Simulated cleanup failure"
                    )
                }

            } catch (e: IllegalStateException) {

                assertEquals(
                    "Simulated cleanup failure",
                    e.message
                )

                exceptionCaught = true
            }

            assertTrue(exceptionCaught)

            val after = env.roomStore.exportData()

            assertEquals(before.contacts, after.contacts)
            assertEquals(before.messages, after.messages)
            assertEquals(before.readStates, after.readStates)
        }
    }

    // =====================================================
    // 3. 削除成功後の状態保存
    // =====================================================

    @Test
    fun successfulRoomCleanupRecordsRoomCleared() = runBlocking {

        withTestEnvironment { env ->

            env.roomStore.importData(createTestData())

            prepareStartedState(env.progressStore)

            env.roomStore.clearOldDeviceRoomData()

            assertRoomEmpty(env.roomStore)

            env.progressStore.save(
                progress(MigrationCleanupStage.ROOM_CLEARED)
            )

            assertEquals(
                MigrationCleanupStage.ROOM_CLEARED,
                env.progressStore.progress.first()?.stage
            )
        }
    }

    // =====================================================
    // 4. 中断後の再実行
    // =====================================================

    @Test
    fun interruptedRoomCleanupCanBeRetried() = runBlocking {

        withTestEnvironment { env ->

            env.roomStore.importData(createTestData())

            prepareStartedState(env.progressStore)

            env.roomStore.clearOldDeviceRoomData()

            assertRoomEmpty(env.roomStore)

            // ROOM_CLEARED保存前の中断を模擬。
            assertEquals(
                MigrationCleanupStage.CLEANUP_STARTED,
                env.progressStore.progress.first()?.stage
            )

            env.roomStore.clearOldDeviceRoomData()

            assertRoomEmpty(env.roomStore)

            env.progressStore.save(
                progress(MigrationCleanupStage.ROOM_CLEARED)
            )

            assertEquals(
                MigrationCleanupStage.ROOM_CLEARED,
                env.progressStore.progress.first()?.stage
            )
        }
    }

    // =====================================================
    // 5. Coordinator経由の正常削除
    // =====================================================

    @Test
    fun coordinatorRecordsRoomClearedAfterSuccessfulDeletion() =
        runBlocking {

            withTestEnvironment { env ->

                env.roomStore.importData(createTestData())

                prepareStartedState(env.progressStore)

                var deletionExecuted = false

                val coordinator = createCoordinator(
                    progressStore = env.progressStore,
                    clearRoomData = {
                        env.roomStore.clearOldDeviceRoomData()
                        deletionExecuted = true
                    }
                )

                val result = coordinator.executeRoomCleanup(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId,
                    explicitlyConfirmed = true
                )

                assertTrue(result.isSuccess)
                assertTrue(deletionExecuted)

                assertRoomEmpty(env.roomStore)

                assertEquals(
                    MigrationCleanupStage.ROOM_CLEARED,
                    env.progressStore.progress.first()?.stage
                )
            }
        }

    // =====================================================
    // 6. Room削除失敗
    // =====================================================

    @Test
    fun coordinatorKeepsStartedStateWhenDeletionFails() =
        runBlocking {

            withTestEnvironment { env ->

                env.roomStore.importData(createTestData())

                prepareStartedState(env.progressStore)

                val before = env.roomStore.exportData()

                val coordinator = createCoordinator(
                    progressStore = env.progressStore,
                    clearRoomData = {
                        throw IllegalStateException(
                            "Simulated Room cleanup failure"
                        )
                    }
                )

                val result = coordinator.executeRoomCleanup(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId,
                    explicitlyConfirmed = true
                )

                assertTrue(result.isFailure)

                assertEquals(
                    MigrationCleanupStage.CLEANUP_STARTED,
                    env.progressStore.progress.first()?.stage
                )

                val after = env.roomStore.exportData()

                assertEquals(before.contacts, after.contacts)
                assertEquals(before.messages, after.messages)
                assertEquals(before.readStates, after.readStates)
            }
        }

    // =====================================================
    // 7. 明示的な確認なし
    // =====================================================

    @Test
    fun coordinatorRejectsCleanupWithoutConfirmation() =
        runBlocking {

            withTestEnvironment { env ->

                env.roomStore.importData(createTestData())

                prepareStartedState(env.progressStore)

                var deletionExecuted = false

                val coordinator = createCoordinator(
                    progressStore = env.progressStore,
                    clearRoomData = {
                        deletionExecuted = true
                        env.roomStore.clearOldDeviceRoomData()
                    }
                )

                val result = coordinator.executeRoomCleanup(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId,
                    explicitlyConfirmed = false
                )

                assertTrue(result.isFailure)
                assertFalse(deletionExecuted)

                assertEquals(
                    MigrationCleanupStage.CLEANUP_STARTED,
                    env.progressStore.progress.first()?.stage
                )

                assertEquals(
                    1,
                    env.roomStore.exportData().messages.size
                )
            }
        }

    // =====================================================
    // 8. セッション不一致
    // =====================================================

    @Test
    fun coordinatorRejectsMismatchedSession() =
        runBlocking {

            withTestEnvironment { env ->

                env.roomStore.importData(createTestData())

                prepareStartedState(env.progressStore)

                var deletionExecuted = false

                val coordinator = createCoordinator(
                    progressStore = env.progressStore,
                    clearRoomData = {
                        deletionExecuted = true
                        env.roomStore.clearOldDeviceRoomData()
                    }
                )

                val result = coordinator.executeRoomCleanup(
                    sessionId = "different-session",
                    oldDeviceId = oldDeviceId,
                    explicitlyConfirmed = true
                )

                assertTrue(result.isFailure)
                assertFalse(deletionExecuted)

                assertEquals(
                    MigrationCleanupStage.CLEANUP_STARTED,
                    env.progressStore.progress.first()?.stage
                )

                assertEquals(
                    1,
                    env.roomStore.exportData().messages.size
                )
            }
        }

    // =====================================================
    // 9. 削除処理未接続
    // =====================================================

    @Test
    fun coordinatorRejectsMissingRoomCleanupAction() =
        runBlocking {

            withTestEnvironment { env ->

                env.roomStore.importData(createTestData())

                prepareStartedState(env.progressStore)

                val coordinator = createCoordinator(
                    progressStore = env.progressStore,
                    clearRoomData = null
                )

                val result = coordinator.executeRoomCleanup(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId,
                    explicitlyConfirmed = true
                )

                assertTrue(result.isFailure)

                assertEquals(
                    MigrationCleanupStage.CLEANUP_STARTED,
                    env.progressStore.progress.first()?.stage
                )

                assertEquals(
                    1,
                    env.roomStore.exportData().messages.size
                )
            }
        }

    // =====================================================
    // 10. Room削除成功後のDataStore保存失敗
    // =====================================================

    /**
     * 今回追加する重要なテスト。
     *
     * 1. Room削除成功
     * 2. ROOM_CLEARED保存だけ失敗
     * 3. CLEANUP_STARTEDが保持される
     * 4. 書き込み障害を解除
     * 5. 再試行成功
     *
     * 本番データには触れない。
     */
    @Test
    fun roomDeletionCanRecoverFromProgressSaveFailure() =
        runBlocking {

            withTestEnvironment { env ->

                // テストデータを保存。
                env.roomStore.importData(createTestData())

                // Cleanup開始済み状態を準備。
                prepareStartedState(env.progressStore)

                var deletionCount = 0

                val coordinator = createCoordinator(
                    progressStore = env.progressStore,
                    clearRoomData = {

                        env.roomStore.clearOldDeviceRoomData()

                        deletionCount++
                    }
                )

                /*
                 * ROOM_CLEAREDの保存だけを失敗させる。
                 *
                 * 事前のVERIFIEDとCLEANUP_STARTEDは
                 * 正常に保存済み。
                 */
                env.failingDataStore.failWrites = true

                val firstResult = coordinator.executeRoomCleanup(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId,
                    explicitlyConfirmed = true
                )

                // Room削除自体は実行された。
                assertEquals(1, deletionCount)

                // DataStore保存失敗によりResult.failure。
                assertTrue(firstResult.isFailure)

                // Roomは空になっている。
                assertRoomEmpty(env.roomStore)

                // しかし保存状態はCLEANUP_STARTEDのまま。
                assertEquals(
                    MigrationCleanupStage.CLEANUP_STARTED,
                    env.progressStore.progress.first()?.stage
                )

                /*
                 * DataStoreの書き込み障害を解除。
                 */
                env.failingDataStore.failWrites = false

                /*
                 * 同じセッションで再試行する。
                 *
                 * clearOldDeviceRoomDataは
                 * 空のRoomに対して再実行可能。
                 */
                val secondResult = coordinator.executeRoomCleanup(
                    sessionId = sessionId,
                    oldDeviceId = oldDeviceId,
                    explicitlyConfirmed = true
                )

                assertTrue(secondResult.isSuccess)

                assertEquals(2, deletionCount)

                assertRoomEmpty(env.roomStore)

                // 再試行成功後にROOM_CLEAREDが保存される。
                assertEquals(
                    MigrationCleanupStage.ROOM_CLEARED,
                    env.progressStore.progress.first()?.stage
                )
            }
        }
}