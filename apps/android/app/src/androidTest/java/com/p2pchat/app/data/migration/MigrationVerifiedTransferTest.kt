package com.p2pchat.app.data.migration

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.peer.PeerSession
import com.p2pchat.app.data.peer.PeerState
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MigrationVerifiedTransferTest {

    private lateinit var oldDatabase: AppDatabase
    private lateinit var newDatabase: AppDatabase

    @Before
    fun setup() {
        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        oldDatabase = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        newDatabase = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()
    }

    @After
    fun cleanup() {
        oldDatabase.close()
        newDatabase.close()
    }

    private class FakePeerSession(
        override val peerDeviceId: String
    ) : PeerSession {

        lateinit var remote: FakePeerSession

        private val mutableState =
            MutableStateFlow<PeerState>(PeerState.Open)

        override val state: StateFlow<PeerState> = mutableState

        private val messages = Channel<String>(Channel.UNLIMITED)

        override val incoming = messages.receiveAsFlow()

        var transferStarted = false
            private set

        override fun send(text: String): Boolean {
            if (state.value !is PeerState.Open) {
                return false
            }

            val type = runCatching {
                Json.parseToJsonElement(text)
                    .jsonObject["type"]
                    ?.jsonPrimitive
                    ?.content
            }.getOrNull()

            if (type == "START") {
                transferStarted = true
            }

            return remote.messages.trySend(text).isSuccess
        }

        override fun close() {
            mutableState.value = PeerState.Disconnected
            messages.close()
        }
    }

    private fun createVerifiedTransfer(
        database: AppDatabase
    ): MigrationVerifiedTransfer {

        return MigrationVerifiedTransfer(
            authenticator = MigrationPeerAuthenticator(),
            dataTransfer = MigrationDataTransfer(
                dataStore = MigrationDataStore(database),
                transferManager = MigrationTransferManager()
            )
        )
    }

    /**
     * secretが異なる場合、相互認証に失敗し、
     * 移行データが送信・保存されないことを確認する。
     */
    @Test
    fun authenticationFailurePreventsDataTransfer() = runBlocking {
        supervisorScope {

            val oldDevice = FakePeerSession("new-device")
            val newDevice = FakePeerSession("old-device")

            oldDevice.remote = newDevice
            newDevice.remote = oldDevice

            val oldTransfer = createVerifiedTransfer(oldDatabase)
            val newTransfer = createVerifiedTransfer(newDatabase)

            val oldDataStore = MigrationDataStore(oldDatabase)
            val newDataStore = MigrationDataStore(newDatabase)

            // 旧端末にテスト用データを準備
            oldDataStore.importData(
                MigrationData(
                    contacts = listOf(
                        MigrationContact(
                            deviceId = "test-device",
                            name = "Migration Test",
                            publicKey = "test-public-key",
                            createdAt = 1000L
                        )
                    ),
                    messages = listOf(
                        MigrationMessage(
                            id = "test-message",
                            deviceId = "test-device",
                            direction = "SENT",
                            body = "認証失敗テスト",
                            status = "SENT",
                            sentAt = 2000L
                        )
                    )
                )
            )

            try {
                withTimeout(5000L) {

                    val sending = async {
                        runCatching {
                            oldTransfer.send(
                                session = oldDevice,
                                sessionId = "test-session",
                                secret = "correct-secret"
                            )
                        }
                    }

                    val receiving = async {
                        runCatching {
                            newTransfer.receive(
                                session = newDevice,
                                sessionId = "test-session",
                                secret = "wrong-secret"
                            )
                        }
                    }

                    val sendResult = sending.await()
                    val receiveResult = receiving.await()

                    assertTrue(
                        "旧端末の認証が成功してしまいました",
                        sendResult.isFailure
                    )

                    assertTrue(
                        "新端末の認証が成功してしまいました",
                        receiveResult.isFailure
                    )
                }

                assertFalse(
                    "旧端末がデータ転送を開始しました",
                    oldDevice.transferStarted
                )

                assertFalse(
                    "新端末がデータ転送を開始しました",
                    newDevice.transferStarted
                )

                val savedData = newDataStore.exportData()

                assertEquals(0, savedData.contacts.size)
                assertEquals(0, savedData.messages.size)

            } finally {
                oldDevice.close()
                newDevice.close()
            }
        }
    }
}