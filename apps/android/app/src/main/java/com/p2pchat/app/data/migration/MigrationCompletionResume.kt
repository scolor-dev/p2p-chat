package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.di.AppContainer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * 保存済みの端末認証情報を使用して移行完了処理を再開する。
 *
 * 認証トークンを呼び出し元へ渡す必要はない。
 * 自動実行は行わない。
 */
class MigrationCompletionResume(
    private val identity: Flow<DeviceIdentity?>,
    private val complete: suspend (String, String, String) -> Result<Unit>
) {

    suspend fun execute(
        sessionId: String
    ): Result<Unit> {

        if (sessionId.isBlank()) {
            return Result.failure(
                IllegalArgumentException("移行セッションIDがありません")
            )
        }

        val savedIdentity = identity.first()
            ?: return Result.failure(
                IllegalStateException("端末の認証情報がありません")
            )

        if (
            savedIdentity.deviceId.isBlank() ||
            savedIdentity.token.isBlank()
        ) {
            return Result.failure(
                IllegalStateException("端末の認証情報が不正です")
            )
        }

        return complete(
            sessionId,
            savedIdentity.deviceId,
            savedIdentity.token
        )
    }
}

/**
 * AppContainerに登録された機種変更処理を利用して、
 * 保存済み認証情報から移行完了を再試行する。
 *
 * 明示的に呼び出された場合のみ実行する。
 */
suspend fun AppContainer.completeMigrationUsingSavedIdentity(
    sessionId: String
): Result<Unit> {

    val resume = MigrationCompletionResume(
        identity = deviceRepository.identity,
        complete = migrationFlowCoordinator::completeOnNewDevice
    )

    return resume.execute(sessionId)
}
