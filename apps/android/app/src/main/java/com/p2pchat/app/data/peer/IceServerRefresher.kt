package com.p2pchat.app.data.peer

/**
 * ICE サーバー（TURN の一時認証情報）の期限を確かめて、古ければ取り直す口（#77）。
 * 実体は [com.p2pchat.app.data.ice.IceServerProvider]。テストでは [None] を使う。
 *
 * - PeerConnection を作る直前と、ICE 再起動の直前に [refreshIfStale] を呼ぶ。
 * - 開いている接続は、[millisUntilStale] が過ぎたら ICE 再起動して、新しい認証情報に切り替える（期限が切れても接続を続けるため）。
 */
fun interface IceServerRefresher {
    suspend fun refreshIfStale()

    /**
     * 今の認証情報を取り直すべきときまでのミリ秒（過ぎていれば 0）。
     * TURN の認証情報を持っていない（STUN だけ。期限がない）なら null で、期限による ICE 再起動はしない。
     */
    fun millisUntilStale(): Long? = null

    companion object {
        /** 何もしない（TURN を使わない構成とテスト用）。 */
        val None = IceServerRefresher { }
    }
}
