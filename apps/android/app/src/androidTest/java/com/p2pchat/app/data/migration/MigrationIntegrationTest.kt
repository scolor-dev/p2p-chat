package com.p2pchat.app.data.migration

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.db.ContactEntity
import com.p2pchat.app.data.db.MessageEntity
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull

@RunWith(AndroidJUnit4::class)
class MigrationIntegrationTest {

    // テスト用のP2P通信
    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        lateinit var remote: FakePeerSession

        private val messages = Channel<String>(Channel.UNLIMITED)

        override val incoming: Flow<String> =
            messages.receiveAsFlow()

        private val mutableState = MutableStateFlow<PeerState>(
            PeerState.Open
        )

        override val state: StateFlow<PeerState> = mutableState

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

    @Test
    fun transferDatabaseBetweenDevices() {
        runBlocking {

            val context =
                InstrumentationRegistry.getInstrumentation()
                    .targetContext

            // 旧端末のデータベース
            val oldDatabase = Room.inMemoryDatabaseBuilder(
                context,
                AppDatabase::class.java
            ).build()

            // 新端末のデータベース
            val newDatabase = Room.inMemoryDatabaseBuilder(
                context,
                AppDatabase::class.java
            ).build()

            try {
                // ========================================
                // 1. 旧端末にデータを保存
                // ========================================

                oldDatabase.contactDao().upsert(
                    ContactEntity(
                        deviceId = "friend-001",
                        name = "Alice",
                        publicKey = "alice-public-key",
                        isVerified = true,
                        createdAt = 1000L
                    )
                )

                oldDatabase.messageDao().upsert(
                    MessageEntity(
                        id = "message-001",
                        deviceId = "friend-001",
                        direction = "SENT",
                        body = "こんにちは！",
                        status = "SENDING",
                        sentAt = 2000L
                    )
                )

                // ========================================
                // 2. P2P接続を準備
                // ========================================

                val oldSession = FakePeerSession("new-device")
                val newSession = FakePeerSession("old-device")

                oldSession.remote = newSession
                newSession.remote = oldSession

                // ========================================
                // 3. 移行処理を準備
                // ========================================

                val oldTransfer = MigrationDataTransfer(
                    dataStore = MigrationDataStore(oldDatabase),
                    transferManager = MigrationTransferManager()
                )

                val newTransfer = MigrationDataTransfer(
                    dataStore = MigrationDataStore(newDatabase),
                    transferManager = MigrationTransferManager()
                )

                // ========================================
                // 4. データ転送
                // ========================================

                withTimeout(10_000L) {

                    // 新端末の受信を先に開始
                    val receiving = async(
                        start = CoroutineStart.UNDISPATCHED
                    ) {
                        newTransfer.receive(
                            session = newSession,
                            sessionId = "test-migration"
                        )
                    }

                    // 旧端末から送信
                    oldTransfer.send(
                        session = oldSession,
                        sessionId = "test-migration"
                    )

                    // 新端末の保存完了を待つ
                    receiving.await()
                }

                // ========================================
                // 5. 新端末のデータを確認
                // ========================================

                val newContact = newDatabase.contactDao()
                    .getByDeviceId("friend-001")

                assertNotNull(newContact)

                assertEquals(
                    "Alice",
                    newContact!!.name
                )

                // 移行先では未確認状態
                assertFalse(newContact.isVerified)

                val newMessage = newDatabase.messageDao()
                    .getById("message-001")

                assertNotNull(newMessage)

                assertEquals(
                    "こんにちは！",
                    newMessage!!.body
                )

                // SENDINGはFAILEDへ変更される
                assertEquals(
                    "FAILED",
                    newMessage.status
                )

                // ========================================
                // 6. 旧端末のデータが残っているか確認
                // ========================================

                val oldContact = oldDatabase.contactDao()
                    .getByDeviceId("friend-001")

                val oldMessage = oldDatabase.messageDao()
                    .getById("message-001")

                assertNotNull(oldContact)
                assertNotNull(oldMessage)

                assertEquals("SENDING", oldMessage!!.status)

            } finally {
                oldDatabase.close()
                newDatabase.close()
            }
        }
    }

    @Test
    fun authenticatedTransferBetweenDevices() = runBlocking {

        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val oldDatabase = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        val newDatabase = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        try {
            // 旧端末にテストデータを保存
            oldDatabase.contactDao().upsert(
                ContactEntity(
                    deviceId = "friend-001",
                    name = "Alice",
                    publicKey = "alice-public-key",
                    isVerified = true,
                    createdAt = 1000L
                )
            )

            oldDatabase.messageDao().upsert(
                MessageEntity(
                    id = "message-001",
                    deviceId = "friend-001",
                    direction = "SENT",
                    body = "認証付きデータ転送テスト",
                    status = "SENDING",
                    sentAt = 2000L
                )
            )

            // Fake P2P接続
            val oldSession = FakePeerSession("new-device")
            val newSession = FakePeerSession("old-device")

            oldSession.remote = newSession
            newSession.remote = oldSession

            // 旧端末側
            val oldTransfer = MigrationVerifiedTransfer(
                authenticator = MigrationPeerAuthenticator(),
                dataTransfer = MigrationDataTransfer(
                    dataStore = MigrationDataStore(oldDatabase),
                    transferManager = MigrationTransferManager()
                )
            )

            // 新端末側
            val newTransfer = MigrationVerifiedTransfer(
                authenticator = MigrationPeerAuthenticator(),
                dataTransfer = MigrationDataTransfer(
                    dataStore = MigrationDataStore(newDatabase),
                    transferManager = MigrationTransferManager()
                )
            )

            // 認証からデータ転送まで実行
            withTimeout(15_000L) {

                val receiving = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    newTransfer.receive(
                        session = newSession,
                        sessionId = "session-001",
                        secret = "shared-secret"
                    )
                }

                val sending = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    oldTransfer.send(
                        session = oldSession,
                        sessionId = "session-001",
                        secret = "shared-secret"
                    )
                }

                sending.await()
                receiving.await()
            }

            // 新端末の連絡先を確認
            val newContact = newDatabase.contactDao()
                .getByDeviceId("friend-001")

            assertNotNull(newContact)
            assertEquals("Alice", newContact!!.name)
            assertFalse(newContact.isVerified)

            // 新端末のメッセージを確認
            val newMessage = newDatabase.messageDao()
                .getById("message-001")

            assertNotNull(newMessage)

            assertEquals(
                "認証付きデータ転送テスト",
                newMessage!!.body
            )

            assertEquals("FAILED", newMessage.status)

            // 旧端末のデータは削除されていない
            assertNotNull(
                oldDatabase.contactDao()
                    .getByDeviceId("friend-001")
            )

            assertNotNull(
                oldDatabase.messageDao()
                    .getById("message-001")
            )

        } finally {
            oldDatabase.close()
            newDatabase.close()
        }
    }

    @Test
    fun authenticationFailureDoesNotTransferData() = runBlocking {

        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        val oldDatabase = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        val newDatabase = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        try {
            oldDatabase.contactDao().upsert(
                ContactEntity(
                    deviceId = "friend-001",
                    name = "Alice",
                    publicKey = "alice-public-key",
                    isVerified = true,
                    createdAt = 1000L
                )
            )

            val oldSession = FakePeerSession("new-device")
            val newSession = FakePeerSession("old-device")

            oldSession.remote = newSession
            newSession.remote = oldSession

            val oldTransfer = MigrationVerifiedTransfer(
                authenticator = MigrationPeerAuthenticator(),
                dataTransfer = MigrationDataTransfer(
                    MigrationDataStore(oldDatabase),
                    MigrationTransferManager()
                )
            )

            val newTransfer = MigrationVerifiedTransfer(
                authenticator = MigrationPeerAuthenticator(),
                dataTransfer = MigrationDataTransfer(
                    MigrationDataStore(newDatabase),
                    MigrationTransferManager()
                )
            )

            withTimeout(10_000L) {

                val receiving = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        newTransfer.receive(
                            session = newSession,
                            sessionId = "session-001",
                            secret = "wrong-secret"
                        )
                    }
                }

                val sending = async(
                    start = CoroutineStart.UNDISPATCHED
                ) {
                    runCatching {
                        oldTransfer.send(
                            session = oldSession,
                            sessionId = "session-001",
                            secret = "correct-secret"
                        )
                    }
                }

                assertTrue(sending.await().isFailure)
                assertTrue(receiving.await().isFailure)
            }

            // 新端末にはデータが保存されていない
            val newContact = newDatabase.contactDao()
                .getByDeviceId("friend-001")

            assertNull(newContact)

            // 旧端末のデータは残っている
            val oldContact = oldDatabase.contactDao()
                .getByDeviceId("friend-001")

            assertNotNull(oldContact)

        } finally {
            oldDatabase.close()
            newDatabase.close()
        }
    }
}