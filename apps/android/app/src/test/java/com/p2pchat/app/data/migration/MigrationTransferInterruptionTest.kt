package com.p2pchat.app.data.migration

import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationTransferInterruptionTest {

    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        lateinit var remote: FakePeerSession

        var failAtSequence: Int? = null

        var failureTriggered = false

        val sentSequences = mutableListOf<Int>()

        private val messages = MutableSharedFlow<String>(
            extraBufferCapacity = 64
        )

        override val incoming: Flow<String> = messages

        private val mutableState = MutableStateFlow<PeerState>(
            PeerState.Open
        )

        override val state: StateFlow<PeerState> = mutableState

        override fun send(text: String): Boolean {
            if (state.value !is PeerState.Open) {
                return false
            }

            val message =
                Json.decodeFromString<MigrationTransferMessage>(text)

            if (message.type == "CHUNK") {
                if (message.sequence == failAtSequence) {
                    failureTriggered = true
                    return false
                }

                sentSequences.add(message.sequence)
            }

            return remote.messages.tryEmit(text)
        }

        override fun close() {
            mutableState.value = PeerState.Disconnected
        }
    }

    /**
     * 開発用：2番目のチャンクで送信失敗を再現する。
     *
     * 不完全なデータが保存されず、
     * 残りのチャンクも送信されないことを確認する。
     */
    @Test
    fun interruptedTransferDoesNotSaveIncompleteData() = runBlocking {
        supervisorScope {

            val oldDevice = FakePeerSession("new-device")
            val newDevice = FakePeerSession("old-device")

            oldDevice.remote = newDevice
            newDevice.remote = oldDevice

            // 2番目のチャンク（sequence = 1）で送信失敗
            oldDevice.failAtSequence = 1

            val manager = MigrationTransferManager()

            val originalData = ByteArray(10000) {
                (it % 256).toByte()
            }

            var saved = false

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "interruption-test"
                ) {
                    saved = true
                }
            }

            try {
                val error = runCatching {
                    withTimeout(5000L) {
                        manager.sendData(
                            session = oldDevice,
                            sessionId = "interruption-test",
                            data = originalData
                        )
                    }
                }.exceptionOrNull()

                assertTrue(
                    "通信失敗を再現できていません",
                    oldDevice.failureTriggered
                )

                assertTrue(
                    "送信失敗が検出されていません",
                    error is IllegalStateException &&
                            error.message?.contains("送信できません") == true
                )

                assertFalse(
                    "不完全なデータが保存されました",
                    saved
                )

                assertTrue(
                    "最初のチャンクが送信されていません",
                    oldDevice.sentSequences.contains(0)
                )

                assertFalse(
                    "失敗したチャンクが送信されています",
                    oldDevice.sentSequences.contains(1)
                )

                assertFalse(
                    "通信失敗後も送信が続いています",
                    oldDevice.sentSequences.contains(2)
                )

            } finally {
                receiving.cancelAndJoin()
            }
        }
    }
}