package com.p2pchat.app.ui.migration

import android.net.Uri

/**
 * 機種変更用QRコードから移行情報を取り出す。
 * この段階では形式のみ検証し、サーバー認証は行わない。
 */
data class MigrationQrData(
    val sessionId: String,
    val secret: String
)

fun parseMigrationQr(content: String): MigrationQrData? {
    return try {
        val uri = Uri.parse(content)

        if (uri.scheme != "p2pchat") return null
        if (uri.host != "migration") return null
        if (uri.path?.isNotEmpty() == true) return null
        if (uri.fragment != null) return null

        val names = uri.queryParameterNames
        if (names != setOf("sessionId", "secret")) return null

        val sessionIds = uri.getQueryParameters("sessionId")
        val secrets = uri.getQueryParameters("secret")

        if (sessionIds.size != 1 || secrets.size != 1) return null

        val sessionId = sessionIds.single()
        val secret = secrets.single()

        if (sessionId.isBlank() || secret.isBlank()) return null

        MigrationQrData(
            sessionId = sessionId,
            secret = secret
        )
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: UnsupportedOperationException) {
        null
    }
}