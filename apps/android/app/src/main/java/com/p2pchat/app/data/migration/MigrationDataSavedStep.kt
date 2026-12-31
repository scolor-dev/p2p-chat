package com.p2pchat.app.data.migration

/**
 * 新端末でのデータ保存成功後の処理。
 *
 * 移行状態を記録してから、正式登録処理へ進む。
 */
class MigrationDataSavedStep(
    private val saveState: suspend (MigrationState) -> Unit
) {

    /**
     * データ保存成功後に実行する。
     *
     * 状態の保存に失敗した場合は、
     * 次の正式登録処理を実行しない。
     */
    suspend fun execute(
        sessionId: String,
        next: suspend () -> Unit
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        saveState(
            MigrationState(
                sessionId = sessionId,
                stage = MigrationStage.DATA_SAVED,
                updatedAt = System.currentTimeMillis()
            )
        )

        next()
    }
}