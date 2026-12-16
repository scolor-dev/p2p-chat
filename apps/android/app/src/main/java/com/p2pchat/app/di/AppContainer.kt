package com.p2pchat.app.di

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import com.p2pchat.app.BuildConfig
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
import com.p2pchat.app.data.device.DeviceIdentityStore
import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.ice.DefaultIceServerProvider
import com.p2pchat.app.data.ice.IceServerProvider
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.OkHttpApiClient
import com.p2pchat.app.data.network.OkHttpWebSocketClient
import com.p2pchat.app.data.network.WebSocketClient
import com.p2pchat.app.data.peer.ConnectionRequestManager
import com.p2pchat.app.data.peer.DefaultConnectionRequestManager
import com.p2pchat.app.data.peer.DefaultPeerConnector
import com.p2pchat.app.data.peer.DefaultPeerReconnector
import com.p2pchat.app.data.peer.IceServerRefresher
import com.p2pchat.app.data.peer.PeerConnector
import com.p2pchat.app.data.peer.PeerReconnector
import com.p2pchat.app.data.peer.WebRtcPeerConnectionFactory
import com.p2pchat.app.data.settings.DataStoreServerSettingsRepository
import com.p2pchat.app.data.settings.ServerSettingsRepository
import com.p2pchat.app.data.signaling.ConnectivityNetworkMonitor
import com.p2pchat.app.data.signaling.DefaultSignalingClient
import com.p2pchat.app.data.signaling.NetworkMonitor
import com.p2pchat.app.data.signaling.SignalingClient
import com.p2pchat.app.data.settings.AppPreferencesRepository
import com.p2pchat.app.data.settings.DataStoreAppPreferencesRepository
import com.p2pchat.app.notification.ActiveChatTracker
import com.p2pchat.app.notification.AndroidMessageNotifier
import com.p2pchat.app.notification.AppForegroundState
import com.p2pchat.app.notification.DefaultActiveChatTracker
import com.p2pchat.app.notification.IncomingMessageNotifier
import com.p2pchat.app.service.AndroidForegroundServiceLauncher
import com.p2pchat.app.service.BackgroundConnectionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 手動 DI の入れ物。アプリで使う部品を、ここ 1 か所で作って持つ。
 *
 * 部品を増やすときは、プロパティを足してここで組み立てる。
 * 使う側（ViewModel）は、必要な部品だけをコンストラクターで受け取る。
 */
class AppContainer(context: Context) {
    /** 端末内の DB。 */
    val database: AppDatabase by lazy { AppDatabase.create(context) }

    /** Room DB を使用する連絡先リポジトリ。 */
    val contactRepository: ContactRepository by lazy {
        OfflineContactRepository(database.contactDao())
    }

    /** Room DB を使用するメッセージリポジトリ。#26 が使う。 */
    val messageRepository: MessageRepository by lazy { RoomMessageRepository(database.messageDao()) }

    /** 相手ごとの既読位置（未読ドットとチャットの既読化）。Room。 */
    val readStateRepository: ReadStateRepository by lazy { RoomReadStateRepository(database.readStateDao()) }

    /** 送信したメッセージの状態の更新口（送信開始・ack・失敗）。#28 がタイムアウトと再送を足す。 */
    val outgoingMessageTracker: OutgoingMessageTracker by lazy { DefaultOutgoingMessageTracker(messageRepository, appScope) }

    /** チャット画面の送信処理。P2P で暗号化して送る。 */
    val chatMessageSender: ChatMessageSender by lazy {
        P2PChatMessageSender(contactRepository, peerConnector, messageCipher, outgoingMessageTracker, messageRepository)
    }

    /** 全ての PeerSession からの受信（msg / ack）を処理する。[P2PChatApp] が起動時に start() する。 */
    val incomingMessageHandler: IncomingMessageHandler by lazy {
        IncomingMessageHandler(
            peerConnector, contactRepository, messageRepository, messageCipher, outgoingMessageTracker, appScope,
        )
    }

    /** 既読位置が進んだ分を、相手へ `read` で伝える。[P2PChatApp] が起動時に start() する。 */
    val readReceiptSender: ReadReceiptSender by lazy {
        ReadReceiptSender(peerConnector, messageRepository, readStateRepository, appScope)
    }

    /** 接続先のサーバー設定。DataStore は 1 つのファイルに 1 つだけ作る決まりなので、ここで持つ。 */
    val serverSettingsRepository: ServerSettingsRepository by lazy {
        DataStoreServerSettingsRepository(
            PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("server_settings") },
        )
    }

    /** HTTP と WebSocket で共有する OkHttp。接続の使い回しのため、アプリで 1 つにする。 */
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** signaling サーバーの HTTP API。 */
    val apiClient: ApiClient by lazy { OkHttpApiClient(okHttpClient) }

    /**
     * WebSocket の部品。[signalingClient] がこの上で動く。
     * 回線が黙って切れたことに気づけるように、こちらからも ping を送る（サーバーも約 20 秒ごとに送る）。
     */
    val webSocketClient: WebSocketClient by lazy {
        OkHttpWebSocketClient(okHttpClient.newBuilder().pingInterval(15, TimeUnit.SECONDS).build())
    }

    /** アプリが動いている間ずっと続く処理（シグナリングの接続、ネットワークの見張り）の置き場所。 */
    val appScope = CoroutineScope(SupervisorJob())

    private val networkMonitor: NetworkMonitor by lazy { ConnectivityNetworkMonitor(context, appScope) }

    /** シグナリングサーバーとの接続。前面にある間だけ動かす（[com.p2pchat.app.P2PChatApp] が start / stop する）。 */
    val signalingClient: SignalingClient by lazy {
        DefaultSignalingClient(
            webSocketClient = webSocketClient,
            deviceRepository = deviceRepository,
            serverSettingsRepository = serverSettingsRepository,
            networkMonitor = networkMonitor,
            scope = appScope,
        )
    }

    /** 相手との P2P 接続（WebRTC の DataChannel）。#26 / #27 / #29 が使う。[P2PChatApp] が起動時に start() する。 */
    val peerConnector: PeerConnector by lazy {
        val ice = iceServerProvider
        DefaultPeerConnector(
            signaling = signalingClient,
            contactRepository = contactRepository,
            factory = WebRtcPeerConnectionFactory(context) { ice.current },
            scope = appScope,
            unknownOfferHandler = connectionRequestManager,
            iceRefresher = object : IceServerRefresher {
                override suspend fun refreshIfStale() = ice.refreshIfStale()
                override fun millisUntilStale(): Long? = ice.millisUntilRefresh()
            },
        )
    }

    /**
     * WebRTC の ICE サーバー（STUN / TURN の一時認証情報）。#77。
     * 作った時点で start() し、シグナリングが ready になるたびに先読みする（[peerConnector] と一緒に作られる）。
     * 開いている接続は、認証情報が古くなる前に ICE 再起動して新しいものに切り替える。
     * 中継の強制は、debug ビルドで `-PforceTurnRelay=true` を付けたときだけ。
     */
    val iceServerProvider: IceServerProvider by lazy {
        DefaultIceServerProvider(
            apiClient = apiClient,
            deviceRepository = deviceRepository,
            serverSettingsRepository = serverSettingsRepository,
            signaling = signalingClient,
            scope = appScope,
            forceRelay = BuildConfig.FORCE_TURN_RELAY,
        ).also { it.start() }
    }

    /** 連絡先にいない相手からの接続の申請（確認ダイアログ）。#27。[peerConnector] に差し込む。 */
    val connectionRequestManager: ConnectionRequestManager by lazy {
        DefaultConnectionRequestManager(
            signaling = signalingClient,
            apiClient = apiClient,
            serverSettingsRepository = serverSettingsRepository,
            contactRepository = contactRepository,
            peerConnector = { peerConnector },
            scope = appScope,
        )
    }

    /** チャット画面を開いている間、相手との P2P 接続を保つ（#29）。 */
    val peerReconnector: PeerReconnector by lazy {
        DefaultPeerReconnector(peerConnector, signalingClient, networkMonitor)
    }

    /** この端末の鍵ペア（Keystore の P-256）。秘密鍵への参照は [messageCipher] が使う。 */
    val deviceKeyStore: DeviceKeyStore by lazy { AndroidKeystoreDeviceKeyStore() }

    /** メッセージ本文の暗号化・復号。相手ごとの共通鍵はメモリ上で使い回す。#26 が使う。 */
    val messageCipher: MessageCipher by lazy {
        AesGcmMessageCipher(EcdhSharedSecretProvider(deviceKeyStore::privateKey))
    }

    /** deviceId と token の保存先。token は Keystore の AES-GCM 鍵で暗号化して置く。 */
    private val deviceIdentityStore: DeviceIdentityStore by lazy {
        val aesKey = AndroidKeystoreAesKey()
        DataStoreDeviceIdentityStore(
            dataStore = PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(DataStoreDeviceIdentityStore.FILE_NAME)
            },
            cipher = AesGcmTokenCipher(aesKey::getOrCreate),
        )
    }

    /** 端末の身元（deviceId）と登録。#20、#23 は、ここから deviceId と token を読む。 */
    val deviceRepository: DeviceRepository by lazy {
        DefaultDeviceRepository(deviceKeyStore, apiClient, deviceIdentityStore)
    }

    // --- 背面での通信と通知（#61） ---

    /** アプリの動作の設定（背面でも通信するか、など）。 */
    val appPreferencesRepository: AppPreferencesRepository by lazy {
        DataStoreAppPreferencesRepository(
            PreferenceDataStoreFactory.create { context.preferencesDataStoreFile(DataStoreAppPreferencesRepository.FILE_NAME) },
        )
    }

    /** アプリ（プロセス）が前面にあるか。[com.p2pchat.app.P2PChatApp] が更新する。 */
    val appForegroundState = AppForegroundState()

    /** いまチャット画面を開いている相手。ChatViewModel が更新する。 */
    val activeChatTracker: ActiveChatTracker = DefaultActiveChatTracker()

    /** 前面・背面と設定から、シグナリングとフォアグラウンドサービスの開始・停止を決める。 */
    val backgroundConnectionController: BackgroundConnectionController by lazy {
        BackgroundConnectionController(
            preferences = appPreferencesRepository,
            signaling = signalingClient,
            launcher = AndroidForegroundServiceLauncher(context),
            scope = appScope,
        )
    }

    /** 受信したメッセージの通知。[com.p2pchat.app.P2PChatApp] が起動時に start() する。 */
    val incomingMessageNotifier: IncomingMessageNotifier by lazy {
        IncomingMessageNotifier(
            received = incomingMessageHandler.receivedMessages,
            contactRepository = contactRepository,
            appForeground = appForegroundState,
            activeChat = activeChatTracker,
            notifier = AndroidMessageNotifier(context),
            scope = appScope,
        )
    }
}
