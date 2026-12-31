package com.p2pchat.app.data.network

import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * OkHttpを使用するHTTP API実装。
 */
class OkHttpApiClient(
    private val client: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ApiClient {

    override suspend fun healthz(
        server: ServerSettings
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val request = Request.Builder()
                .url("${server.httpBaseUrl}/healthz")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("HTTP ${response.code}"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun registerDevice(
        server: ServerSettings,
        name: String,
        publicKey: String
    ): Result<RegisteredDevice> = withContext(ioDispatcher) {
        try {
            val body = json.encodeToString(
                RegisterRequest(name, publicKey)
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url("${server.httpBaseUrl}/devices")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body.string()

                when {
                    response.code == 201 ->
                        Result.success(parseRegistered(text))

                    else ->
                        Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getDevice(
        server: ServerSettings,
        deviceId: String
    ): Result<RemoteDevice> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/devices"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(deviceId)
                .build()

            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body.string()

                when {
                    response.code == 200 ->
                        Result.success(parseDevice(text))

                    else ->
                        Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 旧端末が移行セッションを作成する。
     *
     * CleanupTokenは旧端末専用。
     */
    override suspend fun createMigrationSession(
        server: ServerSettings,
        token: String
    ): Result<MigrationSessionInfo> = withContext(ioDispatcher) {
        try {
            val request = Request.Builder()
                .url("${server.httpBaseUrl}/migration/sessions")
                .header("Authorization", "Bearer $token")
                .post(ByteArray(0).toRequestBody(null))
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body.string()

                if (response.code == 201) {
                    val parsed =
                        json.decodeFromString<MigrationSessionResponse>(text)

                    if (
                        parsed.sessionId.isBlank() ||
                        parsed.oldDeviceId.isBlank() ||
                        parsed.secret.isBlank() ||
                        parsed.expiresAt.isBlank() ||
                        parsed.cleanupToken.isBlank()
                    ) {
                        throw IOException("移行セッションの応答が不完全です")
                    }

                    Result.success(
                        MigrationSessionInfo(
                            sessionId = parsed.sessionId,
                            oldDeviceId = parsed.oldDeviceId,
                            secret = parsed.secret,
                            expiresAt = parsed.expiresAt,
                            cleanupToken = parsed.cleanupToken
                        )
                    )
                } else {
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 旧端末がCleanupTokenを使って移行完了を照会する。
     *
     * POST /migration/sessions/{id}/cleanup/check
     *
     * true  : 正式移行完了
     * false : まだ完了していない
     * failure : 通信・認証・サーバーエラー
     *
     * この処理ではローカルデータを削除しない。
     */
    override suspend fun checkMigrationCleanup(
        server: ServerSettings,
        sessionId: String,
        oldDeviceId: String,
        cleanupToken: String
    ): Result<Boolean> = withContext(ioDispatcher) {

        try {
            if (
                sessionId.isBlank() ||
                oldDeviceId.isBlank() ||
                cleanupToken.isBlank()
            ) {
                return@withContext Result.failure(
                    IllegalArgumentException(
                        "移行完了確認の認証情報が不正です"
                    )
                )
            }

            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("cleanup")
                .addPathSegment("check")
                .build()

            val body = json.encodeToString(
                CheckMigrationCleanupRequest(
                    oldDeviceId = oldDeviceId,
                    cleanupToken = cleanupToken
                )
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->

                val text = response.body.string()

                if (response.code == 200) {

                    val parsed = try {
                        json.decodeFromString<CheckMigrationCleanupResponse>(
                            text
                        )
                    } catch (e: Exception) {
                        throw IOException(
                            "移行完了確認の応答を読めませんでした"
                        )
                    }

                    Result.success(parsed.completed)

                } else {
                    Result.failure(
                        parseError(response.code, text)
                    )
                }
            }

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 新端末が移行セッションを認証する。
     */
    override suspend fun claimMigrationSession(
        server: ServerSettings,
        sessionId: String,
        secret: String
    ): Result<ClaimedMigration> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("claim")
                .build()

            val body = json.encodeToString(
                ClaimMigrationRequest(secret)
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body.string()

                if (response.code == 200) {
                    val parsed =
                        json.decodeFromString<ClaimMigrationResponse>(text)

                    if (
                        parsed.oldDeviceId.isBlank() ||
                        parsed.token.isBlank()
                    ) {
                        throw IOException("移行認証の応答が不完全です")
                    }

                    Result.success(
                        ClaimedMigration(
                            oldDeviceId = parsed.oldDeviceId,
                            token = parsed.token
                        )
                    )
                } else {
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 旧端末が新端末を同じユーザーに登録する。
     */
    override suspend fun addDevice(
        server: ServerSettings,
        token: String,
        name: String,
        publicKey: String
    ): Result<RegisteredDevice> = withContext(ioDispatcher) {
        try {
            val body = json.encodeToString(
                RegisterRequest(name, publicKey)
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url("${server.httpBaseUrl}/devices/add")
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body.string()

                if (response.code == 201) {
                    Result.success(parseRegistered(text))
                } else {
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 旧端末が移行先端末を承認する。
     */
    override suspend fun approveMigrationDevice(
        server: ServerSettings,
        token: String,
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("approve")
                .build()

            val body = json.encodeToString(
                ApproveMigrationRequest(newDeviceId)
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 204) {
                    Result.success(Unit)
                } else {
                    val text = response.body.string()
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 新端末が移行完了を確定する。
     */
    override suspend fun completeMigration(
        server: ServerSettings,
        token: String,
        sessionId: String
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("complete")
                .build()

            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(ByteArray(0).toRequestBody(null))
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 204) {
                    Result.success(Unit)
                } else {
                    val text = response.body.string()
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 正式認証トークンの有効性を確認する。
     */
    override suspend fun verifyDevice(
        server: ServerSettings,
        token: String
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val request = Request.Builder()
                .url("${server.httpBaseUrl}/devices/me/verify")
                .header("Authorization", "Bearer $token")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 204) {
                    Result.success(Unit)
                } else {
                    val text = response.body.string()
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * pending端末を仮登録する。
     */
    override suspend fun registerPendingMigrationDevice(
        server: ServerSettings,
        token: String,
        sessionId: String,
        name: String,
        publicKey: String
    ): Result<RegisteredDevice> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("pending")
                .addPathSegment("register")
                .build()

            val body = json.encodeToString(
                RegisterRequest(name, publicKey)
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body.string()

                if (response.code == 201) {
                    Result.success(parseRegistered(text))
                } else {
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * pending端末を承認する。
     */
    override suspend fun approvePendingMigration(
        server: ServerSettings,
        token: String,
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("pending")
                .addPathSegment("approve")
                .build()

            val body = json.encodeToString(
                ApproveMigrationRequest(newDeviceId)
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 204) {
                    Result.success(Unit)
                } else {
                    val text = response.body.string()
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * pending端末をactive化する。
     */
    override suspend fun activatePendingMigration(
        server: ServerSettings,
        sessionId: String,
        token: String
    ): Result<String> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("pending")
                .addPathSegment("activate")
                .build()

            val body = json.encodeToString(
                ActivatePendingRequest(token)
            ).toRequestBody(JSON_MEDIA_TYPE)

            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body.string()

                if (response.code == 200) {
                    val parsed =
                        json.decodeFromString<ActivatePendingResponse>(text)

                    if (
                        parsed.deviceId.isBlank() ||
                        parsed.status != "active"
                    ) {
                        throw IOException("端末有効化の応答が不完全です")
                    }

                    Result.success(parsed.deviceId)
                } else {
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 未完了のpending登録を中止する。
     */
    override suspend fun abortPendingMigration(
        server: ServerSettings,
        token: String,
        sessionId: String
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val url = "${server.httpBaseUrl}/migration/sessions"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(sessionId)
                .addPathSegment("pending")
                .addPathSegment("abort")
                .build()

            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(ByteArray(0).toRequestBody(null))
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 204) {
                    Result.success(Unit)
                } else {
                    val text = response.body.string()
                    Result.failure(parseError(response.code, text))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseDevice(text: String): RemoteDevice {
        val parsed = try {
            json.decodeFromString<DeviceResponse>(text)
        } catch (e: Exception) {
            throw IOException("サーバーの応答を読めませんでした")
        }

        if (
            parsed.deviceId.isEmpty() ||
            parsed.publicKey.isEmpty()
        ) {
            throw IOException("サーバーの応答が不完全です")
        }

        return RemoteDevice(
            parsed.deviceId,
            parsed.name,
            parsed.publicKey
        )
    }

    private fun parseRegistered(text: String): RegisteredDevice {
        val parsed = try {
            json.decodeFromString<RegisterResponse>(text)
        } catch (e: Exception) {
            throw IOException("サーバーの応答を読めませんでした")
        }

        if (
            parsed.deviceId.isEmpty() ||
            parsed.token.isEmpty()
        ) {
            throw IOException("サーバーの応答が不完全です")
        }

        return RegisteredDevice(
            parsed.deviceId,
            parsed.token
        )
    }

    /**
     * エラー応答に認証情報を含めない。
     */
    private fun parseError(
        status: Int,
        text: String
    ): ApiException {
        val parsed = try {
            json.decodeFromString<ErrorResponse>(text)
        } catch (e: Exception) {
            null
        }

        return ApiException(
            status,
            parsed?.code,
            parsed?.message
        )
    }

    @Serializable
    private data class RegisterRequest(
        val name: String,
        val publicKey: String
    )

    @Serializable
    private data class MigrationSessionResponse(
        val sessionId: String,
        val oldDeviceId: String,
        val secret: String,
        val expiresAt: String,
        val cleanupToken: String = ""
    )

    /**
     * CleanupTokenによる完了照会リクエスト。
     */
    @Serializable
    private data class CheckMigrationCleanupRequest(
        val oldDeviceId: String,
        val cleanupToken: String
    )

    /**
     * CleanupTokenによる完了照会レスポンス。
     */
    @Serializable
    private data class CheckMigrationCleanupResponse(
        val completed: Boolean
    )

    @Serializable
    private data class ClaimMigrationRequest(
        val secret: String
    )

    @Serializable
    private data class ClaimMigrationResponse(
        val oldDeviceId: String,
        val token: String
    )

    @Serializable
    private data class ApproveMigrationRequest(
        val newDeviceId: String
    )

    @Serializable
    private data class ActivatePendingRequest(
        val token: String
    )

    @Serializable
    private data class ActivatePendingResponse(
        val deviceId: String,
        val status: String
    )

    @Serializable
    private class RegisterResponse(
        val deviceId: String = "",
        val token: String = ""
    )

    @Serializable
    private class DeviceResponse(
        val deviceId: String = "",
        val name: String = "",
        val publicKey: String = ""
    )

    @Serializable
    private class ErrorResponse(
        val code: String? = null,
        val message: String? = null
    )

    private companion object {
        val json = Json {
            ignoreUnknownKeys = true
        }

        val JSON_MEDIA_TYPE =
            "application/json; charset=utf-8".toMediaType()
    }
}