package com.p2pchat.app.data.migration

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class MigrationAuthentication {

    fun generateNonce(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)

        return Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(bytes)
    }

    fun createProof(
        secret: String,
        sessionId: String,
        role: String,
        nonce: String
    ): String {
        require(secret.isNotBlank())
        require(sessionId.isNotBlank())
        require(role == "old" || role == "new")
        require(nonce.isNotBlank())

        val message = listOf(
            "p2pchat-migration-v1",
            sessionId,
            role,
            nonce
        ).joinToString("\n")

        val mac = Mac.getInstance("HmacSHA256")

        mac.init(
            SecretKeySpec(
                secret.toByteArray(Charsets.UTF_8),
                "HmacSHA256"
            )
        )

        return Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                mac.doFinal(message.toByteArray(Charsets.UTF_8))
            )
    }

    fun verifyProof(
        secret: String,
        sessionId: String,
        role: String,
        nonce: String,
        receivedProof: String
    ): Boolean {
        if (receivedProof.isBlank()) return false

        val expected = createProof(
            secret = secret,
            sessionId = sessionId,
            role = role,
            nonce = nonce
        )

        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            receivedProof.toByteArray(Charsets.UTF_8)
        )
    }
}
