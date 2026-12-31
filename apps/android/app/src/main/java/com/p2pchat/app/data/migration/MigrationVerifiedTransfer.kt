package com.p2pchat.app.data.migration

import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class MigrationVerifiedTransfer(
    private val authenticator: MigrationPeerAuthenticator,
    private val dataTransfer: MigrationDataTransfer
) {

    suspend fun send(
        session: PeerSession,
        sessionId: String,
        secret: String
    ) {
        sendWithPostTransfer(
            session = session,
            sessionId = sessionId,
            secret = secret
        ) { }
    }

    suspend fun receive(
        session: PeerSession,
        sessionId: String,
        secret: String
    ) {
        receiveWithPostTransfer(
            session = session,
            sessionId = sessionId,
            secret = secret
        ) { }
    }

    // 旧端末：認証とデータ送信後、同じP2P接続で追加処理を行う
    suspend fun sendWithPostTransfer(
        session: PeerSession,
        sessionId: String,
        secret: String,
        postTransfer: suspend (PeerSession) -> Unit
    ) {
        runVerified(
            session = session,
            sessionId = sessionId,
            secret = secret,
            role = "old"
        ) { verifiedSession ->

            dataTransfer.send(
                session = verifiedSession,
                sessionId = sessionId
            )

            // データ送信後も認証済み接続を利用する
            postTransfer(verifiedSession)
        }
    }

    // 新端末：認証とデータ保存後、同じP2P接続で追加処理を行う
    suspend fun receiveWithPostTransfer(
        session: PeerSession,
        sessionId: String,
        secret: String,
        postTransfer: suspend (PeerSession) -> Unit
    ) {
        runVerified(
            session = session,
            sessionId = sessionId,
            secret = secret,
            role = "new"
        ) { verifiedSession ->

            dataTransfer.receive(
                session = verifiedSession,
                sessionId = sessionId
            )

            // データ保存後も認証済み接続を利用する
            postTransfer(verifiedSession)
        }
    }

    /**
     * 新端末：正式移行用のデータ受信。
     *
     * 相互認証後、受信データを暗号化して一時保存する。
     *
     * この段階ではRoomデータを変更しない。
     * 正式identityへの切り替えも行わない。
     *
     * 一時保存成功後、同じ認証済みP2P接続で
     * 追加処理を実行する。
     */
    suspend fun receiveToStagingWithPostTransfer(
        session: PeerSession,
        sessionId: String,
        secret: String,
        staging: MigrationDataStaging,
        postTransfer: suspend (PeerSession) -> Unit
    ) {
        runVerified(
            session = session,
            sessionId = sessionId,
            secret = secret,
            role = "new"
        ) { verifiedSession ->

            // SHA-256検証後、暗号化して一時保存
            dataTransfer.receiveToStaging(
                session = verifiedSession,
                sessionId = sessionId,
                staging = staging
            )

            // 一時保存成功後も認証済み接続を利用する
            postTransfer(verifiedSession)
        }
    }

    /**
     * 開発用：旧端末からテスト文字列だけを送信する。
     *
     * データベースへのアクセスや端末登録は行わない。
     */
    suspend fun sendTestPayload(
        session: PeerSession,
        sessionId: String,
        secret: String
    ) {
        runVerified(
            session = session,
            sessionId = sessionId,
            secret = secret,
            role = "old"
        ) { verifiedSession ->

            check(
                verifiedSession.send("MIGRATION_TRANSFER_TEST")
            ) {
                "テストデータの送信に失敗しました"
            }

            // 新端末から受信確認が返るまで待つ
            val response = withTimeout(10_000L) {
                verifiedSession.incoming.first()
            }

            check(response == "MIGRATION_TRANSFER_ACK") {
                "テストデータの受信確認が不正です"
            }
        }
    }

    /**
     * 開発用：新端末でテスト文字列だけを受信する。
     *
     * データベースへの保存や端末登録は行わない。
     */
    suspend fun receiveTestPayload(
        session: PeerSession,
        sessionId: String,
        secret: String
    ) {
        runVerified(
            session = session,
            sessionId = sessionId,
            secret = secret,
            role = "new"
        ) { verifiedSession ->

            val received = withTimeout(10_000L) {
                verifiedSession.incoming.first()
            }

            check(received == "MIGRATION_TRANSFER_TEST") {
                "受信したテストデータが一致しません"
            }

            // 旧端末へ受信確認を返す
            check(
                verifiedSession.send("MIGRATION_TRANSFER_ACK")
            ) {
                "テストデータの受信確認を送信できません"
            }
        }
    }

    private suspend fun runVerified(
        session: PeerSession,
        sessionId: String,
        secret: String,
        role: String,
        transfer: suspend (PeerSession) -> Unit
    ) = coroutineScope {

        check(session.state.value is PeerState.Open) {
            "P2P接続が確立されていません"
        }

        val messages = Channel<String>(64)

        val collector = launch(
            start = CoroutineStart.UNDISPATCHED
        ) {
            session.incoming.collect { text ->
                messages.send(text)
            }
        }

        val bufferedSession = object : PeerSession {

            override val peerDeviceId: String =
                session.peerDeviceId

            override val state: StateFlow<PeerState> =
                session.state

            override val incoming =
                messages.receiveAsFlow()

            override fun send(text: String): Boolean =
                session.send(text)

            override fun close() {
                session.close()
            }
        }

        try {
            // 最初に相互認証する
            authenticator.authenticate(
                session = bufferedSession,
                sessionId = sessionId,
                secret = secret,
                role = role
            )

            // 認証成功後だけデータ転送
            transfer(bufferedSession)

        } catch (e: Exception) {

            session.close()
            throw e

        } finally {
            collector.cancelAndJoin()
            messages.close()
        }
    }
}