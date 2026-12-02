package com.p2pchat.app.data.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 送信したメッセージの状態を動かす場所。「送信を始めた」「ack を受けた」「送れなかった」の扱いはここに集める。
 *
 * 実装は [DefaultOutgoingMessageTracker]（SENDING で保存 → フレームを DataChannel に載せたら [onFrameSent] で ack 待ちを始める →
 * ack で SENT / 失敗・ack が [ACK_TIMEOUT_MILLIS] 来なければ FAILED）。
 * 手動再送は、同じ id で再び [onSendStarted] → [onFrameSent] を呼ぶ（[P2PChatMessageSender.resend]）。
 */
interface OutgoingMessageTracker {
    /**
     * 送信を始めた。[message]（status = SENDING）を保存する。ack のタイマーはまだ始めない（接続待ちで時間がかかっても FAILED にしないため）。
     */
    suspend fun onSendStarted(message: Message)

    /** [id] の `msg` フレームを DataChannel に載せた（`session.send` が true を返した）。ここから [ACK_TIMEOUT_MILLIS] の ack 待ちを始める。 */
    suspend fun onFrameSent(id: String)

    /** [deviceId] の相手から [id] の `ack` が届いた。 */
    suspend fun onAckReceived(deviceId: String, id: String)

    /**
     * [deviceId] の相手から、[ids] を読んだという `read` が届いた。自分がその相手に送ったメッセージのうち、
     * 届いている（SENT。ack より先に届いた場合の SENDING も含む）ものだけ READ にする。FAILED・他人宛て・受信分・未知の id は無視。
     */
    suspend fun onReadReceived(deviceId: String, ids: List<String>)

    /** [id] を送れなかった（暗号化の失敗、DataChannel に載せられなかった等）。 */
    suspend fun onSendFailed(id: String)

    /**
     * アプリの起動時に 1 回呼ぶ。前回のプロセスで SENDING のまま残ったメッセージは、ack を待つ処理がもう無いので FAILED にする
     * （画面に「送信中」が出続けないように。ユーザーは手動で再送できる）。既定は何もしない。
     */
    suspend fun failInterruptedSending() = Unit
}

/** フレームを DataChannel に載せてから `ack` が届くまでの待ち時間の上限。設計書「送信状態」。 */
const val ACK_TIMEOUT_MILLIS = 10_000L


/**
 * [OutgoingMessageTracker] の本実装。[onFrameSent] で [ackTimeoutMillis] のタイマーを始め、`ack` で止める。
 * 時間切れで、まだ SENDING なら FAILED にする（時間は [scope] の delay なので、テストでは仮想時間で動かせる）。
 *
 * タイマーはメモリ上にしか無い。アプリが終了すると消えるので、残った SENDING は次の起動で [failInterruptedSending] が FAILED にする。
 * FAILED になったあとに遅れて `ack` が届いた場合は、届いているので SENT にする。
 */
class DefaultOutgoingMessageTracker(
    private val messageRepository: MessageRepository,
    private val scope: CoroutineScope,
    private val ackTimeoutMillis: Long = ACK_TIMEOUT_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) : OutgoingMessageTracker {
    private val timers = HashMap<String, Job>()

    override suspend fun onSendStarted(message: Message) {
        // 再送で同じ id が戻ってきたときのために、前回のタイマーは止めておく。
        stopTimer(message.id)
        messageRepository.upsertMessage(message)
    }

    override suspend fun onFrameSent(id: String) {
        // すでに ack / read で SENT 以降になっていれば、待つ必要は無い。
        if (messageRepository.getMessage(id)?.status != MessageStatus.SENDING) return
        startTimer(id)
    }

    override suspend fun onAckReceived(deviceId: String, id: String) {
        val message = messageRepository.getMessage(id) ?: return
        // 自分が、その相手に送ったメッセージの ack だけを受け付ける（他人の id や受信分は無視）。
        if (message.deviceId != deviceId || message.direction != MessageDirection.SENT) return
        stopTimer(id)
        // 既読になったあとに、遅れて（重複して）届いた ack で SENT に戻さない。
        if (message.status != MessageStatus.SENT && message.status != MessageStatus.READ) {
            messageRepository.updateStatus(id, MessageStatus.SENT)
        }
    }

    override suspend fun onReadReceived(deviceId: String, ids: List<String>) {
        for (id in ids) {
            val message = messageRepository.getMessage(id) ?: continue
            if (message.deviceId != deviceId || message.direction != MessageDirection.SENT) continue
            // read は「相手に届いた」ことも意味する。ack が追い越されて SENDING のままでも、読まれたなら READ にしてよい。
            // FAILED（届いていない扱い）と READ（済み）は触らない。
            if (message.status != MessageStatus.SENT && message.status != MessageStatus.SENDING) continue
            stopTimer(id)
            messageRepository.updateStatus(id, MessageStatus.READ)
        }
    }

    override suspend fun onSendFailed(id: String) {
        stopTimer(id)
        messageRepository.updateStatus(id, MessageStatus.FAILED)
    }

    override suspend fun failInterruptedSending() {
        messageRepository.failSendingBefore(clock())
    }

    private fun startTimer(id: String) {
        val job = scope.launch {
            delay(ackTimeoutMillis)
            // ack と競ったときのために、まだ SENDING のときだけ FAILED にする。
            if (messageRepository.getMessage(id)?.status == MessageStatus.SENDING) {
                messageRepository.updateStatus(id, MessageStatus.FAILED)
            }
            synchronized(timers) { if (timers[id] === coroutineContext[Job]) timers.remove(id) }
        }
        synchronized(timers) { timers.put(id, job) }?.cancel()
    }

    private fun stopTimer(id: String) {
        synchronized(timers) { timers.remove(id) }?.cancel()
    }
}
