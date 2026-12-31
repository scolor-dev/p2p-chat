package com.p2pchat.app.data.migration

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 機種変更完了前の安全確認テスト。
 *
 * Fake APIを使用するため、
 * 実際のサーバー通信や旧端末の失効は発生しない。
 */
class MigrationCompletionSafetyGateTest {

    private val sessionId = "completion-test-session"
    private val deviceId = "new-device"
    private val token = "new-token"

    private lateinit var migrationState:
            MutableStateFlow<MigrationState?>

    private var completeApiCalls = 0
    private var saveStateCalls = 0

    private var localCommitComplete = false

    private var apiResult: Result<Unit> =
        Result.success(Unit)

    private var failStateSave = false

    @Before
    fun setUp() {
        migrationState = MutableStateFlow(
            MigrationState(
                sessionId = sessionId,
                stage = MigrationStage.DEVICE_VERIFIED,
                newDeviceId = deviceId,
                updatedAt = 1000L
            )
        )

        completeApiCalls = 0
        saveStateCalls = 0
        localCommitComplete = false
        apiResult = Result.success(Unit)
        failStateSave = false
    }

    private fun createStep(): MigrationCompletionStep {
        return MigrationCompletionStep(
            migrationState = migrationState,

            // Fake完了API
            completeMigration = { receivedSessionId, receivedToken ->

                completeApiCalls++

                check(receivedSessionId == sessionId)
                check(receivedToken == token)

                apiResult
            },

            // Fake状態保存
            saveState = { state ->

                saveStateCalls++

                if (failStateSave) {
                    throw IllegalStateException(
                        "Simulated state save failure"
                    )
                }

                migrationState.value = state
            },

            // Fakeローカル確定確認
            isLocalCommitComplete = { receivedSessionId, receivedDeviceId ->

                receivedSessionId == sessionId &&
                        receivedDeviceId == deviceId &&
                        localCommitComplete
            }
        )
    }

    /**
     * ローカル未確定なら完了APIを呼ばない。
     */
    @Test
    fun incompleteLocalCommitBlocksCompletion() = runBlocking {
        localCommitComplete = false

        val result = createStep().execute(
            sessionId,
            deviceId,
            token
        )

        assertTrue(result.isFailure)
        assertEquals(0, completeApiCalls)
        assertEquals(0, saveStateCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            migrationState.value?.stage
        )
    }

    /**
     * ローカル確定済みなら完了APIを呼ぶ。
     */
    @Test
    fun completedLocalCommitAllowsCompletion() = runBlocking {
        localCommitComplete = true

        val result = createStep().execute(
            sessionId,
            deviceId,
            token
        )

        assertTrue(result.isSuccess)
        assertEquals(1, completeApiCalls)
        assertEquals(1, saveStateCalls)

        assertEquals(
            MigrationStage.MIGRATION_COMPLETED,
            migrationState.value?.stage
        )
    }

    /**
     * 完了APIが失敗した場合は完了状態を保存しない。
     */
    @Test
    fun apiFailureDoesNotSaveCompletion() = runBlocking {
        localCommitComplete = true

        apiResult = Result.failure(
            IllegalStateException("server error")
        )

        val result = createStep().execute(
            sessionId,
            deviceId,
            token
        )

        assertTrue(result.isFailure)

        assertEquals(1, completeApiCalls)
        assertEquals(0, saveStateCalls)

        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            migrationState.value?.stage
        )
    }

    /**
     * セッションIDが一致しなければ完了APIを呼ばない。
     */
    @Test
    fun sessionMismatchBlocksCompletion() = runBlocking {
        localCommitComplete = true

        val result = createStep().execute(
            "wrong-session",
            deviceId,
            token
        )

        assertTrue(result.isFailure)
        assertEquals(0, completeApiCalls)
        assertEquals(0, saveStateCalls)
    }

    /**
     * サーバー完了成功後に状態保存が失敗した場合。
     *
     * サーバー側では完了している可能性があるため、
     * このケースは復旧設計が必要。
     */
    @Test
    fun stateSaveFailureAfterApiSuccess() = runBlocking {
        localCommitComplete = true
        failStateSave = true

        val result = createStep().execute(
            sessionId,
            deviceId,
            token
        )

        assertTrue(result.isFailure)

        // 完了API自体は成功している
        assertEquals(1, completeApiCalls)

        // 状態保存は試行されたが失敗
        assertEquals(1, saveStateCalls)

        // ローカル状態は未完了のまま
        assertEquals(
            MigrationStage.DEVICE_VERIFIED,
            migrationState.value?.stage
        )
    }

    /**
     * すでに完了済みならAPIを再実行しない。
     */
    @Test
    fun alreadyCompletedDoesNotCallApiAgain() = runBlocking {
        migrationState.value = MigrationState(
            sessionId = sessionId,
            stage = MigrationStage.MIGRATION_COMPLETED,
            newDeviceId = deviceId,
            updatedAt = 2000L
        )

        val result = createStep().execute(
            sessionId,
            deviceId,
            token
        )

        assertTrue(result.isSuccess)
        assertEquals(0, completeApiCalls)
        assertEquals(0, saveStateCalls)
    }

    /**
     * 正式認証が未完了なら完了APIを呼ばない。
     */
    @Test
    fun unverifiedDeviceBlocksCompletion() = runBlocking {
        localCommitComplete = true

        migrationState.value = MigrationState(
            sessionId = sessionId,
            stage = MigrationStage.DEVICE_REGISTERED,
            newDeviceId = deviceId,
            updatedAt = 1000L
        )

        val result = createStep().execute(
            sessionId,
            deviceId,
            token
        )

        assertTrue(result.isFailure)
        assertEquals(0, completeApiCalls)
        assertEquals(0, saveStateCalls)
    }
}