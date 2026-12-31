package com.p2pchat.app.data.migration

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.db.ContactEntity
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * P2Pデータ転送と暗号化一時保存の統合テスト。
 *
 * FakePeerSession、インメモリRoom、
 * テスト専用フォルダを使用する。
 *
 * 実サーバー、正式Room、正式identityにはアクセスしない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationDataTransferStagingTest {

    private val sessionId = "transfer-staging-test"

    private lateinit var database: AppDatabase
    private lateinit var dataStore: MigrationDataStore
    private lateinit var staging: MigrationDataStaging
    private lateinit var transfer: MigrationDataTransfer
    private lateinit var testDirectory: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        // テスト専用インメモリRoom
        database = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        dataStore = MigrationDataStore(database)

        // テスト専用フォルダ
        testDirectory = File(
            context.filesDir,
            "migration_data_transfer_staging_test"
        )

        check(
            !testDirectory.exists() ||
                    testDirectory.deleteRecursively()
        )

        check(testDirectory.mkdirs())

        val testContext = object : ContextWrapper(context) {

            override fun getFilesDir(): File {
                return testDirectory
            }

            override fun getApplicationContext(): Context {
                return this
            }
        }

        staging = MigrationDataStaging(testContext)

        transfer = MigrationDataTransfer(
            dataStore = dataStore,
            transferManager = MigrationTransferManager()
        )
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) {
            database.close()
        }

        if (::testDirectory.isInitialized) {
            check(
                !testDirectory.exists() ||
                        testDirectory.deleteRecursively()
            )
        }
    }

    private fun sampleData() = MigrationData(
        contacts = listOf(
            MigrationContact(
                deviceId = "new-contact",
                name = "New Contact",
                publicKey = "new-public-key",
                createdAt = 2000L
            )
        ),
        messages = listOf(
            MigrationMessage(
                id = "new-message",
                deviceId = "new-contact",
                direction = "RECEIVED",
                body = "P2P migration test",
                status = "SENT",
                sentAt = 2000L
            )
        ),
        readStates = listOf(
            MigrationReadState(
                deviceId = "new-contact",
                readUpTo = 2000L
            )
        )
    )

    /**
     * テスト用のP2P接続。
     *
     * 送信したメッセージを相手のincomingへ渡す。
     * 実際のWebRTC接続は使用しない。
     */
    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        lateinit var remote: FakePeerSession

        private val messages = MutableSharedFlow<String>(
            extraBufferCapacity = 64
        )

        override val incoming: Flow<String> = messages

        private val mutableState = MutableStateFlow<PeerState>(
            PeerState.Open
        )

        override val state: StateFlow<PeerState> = mutableState

        override fun send(text: String): Boolean {
            if (state.value !is PeerState.Open) {
                return false
            }

            return remote.messages.tryEmit(text)
        }

        override fun close() {
            mutableState.value = PeerState.Disconnected
        }
    }

    private fun createPeerPair():
            Pair<FakePeerSession, FakePeerSession> {

        val oldDevice = FakePeerSession("new-device")
        val newDevice = FakePeerSession("old-device")

        oldDevice.remote = newDevice
        newDevice.remote = oldDevice

        return oldDevice to newDevice
    }

    /**
     * 既存のRoomデータを用意する。
     *
     * データ受信だけでは、このデータが
     * 削除されないことを確認する。
     */
    private suspend fun prepareExistingRoomData() {
        database.contactDao().upsert(
            ContactEntity(
                deviceId = "old-contact",
                name = "Old Contact",
                publicKey = "old-public-key",
                isVerified = true,
                createdAt = 1000L
            )
        )
    }

    /**
     * P2P受信後、暗号化一時保存に成功する。
     *
     * 最終ACKを含む送信処理が完了することを確認する。
     *
     * この段階ではRoomデータを変更しない。
     */
    @Test
    fun receivedDataIsSavedToStagingWithoutChangingRoom() = runBlocking {
        supervisorScope {

            prepareExistingRoomData()

            val original = sampleData()

            val (oldDevice, newDevice) = createPeerPair()

            val manager = MigrationTransferManager()

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                transfer.receiveToStaging(
                    session = newDevice,
                    sessionId = sessionId,
                    staging = staging
                )
            }

            try {
                val bytes = Json
                    .encodeToString(original)
                    .toByteArray(Charsets.UTF_8)

                // P2Pでデータを送信
                withTimeout(15_000L) {
                    manager.sendData(
                        session = oldDevice,
                        sessionId = sessionId,
                        data = bytes
                    )

                    receiving.await()
                }

                // 一時保存データが元データと一致
                val restored = staging.load(sessionId)

                assertEquals(original, restored)

                // 既存Roomデータは維持される
                assertNotNull(
                    database.contactDao()
                        .getByDeviceId("old-contact")
                )

                // 受信データはまだRoomに反映されない
                assertNull(
                    database.contactDao()
                        .getByDeviceId("new-contact")
                )

            } finally {
                receiving.cancelAndJoin()
            }
        }
    }

    /**
     * 別セッションのデータが保存されている場合、
     * 新しい受信データで上書きしない。
     *
     * 受信側の一時保存処理が失敗した場合、
     * 元の保存データとRoomデータを維持する。
     */
    @Test
    fun differentSessionCannotOverwriteStaging() = runBlocking {
        supervisorScope {

            prepareExistingRoomData()

            val original = sampleData()

            // 別セッションのデータを先に保存
            staging.stage(
                sessionId = "existing-session",
                data = original
            )

            val (oldDevice, newDevice) = createPeerPair()

            val manager = MigrationTransferManager()

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                transfer.receiveToStaging(
                    session = newDevice,
                    sessionId = sessionId,
                    staging = staging
                )
            }

            val bytes = Json
                .encodeToString(sampleData())
                .toByteArray(Charsets.UTF_8)

            val sending = async {
                manager.sendData(
                    session = oldDevice,
                    sessionId = sessionId,
                    data = bytes
                )
            }

            try {
                // 別セッションへの保存は拒否される
                val receiveResult = runCatching {
                    withTimeout(15_000L) {
                        receiving.await()
                    }
                }

                assertTrue(
                    "別セッションの保存が拒否されませんでした",
                    receiveResult.isFailure
                )

                // 元の一時保存データは維持される
                assertEquals(
                    original,
                    staging.load("existing-session")
                )

                // 既存Roomデータも維持される
                assertNotNull(
                    database.contactDao()
                        .getByDeviceId("old-contact")
                )

                assertNull(
                    database.contactDao()
                        .getByDeviceId("new-contact")
                )

            } finally {
                sending.cancelAndJoin()
                receiving.cancelAndJoin()
            }
        }
    }
}