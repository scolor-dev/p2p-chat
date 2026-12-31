package com.p2pchat.app.data.migration

import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

@Serializable
data class MigrationAuthMessage(
    val type: String,
    val sessionId: String,
    val role: String,
    val nonce: String? = null,
    val proof: String? = null
)

class MigrationPeerAuthenticator(
    private val authentication: MigrationAuthentication =
        MigrationAuthentication()
) {

    suspend fun authenticate(
        session: PeerSession,
        sessionId: String,
        secret: String,
        role: String
    ) = coroutineScope {

        require(sessionId.isNotBlank())
        require(secret.isNotBlank())
        require(role == "old" || role == "new")

        check(session.state.value is PeerState.Open) {
            "P2P接続が確立されていません"
        }

        val peerRole = if (role == "old") "new" else "old"

        val messages = Channel<MigrationAuthMessage>(
            Channel.UNLIMITED
        )

        val receiver = launch(
            start = CoroutineStart.UNDISPATCHED
        ) {
            session.incoming.collect { text ->
                val message =
                    Json.decodeFromString<MigrationAuthMessage>(text)

                messages.send(message)
            }
        }

        try {
            withTimeout(20_000L) {

                // 自分のnonceを生成
                val localNonce = authentication.generateNonce()

                // HELLOを送信
                val hello = MigrationAuthMessage(
                    type = "AUTH_HELLO",
                    sessionId = sessionId,
                    role = role,
                    nonce = localNonce
                )

                val helloJson = Json.encodeToString(hello)

                fun sendHello() {
                    check(session.send(helloJson)) {
                        "認証開始メッセージを送信できません"
                    }
                }

                // 相手のHELLOを検証
                fun validateHello(
                    message: MigrationAuthMessage
                ): String {
                    check(message.type == "AUTH_HELLO") {
                        "AUTH_HELLO_TYPE_MISMATCH: received=${message.type}"
                    }

                    check(message.sessionId == sessionId) {
                        "AUTH_HELLO_SESSION_MISMATCH"
                    }

                    check(message.role == peerRole) {
                        "AUTH_HELLO_ROLE_MISMATCH"
                    }

                    val remoteNonce = checkNotNull(message.nonce) {
                        "相手のnonceがありません"
                    }

                    // nonceの形式と長さを確認
                    val nonceBytes = runCatching {
                        Base64.getUrlDecoder().decode(remoteNonce)
                    }.getOrElse {
                        throw IllegalStateException(
                            "相手のnonceが不正です"
                        )
                    }

                    check(nonceBytes.size == 32) {
                        "相手のnonceの長さが不正です"
                    }

                    return remoteNonce
                }

                sendHello()

                // 相手のHELLOを受信
                var remoteNonce: String? = null
                var pendingProof: MigrationAuthMessage? = null

                while (remoteNonce == null) {
                    val message = withTimeoutOrNull(500L) {
                        messages.receive()
                    }

                    if (message == null) {
                        // HELLOが届かなければ同じnonceで再送
                        sendHello()
                        continue
                    }

                    when (message.type) {
                        "AUTH_HELLO" -> {
                            remoteNonce = validateHello(message)
                        }

                        "AUTH_PROOF" -> {
                            // HELLOより先に届いたPROOFを保持
                            check(message.sessionId == sessionId) {
                                "認証証明のセッションIDが不正です"
                            }

                            check(message.role == peerRole) {
                                "認証証明の端末役割が不正です"
                            }

                            check(pendingProof == null) {
                                "認証証明を重複受信しました"
                            }

                            pendingProof = message

                            // 相手がHELLOを取り逃した可能性がある
                            sendHello()
                        }

                        else -> {
                            error(
                                "AUTH_HELLO_TYPE_MISMATCH: received=${message.type}"
                            )
                        }
                    }
                }

                val verifiedRemoteNonce = checkNotNull(remoteNonce)

                // 相手のnonceに対する証明を生成
                val localProof = authentication.createProof(
                    secret = secret,
                    sessionId = sessionId,
                    role = role,
                    nonce = verifiedRemoteNonce
                )

                // PROOFを送信
                val proofMessage = MigrationAuthMessage(
                    type = "AUTH_PROOF",
                    sessionId = sessionId,
                    role = role,
                    proof = localProof
                )

                val proofJson = Json.encodeToString(proofMessage)

                fun sendProof() {
                    check(session.send(proofJson)) {
                        "認証証明を送信できません"
                    }
                }

                sendProof()

                // 相手のPROOFを受信
                var remoteProof: MigrationAuthMessage? = pendingProof

                while (remoteProof == null) {
                    val message = withTimeoutOrNull(500L) {
                        messages.receive()
                    }

                    if (message == null) {
                        // 応答がない場合はHELLOとPROOFを再送
                        sendHello()
                        sendProof()
                        continue
                    }

                    when (message.type) {
                        "AUTH_HELLO" -> {
                            val repeatedNonce = validateHello(message)

                            check(repeatedNonce == verifiedRemoteNonce) {
                                "相手のnonceが途中で変更されました"
                            }

                            // 相手がHELLOを取り逃した場合に対応
                            sendHello()
                            sendProof()
                        }

                        "AUTH_PROOF" -> {
                            remoteProof = message
                        }

                        else -> {
                            error("認証証明メッセージが不正です")
                        }
                    }
                }

                val verifiedRemoteProof = checkNotNull(remoteProof)

                check(
                    verifiedRemoteProof.type == "AUTH_PROOF" &&
                            verifiedRemoteProof.sessionId == sessionId &&
                            verifiedRemoteProof.role == peerRole
                ) {
                    "認証証明メッセージが不正です"
                }

                val receivedProof = checkNotNull(
                    verifiedRemoteProof.proof
                ) {
                    "相手の認証証明がありません"
                }

                // 自分のnonceに対する相手の証明を検証
                check(
                    authentication.verifyProof(
                        secret = secret,
                        sessionId = sessionId,
                        role = peerRole,
                        nonce = localNonce,
                        receivedProof = receivedProof
                    )
                ) {
                    "移行相手の認証に失敗しました"
                }
            }

        } catch (e: Exception) {

            // 認証失敗時は接続を閉じる
            session.close()
            throw e

        } finally {
            receiver.cancelAndJoin()
            messages.close()
        }
    }
}