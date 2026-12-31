package com.p2pchat.app.data.network

import com.p2pchat.app.data.settings.ServerSettings

/**
 * signaling サーバーの HTTP API。
 */
interface ApiClient {

    suspend fun healthz(
        server: ServerSettings
    ): Result<Unit>

    suspend fun registerDevice(
        server: ServerSettings,
        name: String,
        publicKey: String
    ): Result<RegisteredDevice>

    suspend fun getDevice(
        server: ServerSettings,
        deviceId: String
    ): Result<RemoteDevice>

    /** 旧端末が機種変更セッションを作成する。 */
    suspend fun createMigrationSession(
        server: ServerSettings,
        token: String
    ): Result<MigrationSessionInfo>

    /** 新端末が移行セッションを認証する。 */
    suspend fun claimMigrationSession(
        server: ServerSettings,
        sessionId: String,
        secret: String
    ): Result<ClaimedMigration>

    /**
     * 旧端末がCleanupTokenで正式移行完了を確認する。
     *
     * 通常の端末認証トークンは使用しない。
     *
     * true:
     * サーバーが正式移行完了を確認した。
     *
     * false:
     * 移行はまだ完了していない。
     *
     * failure:
     * 通信失敗・認証失敗・不正な応答。
     *
     * このAPIはデータを削除しない。
     */
    suspend fun checkMigrationCleanup(
        server: ServerSettings,
        sessionId: String,
        oldDeviceId: String,
        cleanupToken: String
    ): Result<Boolean> {
        return Result.failure(
            UnsupportedOperationException(
                "checkMigrationCleanup is not implemented"
            )
        )
    }

    suspend fun addDevice(
        server: ServerSettings,
        token: String,
        name: String,
        publicKey: String
    ): Result<RegisteredDevice> {
        return Result.failure(
            UnsupportedOperationException("addDevice is not implemented")
        )
    }

    suspend fun approveMigrationDevice(
        server: ServerSettings,
        token: String,
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> {
        return Result.failure(
            UnsupportedOperationException("approveMigrationDevice is not implemented")
        )
    }

    suspend fun completeMigration(
        server: ServerSettings,
        token: String,
        sessionId: String
    ): Result<Unit> {
        return Result.failure(
            UnsupportedOperationException("completeMigration is not implemented")
        )
    }

    suspend fun verifyDevice(
        server: ServerSettings,
        token: String
    ): Result<Unit> {
        return Result.failure(
            UnsupportedOperationException("verifyDevice is not implemented")
        )
    }

    suspend fun registerPendingMigrationDevice(
        server: ServerSettings,
        token: String,
        sessionId: String,
        name: String,
        publicKey: String
    ): Result<RegisteredDevice> {
        return Result.failure(
            UnsupportedOperationException(
                "registerPendingMigrationDevice is not implemented"
            )
        )
    }

    suspend fun approvePendingMigration(
        server: ServerSettings,
        token: String,
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> {
        return Result.failure(
            UnsupportedOperationException(
                "approvePendingMigration is not implemented"
            )
        )
    }

    suspend fun activatePendingMigration(
        server: ServerSettings,
        sessionId: String,
        token: String
    ): Result<String> {
        return Result.failure(
            UnsupportedOperationException(
                "activatePendingMigration is not implemented"
            )
        )
    }

    suspend fun abortPendingMigration(
        server: ServerSettings,
        token: String,
        sessionId: String
    ): Result<Unit> {
        return Result.failure(
            UnsupportedOperationException(
                "abortPendingMigration is not implemented"
            )
        )
    }
}

/**
 * 移行セッション情報。
 *
 * cleanupTokenは旧端末専用。
 * QRコードには含めない。
 */
data class MigrationSessionInfo(
    val sessionId: String,
    val oldDeviceId: String,
    val secret: String,
    val expiresAt: String,
    val cleanupToken: String = ""
) {
    override fun toString(): String =
        "MigrationSessionInfo(sessionId=$sessionId, secret=***, cleanupToken=***)"
}

data class ClaimedMigration(
    val oldDeviceId: String,
    val token: String
) {
    override fun toString(): String =
        "ClaimedMigration(oldDeviceId=$oldDeviceId, token=***)"
}

data class RemoteDevice(
    val deviceId: String,
    val name: String,
    val publicKey: String
)

data class RegisteredDevice(
    val deviceId: String,
    val token: String
) {
    override fun toString(): String =
        "RegisteredDevice(deviceId=$deviceId, token=***)"
}

class ApiException(
    val status: Int,
    val code: String?,
    val serverMessage: String?
) : Exception(
    "HTTP $status${code?.let { " ($it)" }.orEmpty()}"
)