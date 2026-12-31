package com.p2pchat.app.di

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import com.p2pchat.app.data.contact.ContactRepository
import com.p2pchat.app.data.contact.OfflineContactRepository
import com.p2pchat.app.data.crypto.AesGcmMessageCipher
import com.p2pchat.app.data.crypto.AesGcmTokenCipher
import com.p2pchat.app.data.crypto.AndroidKeystoreAesKey
import com.p2pchat.app.data.crypto.AndroidKeystoreDeviceKeyStore
import com.p2pchat.app.data.crypto.DeviceKeyStore
import com.p2pchat.app.data.crypto.EcdhSharedSecretProvider
import com.p2pchat.app.data.crypto.MessageCipher
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.message.ChatMessageSender
import com.p2pchat.app.data.message.DefaultOutgoingMessageTracker
import com.p2pchat.app.data.message.IncomingMessageHandler
import com.p2pchat.app.data.message.OutgoingMessageTracker
import com.p2pchat.app.data.message.P2PChatMessageSender
import com.p2pchat.app.data.message.MessageRepository
import com.p2pchat.app.data.message.RoomMessageRepository
import com.p2pchat.app.data.message.ReadReceiptSender
import com.p2pchat.app.data.message.ReadStateRepository
import com.p2pchat.app.data.message.RoomReadStateRepository
import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DefaultDeviceRepository
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.OkHttpApiClient
import com.p2pchat.app.data.network.OkHttpWebSocketClient
import com.p2pchat.app.data.network.WebSocketClient
import com.p2pchat.app.data.peer.ConnectionRequestManager
import com.p2pchat.app.data.peer.DefaultConnectionRequestManager
import com.p2pchat.app.data.peer.DefaultPeerConnector
import com.p2pchat.app.data.peer.DefaultPeerReconnector
import com.p2pchat.app.data.peer.PeerConnector
import com.p2pchat.app.data.peer.PeerReconnector
import com.p2pchat.app.data.peer.WebRtcPeerConnectionFactory
import com.p2pchat.app.data.settings.DataStoreServerSettingsRepository
import com.p2pchat.app.data.settings.ServerSettingsRepository
import com.p2pchat.app.data.signaling.ConnectivityNetworkMonitor
import com.p2pchat.app.data.signaling.DefaultSignalingClient
import com.p2pchat.app.data.signaling.NetworkMonitor
import com.p2pchat.app.data.signaling.SignalingClient
import com.p2pchat.app.data.signaling.SignalingState
import com.p2pchat.app.data.settings.AppPreferencesRepository
import com.p2pchat.app.data.settings.DataStoreAppPreferencesRepository
import com.p2pchat.app.data.migration.MigrationRepository
import com.p2pchat.app.data.migration.MigrationDataStore
import com.p2pchat.app.data.migration.MigrationDataStaging
import com.p2pchat.app.data.migration.MigrationStateStore
import com.p2pchat.app.data.migration.MigrationOfferRouter
import com.p2pchat.app.data.migration.MigrationSessionCoordinator
import com.p2pchat.app.data.migration.MigrationPeerConnection
import com.p2pchat.app.data.migration.MigrationDataTransfer
import com.p2pchat.app.data.migration.MigrationTransferManager
import com.p2pchat.app.data.migration.MigrationVerifiedTransfer
import com.p2pchat.app.data.migration.MigrationPeerAuthenticator
import com.p2pchat.app.data.migration.MigrationFlowCoordinator
import com.p2pchat.app.data.migration.MigrationRegistrationExchange
import com.p2pchat.app.data.migration.MigrationRecoveryCoordinator
import com.p2pchat.app.data.migration.MigrationRecoveryStartup
import com.p2pchat.app.ui.migration.MigrationRecoveryNoticeProvider
import com.p2pchat.app.data.migration.MigrationCompletionStep
import com.p2pchat.app.data.migration.MigrationPendingAbortStore
import com.p2pchat.app.data.migration.MigrationPendingAbortRecovery
import com.p2pchat.app.data.migration.MigrationIdentityStaging
import com.p2pchat.app.data.migration.MigrationStagedDeviceActivation
import com.p2pchat.app.data.migration.MigrationLocalCommitStateStore
import com.p2pchat.app.data.migration.MigrationLocalCommitCoordinator
import com.p2pchat.app.data.migration.MigrationLocalCommitVerifier
import com.p2pchat.app.data.migration.MigrationCleanupCoordinator
import com.p2pchat.app.data.migration.MigrationCleanupProgressStore
import com.p2pchat.app.notification.ActiveChatTracker
import com.p2pchat.app.notification.AndroidMessageNotifier
import com.p2pchat.app.notification.AppForegroundState
import com.p2pchat.app.notification.DefaultActiveChatTracker
import com.p2pchat.app.notification.IncomingMessageNotifier
import com.p2pchat.app.service.AndroidForegroundServiceLauncher
import com.p2pchat.app.service.BackgroundConnectionController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 手動DIの入れ物。
 *
 * アプリで使用する各部品を生成し、依存関係を接続する。
 */
class AppContainer(context: Context) {

    /** 端末内のDB。 */
    val database: AppDatabase by lazy {
        AppDatabase.create(context)
    }

    /** Room DBを使用する連絡先リポジトリ。 */
    val contactRepository: ContactRepository by lazy {
        OfflineContactRepository(database.contactDao())
    }

    /** Room DBを使用するメッセージリポジトリ。 */
    val messageRepository: MessageRepository by lazy {
        RoomMessageRepository(database.messageDao())
    }

    /** 相手ごとの既読位置。 */
    val readStateRepository: ReadStateRepository by lazy {
        RoomReadStateRepository(database.readStateDao())
    }

    /** 送信メッセージの状態管理。 */
    val outgoingMessageTracker: OutgoingMessageTracker by lazy {
        DefaultOutgoingMessageTracker(
            messageRepository,
            appScope
        )
    }

    /**
     * チャット画面の送信処理。
     *
     * 認証拒否中は送信・再送を開始しない。
     */
    val chatMessageSender: ChatMessageSender by lazy {
        P2PChatMessageSender(
            contactRepository,
            peerConnector,
            messageCipher,
            outgoingMessageTracker,
            messageRepository,
            isUnauthorized = {
                signalingClient.state.value is
                        SignalingState.Unauthorized
            }
        )
    }

    /** PeerSessionからのメッセージ受信処理。 */
    val incomingMessageHandler: IncomingMessageHandler by lazy {
        IncomingMessageHandler(
            peerConnector,
            contactRepository,
            messageRepository,
            messageCipher,
            outgoingMessageTracker,
            appScope
        )
    }

    /** 既読位置を相手へ通知する。 */
    val readReceiptSender: ReadReceiptSender by lazy {
        ReadReceiptSender(
            peerConnector,
            messageRepository,
            readStateRepository,
            appScope
        )
    }

    /** シグナリングサーバー設定。 */
    val serverSettingsRepository: ServerSettingsRepository by lazy {
        DataStoreServerSettingsRepository(
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(
                    "server_settings"
                )
            }
        )
    }

    /** HTTPとWebSocketで共有するOkHttp。 */
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** シグナリングサーバーのHTTP API。 */
    val apiClient: ApiClient by lazy {
        OkHttpApiClient(okHttpClient)
    }

    /** WebSocket接続。 */
    val webSocketClient: WebSocketClient by lazy {
        OkHttpWebSocketClient(
            okHttpClient.newBuilder()
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        )
    }

    /** アプリ全体で使用するCoroutineScope。 */
    val appScope = CoroutineScope(SupervisorJob())

    private val networkMonitor: NetworkMonitor by lazy {
        ConnectivityNetworkMonitor(context, appScope)
    }

    /** シグナリングサーバーとの接続。 */
    val signalingClient: SignalingClient by lazy {
        DefaultSignalingClient(
            webSocketClient = webSocketClient,
            deviceRepository = deviceRepository,
            serverSettingsRepository = serverSettingsRepository,
            networkMonitor = networkMonitor,
            scope = appScope
        )
    }

    /** 機種変更offerと通常接続申請の振り分け。 */
    val migrationOfferRouter: MigrationOfferRouter by lazy {
        MigrationOfferRouter(
            peerConnector = { peerConnector },
            fallbackHandler = connectionRequestManager
        )
    }

    /** P2P接続。 */
    val peerConnector: PeerConnector by lazy {
        DefaultPeerConnector(
            signaling = signalingClient,
            contactRepository = contactRepository,
            factory = WebRtcPeerConnectionFactory(context),
            scope = appScope,
            unknownOfferHandler = migrationOfferRouter
        )
    }

    /** 連絡先にいない相手からの接続申請。 */
    val connectionRequestManager: ConnectionRequestManager by lazy {
        DefaultConnectionRequestManager(
            signaling = signalingClient,
            apiClient = apiClient,
            serverSettingsRepository = serverSettingsRepository,
            contactRepository = contactRepository,
            peerConnector = { peerConnector },
            scope = appScope
        )
    }

    /** チャット画面表示中のP2P再接続。 */
    val peerReconnector: PeerReconnector by lazy {
        DefaultPeerReconnector(
            peerConnector,
            signalingClient,
            networkMonitor
        )
    }

    // =====================================================
    // Cleanup状態による鍵生成・再登録の制御
    // =====================================================

    /**
     * 新規端末登録を許可するか判定する。
     *
     * Cleanup進行状態とCleanupTokenの両方が
     * 存在しない場合だけ許可する。
     *
     * 読み取り失敗時は拒否する。
     */
    private suspend fun isDeviceRegistrationAllowed(): Boolean {

        return try {
            val progress =
                migrationCleanupProgressStore.progress.first()

            if (progress != null) {
                return false
            }

            val cleanupSession =
                deviceIdentityStore.cleanupSession.first()

            cleanupSession == null

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 同期的なKeystore APIから使用する許可判定。
     *
     * 鍵が存在しない場合だけ呼び出される。
     *
     * 最大3秒で判定を打ち切る。
     *
     * タイムアウト・読み取り失敗時は生成を拒否する。
     */
    private fun isNewKeyGenerationAllowed(): Boolean {

        return try {
            runBlocking(Dispatchers.IO) {
                withTimeout(3_000L) {
                    isDeviceRegistrationAllowed()
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Android Keystoreの正式端末鍵。
     *
     * Cleanup中・完了後は新規生成を拒否する。
     *
     * 同じインスタンスをCleanup削除処理でも使用する。
     */
    private val androidDeviceKeyStore:
            AndroidKeystoreDeviceKeyStore by lazy {

        AndroidKeystoreDeviceKeyStore(
            canGenerateKey = {
                isNewKeyGenerationAllowed()
            }
        )
    }

    /** 通常の端末鍵インターフェース。 */
    val deviceKeyStore: DeviceKeyStore
        get() = androidDeviceKeyStore

    /** メッセージの暗号化・復号。 */
    val messageCipher: MessageCipher by lazy {
        AesGcmMessageCipher(
            EcdhSharedSecretProvider(deviceKeyStore::privateKey)
        )
    }

    /**
     * 正式identityの保存先。
     *
     * CleanupTokenは独立したキーで保持する。
     */
    private val deviceIdentityStore: DataStoreDeviceIdentityStore by lazy {
        val aesKey = AndroidKeystoreAesKey()

        DataStoreDeviceIdentityStore(
            dataStore = PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(
                    DataStoreDeviceIdentityStore.FILE_NAME
                )
            },
            cipher = AesGcmTokenCipher(aesKey::getOrCreate)
        )
    }

    /** 機種変更中の仮認証情報。 */
    val migrationIdentityStaging: MigrationIdentityStaging by lazy {
        deviceIdentityStore
    }

    /** 仮保存した新端末の認証情報で有効化・認証確認する。 */
    val migrationStagedDeviceActivation:
            MigrationStagedDeviceActivation by lazy {

        MigrationStagedDeviceActivation(
            staging = migrationIdentityStaging,
            apiClient = apiClient,
            serverSettingsRepository = serverSettingsRepository
        )
    }

    /** 端末の登録情報。 */
    val deviceRepository: DeviceRepository by lazy {
        DefaultDeviceRepository(
            keyStore = deviceKeyStore,
            apiClient = apiClient,
            identityStore = deviceIdentityStore,
            canRegisterDevice = {
                isDeviceRegistrationAllowed()
            }
        )
    }

    /** 機種変更用のセッション作成・認証処理。 */
    val migrationRepository: MigrationRepository by lazy {
        MigrationRepository(
            apiClient = apiClient,
            deviceRepository = deviceRepository,
            serverSettingsRepository = serverSettingsRepository,
            cleanupSession = deviceIdentityStore.cleanupSession,
            markCleanupVerified =
                deviceIdentityStore::markCleanupVerified
        )
    }

    // =====================================================
    // Cleanup進行管理
    // =====================================================

    /**
     * Cleanup進行状態の永続保存。
     *
     * 専用DataStoreを使用する。
     */
    val migrationCleanupProgressStore:
            MigrationCleanupProgressStore by lazy {

        MigrationCleanupProgressStore(
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(
                    MigrationCleanupProgressStore.FILE_NAME
                )
            }
        )
    }

    /**
     * 旧端末Cleanupの安全判定と進行管理。
     *
     * 本番削除コールバックを接続する。
     *
     * ただし、このインスタンスの生成だけでは
     * Room・秘密鍵・identityを削除しない。
     *
     * 削除処理の実行にはCoordinator側の
     * 安全判定と明示確認が必要。
     *
     * アプリ起動時の自動Cleanupは禁止。
     */
    val migrationCleanupCoordinator:
            MigrationCleanupCoordinator by lazy {

        MigrationCleanupCoordinator(
            cleanupSession = deviceIdentityStore.cleanupSession,

            cleanupVerifiedState =
                deviceIdentityStore.cleanupVerifiedState,

            officialIdentity = deviceRepository.identity,

            /*
             * サーバーで正式移行完了を確認する。
             *
             * CleanupTokenを使用する。
             */
            checkMigrationCompleted = {
                migrationRepository.checkSavedMigrationCleanup()
            },

            /*
             * Cleanup進行状態の保存先。
             */
            progressStore = migrationCleanupProgressStore,

            /*
             * 旧端末のRoomデータ削除。
             *
             * Coordinatorの安全判定成功後だけ実行される。
             *
             * Room内の連絡先・履歴・既読状態を対象とする。
             */
            clearRoomData = {
                migrationDataStore.clearOldDeviceRoomData()
            },

            /*
             * 正式Keystore秘密鍵の削除。
             *
             * ROOM_CLEARED保存後だけ実行される。
             *
             * 同じ鍵の再削除は安全に処理できる。
             */
            deleteDeviceKey = {
                androidDeviceKeyStore.deleteExistingKeyForCleanup()
                Unit
            },

            /*
             * 正式秘密鍵の存在確認。
             *
             * 新しい鍵は生成しない。
             */
            deviceKeyExists = {
                androidDeviceKeyStore.hasExistingKey()
            },

            /*
             * 正式identityの削除。
             *
             * 旧端末IDを指定し、DataStoreの
             * 同一トランザクション内で照合する。
             *
             * CleanupTokenは削除しない。
             */
            clearOfficialIdentity = { oldDeviceId ->
                deviceIdentityStore.clearOfficialIdentityForCleanup(
                    expectedOldDeviceId = oldDeviceId
                )
            }
        )
    }

    // =====================================================
    // 機種変更セッション・データ転送
    // =====================================================

    /** 旧端末の移行セッション管理。 */
    val migrationSessionCoordinator:
            MigrationSessionCoordinator by lazy {

        MigrationSessionCoordinator(
            repository = migrationRepository,
            offerRouter = migrationOfferRouter,
            scope = appScope,
            saveCleanupSession =
                deviceIdentityStore::saveCleanupSession
        )
    }

    /** 新端末から旧端末への移行用WebRTC接続。 */
    val migrationPeerConnection: MigrationPeerConnection by lazy {
        MigrationPeerConnection(
            repository = migrationRepository,
            serverSettingsRepository = serverSettingsRepository,
            webSocketClient = webSocketClient,
            contactRepository = contactRepository,
            rtcFactory = WebRtcPeerConnectionFactory(context),
            scope = appScope
        )
    }

    /** 機種変更用データの読み出し・保存。 */
    val migrationDataStore: MigrationDataStore by lazy {
        MigrationDataStore(database)
    }

    /** 機種変更データを暗号化して一時保存する。 */
    val migrationDataStaging: MigrationDataStaging by lazy {
        MigrationDataStaging(context.applicationContext)
    }

    /** 機種変更の進行状態。 */
    val migrationStateStore: MigrationStateStore by lazy {
        MigrationStateStore(
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(
                    MigrationStateStore.FILE_NAME
                )
            }
        )
    }

    /** Room置換とidentity切り替えの進行状態。 */
    val migrationLocalCommitStateStore:
            MigrationLocalCommitStateStore by lazy {

        MigrationLocalCommitStateStore(
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(
                    MigrationLocalCommitStateStore.FILE_NAME
                )
            }
        )
    }

    /** ローカル確定状態の確認。 */
    val migrationLocalCommitVerifier:
            MigrationLocalCommitVerifier by lazy {

        MigrationLocalCommitVerifier(
            commitStateStore = migrationLocalCommitStateStore,
            officialIdentity = deviceRepository.identity
        )
    }

    /** 機種変更の中止要求を永続保存する。 */
    val migrationPendingAbortStore:
            MigrationPendingAbortStore by lazy {

        MigrationPendingAbortStore(
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(
                    MigrationPendingAbortStore.FILE_NAME
                )
            }
        )
    }

    /** 通信失敗後の中止要求を再試行する。 */
    val migrationPendingAbortRecovery:
            MigrationPendingAbortRecovery by lazy {

        MigrationPendingAbortRecovery(
            abortStore = migrationPendingAbortStore,
            migrationRepository = migrationRepository
        )
    }

    /** 機種変更用データ転送。 */
    val migrationDataTransfer: MigrationDataTransfer by lazy {
        MigrationDataTransfer(
            dataStore = migrationDataStore,
            transferManager = MigrationTransferManager()
        )
    }

    /** 相互認証後の正式データ転送。 */
    val migrationVerifiedTransfer: MigrationVerifiedTransfer by lazy {
        MigrationVerifiedTransfer(
            authenticator = MigrationPeerAuthenticator(),
            dataTransfer = migrationDataTransfer
        )
    }

    /** 正式登録情報のP2P交換。 */
    val migrationRegistrationExchange:
            MigrationRegistrationExchange by lazy {

        MigrationRegistrationExchange(
            migrationRepository = migrationRepository,
            deviceRepository = deviceRepository,
            migrationStateStore = migrationStateStore,
            pendingAbortRecovery = migrationPendingAbortRecovery,
            identityStaging = migrationIdentityStaging,
            stagedDeviceActivation = migrationStagedDeviceActivation
        )
    }

    /** Room置換と正式identity切り替え。 */
    val migrationLocalCommitCoordinator:
            MigrationLocalCommitCoordinator by lazy {

        MigrationLocalCommitCoordinator(
            dataStaging = migrationDataStaging,
            dataStore = migrationDataStore,
            identityStaging = migrationIdentityStaging,
            officialIdentity = deviceRepository.identity,
            migrationStateStore = migrationStateStore,
            commitStateStore = migrationLocalCommitStateStore,
            stagedDeviceActivation = migrationStagedDeviceActivation,

            verifyOfficialIdentity = { identity ->

                val server =
                    serverSettingsRepository.settings.first()

                if (server == null) {
                    Result.failure(
                        IllegalStateException(
                            "サーバーが設定されていません"
                        )
                    )
                } else {
                    apiClient.verifyDevice(
                        server = server,
                        token = identity.token
                    )
                }
            }
        )
    }

    /** 機種変更全体の進行管理。 */
    val migrationFlowCoordinator: MigrationFlowCoordinator by lazy {
        MigrationFlowCoordinator(
            sessionCoordinator = migrationSessionCoordinator,
            peerConnector = peerConnector,
            migrationPeerConnection = migrationPeerConnection,
            verifiedTransfer = migrationVerifiedTransfer,
            registrationExchange = migrationRegistrationExchange,
            migrationStateStore = migrationStateStore,
            completionStep = migrationCompletionStep,
            dataStaging = migrationDataStaging,
            localCommitCoordinator = migrationLocalCommitCoordinator
        )
    }

    /** アプリ再起動後の機種変更状態を確認する。 */
    val migrationRecoveryCoordinator:
            MigrationRecoveryCoordinator by lazy {

        MigrationRecoveryCoordinator(
            stateStore = migrationStateStore,
            identity = deviceRepository.identity,
            verifyDevice = migrationRepository::verifyNewDevice,
            activatePendingDevice =
                migrationRepository::activatePendingNewDevice,
            identityStaging = migrationIdentityStaging,
            stagedDeviceActivation = migrationStagedDeviceActivation,
            completionStep = migrationCompletionStep
        )
    }

    /** アプリ起動時の機種変更復旧確認。 */
    val migrationRecoveryStartup: MigrationRecoveryStartup by lazy {
        MigrationRecoveryStartup(
            inspect = migrationRecoveryCoordinator::inspect
        )
    }

    /** 新端末で移行完了条件を確認する。 */
    val migrationCompletionStep: MigrationCompletionStep by lazy {
        MigrationCompletionStep(
            migrationState = migrationStateStore.state,
            completeMigration = migrationRepository::completeMigration,
            saveState = migrationStateStore::save,
            isLocalCommitComplete =
                migrationLocalCommitVerifier::isComplete
        )
    }

    /** 機種変更の復旧案内。 */
    val migrationRecoveryNoticeProvider:
            MigrationRecoveryNoticeProvider by lazy {

        MigrationRecoveryNoticeProvider(
            recoveryState = migrationRecoveryStartup.state
        )
    }

    // =====================================================
    // 背面での通信と通知
    // =====================================================

    /** アプリの動作設定。 */
    val appPreferencesRepository: AppPreferencesRepository by lazy {
        DataStoreAppPreferencesRepository(
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(
                    DataStoreAppPreferencesRepository.FILE_NAME
                )
            }
        )
    }

    /** アプリが前面にあるか。 */
    val appForegroundState = AppForegroundState()

    /** 現在開いているチャット。 */
    val activeChatTracker: ActiveChatTracker =
        DefaultActiveChatTracker()

    /** 背面通信とフォアグラウンドサービス。 */
    val backgroundConnectionController:
            BackgroundConnectionController by lazy {

        BackgroundConnectionController(
            preferences = appPreferencesRepository,
            signaling = signalingClient,
            launcher = AndroidForegroundServiceLauncher(context),
            scope = appScope
        )
    }

    /** メッセージ受信通知。 */
    val incomingMessageNotifier:
            IncomingMessageNotifier by lazy {

        IncomingMessageNotifier(
            received = incomingMessageHandler.receivedMessages,
            contactRepository = contactRepository,
            appForeground = appForegroundState,
            activeChat = activeChatTracker,
            notifier = AndroidMessageNotifier(context),
            scope = appScope
        )
    }
}