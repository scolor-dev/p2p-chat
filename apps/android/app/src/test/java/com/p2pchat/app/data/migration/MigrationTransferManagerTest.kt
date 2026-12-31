package com.p2pchat.app.data.migration

import java.util.Base64
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class MigrationTransferManagerTest {

    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        lateinit var remote: FakePeerSession

        var outgoingTransform: (String) -> String = { it }

        // ACK欠落テスト用。通常はすべて送信する。
        var dropOutgoing: (String) -> Boolean = { false }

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

            if (dropOutgoing(text)) {
                return true
            }

            return remote.messages.tryEmit(outgoingTransform(text))
        }

        override fun close() {
            mutableState.value = PeerState.Disconnected
        }
    }

    @Test
    fun sendAndReceiveData() = runBlocking {

        val oldDevice = FakePeerSession("new-device")
        val newDevice = FakePeerSession("old-device")

        oldDevice.remote = newDevice
        newDevice.remote = oldDevice

        val manager = MigrationTransferManager()

        val originalData = ByteArray(10000) {
            (it % 256).toByte()
        }

        var receivedData: ByteArray? = null

        withTimeout(5000L) {

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "test-session"
                ) { data ->
                    receivedData = data
                }
            }

            manager.sendData(
                session = oldDevice,
                sessionId = "test-session",
                data = originalData
            )

            receiving.await()
        }

        assertArrayEquals(
            originalData,
            receivedData
        )
    }

    @Test
    fun corruptedDataIsRejected() = runBlocking {
        supervisorScope {
            val oldDevice = FakePeerSession("new-device")
            val newDevice = FakePeerSession("old-device")

            oldDevice.remote = newDevice
            newDevice.remote = oldDevice

            val manager = MigrationTransferManager()

            val originalData = ByteArray(10000) {
                (it % 256).toByte()
            }

            var saved = false

            // 旧端末から送るCHUNKだけを改ざんする
            oldDevice.outgoingTransform = { text ->
                val message =
                    Json.decodeFromString<MigrationTransferMessage>(text)

                if (message.type == "CHUNK") {
                    Json.encodeToString(
                        message.copy(
                            data = Base64.getEncoder()
                                .encodeToString(byteArrayOf(42))
                        )
                    )
                } else {
                    text
                }
            }

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "test-session"
                ) {
                    saved = true
                }
            }

            val sending = launch {
                manager.sendData(
                    session = oldDevice,
                    sessionId = "test-session",
                    data = originalData
                )
            }

            try {
                val error = runCatching {
                    withTimeout(3000L) {
                        receiving.await()
                    }
                }.exceptionOrNull()

                assertTrue(
                    "データ破損を検出できていません",
                    error is IllegalStateException &&
                            error.message?.contains("整合性") == true
                )

                assertFalse(
                    "破損したデータが保存されました",
                    saved
                )
            } finally {
                sending.cancelAndJoin()
            }
        }
    }

    @Test
    fun storageFailureDoesNotSendFinalAck() = runBlocking {
        supervisorScope {
            val oldDevice = FakePeerSession("new-device")
            val newDevice = FakePeerSession("old-device")

            oldDevice.remote = newDevice
            newDevice.remote = oldDevice

            val manager = MigrationTransferManager()

            val originalData = ByteArray(10000) {
                (it % 256).toByte()
            }

            var finalAckSent = false

            // 新端末が最終ACKを送ったか監視する
            newDevice.outgoingTransform = { text ->
                val message =
                    Json.decodeFromString<MigrationTransferMessage>(text)

                if (message.type == "ACK" && message.sequence == 3) {
                    finalAckSent = true
                }

                text
            }

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "test-session"
                ) {
                    // データベースへの保存失敗を再現
                    throw IllegalStateException("保存失敗")
                }
            }

            val sending = launch {
                manager.sendData(
                    session = oldDevice,
                    sessionId = "test-session",
                    data = originalData
                )
            }

            try {
                val error = runCatching {
                    withTimeout(3000L) {
                        receiving.await()
                    }
                }.exceptionOrNull()

                assertTrue(
                    error is IllegalStateException &&
                            error.message == "保存失敗"
                )

                assertFalse(
                    "保存失敗なのに最終ACKが送信されました",
                    finalAckSent
                )
            } finally {
                sending.cancelAndJoin()
            }
        }
    }

    // ========================================
    // 追加テスト：空データ
    // ========================================

    @Test
    fun emptyDataCanBeTransferred() = runBlocking {

        val oldDevice = FakePeerSession("new-device")
        val newDevice = FakePeerSession("old-device")

        oldDevice.remote = newDevice
        newDevice.remote = oldDevice

        val manager = MigrationTransferManager()

        val originalData = byteArrayOf()

        var receivedData: ByteArray? = null

        withTimeout(5000L) {

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "test-session"
                ) { data ->
                    receivedData = data
                }
            }

            manager.sendData(
                session = oldDevice,
                sessionId = "test-session",
                data = originalData
            )

            receiving.await()
        }

        assertArrayEquals(
            originalData,
            receivedData
        )
    }

    // ========================================
    // 追加テスト：4096バイト境界
    // ========================================

    @Test
    fun exactChunkSizeCanBeTransferred() = runBlocking {

        val oldDevice = FakePeerSession("new-device")
        val newDevice = FakePeerSession("old-device")

        oldDevice.remote = newDevice
        newDevice.remote = oldDevice

        val manager = MigrationTransferManager()

        val originalData = ByteArray(4096) {
            (it % 256).toByte()
        }

        var receivedData: ByteArray? = null
        var chunkCount = 0

        oldDevice.outgoingTransform = { text ->
            val message =
                Json.decodeFromString<MigrationTransferMessage>(text)

            if (message.type == "CHUNK") {
                chunkCount++
            }

            text
        }

        withTimeout(5000L) {

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "test-session"
                ) { data ->
                    receivedData = data
                }
            }

            manager.sendData(
                session = oldDevice,
                sessionId = "test-session",
                data = originalData
            )

            receiving.await()
        }

        assertArrayEquals(
            originalData,
            receivedData
        )

        assertEquals(
            "4096バイトは1チャンクで送信される必要があります",
            1,
            chunkCount
        )
    }

    // ========================================
    // 追加テスト：最大サイズ超過
    // ========================================

    @Test
    fun oversizedDataIsRejected() = runBlocking {

        val oldDevice = FakePeerSession("new-device")
        val newDevice = FakePeerSession("old-device")

        oldDevice.remote = newDevice
        newDevice.remote = oldDevice

        val manager = MigrationTransferManager()

        val oversizedData = ByteArray(
            10 * 1024 * 1024 + 1
        )

        var sent = false

        oldDevice.outgoingTransform = { text ->
            sent = true
            text
        }

        val error = runCatching {
            manager.sendData(
                session = oldDevice,
                sessionId = "test-session",
                data = oversizedData
            )
        }.exceptionOrNull()

        assertTrue(
            "最大サイズ超過が拒否されませんでした",
            error is IllegalArgumentException
        )

        assertFalse(
            "サイズ超過データが送信されました",
            sent
        )
    }

    // ========================================
    // 追加テスト：チャンク順序異常
    // ========================================

    @Test
    fun incorrectChunkSequenceIsRejected() = runBlocking {
        supervisorScope {

            val oldDevice = FakePeerSession("new-device")
            val newDevice = FakePeerSession("old-device")

            oldDevice.remote = newDevice
            newDevice.remote = oldDevice

            val manager = MigrationTransferManager()

            val originalData = ByteArray(10000) {
                (it % 256).toByte()
            }

            var saved = false

            // 最初のCHUNKのsequenceを不正な値に変更する
            oldDevice.outgoingTransform = { text ->
                val message =
                    Json.decodeFromString<MigrationTransferMessage>(text)

                if (
                    message.type == "CHUNK" &&
                    message.sequence == 0
                ) {
                    Json.encodeToString(
                        message.copy(sequence = 2)
                    )
                } else {
                    text
                }
            }

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "test-session"
                ) {
                    saved = true
                }
            }

            val sending = launch {
                manager.sendData(
                    session = oldDevice,
                    sessionId = "test-session",
                    data = originalData
                )
            }

            try {
                val error = runCatching {
                    withTimeout(3000L) {
                        receiving.await()
                    }
                }.exceptionOrNull()

                assertTrue(
                    "チャンク順序異常を検出できていません",
                    error is IllegalStateException &&
                            error.message?.contains("順序") == true
                )

                assertFalse(
                    "順序が不正なデータが保存されました",
                    saved
                )
            } finally {
                sending.cancelAndJoin()
            }
        }
    }

    // ========================================
    // 追加テスト：ACK欠落
    // ========================================

    @Test
    fun missingAckCausesTimeout() = runBlocking {
        supervisorScope {

            val oldDevice = FakePeerSession("new-device")
            val newDevice = FakePeerSession("old-device")

            oldDevice.remote = newDevice
            newDevice.remote = oldDevice

            val manager = MigrationTransferManager()

            val originalData = ByteArray(4096) {
                (it % 256).toByte()
            }

            var ackDropped = false
            var saved = false

            // ACKを送信成功扱いにしつつ、相手には届けない
            newDevice.dropOutgoing = { text ->
                val message =
                    Json.decodeFromString<MigrationTransferMessage>(text)

                if (message.type == "ACK") {
                    ackDropped = true
                    true
                } else {
                    false
                }
            }

            val receiving = launch(
                start = CoroutineStart.UNDISPATCHED
            ) {
                manager.receiveData(
                    session = newDevice,
                    sessionId = "test-session"
                ) {
                    saved = true
                }
            }

            try {
                val error = runCatching {
                    withTimeout(1000L) {
                        manager.sendData(
                            session = oldDevice,
                            sessionId = "test-session",
                            data = originalData
                        )
                    }
                }.exceptionOrNull()

                assertTrue(
                    "ACKが欠落した状態を再現できていません",
                    ackDropped
                )

                assertTrue(
                    "ACKがないのに送信処理が終了しました",
                    error is TimeoutCancellationException
                )

                assertFalse(
                    "ACK欠落中にデータが保存されました",
                    saved
                )
            } finally {
                receiving.cancelAndJoin()
            }
        }
    }
}