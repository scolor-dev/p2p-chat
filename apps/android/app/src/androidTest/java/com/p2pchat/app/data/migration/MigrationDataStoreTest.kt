package com.p2pchat.app.data.migration

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MigrationDataStoreTest {

    private lateinit var database: AppDatabase
    private lateinit var dataStore: MigrationDataStore

    @Before
    fun setup() {
        val context =
            InstrumentationRegistry.getInstrumentation().targetContext

        database = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        dataStore = MigrationDataStore(database)
    }

    @After
    fun cleanup() {
        database.close()
    }

    @Test
    fun importAndExportData() {
        runBlocking {

        val original = MigrationData(
            contacts = listOf(
                MigrationContact(
                    deviceId = "device-001",
                    name = "Alice",
                    publicKey = "public-key",
                    createdAt = 1000L
                )
            ),
            messages = listOf(
                MigrationMessage(
                    id = "message-001",
                    deviceId = "device-001",
                    direction = "SENT",
                    body = "こんにちは",
                    status = "SENDING",
                    sentAt = 2000L
                )
            )
        )

        // 新端末へ保存
        dataStore.importData(original)

        // 保存したデータを読み出す
        val exported = dataStore.exportData()

        assertEquals(1, exported.contacts.size)
        assertEquals(1, exported.messages.size)

        assertEquals("Alice", exported.contacts[0].name)
        assertEquals("こんにちは", exported.messages[0].body)

        // SENDINGはFAILEDへ変換される
        assertEquals("FAILED", exported.messages[0].status)

        // 移行した連絡先は未確認
        val contact = database.contactDao()
            .getByDeviceId("device-001")

        assertNotNull(contact)
        assertFalse(contact!!.isVerified)

        // 同じデータを再度保存しても重複しない
        dataStore.importData(original)

        val afterSecondImport = dataStore.exportData()

            assertEquals(1, afterSecondImport.contacts.size)
            assertEquals(1, afterSecondImport.messages.size)
        }
    }

    @Test
    fun existingDataIsNotOverwritten() {
        runBlocking {

            val original = MigrationData(
                contacts = listOf(
                    MigrationContact(
                        deviceId = "device-001",
                        name = "Alice",
                        publicKey = "original-key",
                        createdAt = 1000L
                    )
                ),
                messages = listOf(
                    MigrationMessage(
                        id = "message-001",
                        deviceId = "device-001",
                        direction = "RECEIVED",
                        body = "元のメッセージ",
                        status = "RECEIVED",
                        sentAt = 2000L
                    )
                )
            )

            // 最初のデータを保存
            dataStore.importData(original)

            // 同じIDで内容が異なるデータ
            val conflicting = MigrationData(
                contacts = listOf(
                    MigrationContact(
                        deviceId = "device-001",
                        name = "Bob",
                        publicKey = "different-key",
                        createdAt = 3000L
                    )
                ),
                messages = listOf(
                    MigrationMessage(
                        id = "message-001",
                        deviceId = "device-001",
                        direction = "RECEIVED",
                        body = "書き換えられたメッセージ",
                        status = "RECEIVED",
                        sentAt = 4000L
                    )
                )
            )

            // 同じIDのデータを再度取り込む
            dataStore.importData(conflicting)

            val exported = dataStore.exportData()

            // 件数が増えていない
            assertEquals(1, exported.contacts.size)
            assertEquals(1, exported.messages.size)

            // 元のデータが維持されている
            assertEquals("Alice", exported.contacts[0].name)
            assertEquals("original-key", exported.contacts[0].publicKey)

            assertEquals(
                "元のメッセージ",
                exported.messages[0].body
            )

            assertEquals(1000L, exported.contacts[0].createdAt)
            assertEquals(2000L, exported.messages[0].sentAt)
        }
    }
    @Test
    fun failedImportRollsBackAllData() {
        runBlocking {

            // メッセージ保存時に強制的にエラーを発生させる
            database.openHelper.writableDatabase.execSQL(
                """
            CREATE TRIGGER fail_message_insert
            BEFORE INSERT ON messages
            BEGIN
                SELECT RAISE(ABORT, 'forced failure');
            END
            """.trimIndent()
            )

            val migrationData = MigrationData(
                contacts = listOf(
                    MigrationContact(
                        deviceId = "device-001",
                        name = "Alice",
                        publicKey = "public-key",
                        createdAt = 1000L
                    )
                ),
                messages = listOf(
                    MigrationMessage(
                        id = "message-001",
                        deviceId = "device-001",
                        direction = "RECEIVED",
                        body = "テストメッセージ",
                        status = "RECEIVED",
                        sentAt = 2000L
                    )
                )
            )

            // 保存失敗を確認
            val result = runCatching {
                dataStore.importData(migrationData)
            }

            assertTrue(
                "保存失敗が検出されませんでした",
                result.isFailure
            )

            // 先に保存した連絡先も取り消されていることを確認
            val contact = database.contactDao()
                .getByDeviceId("device-001")

            assertNull(contact)

            // メッセージも保存されていないことを確認
            val message = database.messageDao()
                .getById("message-001")

            assertNull(message)
        }
    }
}