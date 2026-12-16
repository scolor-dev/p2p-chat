package com.p2pchat.app.data.peer

/**
 * PeerConnection を作る直前に、ICE サーバー（TURN の一時認証情報）の期限を確かめて、古ければ取り直す口（#77）。
 * 実体は [com.p2pchat.app.data.ice.IceServerProvider.refreshIfStale]。テストでは [None] を使う。
 */
fun interface IceServerRefresher {
    suspend fun refreshIfStale()

    companion object {
        /** 何もしない（TURN を使わない構成とテスト用）。 */
        val None = IceServerRefresher { }
    }
}
