package com.p2pchat.app.data.migration

import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationPeerAuthenticatorTest {

    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        private val _state = MutableStateFlow<PeerState>(
            PeerState.Open
        )

        override val state: StateFlow<PeerState> = _state

        private val messages = Channel<String>(Channel.UNLIMITED)

        override val incoming = messages.receiveAsFlow()

        lateinit var remote: FakePeerSession

        override fun send(text: String): Boolean {
            if (state.value != PeerState.Open) return false

            return remote.messages.trySend(text).isSuccess
        }

        override fun close() {
            _state.value = PeerState.Disconnected
            messages.close()
        }
    }

    private fun createPair(): Pair<FakePeerSession, FakePeerSession> {
        val old = FakePeerSession("new-device")
        val new = FakePeerSession("old-device")

        old.remote = new
        new.remote = old

        return old to new
    }

    @Test
    fun authenticationSucceedsWithSameSecret() = runBlocking {

        val (old, new) = createPair()

        val authenticator = MigrationPeerAuthenticator()

        try {
            withTimeout(5000L) {

                val oldJob = async {
                    authenticator.authenticate(
                        session = old,
                        sessionId = "session-001",
                        secret = "shared-secret",
                        role = "old"
                    )
                }

                val newJob = async {
                    authenticator.authenticate(
                        session = new,
                        sessionId = "session-001",
                        secret = "shared-secret",
                        role = "new"
                    )
                }

                oldJob.await()
                newJob.await()
            }

            assertTrue(old.state.value is PeerState.Open)
            assertTrue(new.state.value is PeerState.Open)

        } finally {
            old.close()
            new.close()
        }
    }

    @Test
    fun authenticationFailsWithDifferentSecrets() = runBlocking {

        val (old, new) = createPair()

        val authenticator = MigrationPeerAuthenticator()

        try {
            withTimeout(5000L) {

                val oldJob = async {
                    runCatching {
                        authenticator.authenticate(
                            session = old,
                            sessionId = "session-001",
                            secret = "correct-secret",
                            role = "old"
                        )
                    }
                }

                val newJob = async {
                    runCatching {
                        authenticator.authenticate(
                            session = new,
                            sessionId = "session-001",
                            secret = "wrong-secret",
                            role = "new"
                        )
                    }
                }

                assertTrue(oldJob.await().isFailure)
                assertTrue(newJob.await().isFailure)
            }

        } finally {
            old.close()
            new.close()
        }
    }
}