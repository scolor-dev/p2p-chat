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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 相互認証から暗号化一時保存までの統合テスト。
 *
 * 実際のMigrationPeerAuthenticator、
 * MigrationVerifiedTransfer、
 * MigrationTransferManagerを使用する。
 *
 * P2P接続はFakePeerSessionで再現する。
 *
 * インメモリRoomとテスト専用フォルダを使用し、
 * 本番データや実サーバーにはアクセスしない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationVerifiedTransferStagingTest {

    private val sessionId = "verified-staging-test"
    private val secret = "shared-test-secret"

    private lateinit var database: AppDatabase
    private lateinit var dataStore: MigrationDataStore
    private lateinit var staging: MigrationDataStaging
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
            "migration_verified_transfer_staging_test"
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

    /**
     * テスト用P2P接続。
     *
     * Channelを使用して送信メッセージを保持する。
     * 実際のWebRTC通信は行わない。
     */
    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        private val mutableState = MutableStateFlow<PeerState>(
            PeerState.Open
        )

        override val state: StateFlow<PeerState> = mutableState

        private val messages = Channel<String>(
            Channel.UNLIMITED
        )

        override val incoming = messages.receiveAsFlow()

        lateinit var remote: FakePeerSession

        override fun send(text: String): Boolean {
            if (state.value !is PeerState.Open) {
                return false
            }

            return remote.messages.trySend(text).isSuccess
        }

        override fun close() {
            mutableState.value = PeerState.Disconnected
            messages.close()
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
     * 送信元Roomにテストデータを用意する。
     */
    private suspend fun prepareSourceData() {
        database.contactDao().upsert(
            ContactEntity(
                deviceId = "contact-001",
                name = "Test Contact",
                publicKey = "test-public-key",
                isVerified = true,
                createdAt = 1000L
            )
        )
    }

    /**
     * 認証済みデータ転送を作成する。
     *
     * テストごとに独立したTransferManagerを使用する。
     */
    private fun createVerifiedTransfer(): MigrationVerifiedTransfer {
        return MigrationVerifiedTransfer(
            authenticator = MigrationPeerAuthenticator(),
            dataTransfer = MigrationDataTransfer(
                dataStore = dataStore,
                transferManager = MigrationTransferManager()
            )
        )
    }

    /**
     * 正常系：
     *
     * 相互認証成功後にデータを受信し、
     * 暗号化一時保存できる。
     *
     * 保存成功後にpostTransferが実行される。
     *
     * 正式Roomは変更しない。
     */
    @Test
    fun authenticatedTransferSavesToStaging() = runBlocking {
        supervisorScope {

            prepareSourceData()

            val expected = dataStore.exportData()

            val (oldDevice, newDevice) = createPeerPair()

            val oldTransfer = createVerifiedTransfer()
            val newTransfer = createVerifiedTransfer()

            var oldPostTransferCalled = false
            var newPostTransferCalled = false

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                newTransfer.receiveToStagingWithPostTransfer(
                    session = newDevice,
                    sessionId = sessionId,
                    secret = secret,
                    staging = staging
                ) {
                    newPostTransferCalled = true
                }
            }

            val sending = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                oldTransfer.sendWithPostTransfer(
                    session = oldDevice,
                    sessionId = sessionId,
                    secret = secret
                ) {
                    oldPostTransferCalled = true
                }
            }

            try {
                withTimeout(20_000L) {
                    sending.await()
                    receiving.await()
                }

                // 暗号化一時保存に成功
                val restored = staging.load(sessionId)

                assertNotNull(restored)
                assertEquals(expected, restored)

                // 保存成功後に後続処理へ進んだ
                assertTrue(oldPostTransferCalled)
                assertTrue(newPostTransferCalled)

                // 元のRoomデータは維持される
                assertNotNull(
                    database.contactDao()
                        .getByDeviceId("contact-001")
                )

            } finally {
                sending.cancelAndJoin()
                receiving.cancelAndJoin()

                oldDevice.close()
                newDevice.close()
            }
        }
    }

    /**
     * 認証失敗：
     *
     * secretが異なる場合は相互認証に失敗する。
     *
     * データを一時保存せず、
     * postTransferも実行しない。
     */
    @Test
    fun authenticationFailureDoesNotSaveData() = runBlocking {
        supervisorScope {

            prepareSourceData()

            val (oldDevice, newDevice) = createPeerPair()

            val oldTransfer = createVerifiedTransfer()
            val newTransfer = createVerifiedTransfer()

            var postTransferCalled = false

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                runCatching {
                    newTransfer.receiveToStagingWithPostTransfer(
                        session = newDevice,
                        sessionId = sessionId,
                        secret = "wrong-secret",
                        staging = staging
                    ) {
                        postTransferCalled = true
                    }
                }
            }

            val sending = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                runCatching {
                    oldTransfer.sendWithPostTransfer(
                        session = oldDevice,
                        sessionId = sessionId,
                        secret = secret
                    ) {
                        postTransferCalled = true
                    }
                }
            }

            try {
                val results = withTimeout(15_000L) {
                    sending.await() to receiving.await()
                }

                assertTrue(results.first.isFailure)
                assertTrue(results.second.isFailure)

                // 認証失敗時は保存しない
                assertNull(staging.load(sessionId))

                // 後続処理へ進まない
                assertFalse(postTransferCalled)

                // 元のRoomデータは維持される
                assertNotNull(
                    database.contactDao()
                        .getByDeviceId("contact-001")
                )

            } finally {
                sending.cancelAndJoin()
                receiving.cancelAndJoin()

                oldDevice.close()
                newDevice.close()
            }
        }
    }

    /**
     * 一時保存失敗：
     *
     * 別セッションのデータが存在する場合、
     * 新しいセッションによる保存は拒否される。
     *
     * postTransferを実行しない。
     */
    @Test
    fun stagingFailureDoesNotRunPostTransfer() = runBlocking {
        supervisorScope {

            prepareSourceData()

            val existingData = dataStore.exportData()

            // 別セッションのデータを先に保存
            staging.stage(
                sessionId = "existing-session",
                data = existingData
            )

            val (oldDevice, newDevice) = createPeerPair()

            val oldTransfer = createVerifiedTransfer()
            val newTransfer = createVerifiedTransfer()

            var newPostTransferCalled = false

            val receiving = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                runCatching {
                    newTransfer.receiveToStagingWithPostTransfer(
                        session = newDevice,
                        sessionId = sessionId,
                        secret = secret,
                        staging = staging
                    ) {
                        newPostTransferCalled = true
                    }
                }
            }

            val sending = async(
                start = CoroutineStart.UNDISPATCHED
            ) {
                runCatching {
                    oldTransfer.sendWithPostTransfer(
                        session = oldDevice,
                        sessionId = sessionId,
                        secret = secret
                    ) { }
                }
            }

            try {
                val receiveResult = withTimeout(15_000L) {
                    receiving.await()
                }

                // 一時保存が拒否される
                assertTrue(receiveResult.isFailure)

                // 後続処理は実行されない
                assertFalse(newPostTransferCalled)

                // 元の保存データは維持される
                assertEquals(
                    existingData,
                    staging.load("existing-session")
                )

                // 元のRoomデータも維持される
                assertNotNull(
                    database.contactDao()
                        .getByDeviceId("contact-001")
                )

            } finally {
                sending.cancelAndJoin()
                receiving.cancelAndJoin()

                oldDevice.close()
                newDevice.close()
            }
        }
    }
}