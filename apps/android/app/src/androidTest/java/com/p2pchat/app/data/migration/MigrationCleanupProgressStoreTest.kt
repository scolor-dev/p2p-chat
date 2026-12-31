package com.p2pchat.app.data.migration

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Cleanup進行状態の永続化テスト。
 *
 * テスト専用DataStoreのみ使用する。
 *
 * 本番のRoom・identity・Keystoreには触れない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationCleanupProgressStoreTest {

    private val sessionId = "test-session-001"
    private val oldDeviceId = "test-old-device-001"

    private fun progress(
        stage: MigrationCleanupStage,
        session: String = sessionId
    ) = MigrationCleanupProgress(
        sessionId = session,
        oldDeviceId = oldDeviceId,
        stage = stage
    )

    /**
     * テスト専用DataStoreを作成する。
     *
     * テスト終了時にはCoroutineScopeの停止完了を待ち、
     * その後で一時ファイルを削除する。
     */
    private suspend fun withTestStore(
        block: suspend (MigrationCleanupProgressStore) -> Unit
    ) {
        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val file = File(
            context.cacheDir,
            "cleanup-test-${UUID.randomUUID()}.preferences_pb"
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

            // DataStoreの停止完了を待つ。
            scope.coroutineContext[Job]?.cancelAndJoin()

            // 停止後にテスト専用ファイルを削除。
            file.delete()
        }
    }

    /**
     * 初期状態はnull。
     */
    @Test
    fun initialStateIsEmpty() = runBlocking {

        withTestStore { store ->

            assertNull(
                store.progress.first()
            )
        }
    }

    /**
     * VERIFIEDを保存して読み出せる。
     */
    @Test
    fun savesVerifiedState() = runBlocking {

        withTestStore { store ->

            store.save(
                progress(MigrationCleanupStage.VERIFIED)
            )

            assertEquals(
                progress(MigrationCleanupStage.VERIFIED),
                store.progress.first()
            )
        }
    }

    /**
     * 別セッションへの上書きを拒否する。
     */
    @Test
    fun rejectsDifferentSession() = runBlocking {

        withTestStore { store ->

            store.save(
                progress(MigrationCleanupStage.VERIFIED)
            )

            val result = runCatching {
                store.save(
                    progress(
                        MigrationCleanupStage.VERIFIED,
                        session = "different-session"
                    )
                )
            }

            assertTrue(result.isFailure)

            assertEquals(
                progress(MigrationCleanupStage.VERIFIED),
                store.progress.first()
            )
        }
    }

    /**
     * 段階の飛び越しを拒否する。
     */
    @Test
    fun rejectsInvalidTransition() = runBlocking {

        withTestStore { store ->

            store.save(
                progress(MigrationCleanupStage.VERIFIED)
            )

            val result = runCatching {
                store.save(
                    progress(MigrationCleanupStage.ROOM_CLEARED)
                )
            }

            assertTrue(result.isFailure)

            assertEquals(
                progress(MigrationCleanupStage.VERIFIED),
                store.progress.first()
            )
        }
    }

    /**
     * 同じ状態の再保存を許可する。
     */
    @Test
    fun allowsSavingSameStageAgain() = runBlocking {

        withTestStore { store ->

            val state =
                progress(MigrationCleanupStage.VERIFIED)

            store.save(state)
            store.save(state)

            assertEquals(
                state,
                store.progress.first()
            )
        }
    }

    /**
     * 正しい順序で進行できる。
     */
    @Test
    fun advancesThroughStages() = runBlocking {

        withTestStore { store ->

            for (stage in MigrationCleanupStage.values()) {

                store.save(progress(stage))

                assertEquals(
                    progress(stage),
                    store.progress.first()
                )
            }
        }
    }

    /**
     * DataStoreを作り直しても状態が復元される。
     *
     * 最初のDataStoreを完全に停止してから
     * 2つ目のDataStoreを作成する。
     *
     * 同一ファイルに対するDataStoreの
     * 二重起動を防止する。
     */
    @Test
    fun restoresStateAfterRecreation() = runBlocking {

        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val file = File(
            context.cacheDir,
            "cleanup-recovery-${UUID.randomUUID()}.preferences_pb"
        )

        val expected =
            progress(MigrationCleanupStage.CLEANUP_STARTED)

        try {

            // =====================================
            // 1. 最初のDataStore
            // =====================================

            val firstScope = CoroutineScope(
                SupervisorJob() + Dispatchers.IO
            )

            try {
                val firstDataStore =
                    PreferenceDataStoreFactory.create(
                        scope = firstScope,
                        produceFile = { file }
                    )

                val firstStore =
                    MigrationCleanupProgressStore(firstDataStore)

                // 初期段階を保存
                firstStore.save(
                    progress(MigrationCleanupStage.VERIFIED)
                )

                // Cleanup開始状態へ進める
                firstStore.save(expected)

                assertEquals(
                    expected,
                    firstStore.progress.first()
                )

            } finally {

                /*
                 * 重要：
                 *
                 * cancel()だけでは終了完了を待たない。
                 *
                 * cancelAndJoin()で停止完了を待つ。
                 *
                 * これにより、同じファイルに対する
                 * DataStoreの二重起動を防ぐ。
                 */
                firstScope.coroutineContext[Job]
                    ?.cancelAndJoin()
            }

            // =====================================
            // 2. DataStoreを再生成
            // =====================================

            val secondScope = CoroutineScope(
                SupervisorJob() + Dispatchers.IO
            )

            try {
                val secondDataStore =
                    PreferenceDataStoreFactory.create(
                        scope = secondScope,
                        produceFile = { file }
                    )

                val restoredStore =
                    MigrationCleanupProgressStore(secondDataStore)

                // 保存済み状態が復元されることを確認
                assertEquals(
                    expected,
                    restoredStore.progress.first()
                )

            } finally {

                // 2つ目も停止完了まで待つ。
                secondScope.coroutineContext[Job]
                    ?.cancelAndJoin()
            }

        } finally {

            // DataStore停止後にテストファイルを削除。
            file.delete()
        }
    }
}