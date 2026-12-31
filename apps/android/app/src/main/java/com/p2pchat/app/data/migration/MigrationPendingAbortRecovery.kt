package com.p2pchat.app.data.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.io.IOException

/**
 * 保存済みの中止要求を再試行する。
 *
 * 旧端末で使用する。
 * 新端末の認証情報やRoomデータは変更しない。
 */
class MigrationPendingAbortRecovery(
    private val abortStore: MigrationPendingAbortStore,
    private val abortPendingMigration: suspend (String) -> Result<Unit>
) {

    constructor(
        abortStore: MigrationPendingAbortStore,
        migrationRepository: MigrationRepository
    ) : this(
        abortStore = abortStore,
        abortPendingMigration = { sessionId ->
            migrationRepository.abortPendingMigration(
                sessionId = sessionId
            )
        }
    )

    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 500L
    }

    /**
     * 中止要求を保存してからサーバーへ送信する。
     *
     * 通信失敗時は保存済み要求を残す。
     */
    suspend fun requestAbort(
        sessionId: String
    ): Result<Unit> {

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        // API実行前に保存する
        abortStore.savePending(sessionId)

        return retryPending()
    }

    /**
     * 保存済みの中止要求を再試行する。
     *
     * 通信エラーの場合のみ最大3回再試行する。
     * 中止成功時だけ保存済み要求を削除する。
     */
    suspend fun retryPending(): Result<Unit> {

        val sessionId = abortStore.pendingSessionId.first()
            ?: return Result.success(Unit)

        repeat(MAX_ATTEMPTS) { attempt ->

            val result = try {
                abortPendingMigration(sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }

            if (result.isSuccess) {

                // 中止成功後だけ要求を削除
                abortStore.clearPending(sessionId)

                return Result.success(Unit)
            }

            val error = result.exceptionOrNull()
                ?: IllegalStateException(
                    "機種変更の中止に失敗しました"
                )

            // 通信エラー以外は再試行しない
            if (error !is IOException) {
                return Result.failure(error)
            }

            // 最後の試行でも失敗した場合
            if (attempt == MAX_ATTEMPTS - 1) {
                return Result.failure(error)
            }

            delay(RETRY_DELAY_MS)
        }

        return Result.failure(
            IllegalStateException("機種変更の中止に失敗しました")
        )
    }
}