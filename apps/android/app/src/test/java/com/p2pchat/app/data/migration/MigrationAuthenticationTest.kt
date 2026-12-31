package com.p2pchat.app.data.migration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationAuthenticationTest {

    private val authentication = MigrationAuthentication()

    @Test
    fun validProofIsAccepted() {
        val secret = "test-secret"
        val sessionId = "session-001"
        val nonce = authentication.generateNonce()

        val proof = authentication.createProof(
            secret = secret,
            sessionId = sessionId,
            role = "new",
            nonce = nonce
        )

        assertTrue(
            authentication.verifyProof(
                secret = secret,
                sessionId = sessionId,
                role = "new",
                nonce = nonce,
                receivedProof = proof
            )
        )
    }

    @Test
    fun wrongSecretIsRejected() {
        val nonce = authentication.generateNonce()

        val proof = authentication.createProof(
            secret = "correct-secret",
            sessionId = "session-001",
            role = "new",
            nonce = nonce
        )

        assertFalse(
            authentication.verifyProof(
                secret = "wrong-secret",
                sessionId = "session-001",
                role = "new",
                nonce = nonce,
                receivedProof = proof
            )
        )
    }

    @Test
    fun nonceAndRoleAreBoundToProof() {
        val firstNonce = authentication.generateNonce()
        val secondNonce = authentication.generateNonce()

        assertNotEquals(firstNonce, secondNonce)

        val proof = authentication.createProof(
            secret = "test-secret",
            sessionId = "session-001",
            role = "new",
            nonce = firstNonce
        )

        assertFalse(
            authentication.verifyProof(
                secret = "test-secret",
                sessionId = "session-001",
                role = "old",
                nonce = firstNonce,
                receivedProof = proof
            )
        )

        assertFalse(
            authentication.verifyProof(
                secret = "test-secret",
                sessionId = "session-001",
                role = "new",
                nonce = secondNonce,
                receivedProof = proof
            )
        )
    }
}