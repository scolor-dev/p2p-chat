package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.peer.PeerSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException

/**
 * 相互認証済みP2P接続を利用して、
 * 機種変更先の正式登録情報を交換する。
 *
 * MigrationVerifiedTransfer の認証後に使用する。
 */
class MigrationRegistrationExchange(
    private val migrationRepository: MigrationRepository,
    private val deviceRepository: DeviceRepository,
    private val migrationStateStore: MigrationStateStore,
    private val pendingAbortRecovery: MigrationPendingAbortRecovery? = null,
    private val identityStaging: MigrationIdentityStaging? = null,
    private val stagedDeviceActivation: MigrationStagedDeviceActivation? = null
) {

    companion object {
        private const val TIMEOUT_MS = 20_000L
        private const val MAX_MESSAGE_LENGTH = 4096

        private const val VERIFY_RETRY_DELAY_MS = 500L
        private const val VERIFY_MAX_ATTEMPTS = 2

        private const val ABORT_RETRY_DELAY_MS = 500L
        private const val ABORT_MAX_ATTEMPTS = 3
    }

    /**
     * 旧端末：新端末の登録と承認を行う。
     *
     * 新端末の公開鍵を受信し、同じユーザーに仮登録する。
     * 承認後、認証情報を新端末へ送信する。
     */
    suspend fun registerFromOldDevice(
        session: PeerSession,
        sessionId: String
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        // 新端末から登録情報を受信
        val request = receiveMessage(session)

        check(
            request.type == "REGISTER_REQUEST" &&
                    request.sessionId == sessionId
        ) {
            "新端末の登録要求が不正です"
        }

        check(
            request.name.isNotBlank() &&
                    request.publicKey.isNotBlank()
        ) {
            "新端末の登録情報が不足しています"
        }

        // 旧端末の正式認証情報で新端末をpending登録
        val registered = migrationRepository.registerPendingNewDevice(
            sessionId = sessionId,
            name = request.name,
            publicKey = request.publicKey
        ).getOrThrow()

        // 今回の移行先として承認
        migrationRepository.approvePendingNewDevice(
            sessionId = sessionId,
            newDeviceId = registered.deviceId
        ).getOrThrow()

        // 新端末へ認証情報を送信
        try {
            sendMessage(
                session,
                RegistrationMessage(
                    type = "REGISTER_RESULT",
                    sessionId = sessionId,
                    deviceId = registered.deviceId,
                    token = registered.token
                )
            )
        } catch (e: IllegalStateException) {

            // 送信失敗時は未完了のpending登録を中止する。
            // 中止APIの通信エラーは最大3回まで再試行する。
            // 中止に失敗しても登録成功として扱わない。
            val abortResult = if (pendingAbortRecovery != null) {
                pendingAbortRecovery.requestAbort(sessionId)
            } else {
                abortPendingWithRetry(sessionId)
            }

            if (abortResult.isFailure) {
                val abortError = abortResult.exceptionOrNull()

                if (abortError != null) {
                    e.addSuppressed(abortError)
                }
            }

            throw e
        }

        // 新端末での保存・有効化・認証成功を待つ
        val ack = receiveMessage(session)

        check(
            ack.type == "REGISTER_ACK" &&
                    ack.sessionId == sessionId &&
                    ack.deviceId == registered.deviceId
        ) {
            "新端末の登録完了確認が不正です"
        }
    }

    /**
     * 新端末：公開鍵を送信して認証情報を受け取る。
     *
     * 受信したdeviceIdとtokenは仮保存する。
     *
     * 仮保存tokenでpending端末を有効化し、
     * 正式認証が成功してから旧端末へACKを送信する。
     *
     * 既存の正式identityは変更しない。
     * Roomデータの置換や旧端末の失効も行わない。
     */
    suspend fun registerOnNewDevice(
        session: PeerSession,
        sessionId: String,
        deviceName: String
    ): DeviceIdentity {

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        require(deviceName.isNotBlank()) {
            "端末名がありません"
        }

        // 仮保存用の依存関係が未接続なら処理を開始しない
        val staging = checkNotNull(identityStaging) {
            "認証情報の仮保存機能が接続されていません"
        }

        val activation = checkNotNull(stagedDeviceActivation) {
            "仮保存認証情報による認証機能が接続されていません"
        }

        // 新端末自身の公開鍵を取得
        val publicKey = deviceRepository
            .prepareMigrationPublicKey()
            .getOrThrow()

        // 旧端末へ登録情報を送信
        sendMessage(
            session,
            RegistrationMessage(
                type = "REGISTER_REQUEST",
                sessionId = sessionId,
                name = deviceName,
                publicKey = publicKey
            )
        )

        // 旧端末から仮登録結果を受信
        val response = receiveMessage(session)

        check(
            response.type == "REGISTER_RESULT" &&
                    response.sessionId == sessionId
        ) {
            "正式登録の応答が不正です"
        }

        check(
            response.deviceId.isNotBlank() &&
                    response.token.isNotBlank()
        ) {
            "正式登録情報が不足しています"
        }

        val identity = DeviceIdentity(
            deviceId = response.deviceId,
            token = response.token
        )

        // 正式identityは変更せず、暗号化して仮保存
        staging.stageMigrationIdentity(
            sessionId = sessionId,
            identity = identity
        )

        // 仮保存した認証情報とセッションを確認
        val pending = staging.pendingMigrationIdentity.first()

        check(
            pending?.sessionId == sessionId &&
                    pending.identity == identity
        ) {
            "仮保存した認証情報を確認できません"
        }

        // 仮保存成功を登録段階として記録
        migrationStateStore.save(
            MigrationState(
                sessionId = sessionId,
                stage = MigrationStage.DEVICE_REGISTERED,
                newDeviceId = identity.deviceId,
                updatedAt = System.currentTimeMillis()
            )
        )

        // 仮保存tokenを使ってpending端末をactive化
        activation.activate(
            sessionId = sessionId
        ).getOrThrow()

        // active化後、仮保存tokenで正式認証を確認
        verifyStagedDeviceWithRetry(
            sessionId = sessionId,
            activation = activation
        )

        // 正式認証成功を記録
        migrationStateStore.save(
            MigrationState(
                sessionId = sessionId,
                stage = MigrationStage.DEVICE_VERIFIED,
                newDeviceId = identity.deviceId,
                updatedAt = System.currentTimeMillis()
            )
        )

        // 正式認証成功後に旧端末へ通知
        sendMessage(
            session,
            RegistrationMessage(
                type = "REGISTER_ACK",
                sessionId = sessionId,
                deviceId = identity.deviceId
            )
        )

        // この段階では正式identityへcommitしない
        return identity
    }

    /**
     * pending登録の中止を再試行する。
     *
     * IOExceptionの場合だけ再試行する。
     * 認証拒否などのエラーは再試行しない。
     *
     * 旧端末の失効やデータ削除は行わない。
     */
    private suspend fun abortPendingWithRetry(
        sessionId: String
    ): Result<Unit> {

        repeat(ABORT_MAX_ATTEMPTS) { attempt ->

            val result = migrationRepository.abortPendingMigration(
                sessionId = sessionId
            )

            if (result.isSuccess) {
                return result
            }

            val error = result.exceptionOrNull()
                ?: return Result.failure(
                    IllegalStateException("仮登録の中止に失敗しました")
                )

            // 通信エラー以外は再試行しない
            if (error !is IOException) {
                return result
            }

            // 最後の試行でも失敗した場合
            if (attempt == ABORT_MAX_ATTEMPTS - 1) {
                return result
            }

            delay(ABORT_RETRY_DELAY_MS)
        }

        return Result.failure(
            IllegalStateException("仮登録の中止に失敗しました")
        )
    }

    /**
     * 仮保存tokenによる正式認証確認を再試行する。
     *
     * 一時的な通信エラーの場合だけ再試行する。
     * 認証拒否などのエラーは再試行しない。
     */
    private suspend fun verifyStagedDeviceWithRetry(
        sessionId: String,
        activation: MigrationStagedDeviceActivation
    ) {

        repeat(VERIFY_MAX_ATTEMPTS) { attempt ->

            val result = activation.verify(
                sessionId = sessionId
            )

            if (result.isSuccess) {
                return
            }

            val error = result.exceptionOrNull()
                ?: throw IllegalStateException(
                    "正式認証確認に失敗しました"
                )

            if (error is CancellationException) {
                throw error
            }

            // 通信エラー以外は再試行しない
            if (error !is IOException) {
                throw error
            }

            // 最後の試行でも失敗した場合
            if (attempt == VERIFY_MAX_ATTEMPTS - 1) {
                throw error
            }

            delay(VERIFY_RETRY_DELAY_MS)
        }
    }

    // P2Pメッセージを送信
    private fun sendMessage(
        session: PeerSession,
        message: RegistrationMessage
    ) {
        val text = Json.encodeToString(message)

        check(text.length <= MAX_MESSAGE_LENGTH) {
            "登録メッセージが大きすぎます"
        }

        check(session.send(text)) {
            "登録メッセージを送信できませんでした"
        }
    }

    // P2Pメッセージを受信
    private suspend fun receiveMessage(
        session: PeerSession
    ): RegistrationMessage {

        val text = withTimeout(TIMEOUT_MS) {
            session.incoming.first()
        }

        check(text.length <= MAX_MESSAGE_LENGTH) {
            "登録メッセージが大きすぎます"
        }

        return Json.decodeFromString<RegistrationMessage>(text)
    }

    /**
     * 機種変更用の登録メッセージ。
     *
     * tokenをログへ出力しないこと。
     */
    @Serializable
    private data class RegistrationMessage(
        val type: String,
        val sessionId: String,
        val name: String = "",
        val publicKey: String = "",
        val deviceId: String = "",
        val token: String = ""
    ) {
        override fun toString(): String =
            "RegistrationMessage(type=$type, sessionId=$sessionId, token=***)"
    }
}