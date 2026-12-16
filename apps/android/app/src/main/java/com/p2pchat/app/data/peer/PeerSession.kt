package com.p2pchat.app.data.peer

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** DataChannel の label。`docs/design.md` の「6」で `chat` と決まっている。 */
const val DATA_CHANNEL_LABEL = "chat"

/** 接続を試みてから open になるまでの上限（設計書 5-4 の 60 秒）。 */
const val CONNECT_TIMEOUT_MILLIS = 60_000L

/** ICE が `disconnected`（一時的な不通）になってから、切断とみなすまで待つ時間。その間に戻れば切れなかったことにする。 */
const val ICE_DISCONNECTED_GRACE_MILLIS = 5_000L

/**
 * PeerConnection を作る前に、ICE サーバー（TURN の認証情報）の取り直しを待つ上限（#77）。
 * 超えたら手元の設定（期限内のキャッシュか、公開 STUN）で先に進む。相手の offer を長く待たせないため。
 */
const val ICE_REFRESH_TIMEOUT_MILLIS = 2_000L

/**
 * ICE 再起動（#77）を始めてから、つながり直すか answer が届くまで待つ上限。
 * 不通からの再起動なら、超えたら切断とみなす（[PeerConnector] の利用側が session を作り直す）。
 * 期限前の再起動なら、送った offer を取り消して、[ICE_RESTART_RETRY_MILLIS] のあとにもう一度試す。
 */
const val ICE_RESTART_TIMEOUT_MILLIS = 15_000L

/** 期限前の ICE 再起動ができなかった（認証情報を取り直せない、answer が来ない）ときに、次に試すまでの待ち時間。 */
const val ICE_RESTART_RETRY_MILLIS = 60_000L

/**
 * 相手 1 人との P2P 接続 1 回分。使い捨てで、[PeerState.Disconnected] か [PeerState.Failed] になったら終わり。
 * つなぎ直すときは [PeerConnector.connect] で新しい [PeerSession] を作る。
 *
 * open の間に経路が切れた・TURN の認証情報の期限が近づいたときは、まず ICE 再起動で経路だけを探し直す（#77）。
 * その間も [PeerState.Open] のまま。再起動でつながり直せなかったときに [PeerState.Disconnected] になる。
 */
interface PeerSession {
    val peerDeviceId: String

    val state: StateFlow<PeerState>

    /**
     * DataChannel で届いた文字列フレーム。[PeerState.Open] になってから流れる。
     * 購読していない間に届いたものは捨てる（session を受け取ったらすぐ購読すること）。
     */
    val incoming: Flow<String>

    /** 文字列を 1 フレームで送る。[PeerState.Open] でなければ、または送信を予約できなければ false。 */
    fun send(text: String): Boolean

    /** 自分から切る。[PeerState.Disconnected] になる。すでに終わっていれば何もしない。 */
    fun close()
}

/** [PeerSession] の状態。表示する文言は画面側（strings.xml）で決める。 */
sealed interface PeerState {
    /** offer / answer / candidate をやりとりしている。 */
    data object Connecting : PeerState

    /** DataChannel が open。[PeerSession.send] で送れる。 */
    data object Open : PeerState

    /** open だった接続が切れた、または自分から [PeerSession.close] した。 */
    data object Disconnected : PeerState

    /** open になる前に失敗した。 */
    data class Failed(val reason: PeerFailure) : PeerState
}

enum class PeerFailure {
    /** 宛先が WebSocket につながっていない（`peer-offline`）。「オンラインではありません」。 */
    PeerOffline,

    /** 相手が接続の申請を拒否した（`reject`）。「接続を拒否されました」。 */
    Rejected,

    /** [CONNECT_TIMEOUT_MILLIS] 以内に open にならなかった。「応答がありません」。 */
    Timeout,

    /** シグナリングが `ready` でなく、offer / answer を送れなかった。 */
    SignalingUnavailable,

    /** ICE が失敗した、または SDP の処理に失敗した。 */
    ConnectionFailed,
}

val PeerState.isTerminal: Boolean get() = this is PeerState.Disconnected || this is PeerState.Failed
