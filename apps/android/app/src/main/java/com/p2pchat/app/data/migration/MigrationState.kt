package com.p2pchat.app.data.migration

/**
 * 機種変更の進行段階。
 *
 * アプリ再起動後に移行状態を確認するために使用する。
 */
enum class MigrationStage {

    // 新端末へのデータ保存が完了
    DATA_SAVED,

    // 新端末の正式認証情報を保存
    DEVICE_REGISTERED,

    // サーバーによる正式認証確認が成功
    DEVICE_VERIFIED,

    // サーバーで移行完了が確定
    MIGRATION_COMPLETED
}

/**
 * 機種変更の進行状態。
 *
 * 認証トークンや移行用secretは保存しない。
 */
data class MigrationState(
    val sessionId: String,
    val stage: MigrationStage,
    val newDeviceId: String? = null,
    val updatedAt: Long
)