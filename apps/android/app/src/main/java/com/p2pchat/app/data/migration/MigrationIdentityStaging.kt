package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.flow.Flow

/**
 * 機種変更中の認証情報を仮保存するための窓口。
 *
 * 通常のDeviceIdentityStoreとは分離する。
 * 仮保存した認証情報は、確定するまで通常のidentityに反映しない。
 */
interface MigrationIdentityStaging {

    /** 仮保存されている移行先端末の認証情報。 */
    val pendingMigrationIdentity: Flow<StagedMigrationIdentity?>

    /**
     * 新しい認証情報を暗号化して仮保存する。
     *
     * 既存の正式認証情報は変更しない。
     * 別セッションの仮保存情報は上書きしない。
     */
    suspend fun stageMigrationIdentity(
        sessionId: String,
        identity: DeviceIdentity
    )

    /**
     * 仮保存した認証情報を正式な認証情報へ切り替える。
     *
     * deviceIdと暗号化tokenを1回のDataStore更新で保存する。
     */
    suspend fun commitMigrationIdentity(
        sessionId: String
    )

    /**
     * 指定セッションの仮保存情報を破棄する。
     *
     * 正式な認証情報は変更しない。
     */
    suspend fun discardMigrationIdentity(
        sessionId: String
    )
}

/**
 * 機種変更中に仮保存された認証情報。
 */
data class StagedMigrationIdentity(
    val sessionId: String,
    val identity: DeviceIdentity
)
