package com.p2pchat.app.data.migration

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.db.ContactEntity
import com.p2pchat.app.data.db.MessageEntity
import com.p2pchat.app.data.db.ReadStateEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MigrationDataReplaceTest {

    private lateinit var database: AppDatabase
    private lateinit var migrationDataStore: MigrationDataStore

    @Before
    fun setUp() {
        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        // テスト専用のインメモリDB
        database = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).build()

        migrationDataStore = MigrationDataStore(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private suspend fun insertExistingData() {

        database.contactDao().upsert(
            ContactEntity(
                deviceId = "old-contact",
                name = "Old Contact",
                publicKey = "old-public-key",
                isVerified = true,
                createdAt = 1000L
            )
        )

        database.messageDao().upsert(
            MessageEntity(
                id = "old-message",
                deviceId = "old-contact",
                direction = "RECEIVED",
                body = "Old message",
                status = "RECEIVED",
                sentAt = 1000L
            )
        )

        database.readStateDao().upsert(
            ReadStateEntity(
                deviceId = "old-contact",
                readUpTo = 1000L
            )
        )
    }

    private fun createMigrationData(): MigrationData {

        return MigrationData(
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
                    direction = "SENT",
                    body = "New message",
                    status = "SENDING",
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
    }

    @Test
    fun replaceDataRemovesOldContacts() = runBlocking {

        insertExistingData()

        migrationDataStore.replaceData(
            createMigrationData()
        )

        val contacts = database.contactDao().getAll()

        assertEquals(1, contacts.size)

        assertEquals(
            "new-contact",
            contacts.first().deviceId
        )

        assertEquals(
            "New Contact",
            contacts.first().name
        )

        assertNull(
            database.contactDao()
                .getByDeviceId("old-contact")
        )
    }

    @Test
    fun replaceDataRemovesOldMessages() = runBlocking {

        insertExistingData()

        migrationDataStore.replaceData(
            createMigrationData()
        )

        val messages = database.messageDao()
            .getAllMessages()

        assertEquals(1, messages.size)

        assertEquals(
            "new-message",
            messages.first().id
        )

        assertNull(
            database.messageDao()
                .getById("old-message")
        )
    }

    @Test
    fun replaceDataMigratesReadStates() = runBlocking {

        insertExistingData()

        migrationDataStore.replaceData(
            createMigrationData()
        )

        assertNull(
            database.readStateDao()
                .getReadUpTo("old-contact")
        )

        assertEquals(
            2000L,
            database.readStateDao()
                .getReadUpTo("new-contact")
        )
    }

    @Test
    fun replaceDataConvertsSendingToFailed() = runBlocking {

        migrationDataStore.replaceData(
            createMigrationData()
        )

        val message = database.messageDao()
            .getById("new-message")

        assertEquals(
            "FAILED",
            message?.status
        )
    }

    @Test
    fun importDataKeepsExistingData() = runBlocking {

        insertExistingData()

        migrationDataStore.importData(
            createMigrationData()
        )

        val contacts = database.contactDao().getAll()

        val messages = database.messageDao()
            .getAllMessages()

        assertEquals(2, contacts.size)
        assertEquals(2, messages.size)

        assertTrue(
            contacts.any {
                it.deviceId == "old-contact"
            }
        )

        assertTrue(
            contacts.any {
                it.deviceId == "new-contact"
            }
        )

        assertEquals(
            1000L,
            database.readStateDao()
                .getReadUpTo("old-contact")
        )

        assertEquals(
            2000L,
            database.readStateDao()
                .getReadUpTo("new-contact")
        )
    }

    @Test
    fun replaceDataRollsBackWhenOuterTransactionFails() = runBlocking {

        insertExistingData()

        var exceptionCaught = false

        try {
            database.withTransaction {

                migrationDataStore.replaceData(
                    createMigrationData()
                )

                // 保存後、外側のトランザクションで失敗を再現
                throw IllegalStateException(
                    "Simulated transaction failure"
                )
            }

        } catch (e: IllegalStateException) {
            exceptionCaught = true
        }

        assertTrue(exceptionCaught)

        // 元の連絡先が残っている
        assertEquals(
            "Old Contact",
            database.contactDao()
                .getByDeviceId("old-contact")
                ?.name
        )

        // 元のメッセージが残っている
        assertEquals(
            "Old message",
            database.messageDao()
                .getById("old-message")
                ?.body
        )

        // 元の既読状態が残っている
        assertEquals(
            1000L,
            database.readStateDao()
                .getReadUpTo("old-contact")
        )

        // 新しいデータは保存されていない
        assertNull(
            database.contactDao()
                .getByDeviceId("new-contact")
        )

        assertNull(
            database.messageDao()
                .getById("new-message")
        )

        assertNull(
            database.readStateDao()
                .getReadUpTo("new-contact")
        )
    }
}