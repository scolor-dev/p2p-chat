package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

class MigrationRepository(
    private val apiClient: ApiClient,
    private val deviceRepository: DeviceRepository,
    private val serverSettingsRepository: ServerSettingsRepository,

    /**
     * 旧端末に保存したCleanupToken情報。
     */
    private val cleanupSession:
    Flow<DataStoreDeviceIdentityStore.CleanupSession?>? = null,

    /**
     * サーバーによる正式移行完了を確認した後、
     * 確認済み状態を永続保存する。
     *
     * AppContainerから接続する。
     *
     * 未接続の場合は安全のため失敗する。
     */
    private val markCleanupVerified:
    suspend (String, String) -> Unit = { _, _ ->
        error("Cleanup確認済み状態の保存先が接続されていません")
    }
) {

    /**
     * 旧端末で移行セッションを作成する。
     */
    suspend fun createSession(): Result<MigrationSessionInfo> {

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException("端末が登録されていません")
            )

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.createMigrationSession(
            server = server,
            token = identity.token
        )
    }

    /**
     * 旧端末が保存済みCleanupTokenで移行完了を照会する。
     *
     * completed=trueの場合のみ、
     * 確認済み状態を永続保存する。
     *
     * true:
     * サーバー確認とローカル状態保存の両方が成功。
     *
     * false:
     * サーバーが移行未完了と回答。
     *
     * failure:
     * 認証失敗、通信失敗、情報不整合、保存失敗など。
     *
     * この処理ではRoom・identity・秘密鍵を削除しない。
     */
    suspend fun checkSavedMigrationCleanup(): Result<Boolean> {

        try {
            val savedSessionFlow = cleanupSession
                ?: return Result.failure(
                    IllegalStateException(
                        "CleanupTokenの保存先が接続されていません"
                    )
                )

            val saved = savedSessionFlow.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "保存済みCleanupTokenがありません"
                    )
                )

            if (
                saved.sessionId.isBlank() ||
                saved.oldDeviceId.isBlank() ||
                saved.cleanupToken.isBlank()
            ) {
                return Result.failure(
                    IllegalStateException(
                        "保存済みCleanupTokenの情報が不正です"
                    )
                )
            }

            /*
             * 正式identityが残っている場合は
             * 保存済みの旧端末IDと照合する。
             *
             * identityが既に削除されていても、
             * CleanupTokenによる完了照会は許可する。
             */
            val currentIdentity =
                deviceRepository.identity.first()

            if (
                currentIdentity != null &&
                currentIdentity.deviceId != saved.oldDeviceId
            ) {
                return Result.failure(
                    IllegalStateException(
                        "保存済み移行情報と現在の端末IDが一致しません"
                    )
                )
            }

            val server = serverSettingsRepository.settings.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "サーバーが設定されていません"
                    )
                )

            /*
             * サーバーへ正式移行完了を問い合わせる。
             *
             * 403・500・通信失敗はResult.failure。
             */
            val checkResult = apiClient.checkMigrationCleanup(
                server = server,
                sessionId = saved.sessionId,
                oldDeviceId = saved.oldDeviceId,
                cleanupToken = saved.cleanupToken
            )

            /*
             * 通信失敗・認証失敗なら、
             * 確認済み状態を保存しない。
             */
            val completed = checkResult.getOrElse { error ->
                return Result.failure(error)
            }

            /*
             * 移行未完了の場合も保存しない。
             */
            if (!completed) {
                return Result.success(false)
            }

            /*
             * サーバーがcompleted=trueを返した場合のみ
             * 確認済み状態を永続保存する。
             *
             * DataStore側でも保存済みセッションとの
             * 一致を確認する。
             *
             * 保存失敗時は成功扱いにしない。
             */
            markCleanupVerified(
                saved.sessionId,
                saved.oldDeviceId
            )

            /*
             * サーバー確認と永続保存の両方が成功。
             *
             * ただし、これはデータ削除の許可ではない。
             */
            return Result.success(true)

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
    }

    /**
     * 新端末で移行セッションを認証する。
     */
    suspend fun claimSession(
        sessionId: String,
        secret: String
    ): Result<ClaimedMigration> {

        if (sessionId.isBlank() || secret.isBlank()) {
            return Result.failure(
                IllegalArgumentException("移行セッション情報が不正です")
            )
        }

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.claimMigrationSession(
            server = server,
            sessionId = sessionId,
            secret = secret
        )
    }

    /**
     * 旧端末が新端末を同じユーザーに正式登録する。
     */
    suspend fun registerNewDevice(
        name: String,
        publicKey: String
    ): Result<RegisteredDevice> {

        if (name.isBlank() || publicKey.isBlank()) {
            return Result.failure(
                IllegalArgumentException("新端末の登録情報が不正です")
            )
        }

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException("旧端末が登録されていません")
            )

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.addDevice(
            server = server,
            token = identity.token,
            name = name,
            publicKey = publicKey
        )
    }

    /**
     * 旧端末が新端末を移行先として承認する。
     */
    suspend fun approveNewDevice(
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> {

        if (sessionId.isBlank() || newDeviceId.isBlank()) {
            return Result.failure(
                IllegalArgumentException("移行先端末の情報が不正です")
            )
        }

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException("旧端末が登録されていません")
            )

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.approveMigrationDevice(
            server = server,
            token = identity.token,
            sessionId = sessionId,
            newDeviceId = newDeviceId
        )
    }

    /**
     * 旧端末が新端末をpending状態で仮登録する。
     */
    suspend fun registerPendingNewDevice(
        sessionId: String,
        name: String,
        publicKey: String
    ): Result<RegisteredDevice> {

        if (
            sessionId.isBlank() ||
            name.isBlank() ||
            publicKey.isBlank()
        ) {
            return Result.failure(
                IllegalArgumentException("仮登録情報が不正です")
            )
        }

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException("旧端末が登録されていません")
            )

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.registerPendingMigrationDevice(
            server = server,
            token = identity.token,
            sessionId = sessionId,
            name = name,
            publicKey = publicKey
        )
    }

    /**
     * 旧端末がpending端末を承認する。
     */
    suspend fun approvePendingNewDevice(
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> {

        if (
            sessionId.isBlank() ||
            newDeviceId.isBlank()
        ) {
            return Result.failure(
                IllegalArgumentException("移行先端末の情報が不正です")
            )
        }

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException("旧端末が登録されていません")
            )

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.approvePendingMigration(
            server = server,
            token = identity.token,
            sessionId = sessionId,
            newDeviceId = newDeviceId
        )
    }

    /**
     * 新端末が保存済みトークンを使ってactive化する。
     */
    suspend fun activatePendingNewDevice(
        sessionId: String
    ): Result<Unit> {

        if (sessionId.isBlank()) {
            return Result.failure(
                IllegalArgumentException("移行セッションIDがありません")
            )
        }

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException(
                    "新端末の認証情報が保存されていません"
                )
            )

        if (
            identity.deviceId.isBlank() ||
            identity.token.isBlank()
        ) {
            return Result.failure(
                IllegalStateException("新端末の認証情報が不正です")
            )
        }

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.activatePendingMigration(
            server = server,
            sessionId = sessionId,
            token = identity.token
        ).mapCatching { activatedDeviceId ->

            check(
                activatedDeviceId == identity.deviceId
            ) {
                "有効化された端末IDが一致しません"
            }

            Unit
        }
    }

    /**
     * 新端末がデータ保存と正式登録の成功後に
     * 移行完了を確定する。
     */
    suspend fun completeMigration(
        sessionId: String,
        newDeviceToken: String
    ): Result<Unit> {

        if (
            sessionId.isBlank() ||
            newDeviceToken.isBlank()
        ) {
            return Result.failure(
                IllegalArgumentException("移行完了情報が不正です")
            )
        }

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.completeMigration(
            server = server,
            token = newDeviceToken,
            sessionId = sessionId
        )
    }

    /**
     * 新端末の正式認証トークンが有効か確認する。
     */
    suspend fun verifyNewDevice(): Result<Unit> {

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException(
                    "新端末の認証情報が保存されていません"
                )
            )

        if (
            identity.deviceId.isBlank() ||
            identity.token.isBlank()
        ) {
            return Result.failure(
                IllegalStateException("新端末の認証情報が不正です")
            )
        }

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.verifyDevice(
            server = server,
            token = identity.token
        )
    }

    /**
     * 旧端末から未完了のpending登録を中止する。
     */
    suspend fun abortPendingMigration(
        sessionId: String
    ): Result<Unit> {

        if (sessionId.isBlank()) {
            return Result.failure(
                IllegalArgumentException("移行セッションIDがありません")
            )
        }

        val identity = deviceRepository.identity.first()
            ?: return Result.failure(
                IllegalStateException("旧端末が登録されていません")
            )

        val server = serverSettingsRepository.settings.first()
            ?: return Result.failure(
                IllegalStateException("サーバーが設定されていません")
            )

        return apiClient.abortPendingMigration(
            server = server,
            token = identity.token,
            sessionId = sessionId
        )
    }
}