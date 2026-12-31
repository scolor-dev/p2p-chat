package com.p2pchat.app.data.migration

import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

class MigrationTransferManager {

    companion object {
        private const val CHUNK_SIZE = 4096
        private const val MAX_DATA_SIZE = 10 * 1024 * 1024
        private const val ACK_TIMEOUT = 10_000L
    }

    // ========================================
    // 旧端末：データ送信
    // ========================================

    suspend fun sendData(
        session: PeerSession,
        sessionId: String,
        data: ByteArray
    ) = coroutineScope {

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        require(data.size <= MAX_DATA_SIZE) {
            "転送データが大きすぎます"
        }

        check(session.state.value is PeerState.Open) {
            "P2P接続が確立されていません"
        }

        val replies = Channel<MigrationTransferMessage>(64)

        val receiver = launch(start = CoroutineStart.UNDISPATCHED) {
            session.incoming.collect { text ->
                val message =
                    Json.decodeFromString<MigrationTransferMessage>(text)

                replies.send(message)
            }
        }

        try {
            val checksum = MessageDigest
                .getInstance("SHA-256")
                .digest(data)
                .joinToString("") { "%02x".format(it) }

            val totalChunks =
                (data.size + CHUNK_SIZE - 1) / CHUNK_SIZE

            suspend fun sendAndWait(
                message: MigrationTransferMessage
            ) {
                val json = Json.encodeToString(message)

                check(session.send(json)) {
                    "データを送信できませんでした"
                }

                val response = withTimeout(ACK_TIMEOUT) {
                    replies.receive()
                }

                check(
                    response.type == "ACK" &&
                            response.sessionId == sessionId &&
                            response.sequence == message.sequence
                ) {
                    "受信確認が一致しません"
                }
            }

            // 転送開始
            sendAndWait(
                MigrationTransferMessage(
                    type = "START",
                    sessionId = sessionId,
                    sequence = -1,
                    totalChunks = totalChunks,
                    checksum = checksum
                )
            )

            // 分割データ送信
            for (index in 0 until totalChunks) {
                val start = index * CHUNK_SIZE
                val end = minOf(start + CHUNK_SIZE, data.size)

                val chunk = data.copyOfRange(start, end)

                val encoded = Base64.getEncoder()
                    .encodeToString(chunk)

                sendAndWait(
                    MigrationTransferMessage(
                        type = "CHUNK",
                        sessionId = sessionId,
                        sequence = index,
                        totalChunks = totalChunks,
                        data = encoded
                    )
                )
            }

            // 転送完了
            sendAndWait(
                MigrationTransferMessage(
                    type = "COMPLETE",
                    sessionId = sessionId,
                    sequence = totalChunks
                )
            )

        } finally {
            receiver.cancelAndJoin()
            replies.close()
        }
    }

    // ========================================
    // 新端末：データ受信
    // ========================================

    suspend fun receiveData(
        session: PeerSession,
        sessionId: String,
        onVerifiedData: suspend (ByteArray) -> Unit
    ) = coroutineScope {

        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        check(session.state.value is PeerState.Open) {
            "P2P接続が確立されていません"
        }

        val frames = Channel<String>(64)

        val receiver = launch(start = CoroutineStart.UNDISPATCHED) {
            session.incoming.collect { text ->
                frames.send(text)
            }
        }

        try {
            suspend fun receiveMessage(): MigrationTransferMessage {
                val text = withTimeout(ACK_TIMEOUT) {
                    frames.receive()
                }

                return Json.decodeFromString<MigrationTransferMessage>(text)
            }

            fun sendAck(sequence: Int) {
                val ack = MigrationTransferMessage(
                    type = "ACK",
                    sessionId = sessionId,
                    sequence = sequence
                )

                check(session.send(Json.encodeToString(ack))) {
                    "受信確認を送信できませんでした"
                }
            }

            // 転送開始を受信
            val start = receiveMessage()

            check(start.type == "START") {
                "転送開始メッセージではありません"
            }

            check(start.sessionId == sessionId) {
                "移行セッションIDが一致しません"
            }

            check(start.sequence == -1) {
                "開始メッセージが不正です"
            }

            check(start.totalChunks in 0..2560) {
                "分割数が不正です"
            }

            val expectedChecksum = start.checksum

            check(
                expectedChecksum != null &&
                        expectedChecksum.matches(Regex("[0-9a-f]{64}"))
            ) {
                "チェックサムが不正です"
            }

            val output = ByteArrayOutputStream()

            sendAck(-1)

            // 分割データを受信
            for (index in 0 until start.totalChunks) {
                val message = receiveMessage()

                check(
                    message.type == "CHUNK" &&
                            message.sessionId == sessionId &&
                            message.sequence == index &&
                            message.totalChunks == start.totalChunks
                ) {
                    "分割データの順序が不正です"
                }

                val encoded = checkNotNull(message.data) {
                    "転送データがありません"
                }

                val chunk = Base64.getDecoder().decode(encoded)

                check(chunk.size in 1..CHUNK_SIZE) {
                    "分割データのサイズが不正です"
                }

                check(output.size() + chunk.size <= MAX_DATA_SIZE) {
                    "転送データが大きすぎます"
                }

                output.write(chunk)

                sendAck(index)
            }

            // 転送完了を受信
            val complete = receiveMessage()

            check(
                complete.type == "COMPLETE" &&
                        complete.sessionId == sessionId &&
                        complete.sequence == start.totalChunks
            ) {
                "転送完了メッセージが不正です"
            }

            val data = output.toByteArray()

            // SHA-256で整合性を確認
            val actualChecksum = MessageDigest
                .getInstance("SHA-256")
                .digest(data)
                .joinToString("") { "%02x".format(it) }

            check(actualChecksum == expectedChecksum) {
                "転送データの整合性確認に失敗しました"
            }

            // データ保存処理を呼び出す
            onVerifiedData(data)

            // 保存成功後に最終ACKを返す
            sendAck(start.totalChunks)

        } finally {
            receiver.cancelAndJoin()
            frames.close()
        }
    }
}