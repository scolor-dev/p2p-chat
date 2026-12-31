package com.p2pchat.app.data.migration

import com.p2pchat.app.data.peer.PeerConnector
import com.p2pchat.app.data.peer.UnknownOfferHandler
import com.p2pchat.app.data.signaling.IncomingSignal

class MigrationOfferRouter(
    private val peerConnector: () -> PeerConnector,
    private val fallbackHandler: UnknownOfferHandler
) : UnknownOfferHandler {

    @Volatile
    private var activeSessionId: String? = null

    fun activate(sessionId: String) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        activeSessionId = sessionId
    }

    fun deactivate() {
        activeSessionId = null
    }

    override suspend fun onOffer(
        offer: IncomingSignal.Offer
    ) {
        val sessionId = activeSessionId

        if (
            sessionId != null &&
            offer.from == "migration:$sessionId"
        ) {
            peerConnector().acceptOffer(offer)
            return
        }

        fallbackHandler.onOffer(offer)
    }
}