package com.p2pchat.app.data.migration

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import java.io.File

/**
 * MigrationDataStagingの実機テスト。
 *
 * テスト専用フォルダを使用する。
 * 通常のRoomデータや正式identityは変更しない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationDataStagingTest {

    private val sessionId = "test-migration-session"

    private lateinit var testDirectory: File
    private lateinit var testContext: Context
    private lateinit var staging: MigrationDataStaging

    private fun sampleData() = MigrationData(
        contacts = listOf(
            MigrationContact(
                deviceId = "contact-001",
                name = "Alice",
                publicKey = "test-public-key",
                createdAt = 1000L
            )
        ),
        messages = listOf(
            MigrationMessage(
                id = "message-001",
                deviceId = "contact-001",
                direction = "RECEIVED",
                body = "テストメッセージ",
                status = "SENT",
                sentAt = 2000L
            )
        ),
        readStates = listOf(
            MigrationReadState(
                deviceId = "contact-001",
                readUpTo = 2000L
            )
        )
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider
            .getApplicationContext<Context>()

        testDirectory = File(
            context.filesDir,
            "migration_staging_android_test"
        )

        check(!testDirectory.exists() ||
                testDirectory.deleteRecursively()
        )

        check(testDirectory.mkdirs())

        testContext = object : ContextWrapper(context) {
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
        if (::testDirectory.isInitialized) {
            check(
                !testDirectory.exists() ||
                        testDirectory.deleteRecursively()
            )
        }
    }

    @Test
    fun encryptedSaveAndLoad() = runBlocking {
        val original = sampleData()

        staging.stage(sessionId, original)

        val restored = staging.load(sessionId)

        assertNotNull(restored)
        assertEquals(original, restored)
    }

    @Test
    fun differentSessionCannotOverwrite() = runBlocking {
        val original = sampleData()

        staging.stage(sessionId, original)

        var rejected = false

        try {
            staging.stage(
                "another-session",
                original
            )
        } catch (e: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)
        assertEquals(original, staging.load(sessionId))
    }

    @Test
    fun sameDataCanBeSavedAgain() = runBlocking {
        val original = sampleData()

        staging.stage(sessionId, original)
        staging.stage(sessionId, original)

        assertEquals(original, staging.load(sessionId))
    }

    @Test
    fun differentSessionCannotLoad() = runBlocking {
        staging.stage(sessionId, sampleData())

        var rejected = false

        try {
            staging.load("wrong-session")
        } catch (e: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)
    }

    @Test
    fun dataSurvivesInstanceRecreation() = runBlocking {
        val original = sampleData()

        staging.stage(sessionId, original)

        // アプリ再起動を想定してインスタンスを再作成
        val recreated = MigrationDataStaging(testContext)

        assertEquals(original, recreated.load(sessionId))
    }

    @Test
    fun clearRemovesStagedData() = runBlocking {
        staging.stage(sessionId, sampleData())

        assertNotNull(staging.load(sessionId))

        staging.clear(sessionId)

        assertNull(staging.load(sessionId))
    }

    @Test
    fun differentSessionCannotClear() = runBlocking {
        val original = sampleData()

        staging.stage(sessionId, original)

        var rejected = false

        try {
            staging.clear("wrong-session")
        } catch (e: IllegalStateException) {
            rejected = true
        }

        assertTrue(rejected)
        assertEquals(original, staging.load(sessionId))
    }

    @Test
    fun storedFileDoesNotContainPlaintext() = runBlocking {
        staging.stage(sessionId, sampleData())

        val file = File(
            testDirectory,
            "migration_data_staging"
        )

        assertTrue(file.exists())

        val bytes = file.readBytes()
        val content = bytes.toString(Charsets.ISO_8859_1)

        assertFalse(content.contains("Alice"))
        assertFalse(content.contains("test-public-key"))
    }
}