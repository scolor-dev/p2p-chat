package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.MigrationSessionInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MigrationSessionCoordinator(
    private val repository: MigrationRepository,
    private val offerRouter: MigrationOfferRouter,
    private val scope: CoroutineScope,

    /**
     * 旧端末専用CleanupTokenの永続保存処理。
     *
     * 保存が完了するまで移行用offerを受け付けない。
     */
    private val saveCleanupSession: suspend (MigrationSessionInfo) -> Unit
) {

    private var expirationJob: Job? = null

    suspend fun startMigration(): Result<MigrationSessionInfo> {

        // 以前のoffer受付を停止する。
        // 保存済みCleanupTokenは削除しない。
        stopMigration()

        // サーバーで移行セッションを作成する。
        val result = repository.createSession()

        val session = result.getOrElse { error ->
            return Result.failure(error)
        }

        // CleanupTokenが存在することを確認する。
        if (
            session.sessionId.isBlank() ||
            session.oldDeviceId.isBlank() ||
            session.cleanupToken.isBlank()
        ) {
            return Result.failure(
                IllegalStateException(
                    "移行セッションのCleanupTokenが不正です"
                )
            )
        }

        // 移行開始前にCleanupTokenを永続保存する。
        try {
            saveCleanupSession(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {

            // 保存失敗時はoffer受付を開始しない。
            // Room・identity・秘密鍵には触れない。
            return Result.failure(
                IllegalStateException(
                    "CleanupTokenを安全に保存できませんでした。移行を開始できません",
                    e
                )
            )
        }

        // 保存成功後に今回のセッションを有効化する。
        offerRouter.activate(session.sessionId)

        // 5分後にoffer受付を停止する。
        expirationJob = scope.launch {
            delay(5 * 60 * 1000L)
            offerRouter.deactivate()
        }

        return Result.success(session)
    }

    fun stopMigration() {

        expirationJob?.cancel()
        expirationJob = null

        // offer受付だけを停止する。
        // CleanupTokenは保持する。
        offerRouter.deactivate()
    }
}