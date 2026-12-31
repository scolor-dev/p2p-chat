package com.p2pchat.app.ui.migration

import com.p2pchat.app.data.migration.MigrationRecoveryReason
import com.p2pchat.app.data.migration.MigrationRecoveryResult
import com.p2pchat.app.data.migration.MigrationRecoveryStartupState

/**
 * 機種変更の復旧案内。
 *
 * UIの表示方法には依存しない。
 */
data class MigrationRecoveryNotice(
    val title: String,
    val message: String
)

/**
 * 復旧判定結果から案内内容を決定する。
 *
 * 案内が不要な場合はnullを返す。
 * 旧端末の失効やデータ削除は行わない。
 */
fun migrationRecoveryNotice(
    state: MigrationRecoveryStartupState
): MigrationRecoveryNotice? {

    return when (state) {

        MigrationRecoveryStartupState.NotChecked,
        MigrationRecoveryStartupState.Checking -> null

        is MigrationRecoveryStartupState.Failed ->
            MigrationRecoveryNotice(
                title = "機種変更の確認に失敗しました",
                message = "機種変更の状態を確認できませんでした。" +
                        "旧端末のデータは削除せず、再度確認してください。"
            )

        is MigrationRecoveryStartupState.Finished ->
            when (val result = state.result) {

                MigrationRecoveryResult.NoPendingMigration -> null

                is MigrationRecoveryResult.NeedsReview ->
                    when (result.reason) {

                        MigrationRecoveryReason.REGISTRATION_NOT_CONFIRMED ->
                            MigrationRecoveryNotice(
                                title = "機種変更が中断されています",
                                message = "データの保存は完了していますが、" +
                                        "新端末の正式登録は確認できていません。" +
                                        "旧端末のデータは削除しないでください。"
                            )

                        MigrationRecoveryReason.IDENTITY_MISSING ->
                            MigrationRecoveryNotice(
                                title = "認証情報が見つかりません",
                                message = "機種変更先の認証情報が確認できません。" +
                                        "安全のため自動復旧を停止しています。"
                            )

                        MigrationRecoveryReason.DEVICE_ID_MISMATCH ->
                            MigrationRecoveryNotice(
                                title = "端末情報が一致しません",
                                message = "保存された端末情報と移行状態が一致しません。" +
                                        "安全のため自動復旧を停止しています。"
                            )

                        MigrationRecoveryReason.PENDING_IDENTITY_MISSING ->
                            MigrationRecoveryNotice(
                                title = "仮保存した認証情報が見つかりません",
                                message = "新端末の仮登録状態は記録されていますが、" +
                                        "仮保存した認証情報が見つかりません。" +
                                        "安全のため自動復旧を停止しています。" +
                                        "旧端末のデータは削除しないでください。"
                            )

                        MigrationRecoveryReason.PENDING_SESSION_MISMATCH ->
                            MigrationRecoveryNotice(
                                title = "移行セッションが一致しません",
                                message = "仮保存された認証情報と、" +
                                        "保存済みの移行セッションが一致しません。" +
                                        "安全のため自動復旧を停止しています。"
                            )

                        MigrationRecoveryReason.PENDING_IDENTITY_REMAINS ->
                            MigrationRecoveryNotice(
                                title = "仮保存した認証情報が残っています",
                                message = "機種変更の完了状態が記録されていますが、" +
                                        "仮保存した認証情報が残っています。" +
                                        "自動削除は行わず、確認が必要な状態です。"
                            )

                        MigrationRecoveryReason.STAGED_ACTIVATION_UNAVAILABLE ->
                            MigrationRecoveryNotice(
                                title = "新端末の認証機能を利用できません",
                                message = "仮保存した認証情報は確認できましたが、" +
                                        "新端末の認証確認機能を利用できません。" +
                                        "安全のため自動復旧を停止しています。"
                            )

                        MigrationRecoveryReason.UNEXPECTED_STAGE ->
                            MigrationRecoveryNotice(
                                title = "機種変更の状態を確認できません",
                                message = "保存された移行状態が想定した段階と一致しません。" +
                                        "安全のため自動復旧を停止しています。" +
                                        "旧端末のデータは削除しないでください。"
                            )
                    }

                is MigrationRecoveryResult.VerificationFailed ->
                    MigrationRecoveryNotice(
                        title = "端末の認証を確認できません",
                        message = "新端末の正式認証を確認できませんでした。" +
                                "通信環境やサーバーの状態を確認してください。" +
                                "旧端末のデータは削除しないでください。"
                    )

                is MigrationRecoveryResult.DeviceVerified ->
                    MigrationRecoveryNotice(
                        title = "新端末の認証を確認しました",
                        message = "新端末の正式認証が確認できました。" +
                                "ただし、機種変更全体の完了はまだ確認されていません。" +
                                "旧端末のデータは削除しないでください。"
                    )

                is MigrationRecoveryResult.MigrationCompleted ->
                    MigrationRecoveryNotice(
                        title = "機種変更が完了しています",
                        message = "保存済みの移行完了状態を確認し、" +
                                "新端末の正式認証にも成功しました。" +
                                "旧端末内のデータ削除はまだ確認されていません。"
                    )
            }
    }
}