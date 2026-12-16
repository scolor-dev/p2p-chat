package com.p2pchat.app.data.network

import com.p2pchat.app.data.settings.ServerSettings

/**
 * signaling サーバーの HTTP API。
 *
 * 接続の確認（`GET /healthz`）、端末の登録（`POST /devices`）、端末の取得（`GET /devices/{id}`）、
 * ICE サーバーの取得（`GET /ice-servers`）。
 */
interface ApiClient {
    /** [server] の `GET /healthz` を呼び、200 が返れば成功。失敗の理由は例外で返す。 */
    suspend fun healthz(server: ServerSettings): Result<Unit>

    /**
     * [server] の `POST /devices` を呼んで端末を登録する。
     *
     * 失敗の理由は例外で返す。サーバーが 400 などのエラーを返したときは [ApiException]、
     * 到達できない・タイムアウト・応答が読めないときは [java.io.IOException]。
     *
     * @param publicKey X.509（DER）を base64 にした公開鍵
     */
    suspend fun registerDevice(server: ServerSettings, name: String, publicKey: String): Result<RegisteredDevice>

    /**
     * [server] の `GET /devices/{id}` を呼んで、相手の端末の名前と公開鍵を取得する。
     *
     * 存在しない `deviceId` なら [ApiException]（status 404）。ほかの失敗は [registerDevice] と同じ。
     */
    suspend fun getDevice(server: ServerSettings, deviceId: String): Result<RemoteDevice>

    /**
     * [server] の `GET /ice-servers` を `Authorization: Bearer <token>` つきで呼び、
     * WebRTC で使う STUN / TURN と、その一時認証情報の有効期間を取得する（#77）。
     *
     * 失敗の理由は例外で返す。401（token が無効）や 404（エンドポイントの無い古いサーバー）は [ApiException]、
     * 到達できない・応答が読めないときは [java.io.IOException]。例外のメッセージに認証情報は入れない。
     *
     * 既定の実装は「対応していない」で失敗する（テスト用の偽物が実装しなくて済むように）。
     * 呼び出し側は、失敗を STUN のみへのフォールバックとして扱う。
     */
    suspend fun getIceServers(server: ServerSettings, token: String): Result<IceServersResponse> =
        Result.failure(UnsupportedOperationException("getIceServers は実装されていません"))
}

/**
 * `GET /ice-servers` の 1 項目。[urls] は `stun:` / `turn:` / `turns:` の URL。
 * STUN の項目は [username] と [credential] が null。
 * [toString] には username と credential を出さない（ログや例外メッセージに混ざらないように）。
 */
data class IceServerEntry(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
) {
    override fun toString(): String =
        "IceServerEntry(urls=$urls, username=${username?.let { "***" }}, credential=${credential?.let { "***" }})"
}

/**
 * `GET /ice-servers` の結果（`200`）。
 *
 * ```json
 * { "iceServers": [{ "urls": ["turn:host:3478"], "username": "...", "credential": "..." }], "ttlSeconds": 86400 }
 * ```
 *
 * [ttlSeconds] は認証情報の有効期間（受け取った時点からの秒数）。サーバーで TURN が未設定なら、
 * [iceServers] は STUN だけ、または空になる。
 */
data class IceServersResponse(val iceServers: List<IceServerEntry>, val ttlSeconds: Long)

/** `GET /devices/{id}` の結果。[publicKey] は X.509（DER）を base64 にした値。 */
data class RemoteDevice(val deviceId: String, val name: String, val publicKey: String)

/**
 * 登録の結果（`201`）。[token] は**このレスポンスでしか返らない**ので、受け取ったらすぐ保存する。
 * [toString] には token を出さない（ログや例外メッセージに混ざらないように）。
 */
data class RegisteredDevice(val deviceId: String, val token: String) {
    override fun toString(): String = "RegisteredDevice(deviceId=$deviceId, token=***)"
}

/** サーバーが返したエラー（`{ code, message }`）。[status] は HTTP の状態コード。 */
class ApiException(val status: Int, val code: String?, val serverMessage: String?) :
    Exception("HTTP $status${code?.let { " ($it)" }.orEmpty()}")
