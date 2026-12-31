package com.p2pchat.app.data.migration

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * MigrationLocalCommitVerifierの実機テスト。
 *
 * テスト専用DataStoreとFake identityを使用する。
 *
 * 本番Room、正式identity、実サーバーは変更しない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationLocalCommitVerifierTest {

    private val sessionId = "local-commit-verifier-test"
    private val deviceId = "new-device"
    private val token = "new-token"

    private lateinit var testDirectory: File
    private lateinit var testScope: CoroutineScope

    private lateinit var commitStateStore:
            MigrationLocalCommitStateStore

    private lateinit var officialIdentity:
            MutableStateFlow<DeviceIdentity?>

    private lateinit var verifier:
            MigrationLocalCommitVerifier

    @Before
    fun setUp() {
        val context = InstrumentationRegistry
            .getInstrumentation()
            .targetContext

        testDirectory = File(
            context.filesDir,
            "migration_local_commit_verifier_test"
        )

        check(
            !testDirectory.exists() ||
                    testDirectory.deleteRecursively()
        )

        check(testDirectory.mkdirs())

        testScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        val dataStore = PreferenceDataStoreFactory.create(
            scope = testScope,
            produceFile = {
                File(
                    testDirectory,
                    "local_commit.preferences_pb"
                )
            }
        )

        commitStateStore = MigrationLocalCommitStateStore(
            dataStore
        )

        officialIdentity = MutableStateFlow(
            DeviceIdentity(
                deviceId = deviceId,
                token = token
            )
        )

        verifier = MigrationLocalCommitVerifier(
            commitStateStore = commitStateStore,
            officialIdentity = officialIdentity
        )
    }

    @After
    fun tearDown() {
        if (::testScope.isInitialized) {
            testScope.cancel()
        }

        if (::testDirectory.isInitialized) {
            check(
                !testDirectory.exists() ||
                        testDirectory.deleteRecursively()
            )
        }
    }

    private fun sha256(value: String): String {
        return MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
    }

    private suspend fun saveCommitState(
        stage: MigrationLocalCommitStage,
        session: String = sessionId,
        device: String = deviceId,
        tokenHash: String? = sha256(token)
    ) {
        commitStateStore.save(
            MigrationLocalCommitState(
                sessionId = session,
                newDeviceId = device,
                stage = stage,
                tokenSha256 = tokenHash
            )
        )
    }

    /**
     * 正常なローカル確定状態ならtrue。
     */
    @Test
    fun completedStateReturnsTrue() = runBlocking {
        saveCommitState(
            MigrationLocalCommitStage.IDENTITY_COMMITTED
        )

        val result = verifier.isComplete(
            sessionId,
            deviceId
        )

        assertTrue(result)
    }

    /**
     * Room置換までしか完了していない場合はfalse。
     */
    @Test
    fun roomAppliedReturnsFalse() = runBlocking {
        saveCommitState(
            MigrationLocalCommitStage.ROOM_APPLIED
        )

        val result = verifier.isComplete(
            sessionId,
            deviceId
        )

        assertFalse(result)
    }

    /**
     * 移行セッションIDが一致しなければfalse。
     */
    @Test
    fun sessionMismatchReturnsFalse() = runBlocking {
        saveCommitState(
            MigrationLocalCommitStage.IDENTITY_COMMITTED
        )

        val result = verifier.isComplete(
            "wrong-session",
            deviceId
        )

        assertFalse(result)
    }

    /**
     * 新端末IDが一致しなければfalse。
     */
    @Test
    fun deviceIdMismatchReturnsFalse() = runBlocking {
        saveCommitState(
            MigrationLocalCommitStage.IDENTITY_COMMITTED
        )

        val result = verifier.isComplete(
            sessionId,
            "wrong-device"
        )

        assertFalse(result)
    }

    /**
     * 正式identityのtokenが一致しなければfalse。
     */
    @Test
    fun tokenMismatchReturnsFalse() = runBlocking {
        saveCommitState(
            MigrationLocalCommitStage.IDENTITY_COMMITTED
        )

        officialIdentity.value = DeviceIdentity(
            deviceId = deviceId,
            token = "wrong-token"
        )

        val result = verifier.isComplete(
            sessionId,
            deviceId
        )

        assertFalse(result)
    }

    /**
     * token照合値が保存されていなければfalse。
     */
    @Test
    fun missingTokenHashReturnsFalse() = runBlocking {
        saveCommitState(
            stage = MigrationLocalCommitStage.IDENTITY_COMMITTED,
            tokenHash = null
        )

        val result = verifier.isComplete(
            sessionId,
            deviceId
        )

        assertFalse(result)
    }
}
