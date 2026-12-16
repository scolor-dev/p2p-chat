package com.p2pchat.app.data.ice

import com.p2pchat.app.data.network.IceServerEntry

/**
 * WebRTC で使う ICE サーバー（STUN / TURN）の窓口（#77）。
 *
 * signaling サーバーの `GET /ice-servers` で TURN の一時認証情報を受け取り、期限つきで持つ。
 * 取得できないとき（TURN 未設定・古いサーバー・通信の失敗）は、公開 STUN だけを返す。
 */
interface IceServerProvider {
    /** シグナリングが `ready` になるたびに先読みする。アプリの起動時に 1 回だけ呼ぶ。 */
    fun start()

    /**
     * 今使える設定。PeerConnection を作るとき（同期の処理）に読む。
     * 取得していない・期限が切れた・取得に失敗したときは、公開 STUN だけになる。
     */
    val current: IceConfig

    /**
     * 期限の約 8 割を過ぎていれば（または未取得なら）取り直す。新しければ何もしない。
     * 同時に呼ばれても、通信は 1 回にまとめる。失敗しても例外は投げない（[current] がフォールバックになる）。
     */
    suspend fun refreshIfStale()

    /**
     * 今の TURN の認証情報を取り直すべきときまでのミリ秒（過ぎていれば 0）。開いている接続は、このときに ICE 再起動する。
     * TURN の認証情報を持っていない（STUN だけ）なら null。
     */
    fun millisUntilRefresh(): Long?
}

/**
 * PeerConnection に渡す ICE の設定。
 *
 * @param relayOnly true なら TURN の中継だけを使う（`iceTransportPolicy = relay`）。開発時の確認用。
 */
data class IceConfig(val servers: List<IceServerEntry>, val relayOnly: Boolean = false) {
    companion object {
        /** TURN が無いときに使う公開 STUN（#77 より前と同じ）。 */
        val DEFAULT_STUN_SERVERS: List<IceServerEntry> = listOf(IceServerEntry(listOf("stun:stun.l.google.com:19302")))

        /** 公開 STUN だけの設定。 */
        val STUN_ONLY = IceConfig(DEFAULT_STUN_SERVERS)
    }
}
