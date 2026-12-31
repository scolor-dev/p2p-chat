package com.p2pchat.app.data.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * 新端末側で機種変更の完了条件を確認する。
 *
 * データ保存と正式認証が完了している場合のみ、
 * サーバーへ移行完了を要求する。
 *
 * 旧端末内のデータ削除は行わない。
 */
class MigrationCompletionStep(
    private val migrationState: Flow<MigrationState?>,
    private val completeMigration: suspend (String, String) -> Result<Unit>,
    private val saveState: suspend (MigrationState) -> Unit,

    /**
     * Roomデータと正式identityの確定が
     * 完了しているか確認する。
     *
     * 確認機能が未接続の場合はfalseとする。
     */
    private val isLocalCommitComplete:
    suspend (String, String) -> Boolean = { _, _ -> false }
) {

    suspend fun execute(
        sessionId: String,
        newDeviceId: String,
        newDeviceToken: String
    ): Result<Unit> {

        if (
            sessionId.isBlank() ||
            newDeviceId.isBlank() ||
            newDeviceToken.isBlank()
        ) {
            return Result.failure(
                IllegalArgumentException("移行完了情報が不正です")
            )
        }

        return try {
            val state = migrationState.first()
                ?: return Result.failure(
                    IllegalStateException("機種変更の進行状態がありません")
                )

            // 別の移行セッションを完了させない
            if (state.sessionId != sessionId) {
                return Result.failure(
                    IllegalStateException("移行セッションIDが一致しません")
                )
            }

            // 認証済みの新端末IDと一致すること
            if (state.newDeviceId != newDeviceId) {
                return Result.failure(
                    IllegalStateException("新端末IDが一致しません")
                )
            }

            // すでに完了状態が保存されていれば再実行しない
            if (state.stage == MigrationStage.MIGRATION_COMPLETED) {
                return Result.success(Unit)
            }

            // 新端末の正式認証が完了していること
            if (state.stage != MigrationStage.DEVICE_VERIFIED) {
                return Result.failure(
                    IllegalStateException(
                        "新端末の正式認証が完了していません"
                    )
                )
            }

            // Roomデータと正式identityの確定を確認
            val localCommitComplete = isLocalCommitComplete(
                sessionId,
                newDeviceId
            )

            if (!localCommitComplete) {
                return Result.failure(
                    IllegalStateException(
                        "新端末内のデータと認証情報の確定が完了していません"
                    )
                )
            }

            // 条件を満たした場合のみ移行完了APIを呼ぶ
            val result = completeMigration(
                sessionId,
                newDeviceToken
            )

            // API失敗時は状態を変更しない
            if (result.isFailure) {
                return result
            }

            // サーバーでの移行完了成功後に状態を保存
            saveState(
                MigrationState(
                    sessionId = sessionId,
                    stage = MigrationStage.MIGRATION_COMPLETED,
                    newDeviceId = newDeviceId,
                    updatedAt = maxOf(
                        System.currentTimeMillis(),
                        state.updatedAt
                    )
                )
            )

            Result.success(Unit)

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}