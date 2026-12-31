package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity

/**
 * 移行完了処理の再試行判断。
 *
 * この判定自体はAPI通信やデータ変更を行わない。
 */
enum class MigrationCompletionRetryDecision {

    // 保存済みの移行状態がない
    NO_PENDING_MIGRATION,

    // 正式登録がまだ確認できない
    REGISTRATION_REQUIRED,

    // サーバー認証の確認が必要
    VERIFICATION_REQUIRED,

    // 移行完了APIを再試行できる候補
    RETRY_AVAILABLE,

    // 移行完了状態が保存されている
    ALREADY_COMPLETED,

    // 認証情報が見つからない
    IDENTITY_MISSING,

    // 保存済み端末IDと認証情報が一致しない
    DEVICE_ID_MISMATCH
}

/**
 * 保存済みの移行状態と端末認証情報から、
 * 移行完了処理を再試行できるか判断する。
 *
 * 旧端末の失効やデータ削除は行わない。
 */
fun migrationCompletionRetryDecision(
    state: MigrationState?,
    identity: DeviceIdentity?
): MigrationCompletionRetryDecision {

    if (state == null) {
        return MigrationCompletionRetryDecision.NO_PENDING_MIGRATION
    }

    // データ保存だけでは正式登録が完了していない
    if (state.stage == MigrationStage.DATA_SAVED) {
        return MigrationCompletionRetryDecision.REGISTRATION_REQUIRED
    }

    // 正式登録以降は認証情報が必要
    if (
        identity == null ||
        identity.deviceId.isBlank() ||
        identity.token.isBlank()
    ) {
        return MigrationCompletionRetryDecision.IDENTITY_MISSING
    }

    // 保存済みの移行先端末と一致すること
    if (state.newDeviceId != identity.deviceId) {
        return MigrationCompletionRetryDecision.DEVICE_ID_MISMATCH
    }

    return when (state.stage) {

        MigrationStage.DATA_SAVED ->
            MigrationCompletionRetryDecision.REGISTRATION_REQUIRED

        MigrationStage.DEVICE_REGISTERED ->
            MigrationCompletionRetryDecision.VERIFICATION_REQUIRED

        MigrationStage.DEVICE_VERIFIED ->
            MigrationCompletionRetryDecision.RETRY_AVAILABLE

        MigrationStage.MIGRATION_COMPLETED ->
            MigrationCompletionRetryDecision.ALREADY_COMPLETED
    }
}