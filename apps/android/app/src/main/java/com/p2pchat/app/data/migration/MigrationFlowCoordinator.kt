package com.p2pchat.app.data.migration

import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.peer.PeerConnector
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class MigrationFlowCoordinator(
    private val sessionCoordinator: MigrationSessionCoordinator,
    private val peerConnector: PeerConnector,
    private val migrationPeerConnection: MigrationPeerConnection,
    private val verifiedTransfer: MigrationVerifiedTransfer,
    private val registrationExchange: MigrationRegistrationExchange,
    private val migrationStateStore: MigrationStateStore,
    private val completionStep: MigrationCompletionStep,
    private val dataStaging: MigrationDataStaging,
    private val localCommitCoordinator: MigrationLocalCommitCoordinator
) {

    // 旧端末：移行セッションを開始
    suspend fun startOldDeviceMigration(): MigrationSessionInfo {
        return sessionCoordinator.startMigration().getOrThrow()
    }

    // 旧端末：新端末の接続を待ってデータを送信
    suspend fun sendFromOldDevice(
        sessionInfo: MigrationSessionInfo
    ) {
        val peerId = "migration:${sessionInfo.sessionId}"

        try {
            // 新端末からの接続を待つ
            val session = withTimeout(90_000L) {
                peerConnector.sessions.first {
                    it[peerId] != null
                }.getValue(peerId)
            }

            // DataChannelのOpenを待つ
            val state = withTimeout(65_000L) {
                session.state.first {
                    it is PeerState.Open ||
                            it is PeerState.Failed ||
                            it is PeerState.Disconnected
                }
            }

            check(state is PeerState.Open) {
                "旧端末側のP2P接続に失敗しました: $state"
            }

            // 相互認証してからデータ送信
            // データ送信後も同じ認証済み接続を利用する
            verifiedTransfer.sendWithPostTransfer(
                session = session,
                sessionId = sessionInfo.sessionId,
                secret = sessionInfo.secret
            ) { verifiedSession ->

                // 新端末から登録情報を受信し、正式登録と承認を行う
                registrationExchange.registerFromOldDevice(
                    session = verifiedSession,
                    sessionId = sessionInfo.sessionId
                )
            }

        } finally {
            peerConnector.disconnect(peerId)
            sessionCoordinator.stopMigration()
        }
    }

    // 新端末：旧端末に接続してデータを受信
    suspend fun receiveOnNewDevice(
        sessionId: String,
        secret: String,
        deviceName: String
    ) {
        try {
            val session = migrationPeerConnection.connect(
                sessionId = sessionId,
                secret = secret
            )

            // 相互認証してからデータ受信
            // SHA-256検証済みデータを暗号化して一時保存する
            // この段階では正式Roomを変更しない
            //
            // 一時保存成功後も同じ認証済み接続を利用する
            verifiedTransfer.receiveToStagingWithPostTransfer(
                session = session,
                sessionId = sessionId,
                secret = secret,
                staging = dataStaging
            ) { verifiedSession ->

                // 暗号化一時保存成功後に移行状態を記録する
                val dataSavedStep = MigrationDataSavedStep(
                    migrationStateStore::save
                )

                dataSavedStep.execute(sessionId) {

                    // 新端末の公開鍵を送り、
                    // 認証情報を仮保存してactive化・認証確認する
                    //
                    // 正式identityへの切り替えは行わない
                    registrationExchange.registerOnNewDevice(
                        session = verifiedSession,
                        sessionId = sessionId,
                        deviceName = deviceName
                    )
                }
            }

        } finally {
            migrationPeerConnection.disconnect()
        }
    }

    /**
     * 新端末：暗号化一時保存を使うデータ受信。
     *
     * 相互認証後にデータを受信し、
     * SHA-256検証済みデータを暗号化して一時保存する。
     *
     * この処理では以下を行わない。
     *
     * ・正式なRoomデータの変更
     * ・端末認証情報の変更
     * ・pending端末の有効化
     * ・移行完了状態への変更
     * ・旧端末の失効
     *
     * 正式登録処理との統合は別の段階で行う。
     */
    suspend fun receiveToStagingOnNewDevice(
        sessionId: String,
        secret: String,
        staging: MigrationDataStaging
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        require(secret.isNotBlank()) {
            "移行用secretがありません"
        }

        try {
            // 旧端末へ接続
            val session = migrationPeerConnection.connect(
                sessionId = sessionId,
                secret = secret
            )

            // 相互認証・データ受信・SHA-256検証・暗号化一時保存
            verifiedTransfer.receiveToStagingWithPostTransfer(
                session = session,
                sessionId = sessionId,
                secret = secret,
                staging = staging
            ) {
                // この段階では正式登録を行わない。
                // データの一時保存成功だけを確認する。
            }

        } finally {
            migrationPeerConnection.disconnect()
        }
    }

    /**
     * 新端末：ローカルデータと正式identityを確定する。
     *
     * 暗号化一時保存データを正式Roomへ反映し、
     * 仮保存identityを正式identityへ切り替える。
     *
     * 実行条件や途中終了からの再開処理は
     * MigrationLocalCommitCoordinatorに委譲する。
     *
     * このメソッドは自動実行しない。
     * 呼び出し元による明示的な操作が必要。
     *
     * サーバー移行完了APIは呼び出さない。
     * 旧端末の失効や一時保存データの削除も行わない。
     */
    suspend fun commitLocalMigration(
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> {

        return localCommitCoordinator.execute(
            sessionId = sessionId,
            newDeviceId = newDeviceId
        )
    }

    // 新端末：正式認証後に移行完了を明示的に確定する
    suspend fun completeOnNewDevice(
        sessionId: String,
        newDeviceId: String,
        newDeviceToken: String
    ): Result<Unit> {

        return completionStep.execute(
            sessionId = sessionId,
            newDeviceId = newDeviceId,
            newDeviceToken = newDeviceToken
        )
    }

    // 旧端末：移行をキャンセル
    fun cancelOldDeviceMigration() {
        sessionCoordinator.stopMigration()
    }

    /**
     * 開発用：旧端末でP2P接続だけを確認する。
     *
     * 新しく受け入れたセッションを直接監視する。
     * データ転送や端末登録は行わない。
     */
    suspend fun testOldDeviceConnection(
        sessionInfo: MigrationSessionInfo
    ) {
        val peerId = "migration:${sessionInfo.sessionId}"

        try {
            // 新端末から新しく受け入れたセッションを待つ
            val session = withTimeout(90_000L) {
                peerConnector.acceptedSessions.first {
                    it.peerDeviceId == peerId
                }
            }

            // 開発用：取得時点の状態を記録
            val initialState = session.state.value
            val observedStates = mutableListOf<String>()

            // DataChannelのOpenを待つ
            val state = withTimeout(65_000L) {
                session.state.first { current ->
                    observedStates += when (current) {
                        is PeerState.Open -> "Open"
                        is PeerState.Failed -> "Failed"
                        is PeerState.Disconnected -> "Disconnected"
                        else -> "Connecting"
                    }

                    current is PeerState.Open ||
                            current is PeerState.Failed ||
                            current is PeerState.Disconnected
                }
            }

            // 開発用：セッションが置き換わったか確認
            val currentSession = peerConnector.sessions.value[peerId]
            val sessionReplaced = currentSession !== session

            check(state is PeerState.Open) {
                "旧端末側のP2P接続に失敗しました。" +
                        "\n初期状態: ${initialState.javaClass.simpleName}" +
                        "\n観測状態: ${observedStates.joinToString(" → ")}" +
                        "\nセッション置換: $sessionReplaced"
            }

            // 接続確認のみ。データ転送は行わない。

        } finally {
            peerConnector.disconnect(peerId)
            sessionCoordinator.stopMigration()
        }
    }

    /**
     * 開発用：新端末からP2P接続だけを確認する。
     *
     * データ転送や端末登録は行わない。
     */
    suspend fun testNewDeviceConnection(
        sessionId: String,
        secret: String
    ) {
        try {
            // connect() 内でDataChannelのOpenまで待つ
            migrationPeerConnection.connect(
                sessionId = sessionId,
                secret = secret
            )

            // 開発用：旧端末がOpenを検出できるよう10秒間維持する
            delay(10_000L)

            // 接続確認のみ。データ転送は行わない。

        } finally {
            migrationPeerConnection.disconnect()
        }
    }

    /**
     * 開発用：旧端末で相互認証だけを確認する。
     *
     * データ転送・端末登録は行わない。
     */
    suspend fun testOldDeviceAuthentication(
        sessionInfo: MigrationSessionInfo
    ) {
        val peerId = "migration:${sessionInfo.sessionId}"

        try {
            val session = withTimeout(90_000L) {
                peerConnector.acceptedSessions.first {
                    it.peerDeviceId == peerId
                }
            }

            val state = withTimeout(65_000L) {
                session.state.first {
                    it is PeerState.Open ||
                            it is PeerState.Failed ||
                            it is PeerState.Disconnected
                }
            }

            check(state is PeerState.Open) {
                "旧端末側のP2P接続に失敗しました"
            }

            MigrationPeerAuthenticator().authenticate(
                session = session,
                sessionId = sessionInfo.sessionId,
                secret = sessionInfo.secret,
                role = "old"
            )

        } finally {
            peerConnector.disconnect(peerId)
            sessionCoordinator.stopMigration()
        }
    }

    /**
     * 開発用：新端末で相互認証だけを確認する。
     *
     * データ転送・端末登録は行わない。
     */
    suspend fun testNewDeviceAuthentication(
        sessionId: String,
        secret: String,
        onStageChanged: (String) -> Unit = {}
    ) {
        try {
            onStageChanged("P2P接続開始")

            val session = migrationPeerConnection.connect(
                sessionId = sessionId,
                secret = secret
            )

            onStageChanged("DataChannel Open成功")
            onStageChanged("相互認証開始")

            MigrationPeerAuthenticator().authenticate(
                session = session,
                sessionId = sessionId,
                secret = secret,
                role = "new"
            )

            onStageChanged("相互認証成功")

        } finally {
            migrationPeerConnection.disconnect()
        }
    }

    /**
     * 開発用：旧端末から認証済み接続でテストデータを送信する。
     *
     * データベースの読み出し・保存や端末登録は行わない。
     */
    suspend fun testOldDeviceTransfer(
        sessionInfo: MigrationSessionInfo
    ) {
        val peerId = "migration:${sessionInfo.sessionId}"

        try {
            val session = withTimeout(90_000L) {
                peerConnector.acceptedSessions.first {
                    it.peerDeviceId == peerId
                }
            }

            val state = withTimeout(65_000L) {
                session.state.first {
                    it is PeerState.Open ||
                            it is PeerState.Failed ||
                            it is PeerState.Disconnected
                }
            }

            check(state is PeerState.Open) {
                "旧端末側のP2P接続に失敗しました"
            }

            verifiedTransfer.sendTestPayload(
                session = session,
                sessionId = sessionInfo.sessionId,
                secret = sessionInfo.secret
            )

        } finally {
            peerConnector.disconnect(peerId)
            sessionCoordinator.stopMigration()
        }
    }

    /**
     * 開発用：新端末で認証済み接続からテストデータを受信する。
     *
     * データベースへの保存や端末登録は行わない。
     */
    suspend fun testNewDeviceTransfer(
        sessionId: String,
        secret: String
    ) {
        try {
            val session = migrationPeerConnection.connect(
                sessionId = sessionId,
                secret = secret
            )

            verifiedTransfer.receiveTestPayload(
                session = session,
                sessionId = sessionId,
                secret = secret
            )

        } finally {
            migrationPeerConnection.disconnect()
        }
    }

    /**
     * 開発用：旧端末からテスト専用Roomのデータを送信する。
     *
     * 通常のアプリDBにはアクセスしない。
     * 正式な端末登録・旧端末失効は行わない。
     */
    suspend fun testOldDeviceRealDataTransfer(
        sessionInfo: MigrationSessionInfo,
        helper: MigrationRealDataTransferTestHelper
    ) {
        val peerId = "migration:${sessionInfo.sessionId}"

        try {
            // 新端末から新しく受け入れたセッションを待つ
            val session = withTimeout(90_000L) {
                peerConnector.acceptedSessions.first {
                    it.peerDeviceId == peerId
                }
            }

            // DataChannelのOpenを待つ
            val state = withTimeout(65_000L) {
                session.state.first {
                    it is PeerState.Open ||
                            it is PeerState.Failed ||
                            it is PeerState.Disconnected
                }
            }

            check(state is PeerState.Open) {
                "旧端末側のP2P接続に失敗しました"
            }

            // テスト専用Roomからデータを取得し、認証後に送信
            helper.send(
                session = session,
                sessionId = sessionInfo.sessionId,
                secret = sessionInfo.secret
            )

            // 開発用テストのため、端末登録は行わない。

        } finally {
            peerConnector.disconnect(peerId)
            sessionCoordinator.stopMigration()
        }
    }

    /**
     * 開発用：新端末でテスト専用Roomにデータを保存する。
     *
     * 保存後に連絡先とメッセージの内容を検証する。
     * 正式な端末登録・旧端末失効は行わない。
     */
    suspend fun testNewDeviceRealDataTransfer(
        sessionId: String,
        secret: String,
        helper: MigrationRealDataTransferTestHelper
    ): MigrationData {
        try {
            // 旧端末へ接続し、DataChannelのOpenを待つ
            val session = migrationPeerConnection.connect(
                sessionId = sessionId,
                secret = secret
            )

            // 相互認証・受信・SHA-256検証・Room保存
            return helper.receive(
                session = session,
                sessionId = sessionId,
                secret = secret
            )

        } finally {
            migrationPeerConnection.disconnect()
        }
    }
}