package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * アプリ再起動後の機種変更状態を確認する。
 *
 * 保存済み状態と端末認証情報を照合し、
 * 必要な場合はサーバーへの正式認証を再実行する。
 *
 * inspect() は旧端末の失効やデータ削除を実行しない。
 *
 * resumeCompletion() は明示的に呼び出された場合だけ、
 * 安全条件を確認して移行完了APIを再実行する。
 */
class MigrationRecoveryCoordinator(
    private val stateStore: MigrationStateStore,
    private val identity: Flow<DeviceIdentity?>,
    private val verifyDevice: suspend () -> Result<Unit>,
    private val activatePendingDevice: (suspend (String) -> Result<Unit>)? = null,
    private val identityStaging: MigrationIdentityStaging? = null,
    private val stagedDeviceActivation: MigrationStagedDeviceActivation? = null,
    private val completionStep: MigrationCompletionStep? = null
) {

    /**
     * 保存済みの移行状態を確認する。
     *
     * 安全に確認できる範囲だけ自動処理する。
     */
    suspend fun inspect(): MigrationRecoveryResult {

        val state = stateStore.state.first()
            ?: return MigrationRecoveryResult.NoPendingMigration

        // データ保存段階では正式登録が完了したと判断しない
        if (state.stage == MigrationStage.DATA_SAVED) {
            return MigrationRecoveryResult.NeedsReview(
                stage = state.stage,
                reason = MigrationRecoveryReason.REGISTRATION_NOT_CONFIRMED
            )
        }

        val savedIdentity = identity.first()

        // 仮保存identityを確認
        val pending = identityStaging
            ?.pendingMigrationIdentity
            ?.first()

        // 仮保存情報がある場合
        if (pending != null) {

            // 完了済み状態と仮保存情報が同時に存在する場合は
            // 自動処理せず確認を要求する
            if (state.stage == MigrationStage.MIGRATION_COMPLETED) {
                return MigrationRecoveryResult.NeedsReview(
                    stage = state.stage,
                    reason = MigrationRecoveryReason.PENDING_IDENTITY_REMAINS
                )
            }

            // 移行セッションの一致確認
            if (pending.sessionId != state.sessionId) {
                return MigrationRecoveryResult.NeedsReview(
                    stage = state.stage,
                    reason = MigrationRecoveryReason.PENDING_SESSION_MISMATCH
                )
            }

            // 新端末IDの一致確認
            if (
                state.newDeviceId == null ||
                state.newDeviceId != pending.identity.deviceId
            ) {
                return MigrationRecoveryResult.NeedsReview(
                    stage = state.stage,
                    reason = MigrationRecoveryReason.DEVICE_ID_MISMATCH
                )
            }

            val activation = stagedDeviceActivation
                ?: return MigrationRecoveryResult.NeedsReview(
                    stage = state.stage,
                    reason = MigrationRecoveryReason.STAGED_ACTIVATION_UNAVAILABLE
                )

            // DEVICE_REGISTERED段階では
            // active化APIを自動再実行しない。
            //
            // まず仮保存tokenで認証確認する。
            // すでにactive化済みなら成功する。
            //
            // 未activeの場合は認証に失敗するため、
            // 状態を進めず確認を要求する。
            if (state.stage == MigrationStage.DEVICE_REGISTERED) {

                val verification = try {
                    activation.verify(state.sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }

                if (verification.isFailure) {
                    return MigrationRecoveryResult.VerificationFailed(
                        stage = state.stage,
                        cause = verification.exceptionOrNull()
                            ?: IllegalStateException(
                                "仮保存端末の認証確認に失敗しました"
                            )
                    )
                }

                // 認証成功後に状態を進める
                stateStore.save(
                    MigrationState(
                        sessionId = state.sessionId,
                        stage = MigrationStage.DEVICE_VERIFIED,
                        newDeviceId = pending.identity.deviceId,
                        updatedAt = maxOf(
                            System.currentTimeMillis(),
                            state.updatedAt
                        )
                    )
                )

                return MigrationRecoveryResult.DeviceVerified(
                    sessionId = state.sessionId,
                    deviceId = pending.identity.deviceId
                )
            }

            // DEVICE_VERIFIED段階では仮保存tokenで再認証
            if (state.stage == MigrationStage.DEVICE_VERIFIED) {

                val verification = try {
                    activation.verify(state.sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }

                if (verification.isFailure) {
                    return MigrationRecoveryResult.VerificationFailed(
                        stage = state.stage,
                        cause = verification.exceptionOrNull()
                            ?: IllegalStateException(
                                "仮保存端末の認証確認に失敗しました"
                            )
                    )
                }

                return MigrationRecoveryResult.DeviceVerified(
                    sessionId = state.sessionId,
                    deviceId = pending.identity.deviceId
                )
            }

            return MigrationRecoveryResult.NeedsReview(
                stage = state.stage,
                reason = MigrationRecoveryReason.UNEXPECTED_STAGE
            )
        }

        // 仮保存identityがない場合、
        // DEVICE_REGISTERED段階を自動復旧しない
        if (state.stage == MigrationStage.DEVICE_REGISTERED) {
            return MigrationRecoveryResult.NeedsReview(
                stage = state.stage,
                reason = MigrationRecoveryReason.PENDING_IDENTITY_MISSING
            )
        }

        // 正式登録以降は認証情報が必要
        if (savedIdentity == null) {
            return MigrationRecoveryResult.NeedsReview(
                stage = state.stage,
                reason = MigrationRecoveryReason.IDENTITY_MISSING
            )
        }

        // 保存済みの新端末IDと一致することを確認
        if (
            state.newDeviceId == null ||
            state.newDeviceId != savedIdentity.deviceId
        ) {
            return MigrationRecoveryResult.NeedsReview(
                stage = state.stage,
                reason = MigrationRecoveryReason.DEVICE_ID_MISMATCH
            )
        }

        // 正式identityでサーバーへ認証
        val verification = try {
            verifyDevice()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

        if (verification.isFailure) {
            return MigrationRecoveryResult.VerificationFailed(
                stage = state.stage,
                cause = verification.exceptionOrNull()
                    ?: IllegalStateException(
                        "正式認証確認に失敗しました"
                    )
            )
        }

        // 移行完了済みなら状態を変更せず結果を返す
        if (state.stage == MigrationStage.MIGRATION_COMPLETED) {
            return MigrationRecoveryResult.MigrationCompleted(
                sessionId = state.sessionId,
                deviceId = savedIdentity.deviceId
            )
        }

        // DEVICE_VERIFIED段階で正式identityへの
        // 切り替えが完了している場合
        if (state.stage == MigrationStage.DEVICE_VERIFIED) {
            return MigrationRecoveryResult.DeviceVerified(
                sessionId = state.sessionId,
                deviceId = savedIdentity.deviceId
            )
        }

        return MigrationRecoveryResult.NeedsReview(
            stage = state.stage,
            reason = MigrationRecoveryReason.UNEXPECTED_STAGE
        )
    }

    /**
     * 明示的な操作によって移行完了を再試行する。
     *
     * アプリ起動時のinspect()からは呼び出さない。
     *
     * ローカル確定の確認とサーバー完了APIの呼び出しは、
     * 既存のMigrationCompletionStepに委譲する。
     *
     * サーバー側では同じセッション・同じ新端末による
     * 完了APIの再実行が許可されている。
     */
    suspend fun resumeCompletion(): Result<Unit> {

        return try {

            val step = completionStep
                ?: return Result.failure(
                    IllegalStateException(
                        "移行完了処理が接続されていません"
                    )
                )

            // 保存済み状態を確認
            val state = stateStore.state.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "機種変更の進行状態がありません"
                    )
                )

            // 完了済みなら再実行しない
            if (state.stage == MigrationStage.MIGRATION_COMPLETED) {
                return Result.success(Unit)
            }

            // 正式認証段階以外では完了処理を実行しない
            if (state.stage != MigrationStage.DEVICE_VERIFIED) {
                return Result.failure(
                    IllegalStateException(
                        "移行完了を再試行できる状態ではありません"
                    )
                )
            }

            // 仮保存identityの確認機能が必要
            val staging = identityStaging
                ?: return Result.failure(
                    IllegalStateException(
                        "仮保存認証情報を確認できません"
                    )
                )

            // 仮保存identityが残っている場合は停止
            val pending = staging.pendingMigrationIdentity.first()

            if (pending != null) {
                return Result.failure(
                    IllegalStateException(
                        "仮保存認証情報が残っているため移行完了できません"
                    )
                )
            }

            // 正式identityを取得
            val savedIdentity = identity.first()
                ?: return Result.failure(
                    IllegalStateException(
                        "正式認証情報がありません"
                    )
                )

            // 新端末IDの一致確認
            if (
                state.newDeviceId == null ||
                state.newDeviceId != savedIdentity.deviceId
            ) {
                return Result.failure(
                    IllegalStateException(
                        "新端末IDが一致しません"
                    )
                )
            }

            // 正式identityでサーバー認証
            val verification = verifyDevice()

            if (verification.isFailure) {
                return verification
            }

            // 既存の完了処理を再利用する。
            //
            // MigrationCompletionStep側で
            // ローカル確定状態を再確認する。
            //
            // API成功後の状態保存も既存処理に任せる。
            step.execute(
                sessionId = state.sessionId,
                newDeviceId = savedIdentity.deviceId,
                newDeviceToken = savedIdentity.token
            )

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/**
 * 復旧状態の確認結果。
 */
sealed interface MigrationRecoveryResult {

    data object NoPendingMigration : MigrationRecoveryResult

    data class NeedsReview(
        val stage: MigrationStage,
        val reason: MigrationRecoveryReason
    ) : MigrationRecoveryResult

    data class VerificationFailed(
        val stage: MigrationStage,
        val cause: Throwable
    ) : MigrationRecoveryResult

    data class DeviceVerified(
        val sessionId: String,
        val deviceId: String
    ) : MigrationRecoveryResult

    data class MigrationCompleted(
        val sessionId: String,
        val deviceId: String
    ) : MigrationRecoveryResult
}

/**
 * 自動復旧を停止する理由。
 */
enum class MigrationRecoveryReason {

    REGISTRATION_NOT_CONFIRMED,

    IDENTITY_MISSING,

    DEVICE_ID_MISMATCH,

    PENDING_IDENTITY_MISSING,

    PENDING_SESSION_MISMATCH,

    PENDING_IDENTITY_REMAINS,

    STAGED_ACTIVATION_UNAVAILABLE,

    UNEXPECTED_STAGE
}