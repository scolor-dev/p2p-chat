package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * 仮保存した認証情報で新端末を有効化・認証する。
 *
 * 既存の正式認証情報は変更しない。
 * Roomデータの削除や旧端末の失効も行わない。
 */
class MigrationStagedDeviceActivation(
    private val staging: MigrationIdentityStaging,
    private val apiClient: ApiClient,
    private val serverSettingsRepository: ServerSettingsRepository
) {

    /**
     * 仮保存した認証情報でpending端末をactive化する。
     *
     * サーバーから返されたdeviceIdが
     * 仮保存したdeviceIdと一致することを確認する。
     */
    suspend fun activate(
        sessionId: String
    ): Result<Unit> {

        if (sessionId.isBlank()) {
            return Result.failure(
                IllegalArgumentException("移行セッションIDがありません")
            )
        }

        return try {
            val pending = staging.pendingMigrationIdentity.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "仮保存された認証情報がありません"
                    )
                )

            if (pending.sessionId != sessionId) {
                return Result.failure(
                    IllegalStateException(
                        "移行セッションIDが一致しません"
                    )
                )
            }

            val identity = pending.identity

            val server = serverSettingsRepository.settings.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "サーバーが設定されていません"
                    )
                )

            val result = apiClient.activatePendingMigration(
                server = server,
                sessionId = sessionId,
                token = identity.token
            )

            result.mapCatching { activatedDeviceId ->

                check(activatedDeviceId == identity.deviceId) {
                    "有効化された端末IDが一致しません"
                }

                Unit
            }

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 仮保存した認証トークンで正式認証を確認する。
     *
     * 認証成功後も仮保存情報は削除しない。
     * 正式な認証情報への切り替えは別処理で行う。
     */
    suspend fun verify(
        sessionId: String
    ): Result<Unit> {

        if (sessionId.isBlank()) {
            return Result.failure(
                IllegalArgumentException("移行セッションIDがありません")
            )
        }

        return try {
            val pending = staging.pendingMigrationIdentity.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "仮保存された認証情報がありません"
                    )
                )

            if (pending.sessionId != sessionId) {
                return Result.failure(
                    IllegalStateException(
                        "移行セッションIDが一致しません"
                    )
                )
            }

            val server = serverSettingsRepository.settings.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "サーバーが設定されていません"
                    )
                )

            apiClient.verifyDevice(
                server = server,
                token = pending.identity.token
            )

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}