package com.p2pchat.app.data.message

import com.p2pchat.app.data.contact.ContactRepository
import com.p2pchat.app.data.crypto.MessageCipher
import com.p2pchat.app.data.crypto.MessageCryptoException
import com.p2pchat.app.data.crypto.PeerKey
import com.p2pchat.app.data.crypto.PublicKeyEncoder
import com.p2pchat.app.data.peer.PeerConnector
import com.p2pchat.app.data.peer.PeerFailure
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.UUID

/** 送れなかった理由。画面はこれを見て文言を出し分ける（例外のメッセージは画面に出さない）。 */
class ChatSendException(
    val reason: Reason,
    /** [reason] が [Reason.PEER] のときの、接続に失敗した理由。 */
    val peerFailure: PeerFailure? = null,
    cause: Throwable? = null,
) : Exception(reason.name, cause) {
    enum class Reason {
        /** 制御文字を除くと空になった。 */
        EMPTY_BODY,

        /** 制御文字を除いたあとも UTF-8 で 4096 バイトを超えている。 */
        TOO_LONG,

        /** 連絡先がない、または公開鍵が無い・読めない。 */
        NO_PUBLIC_KEY,

        /** P2P 接続を作れなかった。[peerFailure] に理由。 */
        PEER,

        /** 接続の待ち中に、または送る前に切れた。 */
        DISCONNECTED,

        /** 暗号化できなかった。 */
        ENCRYPT_FAILED,

        /** DataChannel に載せられなかった。 */
        SEND_FAILED,
    }
}

/**
 * [ChatMessageSender] の本実装。整形 → 相手の公開鍵 → PeerSession（無ければ接続して open まで待つ）→
 * SENDING で保存 → 暗号化 → `msg` を DataChannel に送る（ack 待ちのタイマーは送れた後に始める）。送れなければ保存したメッセージを FAILED にする。
 * 状態の更新は [OutgoingMessageTracker] 経由（#28 の差し込み口）。
 *
 * 認証拒否（Unauthorized）中は送信・再送を開始しない。
 * 通常の通信断では従来の動作を維持する。
 */
class P2PChatMessageSender(
    private val contactRepository: ContactRepository,
    private val peerConnector: PeerConnector,
    private val cipher: MessageCipher,
    private val tracker: OutgoingMessageTracker,
    private val messageRepository: MessageRepository,
    private val cryptoDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = System::currentTimeMillis,

    /**
     * シグナリング認証が拒否されているか。
     *
     * 本番ではAppContainerから接続する。
     * 既存テストとの互換性のため、デフォルトはfalse。
     */
    private val isUnauthorized: () -> Boolean = { false },
) : ChatMessageSender {

    override suspend fun send(deviceId: String, body: String): Result<Unit> = try {
        sendOrThrow(deviceId, body)
        Result.success(Unit)
    } catch (e: ChatSendException) {
        Result.failure(e)
    }

    override suspend fun resend(deviceId: String, id: String): Result<Unit> = try {
        resendOrThrow(deviceId, id)
        Result.success(Unit)
    } catch (e: ChatSendException) {
        Result.failure(e)
    }

    /**
     * 認証拒否中は送信を禁止する。
     *
     * 既存のPeerFailure.Rejectedを使用するため、
     * UIのエラー変換処理は変更しない。
     */
    private fun checkAuthorization() {
        if (isUnauthorized()) {
            throw ChatSendException(
                ChatSendException.Reason.PEER,
                PeerFailure.Rejected
            )
        }
    }

    private suspend fun sendOrThrow(deviceId: String, body: String) {
        // 認証拒否中は新しいメッセージを保存しない。
        checkAuthorization()

        val text = sanitizeBody(body)
        if (text.isBlank()) throw ChatSendException(ChatSendException.Reason.EMPTY_BODY)
        if (exceedsBodyLimit(text)) throw ChatSendException(ChatSendException.Reason.TOO_LONG)

        val peerKey = peerKeyOf(deviceId)

        // 接続待ち前の保存直前にも認証状態を確認する。
        checkAuthorization()

        // 接続を待つ前に SENDING で保存する。つながらなければ FAILED のまま履歴に残り、タップで再送できる（#58）。
        val message = Message(newId(), deviceId, MessageDirection.SENT, text, MessageStatus.SENDING, clock())
        tracker.onSendStarted(message)

        val session = try {
            openSession(deviceId)
        } catch (e: Throwable) {
            withContext(NonCancellable) { tracker.onSendFailed(message.id) }
            throw e
        }

        transmit(session, peerKey, message, alreadySaved = true)
    }

    private suspend fun resendOrThrow(deviceId: String, id: String) {
        // 認証拒否中は既存メッセージも再送しない。
        checkAuthorization()

        val message = messageRepository.getMessage(id) ?: return
        if (message.deviceId != deviceId || message.direction != MessageDirection.SENT) return
        if (message.status != MessageStatus.FAILED) return

        val peerKey = peerKeyOf(deviceId)
        val session = openSession(deviceId)

        // 同じ id・同じ本文・同じ sentAt（並び順を変えない）で SENDING に戻す。暗号化は transmit の中でやり直す。
        transmit(session, peerKey, message.copy(status = MessageStatus.SENDING))
    }

    /** 相手に接続し（open 済みならそのまま）、open になるまで待つ。open にならなければ例外。 */
    private suspend fun openSession(deviceId: String): PeerSession {
        // 認証拒否中は接続を開始しない。
        checkAuthorization()

        val session = peerConnector.connect(deviceId)

        when (val state = session.state.first { it != PeerState.Connecting }) {
            PeerState.Open -> Unit
            is PeerState.Failed -> throw ChatSendException(ChatSendException.Reason.PEER, state.reason)
            else -> throw ChatSendException(ChatSendException.Reason.DISCONNECTED)
        }

        // 接続待ち中に認証拒否になった場合も停止する。
        checkAuthorization()

        return session
    }

    /**
     * [message]（status = SENDING）を保存し、暗号化して `msg` を送る。送信と手動再送で共通。
     * 暗号化は毎回ここで行うので、再送のたびに nonce が新しくなる。送れなければ FAILED にして例外を投げる。
     */
    private suspend fun transmit(session: PeerSession, peerKey: PeerKey, message: Message, alreadySaved: Boolean = false) {
        // 先に保存して、画面に出す（送信では接続待ちの前に保存済み）。以降に失敗したら FAILED にする。
        if (!alreadySaved) tracker.onSendStarted(message)

        try {
            // 認証拒否中は暗号化・送信しない。
            checkAuthorization()

            val encrypted = try {
                withContext(cryptoDispatcher) {
                    cipher.encrypt(peerKey, message.id, message.body.toByteArray(Charsets.UTF_8))
                }
            } catch (e: MessageCryptoException) {
                throw ChatSendException(ChatSendException.Reason.ENCRYPT_FAILED, cause = e)
            }

            // 暗号化中に認証拒否になった場合も送信を停止する。
            checkAuthorization()

            val frame = ChatFrameCodec.encode(ChatFrame.Msg(message.id, encrypted.nonceBase64(), encrypted.ctBase64()))

            if (!session.send(frame)) throw ChatSendException(ChatSendException.Reason.SEND_FAILED)

            // DataChannel に載せたここから ack を待つ。接続待ちの時間は含めない。
            tracker.onFrameSent(message.id)

        } catch (e: Throwable) {
            withContext(NonCancellable) { tracker.onSendFailed(message.id) }
            throw e
        }
    }

    private suspend fun peerKeyOf(deviceId: String): PeerKey {
        val publicKey = contactRepository.getContact(deviceId)?.publicKey?.takeIf { it.isNotBlank() }
            ?: throw ChatSendException(ChatSendException.Reason.NO_PUBLIC_KEY)

        val der = try {
            PublicKeyEncoder.fromBase64(publicKey)
        } catch (e: IllegalArgumentException) {
            throw ChatSendException(ChatSendException.Reason.NO_PUBLIC_KEY, cause = e)
        }

        return PeerKey(deviceId, der)
    }
}