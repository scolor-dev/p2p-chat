package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Cleanup Coordinatorの安全性テスト。
 *
 * 既存33件 + identity Cleanup最終テスト8件。
 *
 * 本番Room・identity・Keystore・Goサーバーには触れない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationCleanupCoordinatorTest {

    private val sessionId = "test-session-001"
    private val oldDeviceId = "test-old-device-001"

    private fun createSession() =
        DataStoreDeviceIdentityStore.CleanupSession(
            sessionId = sessionId,
            oldDeviceId = oldDeviceId,
            cleanupToken = "test-cleanup-token"
        )

    private fun createVerifiedState() =
        DataStoreDeviceIdentityStore.CleanupVerifiedState(
            sessionId = sessionId,
            oldDeviceId = oldDeviceId
        )

    private fun createIdentity() =
        DeviceIdentity(
            deviceId = oldDeviceId,
            token = "test-device-token"
        )

    private fun createProgress(
        stage: MigrationCleanupStage =
            MigrationCleanupStage.VERIFIED
    ) = MigrationCleanupProgress(
        sessionId = sessionId,
        oldDeviceId = oldDeviceId,
        stage = stage
    )

    private fun createCoordinator(
        session: DataStoreDeviceIdentityStore.CleanupSession? =
            createSession(),

        verified: DataStoreDeviceIdentityStore.CleanupVerifiedState? =
            createVerifiedState(),

        identity: DeviceIdentity? = createIdentity(),

        serverCompleted: Boolean = true,

        progressStore: MigrationCleanupProgressStore? = null,

        deleteDeviceKey: (suspend () -> Unit)? = null,

        deviceKeyExists: (suspend () -> Boolean)? = null,

        clearOfficialIdentity: (suspend (String) -> Unit)? = null
    ): MigrationCleanupCoordinator {

        return MigrationCleanupCoordinator(
            cleanupSession = MutableStateFlow(session),
            cleanupVerifiedState = MutableStateFlow(verified),
            officialIdentity = MutableStateFlow(identity),
            checkMigrationCompleted = {
                Result.success(serverCompleted)
            },
            progressStore = progressStore,
            deleteDeviceKey = deleteDeviceKey,
            deviceKeyExists = deviceKeyExists,
            clearOfficialIdentity = clearOfficialIdentity
        )
    }

    private suspend fun withTestProgressStore(
        block: suspend (MigrationCleanupProgressStore) -> Unit
    ) {
        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val file = File(
            context.cacheDir,
            "cleanup-coordinator-${UUID.randomUUID()}.preferences_pb"
        )

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file }
        )

        try {
            block(MigrationCleanupProgressStore(dataStore))
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            file.delete()
        }
    }

    private suspend fun advanceToStage(
        store: MigrationCleanupProgressStore,
        target: MigrationCleanupStage
    ) {
        for (stage in MigrationCleanupStage.values()) {
            store.save(createProgress(stage))

            if (stage == target) {
                return
            }
        }

        error("指定されたCleanup段階が存在しません")
    }

    // =====================================================
    // 1. 安全判定テスト5件
    // =====================================================

    @Test
    fun completedMigrationReturnsReady() = runBlocking {
        val result = createCoordinator().inspectReadiness()

        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow().ready)
        assertEquals(sessionId, result.getOrThrow().sessionId)
        assertEquals(oldDeviceId, result.getOrThrow().oldDeviceId)
    }

    @Test
    fun incompleteMigrationIsRejected() = runBlocking {
        assertTrue(
            createCoordinator(
                serverCompleted = false
            ).inspectReadiness().isFailure
        )
    }

    @Test
    fun mismatchedDeviceIdIsRejected() = runBlocking {
        assertTrue(
            createCoordinator(
                identity = DeviceIdentity(
                    "different-device",
                    "test-token"
                )
            ).inspectReadiness().isFailure
        )
    }

    @Test
    fun missingIdentityIsRejected() = runBlocking {
        assertTrue(
            createCoordinator(
                identity = null
            ).inspectReadiness().isFailure
        )
    }

    @Test
    fun mismatchedVerifiedStateIsRejected() = runBlocking {
        assertTrue(
            createCoordinator(
                verified =
                    DataStoreDeviceIdentityStore.CleanupVerifiedState(
                        "different-session",
                        oldDeviceId
                    )
            ).inspectReadiness().isFailure
        )
    }

    // =====================================================
    // 2. VERIFIED永続化テスト5件
    // =====================================================

    @Test
    fun successfulInspectionRecordsVerified() = runBlocking {
        withTestProgressStore { store ->
            val result = createCoordinator(
                progressStore = store
            ).inspectAndRecordVerified()

            assertTrue(result.isSuccess)
            assertTrue(result.getOrThrow().ready)
            assertEquals(createProgress(), store.progress.first())
        }
    }

    @Test
    fun incompleteMigrationDoesNotRecordProgress() = runBlocking {
        withTestProgressStore { store ->
            val result = createCoordinator(
                serverCompleted = false,
                progressStore = store
            ).inspectAndRecordVerified()

            assertTrue(result.isFailure)
            assertNull(store.progress.first())
        }
    }

    @Test
    fun mismatchedIdentityDoesNotRecordProgress() = runBlocking {
        withTestProgressStore { store ->
            val result = createCoordinator(
                identity = DeviceIdentity(
                    "different-device",
                    "test-token"
                ),
                progressStore = store
            ).inspectAndRecordVerified()

            assertTrue(result.isFailure)
            assertNull(store.progress.first())
        }
    }

    @Test
    fun missingProgressStoreIsRejected() = runBlocking {
        assertTrue(
            createCoordinator(
                progressStore = null
            ).inspectAndRecordVerified().isFailure
        )
    }

    @Test
    fun existingDifferentSessionIsNotOverwritten() = runBlocking {
        withTestProgressStore { store ->
            val existing = MigrationCleanupProgress(
                "another-session",
                "another-device",
                MigrationCleanupStage.VERIFIED
            )

            store.save(existing)

            val result = createCoordinator(
                progressStore = store
            ).inspectAndRecordVerified()

            assertTrue(result.isFailure)
            assertEquals(existing, store.progress.first())
        }
    }

    // =====================================================
    // 3. CLEANUP_STARTEDテスト7件
    // =====================================================

    @Test
    fun cleanupStartRequiresExplicitConfirmation() = runBlocking {
        withTestProgressStore { store ->
            store.save(createProgress())

            val result = createCoordinator(
                progressStore = store
            ).recordCleanupStarted(
                sessionId,
                oldDeviceId,
                false
            )

            assertTrue(result.isFailure)
            assertEquals(createProgress(), store.progress.first())
        }
    }

    @Test
    fun cleanupStartRequiresVerifiedProgress() = runBlocking {
        withTestProgressStore { store ->
            val result = createCoordinator(
                progressStore = store
            ).recordCleanupStarted(
                sessionId,
                oldDeviceId,
                true
            )

            assertTrue(result.isFailure)
            assertNull(store.progress.first())
        }
    }

    @Test
    fun cleanupStartRejectsDifferentSession() = runBlocking {
        withTestProgressStore { store ->
            store.save(createProgress())

            val result = createCoordinator(
                progressStore = store
            ).recordCleanupStarted(
                "different-session",
                oldDeviceId,
                true
            )

            assertTrue(result.isFailure)
            assertEquals(createProgress(), store.progress.first())
        }
    }

    @Test
    fun cleanupStartRecordsStartedStage() = runBlocking {
        withTestProgressStore { store ->
            store.save(createProgress())

            val result = createCoordinator(
                progressStore = store
            ).recordCleanupStarted(
                sessionId,
                oldDeviceId,
                true
            )

            assertTrue(result.isSuccess)

            assertEquals(
                createProgress(MigrationCleanupStage.CLEANUP_STARTED),
                store.progress.first()
            )
        }
    }

    @Test
    fun cleanupStartCanBeRepeatedForSameSession() = runBlocking {
        withTestProgressStore { store ->
            store.save(createProgress())

            val coordinator = createCoordinator(
                progressStore = store
            )

            assertTrue(
                coordinator.recordCleanupStarted(
                    sessionId,
                    oldDeviceId,
                    true
                ).isSuccess
            )

            assertTrue(
                coordinator.recordCleanupStarted(
                    sessionId,
                    oldDeviceId,
                    true
                ).isSuccess
            )

            assertEquals(
                createProgress(MigrationCleanupStage.CLEANUP_STARTED),
                store.progress.first()
            )
        }
    }

    @Test
    fun cleanupStartRejectsIncompleteMigration() = runBlocking {
        withTestProgressStore { store ->
            store.save(createProgress())

            val result = createCoordinator(
                serverCompleted = false,
                progressStore = store
            ).recordCleanupStarted(
                sessionId,
                oldDeviceId,
                true
            )

            assertTrue(result.isFailure)
            assertEquals(createProgress(), store.progress.first())
        }
    }

    @Test
    fun cleanupStartRejectsMismatchedIdentity() = runBlocking {
        withTestProgressStore { store ->
            store.save(createProgress())

            val result = createCoordinator(
                identity = DeviceIdentity(
                    "different-device",
                    "test-token"
                ),
                progressStore = store
            ).recordCleanupStarted(
                sessionId,
                oldDeviceId,
                true
            )

            assertTrue(result.isFailure)
            assertEquals(createProgress(), store.progress.first())
        }
    }

    // =====================================================
    // 4. 復旧判定テスト8件
    // =====================================================

    @Test
    fun recoveryReturnsNoneWhenNoProgressExists() = runBlocking {
        withTestProgressStore { store ->
            val result = createCoordinator(
                progressStore = store
            ).inspectRecovery()

            assertTrue(result.isSuccess)
            assertEquals(
                MigrationCleanupCoordinator.RecoveryStatus.NONE,
                result.getOrThrow().status
            )
            assertNull(result.getOrThrow().sessionId)
            assertNull(result.getOrThrow().oldDeviceId)
        }
    }

    @Test
    fun recoveryRequiresReverificationForVerified() = runBlocking {
        assertRecovery(
            MigrationCleanupStage.VERIFIED,
            MigrationCleanupCoordinator.RecoveryStatus.REVERIFY_REQUIRED
        )
    }

    @Test
    fun recoveryDetectsInterruptedCleanup() = runBlocking {
        assertRecovery(
            MigrationCleanupStage.CLEANUP_STARTED,
            MigrationCleanupCoordinator.RecoveryStatus.INTERRUPTED
        )
    }

    @Test
    fun recoveryDetectsRoomClearedState() = runBlocking {
        assertRecovery(
            MigrationCleanupStage.ROOM_CLEARED,
            MigrationCleanupCoordinator.RecoveryStatus
                .ROOM_CLEARED_NEEDS_REVIEW
        )
    }

    @Test
    fun recoveryDetectsKeyClearedState() = runBlocking {
        assertRecovery(
            MigrationCleanupStage.KEY_CLEARED,
            MigrationCleanupCoordinator.RecoveryStatus
                .KEY_CLEARED_NEEDS_REVIEW
        )
    }

    @Test
    fun recoveryDetectsIdentityClearedState() = runBlocking {
        assertRecovery(
            MigrationCleanupStage.IDENTITY_CLEARED,
            MigrationCleanupCoordinator.RecoveryStatus
                .IDENTITY_CLEARED_NEEDS_REVIEW
        )
    }

    @Test
    fun recoveryDetectsCompletedState() = runBlocking {
        assertRecovery(
            MigrationCleanupStage.COMPLETED,
            MigrationCleanupCoordinator.RecoveryStatus.COMPLETED
        )
    }

    @Test
    fun recoveryInspectionDoesNotModifyProgress() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.CLEANUP_STARTED
            )

            val before = store.progress.first()

            val result = createCoordinator(
                progressStore = store
            ).inspectRecovery()

            assertTrue(result.isSuccess)
            assertEquals(before, store.progress.first())
        }
    }

    private suspend fun assertRecovery(
        stage: MigrationCleanupStage,
        expected: MigrationCleanupCoordinator.RecoveryStatus
    ) {
        withTestProgressStore { store ->
            advanceToStage(store, stage)

            val result = createCoordinator(
                progressStore = store
            ).inspectRecovery()

            assertTrue(result.isSuccess)
            assertEquals(expected, result.getOrThrow().status)
            assertEquals(sessionId, result.getOrThrow().sessionId)
            assertEquals(oldDeviceId, result.getOrThrow().oldDeviceId)
        }
    }

    // =====================================================
    // 5. 秘密鍵Cleanupテスト8件
    // =====================================================

    @Test
    fun keyCleanupRejectsBeforeRoomCleared() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.CLEANUP_STARTED
            )

            var keyExists = true
            var deleteCount = 0

            val coordinator = createCoordinator(
                progressStore = store,
                deleteDeviceKey = {
                    deleteCount++
                    keyExists = false
                },
                deviceKeyExists = { keyExists }
            )

            val result = coordinator.executeKeyCleanup(
                sessionId,
                oldDeviceId,
                true
            )

            assertTrue(result.isFailure)
            assertTrue(keyExists)
            assertEquals(0, deleteCount)
        }
    }

    @Test
    fun keyCleanupRequiresExplicitConfirmation() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.ROOM_CLEARED
            )

            var keyExists = true

            val coordinator = createCoordinator(
                progressStore = store,
                deleteDeviceKey = { keyExists = false },
                deviceKeyExists = { keyExists }
            )

            assertTrue(
                coordinator.executeKeyCleanup(
                    sessionId,
                    oldDeviceId,
                    false
                ).isFailure
            )

            assertTrue(keyExists)
        }
    }

    @Test
    fun keyCleanupRejectsIncompleteServerMigration() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.ROOM_CLEARED
            )

            var keyExists = true

            val coordinator = createCoordinator(
                serverCompleted = false,
                progressStore = store,
                deleteDeviceKey = { keyExists = false },
                deviceKeyExists = { keyExists }
            )

            assertTrue(
                coordinator.executeKeyCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )

            assertTrue(keyExists)
        }
    }

    @Test
    fun keyCleanupRejectsMismatchedIdentity() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.ROOM_CLEARED
            )

            var keyExists = true

            val coordinator = createCoordinator(
                identity = DeviceIdentity(
                    "different-device",
                    "test-token"
                ),
                progressStore = store,
                deleteDeviceKey = { keyExists = false },
                deviceKeyExists = { keyExists }
            )

            assertTrue(
                coordinator.executeKeyCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )

            assertTrue(keyExists)
        }
    }

    @Test
    fun keyCleanupRejectsMissingDeleteCallback() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.ROOM_CLEARED
            )

            assertTrue(
                createCoordinator(
                    progressStore = store
                ).executeKeyCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )
        }
    }

    @Test
    fun successfulKeyCleanupRecordsKeyCleared() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.ROOM_CLEARED
            )

            var keyExists = true
            var deleteCount = 0

            val coordinator = createCoordinator(
                progressStore = store,
                deleteDeviceKey = {
                    deleteCount++
                    keyExists = false
                },
                deviceKeyExists = { keyExists }
            )

            assertTrue(
                coordinator.executeKeyCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isSuccess
            )

            assertFalse(keyExists)
            assertEquals(1, deleteCount)

            assertEquals(
                createProgress(MigrationCleanupStage.KEY_CLEARED),
                store.progress.first()
            )
        }
    }

    @Test
    fun failedKeyDeletionCanBeRetried() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.ROOM_CLEARED
            )

            var keyExists = true
            var attempts = 0

            val coordinator = createCoordinator(
                progressStore = store,
                deleteDeviceKey = {
                    attempts++

                    if (attempts == 1) {
                        error("テスト用の削除失敗")
                    }

                    keyExists = false
                },
                deviceKeyExists = { keyExists }
            )

            assertTrue(
                coordinator.executeKeyCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )

            assertEquals(
                createProgress(MigrationCleanupStage.ROOM_CLEARED),
                store.progress.first()
            )

            assertTrue(
                coordinator.executeKeyCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isSuccess
            )

            assertFalse(keyExists)
            assertEquals(2, attempts)
        }
    }

    @Test
    fun keyCleanupSupportsRetryAfterDeletionBeforeProgressSave() =
        runBlocking {

            withTestProgressStore { store ->
                advanceToStage(
                    store,
                    MigrationCleanupStage.ROOM_CLEARED
                )

                var keyExists = true
                var attempts = 0

                val interrupted = createCoordinator(
                    progressStore = store,
                    deleteDeviceKey = {
                        attempts++
                        keyExists = false
                        error("鍵削除直後の中断を模擬")
                    },
                    deviceKeyExists = { keyExists }
                )

                assertTrue(
                    interrupted.executeKeyCleanup(
                        sessionId,
                        oldDeviceId,
                        true
                    ).isFailure
                )

                assertFalse(keyExists)

                assertEquals(
                    createProgress(MigrationCleanupStage.ROOM_CLEARED),
                    store.progress.first()
                )

                val restarted = createCoordinator(
                    progressStore = store,
                    deleteDeviceKey = {
                        attempts++
                        keyExists = false
                    },
                    deviceKeyExists = { keyExists }
                )

                assertTrue(
                    restarted.executeKeyCleanup(
                        sessionId,
                        oldDeviceId,
                        true
                    ).isSuccess
                )

                assertEquals(2, attempts)

                assertEquals(
                    createProgress(MigrationCleanupStage.KEY_CLEARED),
                    store.progress.first()
                )
            }
        }

    // =====================================================
    // 6. identity Cleanup・完了処理テスト8件
    // =====================================================

    /**
     * 正式identity削除成功。
     *
     * 削除対象IDが正しく渡されることも確認する。
     */
    @Test
    fun identityCleanupRecordsIdentityCleared() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.KEY_CLEARED
            )

            val identity = MutableStateFlow<DeviceIdentity?>(
                createIdentity()
            )

            var receivedDeviceId: String? = null

            val coordinator = MigrationCleanupCoordinator(
                cleanupSession = MutableStateFlow(createSession()),
                cleanupVerifiedState =
                    MutableStateFlow(createVerifiedState()),
                officialIdentity = identity,
                checkMigrationCompleted = { Result.success(true) },
                progressStore = store,
                deviceKeyExists = { false },
                clearOfficialIdentity = { deviceId ->
                    receivedDeviceId = deviceId

                    check(identity.value?.deviceId == deviceId)
                    identity.value = null
                }
            )

            val result = coordinator.executeIdentityCleanup(
                sessionId,
                oldDeviceId,
                true
            )

            assertTrue(result.isSuccess)
            assertNull(identity.value)
            assertEquals(oldDeviceId, receivedDeviceId)

            assertEquals(
                createProgress(MigrationCleanupStage.IDENTITY_CLEARED),
                store.progress.first()
            )
        }
    }

    /**
     * 明示確認がない場合は削除しない。
     */
    @Test
    fun identityCleanupRequiresConfirmation() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.KEY_CLEARED
            )

            var deleted = false

            val coordinator = createCoordinator(
                progressStore = store,
                deviceKeyExists = { false },
                clearOfficialIdentity = {
                    deleted = true
                }
            )

            val result = coordinator.executeIdentityCleanup(
                sessionId,
                oldDeviceId,
                false
            )

            assertTrue(result.isFailure)
            assertFalse(deleted)

            assertEquals(
                createProgress(MigrationCleanupStage.KEY_CLEARED),
                store.progress.first()
            )
        }
    }

    /**
     * サーバー未完了なら削除しない。
     */
    @Test
    fun identityCleanupRejectsIncompleteMigration() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.KEY_CLEARED
            )

            var deleted = false

            val coordinator = createCoordinator(
                serverCompleted = false,
                progressStore = store,
                deviceKeyExists = { false },
                clearOfficialIdentity = {
                    deleted = true
                }
            )

            assertTrue(
                coordinator.executeIdentityCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )

            assertFalse(deleted)
        }
    }

    /**
     * 秘密鍵が残っている場合はidentityを削除しない。
     */
    @Test
    fun identityCleanupRejectsExistingKey() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.KEY_CLEARED
            )

            var deleted = false

            val coordinator = createCoordinator(
                progressStore = store,
                deviceKeyExists = { true },
                clearOfficialIdentity = {
                    deleted = true
                }
            )

            assertTrue(
                coordinator.executeIdentityCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )

            assertFalse(deleted)
        }
    }

    /**
     * 別端末identityは削除しない。
     */
    @Test
    fun identityCleanupRejectsDifferentIdentity() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.KEY_CLEARED
            )

            var deleted = false

            val coordinator = createCoordinator(
                identity = DeviceIdentity(
                    "different-device",
                    "test-token"
                ),
                progressStore = store,
                deviceKeyExists = { false },
                clearOfficialIdentity = {
                    deleted = true
                }
            )

            assertTrue(
                coordinator.executeIdentityCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )

            assertFalse(deleted)
        }
    }

    /**
     * identity削除後に中断した場合の再試行。
     *
     * 実際のプロセス強制終了ではない。
     */
    @Test
    fun identityCleanupCanRecoverAfterDeletion() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.KEY_CLEARED
            )

            val identity = MutableStateFlow<DeviceIdentity?>(
                createIdentity()
            )

            val interrupted = MigrationCleanupCoordinator(
                cleanupSession = MutableStateFlow(createSession()),
                cleanupVerifiedState =
                    MutableStateFlow(createVerifiedState()),
                officialIdentity = identity,
                checkMigrationCompleted = { Result.success(true) },
                progressStore = store,
                deviceKeyExists = { false },
                clearOfficialIdentity = {
                    identity.value = null
                    error("identity削除直後の中断を模擬")
                }
            )

            assertTrue(
                interrupted.executeIdentityCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isFailure
            )

            assertNull(identity.value)

            assertEquals(
                createProgress(MigrationCleanupStage.KEY_CLEARED),
                store.progress.first()
            )

            val restarted = MigrationCleanupCoordinator(
                cleanupSession = MutableStateFlow(createSession()),
                cleanupVerifiedState =
                    MutableStateFlow(createVerifiedState()),
                officialIdentity = identity,
                checkMigrationCompleted = { Result.success(true) },
                progressStore = store,
                deviceKeyExists = { false },
                clearOfficialIdentity = { deviceId ->
                    assertEquals(oldDeviceId, deviceId)
                    identity.value = null
                }
            )

            assertTrue(
                restarted.executeIdentityCleanup(
                    sessionId,
                    oldDeviceId,
                    true
                ).isSuccess
            )

            assertEquals(
                createProgress(MigrationCleanupStage.IDENTITY_CLEARED),
                store.progress.first()
            )
        }
    }

    /**
     * 正常なCleanup完了記録。
     */
    @Test
    fun cleanupCompletionRecordsCompleted() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.IDENTITY_CLEARED
            )

            val coordinator = createCoordinator(
                identity = null,
                progressStore = store,
                deviceKeyExists = { false }
            )

            val result = coordinator.executeCleanupCompletion(
                sessionId,
                oldDeviceId
            )

            assertTrue(result.isSuccess)

            assertEquals(
                createProgress(MigrationCleanupStage.COMPLETED),
                store.progress.first()
            )

            assertEquals(
                MigrationCleanupCoordinator.RecoveryStatus.COMPLETED,
                coordinator.inspectRecovery().getOrThrow().status
            )
        }
    }

    /**
     * 秘密鍵が残る場合はCOMPLETEDに進めない。
     */
    @Test
    fun cleanupCompletionRejectsRemainingKey() = runBlocking {
        withTestProgressStore { store ->
            advanceToStage(
                store,
                MigrationCleanupStage.IDENTITY_CLEARED
            )

            val coordinator = createCoordinator(
                identity = null,
                progressStore = store,
                deviceKeyExists = { true }
            )

            val result = coordinator.executeCleanupCompletion(
                sessionId,
                oldDeviceId
            )

            assertTrue(result.isFailure)

            assertEquals(
                createProgress(MigrationCleanupStage.IDENTITY_CLEARED),
                store.progress.first()
            )
        }
    }
}