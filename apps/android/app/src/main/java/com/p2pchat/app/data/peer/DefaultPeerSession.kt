package com.p2pchat.app.data.peer

import com.p2pchat.app.data.signaling.CandidatePayload
import com.p2pchat.app.data.signaling.ErrorCodes
import com.p2pchat.app.data.signaling.IncomingSignal
import com.p2pchat.app.data.signaling.OutgoingSignal
import com.p2pchat.app.data.signaling.SdpPayload
import com.p2pchat.app.data.signaling.SignalingClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [PeerSession] の実体。offer / answer / candidate の取り回し、offer の衝突解決、candidate の保留、
 * タイムアウト、ICE 再起動、エラーの扱いをここに持つ。libwebrtc には触らず、[RtcPeerConnection] 越しに動かす。
 *
 * すべての出来事（相手からのシグナル、PeerConnection の通知、タイムアウト、close）は 1 本のキューに入れ、
 * 1 つのコルーチンで順番に処理する。スレッドをまたぐ競合と、順序の入れ替わりを避けるため。
 *
 * ## ICE 再起動（#77）
 * open の間は、PeerConnection と DataChannel を保ったまま、経路だけを探し直す（`iceRestart` つきの offer / answer）。
 * - **期限前**: TURN の認証情報が古くなる時刻（[IceServerRefresher.millisUntilStale]）に、取り直して再起動する。
 *   answer が来なければ取り消して、[ICE_RESTART_RETRY_MILLIS] のあとにもう一度試す。
 * - **不通**: ICE が `failed`、または `disconnected` のまま猶予を過ぎたら再起動する。
 *   [ICE_RESTART_TIMEOUT_MILLIS] 以内に `connected` に戻らなければ切断とみなす（利用側が session を作り直す）。
 * - **ぶつかったとき**: 両方が同時に再起動の offer を送ったら、5-6 と同じく deviceId が小さいほうの offer を採用する。
 *   大きいほうは自分の offer を rollback して answer を返す。
 */
internal class DefaultPeerSession(
    override val peerDeviceId: String,
    private val selfDeviceId: String,
    private val signaling: SignalingClient,
    private val factory: RtcPeerConnectionFactory,
    private val scope: CoroutineScope,
    private val timeoutMillis: Long,
    private val iceDisconnectedGraceMillis: Long = ICE_DISCONNECTED_GRACE_MILLIS,
    /** null なら話しかける側（offer を送る）。非 null なら受ける側で、この offer に answer を返す。 */
    private val remoteOffer: IncomingSignal.Offer? = null,
    initialRemoteCandidates: List<CandidatePayload> = emptyList(),
    /** PeerConnection を作る直前と ICE 再起動の直前に、TURN の認証情報の期限を確かめる（#77）。 */
    private val iceRefresher: IceServerRefresher = IceServerRefresher.None,
    private val iceRefreshTimeoutMillis: Long = ICE_REFRESH_TIMEOUT_MILLIS,
    private val iceRestartTimeoutMillis: Long = ICE_RESTART_TIMEOUT_MILLIS,
    private val iceRestartRetryMillis: Long = ICE_RESTART_RETRY_MILLIS,
) : PeerSession {

    private sealed interface Event {
        data object Begin : Event
        data class Signal(val signal: IncomingSignal) : Event
        data class LocalCandidate(val generation: Int, val candidate: CandidatePayload) : Event
        data class ConnectionState(val generation: Int, val state: RtcConnectionState) : Event
        data class ChannelOpen(val generation: Int) : Event
        data class ChannelClosed(val generation: Int) : Event
        data class Message(val generation: Int, val text: String) : Event
        data object Timeout : Event
        data class IceGraceExpired(val generation: Int) : Event

        /** TURN の認証情報が古くなる時刻になった（期限前の ICE 再起動）。 */
        data class ScheduledRestart(val token: Int) : Event

        /** 送った再起動の offer に、時間内に answer が来なかった。 */
        data class RestartAnswerTimeout(val token: Int) : Event

        /** 不通からの再起動で、時間内につながり直さなかった。 */
        data class RecoveryTimeout(val token: Int) : Event
        data object Close : Event
    }

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val _state = MutableStateFlow<PeerState>(PeerState.Connecting)
    private val _incoming = MutableSharedFlow<String>(extraBufferCapacity = 64)

    override val state: StateFlow<PeerState> = _state.asStateFlow()
    override val incoming: Flow<String> = _incoming.asSharedFlow()

    // 以下は処理用のコルーチンの中でだけ書き換える（pc と awaitingAnswer は外から読むので @Volatile）
    @Volatile private var pc: RtcPeerConnection? = null
    private var generation = 0
    private var remoteDescriptionSet = false
    private var localSdpSent = false
    private val pendingRemoteCandidates = initialRemoteCandidates.toMutableList()
    private val pendingLocalCandidates = mutableListOf<CandidatePayload>()

    /** 自分の offer を送って answer を待っている間は true。衝突解決の対象になる。 */
    @Volatile
    var awaitingAnswer: Boolean = remoteOffer == null
        private set

    private var timeoutJob: Job? = null
    private var iceGraceJob: Job? = null
    private var iceDisconnected = false

    // ICE 再起動の状態
    /** 自分の再起動の offer を送って、answer を待っている。 */
    private var restartPending = false

    /** 経路が切れて、再起動でつながり直すのを待っている。 */
    private var recovering = false

    /** 古いタイマーの通知を見分ける番号。タイマーを掛け直すたびに増やす。 */
    private var restartToken = 0
    private var scheduledRestartJob: Job? = null
    private var restartAnswerJob: Job? = null
    private var recoveryJob: Job? = null

    private val loopJob: Job = scope.launch(start = CoroutineStart.LAZY) { run() }

    /** 処理を始める。作った直後に 1 回だけ呼ぶ。 */
    fun start() {
        timeoutJob = scope.launch {
            delay(timeoutMillis)
            events.trySend(Event.Timeout)
        }
        events.trySend(Event.Begin)
        loopJob.start()
    }

    /** 始めずに失敗にする（シグナリングが `ready` でないときなど）。 */
    fun abort(reason: PeerFailure) {
        setState(PeerState.Failed(reason))
        events.close()
        loopJob.cancel()
    }

    fun onSignal(signal: IncomingSignal) {
        events.trySend(Event.Signal(signal))
    }

    override fun send(text: String): Boolean = state.value == PeerState.Open && pc?.send(text) == true

    override fun close() {
        if (state.value.isTerminal) return
        setState(PeerState.Disconnected)
        events.trySend(Event.Close)
    }

    private fun setState(next: PeerState) {
        // 終わった状態は、あとから書き換えない
        _state.update { if (it.isTerminal) it else next }
    }

    private suspend fun run() {
        try {
            for (event in events) {
                try {
                    handle(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // SDP の処理の失敗など。中身（SDP）はログにも出さない
                    setState(PeerState.Failed(PeerFailure.ConnectionFailed))
                }
                if (state.value.isTerminal) break
            }
        } finally {
            setState(PeerState.Disconnected) // 外から止められたときの保険（終わっていれば変わらない）
            timeoutJob?.cancel()
            iceGraceJob?.cancel()
            scheduledRestartJob?.cancel()
            restartAnswerJob?.cancel()
            recoveryJob?.cancel()
            events.close()
            pc?.close()
        }
    }

    private suspend fun handle(event: Event) {
        when (event) {
            Event.Begin -> begin()
            is Event.Signal -> handleSignal(event.signal)
            is Event.LocalCandidate -> if (event.generation == generation) sendLocalCandidate(event.candidate)
            is Event.ConnectionState -> if (event.generation == generation) handleRtcState(event.state)
            is Event.ChannelOpen -> if (event.generation == generation && state.value == PeerState.Connecting) {
                setState(PeerState.Open)
                timeoutJob?.cancel()
                scheduleRestartBeforeExpiry()
            }
            is Event.ChannelClosed -> if (event.generation == generation) disconnected()
            is Event.Message -> if (event.generation == generation) _incoming.tryEmit(event.text)
            is Event.IceGraceExpired ->
                if (event.generation == generation && iceDisconnected) lostPath()
            Event.Timeout -> if (state.value == PeerState.Connecting) setState(PeerState.Failed(PeerFailure.Timeout))
            is Event.ScheduledRestart -> if (event.token == restartToken) restartBeforeExpiry()
            is Event.RestartAnswerTimeout -> if (event.token == restartToken && restartPending) restartUnanswered()
            is Event.RecoveryTimeout -> if (event.token == restartToken && recovering) disconnected()
            Event.Close -> setState(PeerState.Disconnected)
        }
    }

    private suspend fun begin() {
        val offer = remoteOffer
        if (offer == null) {
            refreshIceServers()
            val conn = newConnection()
            val sdp = conn.createOffer()
            if (!signaling.send(OutgoingSignal.Offer(peerDeviceId, SdpPayload(sdp)))) {
                setState(PeerState.Failed(PeerFailure.SignalingUnavailable))
                return
            }
            localSdpSent = true
            flushLocalCandidates()
        } else {
            answer(offer)
        }
    }

    /** 相手の offer を受け入れて answer を返す。 */
    private suspend fun answer(offer: IncomingSignal.Offer) {
        val conn = pc ?: run {
            refreshIceServers()
            newConnection()
        }
        val sdp = conn.acceptOffer(offer.payload.sdp)
        remoteDescriptionSet = true
        flushRemoteCandidates(conn)
        if (!signaling.send(OutgoingSignal.Answer(peerDeviceId, SdpPayload(sdp)))) {
            setState(PeerState.Failed(PeerFailure.SignalingUnavailable))
            return
        }
        localSdpSent = true
        flushLocalCandidates()
    }

    private suspend fun handleSignal(signal: IncomingSignal) {
        when (signal) {
            is IncomingSignal.Offer ->
                if (signal.payload.iceRestart) handleRestartOffer(signal) else handleCollidingOffer(signal)
            is IncomingSignal.Answer -> when {
                awaitingAnswer && !remoteDescriptionSet -> {
                    val conn = pc ?: return
                    conn.acceptAnswer(signal.payload.sdp)
                    remoteDescriptionSet = true
                    awaitingAnswer = false
                    flushRemoteCandidates(conn)
                }
                restartPending -> acceptRestartAnswer(signal)
            }
            is IncomingSignal.Candidate -> {
                val conn = pc
                if (remoteDescriptionSet && conn != null) addCandidate(conn, signal.payload)
                else pendingRemoteCandidates += signal.payload
            }
            is IncomingSignal.Reject -> if (state.value == PeerState.Connecting) {
                setState(PeerState.Failed(PeerFailure.Rejected))
            }
            is IncomingSignal.ServerError ->
                if (signal.code == ErrorCodes.PEER_OFFLINE && state.value == PeerState.Connecting) {
                    setState(PeerState.Failed(PeerFailure.PeerOffline))
                }
            is IncomingSignal.Ready -> Unit
        }
    }

    /**
     * 自分の offer を送ったあと、相手からも offer が届いた（設計書 5-6）。
     * deviceId が小さいほうの offer を採用する。
     */
    private suspend fun handleCollidingOffer(offer: IncomingSignal.Offer) {
        if (!awaitingAnswer || remoteDescriptionSet) return
        if (selfDeviceId < peerDeviceId) return // 自分のほうが小さい: 相手の offer を無視する

        // 自分のほうが大きい: 自分の offer を捨てて（rollback の代わりに PeerConnection ごと作り直す）、相手の offer を受け入れる
        pc?.close()
        pc = null
        generation++
        awaitingAnswer = false
        localSdpSent = false
        pendingLocalCandidates.clear()
        pendingRemoteCandidates.clear()
        answer(offer)
    }

    private suspend fun handleRtcState(rtc: RtcConnectionState) {
        when (rtc) {
            RtcConnectionState.Disconnected -> {
                // 一時的な不通かもしれないので、少し待って戻らなければ経路が切れたとみなす
                if (!iceDisconnected) {
                    iceDisconnected = true
                    val gen = generation
                    iceGraceJob?.cancel()
                    iceGraceJob = scope.launch {
                        delay(iceDisconnectedGraceMillis)
                        events.trySend(Event.IceGraceExpired(gen))
                    }
                }
            }
            RtcConnectionState.Connected -> {
                clearIceDisconnected()
                if (recovering) {
                    // 再起動でつながり直した
                    recovering = false
                    recoveryJob?.cancel()
                    if (!restartPending) scheduleRestartBeforeExpiry()
                }
            }
            RtcConnectionState.Failed -> {
                clearIceDisconnected()
                lostPath()
            }
            RtcConnectionState.Closed -> {
                clearIceDisconnected()
                disconnected()
            }
            RtcConnectionState.Other -> Unit
        }
    }

    private fun clearIceDisconnected() {
        iceDisconnected = false
        iceGraceJob?.cancel()
    }

    /**
     * 経路が切れた（ICE が failed、または disconnected のまま猶予を過ぎた）。
     * open なら ICE 再起動でつながり直すのを試し、それ以外は今までどおり失敗・切断にする。
     */
    private suspend fun lostPath() {
        if (state.value != PeerState.Open) {
            disconnected()
            return
        }
        if (recovering) return
        recovering = true
        scheduledRestartJob?.cancel()
        val token = ++restartToken
        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            delay(iceRestartTimeoutMillis)
            events.trySend(Event.RecoveryTimeout(token))
        }
        // すでに再起動の offer を出していれば、その answer を待つ
        if (!restartPending && !sendRestartOffer()) disconnected()
    }

    /** open だった接続なら切断、そうでなければ失敗。 */
    private fun disconnected() {
        when (state.value) {
            PeerState.Open -> setState(PeerState.Disconnected)
            PeerState.Connecting -> setState(PeerState.Failed(PeerFailure.ConnectionFailed))
            else -> Unit
        }
    }

    // --- ICE 再起動（#77） ---

    /** TURN の認証情報が古くなる時刻に、ICE 再起動を予約する。TURN を使っていなければ何もしない。 */
    private fun scheduleRestartBeforeExpiry(afterMillis: Long? = iceRefresher.millisUntilStale()) {
        scheduledRestartJob?.cancel()
        if (afterMillis == null || state.value != PeerState.Open) return
        val token = ++restartToken
        scheduledRestartJob = scope.launch {
            delay(afterMillis)
            events.trySend(Event.ScheduledRestart(token))
        }
    }

    /** 期限前の再起動。新しい認証情報を取れたときだけ行う（同じ認証情報で探し直しても意味がないため）。 */
    private suspend fun restartBeforeExpiry() {
        if (state.value != PeerState.Open || restartPending || recovering) return
        refreshIceServers()
        val remaining = iceRefresher.millisUntilStale() ?: return // 期限が切れて STUN だけになった。再起動しても変わらない
        if (remaining <= 0L || !sendRestartOffer(refresh = false)) {
            scheduleRestartBeforeExpiry(iceRestartRetryMillis)
        }
    }

    /**
     * 再起動の offer を作って送る。送れなかったら offer を取り消して false を返す。
     * answer が [iceRestartTimeoutMillis] 以内に来なければ、[restartUnanswered] で取り消す。
     */
    private suspend fun sendRestartOffer(refresh: Boolean = true): Boolean {
        val conn = pc ?: return false
        if (refresh) refreshIceServers()
        return try {
            conn.updateIceServers()
            val sdp = conn.createRestartOffer()
            // 相手の新しい candidate は、answer を受けるまで溜める
            remoteDescriptionSet = false
            pendingRemoteCandidates.clear()
            if (!signaling.send(OutgoingSignal.Offer(peerDeviceId, SdpPayload(sdp, iceRestart = true)))) {
                conn.rollbackLocalOffer()
                remoteDescriptionSet = true
                return false
            }
            restartPending = true
            val token = restartToken
            restartAnswerJob?.cancel()
            restartAnswerJob = scope.launch {
                delay(iceRestartTimeoutMillis)
                events.trySend(Event.RestartAnswerTimeout(token))
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 再起動に失敗しても、今の経路が生きていれば接続はそのまま使える
            remoteDescriptionSet = true
            false
        }
    }

    /** 再起動の answer を受けた。新しい経路の candidate のやりとりが始まる。 */
    private suspend fun acceptRestartAnswer(answer: IncomingSignal.Answer) {
        val conn = pc ?: return
        restartPending = false
        restartAnswerJob?.cancel()
        conn.acceptAnswer(answer.payload.sdp)
        remoteDescriptionSet = true
        flushRemoteCandidates(conn)
        if (!recovering) scheduleRestartBeforeExpiry()
    }

    /** 再起動の offer に answer が来なかった。不通からの再起動なら切断、期限前ならあとで試し直す。 */
    private suspend fun restartUnanswered() {
        val conn = pc ?: return
        restartPending = false
        runCatchingNonCancel { conn.rollbackLocalOffer() }
        remoteDescriptionSet = true
        flushRemoteCandidates(conn)
        if (recovering) disconnected() else scheduleRestartBeforeExpiry(iceRestartRetryMillis)
    }

    /**
     * 相手から再起動の offer が届いた。PeerConnection は作り直さず、今の接続のまま answer を返す。
     * 自分も再起動の offer を出していたら、deviceId が小さいほうを採用する（5-6 と同じ）。
     */
    private suspend fun handleRestartOffer(offer: IncomingSignal.Offer) {
        val conn = pc ?: return
        if (state.value != PeerState.Open) return // まだ開いていない接続には、再起動の offer は来ないはず
        if (restartPending) {
            if (selfDeviceId < peerDeviceId) return // 自分の offer が採用される。相手が rollback して answer を返す
            restartPending = false
            restartAnswerJob?.cancel()
            runCatchingNonCancel { conn.rollbackLocalOffer() }
        }
        refreshIceServers()
        try {
            conn.updateIceServers()
            pendingRemoteCandidates.clear() // 古い経路の candidate
            localSdpSent = false // 新しい経路の candidate は、answer を送ったあとに送る
            val sdp = conn.acceptOffer(offer.payload.sdp)
            remoteDescriptionSet = true
            signaling.send(OutgoingSignal.Answer(peerDeviceId, SdpPayload(sdp)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 再起動の offer を受け入れられなくても、今の経路が生きていれば接続はそのまま使える
            remoteDescriptionSet = true
        } finally {
            localSdpSent = true
            flushLocalCandidates()
        }
        if (!recovering) scheduleRestartBeforeExpiry()
    }

    /**
     * TURN の認証情報が古ければ取り直す。[iceRefreshTimeoutMillis] を超えたら待たずに進む。
     * 失敗しても接続は止めない（factory は手元の設定か公開 STUN で PeerConnection を作る）。
     */
    private suspend fun refreshIceServers() {
        try {
            withTimeoutOrNull(iceRefreshTimeoutMillis) { iceRefresher.refreshIfStale() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 認証情報を含みうるので、中身は扱わない
        }
    }

    private fun newConnection(): RtcPeerConnection {
        val gen = ++generation
        val listener = object : RtcListener {
            override fun onLocalCandidate(candidate: CandidatePayload) {
                events.trySend(Event.LocalCandidate(gen, candidate))
            }

            override fun onConnectionState(state: RtcConnectionState) {
                events.trySend(Event.ConnectionState(gen, state))
            }

            override fun onChannelOpen() {
                events.trySend(Event.ChannelOpen(gen))
            }

            override fun onChannelClosed() {
                events.trySend(Event.ChannelClosed(gen))
            }

            override fun onMessage(text: String) {
                events.trySend(Event.Message(gen, text))
            }
        }
        return factory.create(listener).also { pc = it }
    }

    /** offer / answer を送るより前に candidate を送ると、相手が session を持っていないので、送ったあとまで溜める。 */
    private fun sendLocalCandidate(candidate: CandidatePayload) {
        if (localSdpSent) signaling.send(OutgoingSignal.Candidate(peerDeviceId, candidate))
        else pendingLocalCandidates += candidate
    }

    private fun flushLocalCandidates() {
        pendingLocalCandidates.forEach { signaling.send(OutgoingSignal.Candidate(peerDeviceId, it)) }
        pendingLocalCandidates.clear()
    }

    private suspend fun flushRemoteCandidates(conn: RtcPeerConnection) {
        val candidates = pendingRemoteCandidates.toList()
        pendingRemoteCandidates.clear()
        candidates.forEach { addCandidate(conn, it) }
    }

    /** 古い offer の candidate など、追加に失敗するものがあっても接続全体は失敗にしない。 */
    private suspend fun addCandidate(conn: RtcPeerConnection, candidate: CandidatePayload) {
        runCatchingNonCancel { conn.addRemoteCandidate(candidate) }
    }

    private inline fun runCatchingNonCancel(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 無視
        }
    }
}
