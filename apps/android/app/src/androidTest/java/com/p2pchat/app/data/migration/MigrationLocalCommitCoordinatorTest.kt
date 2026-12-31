package com.p2pchat.app.data.migration

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.db.ContactEntity
import com.p2pchat.app.data.device.DeviceIdentity
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ClaimedMigration
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.data.network.RegisteredDevice
import com.p2pchat.app.data.network.RemoteDevice
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * ローカル確定処理の実機テスト。
 *
 * インメモリRoom、テスト専用DataStore、
 * Fake認証情報、Fake APIを使用する。
 *
 * 本番データや実サーバーにはアクセスしない。
 */
@RunWith(AndroidJUnit4::class)
class MigrationLocalCommitCoordinatorTest {

    private val sessionId = "local-commit-coordinator-test"

    private val oldIdentity = DeviceIdentity(
        deviceId = "old-device",
        token = "old-token"
    )

    private val newIdentity = DeviceIdentity(
        deviceId = "new-device",
        token = "new-token"
    )

    private lateinit var database: AppDatabase
    private lateinit var dataStore: MigrationDataStore
    private lateinit var dataStaging: MigrationDataStaging

    private lateinit var migrationStateStore: MigrationStateStore
    private lateinit var commitStateStore: MigrationLocalCommitStateStore

    private lateinit var testDirectory: File
    private lateinit var testScope: CoroutineScope

    private lateinit var officialIdentity: MutableStateFlow<DeviceIdentity?>
    private lateinit var identityStaging: FakeIdentityStaging
    private lateinit var apiClient: FakeApiClient
    private lateinit var activation: MigrationStagedDeviceActivation

    private lateinit var coordinator: MigrationLocalCommitCoordinator

    private var officialVerifyCalls = 0

    private var officialVerificationResult: Result<Unit> =
        Result.success(Unit)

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
            "migration_local_commit_coordinator_test"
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

        dataStaging = MigrationDataStaging(testContext)

        testScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO
        )

        migrationStateStore = MigrationStateStore(
            PreferenceDataStoreFactory.create(
                scope = testScope,
                produceFile = {
                    File(
                        testDirectory,
                        "migration_state.preferences_pb"
                    )
                }
            )
        )

        commitStateStore = MigrationLocalCommitStateStore(
            PreferenceDataStoreFactory.create(
                scope = testScope,
                produceFile = {
                    File(
                        testDirectory,
                        "local_commit.preferences_pb"
                    )
                }
            )
        )

        officialIdentity = MutableStateFlow(oldIdentity)

        identityStaging = FakeIdentityStaging(
            officialIdentity = officialIdentity,
            initial = StagedMigrationIdentity(
                sessionId = sessionId,
                identity = newIdentity
            )
        )

        apiClient = FakeApiClient()

        val serverRepository = FakeServerRepository(
            ServerSettings(
                host = "127.0.0.1",
                port = 8080
            )
        )

        activation = MigrationStagedDeviceActivation(
            staging = identityStaging,
            apiClient = apiClient,
            serverSettingsRepository = serverRepository
        )

        officialVerifyCalls = 0
        officialVerificationResult = Result.success(Unit)

        coordinator = createCoordinator()
    }

    /**
     * 正式identityの再認証もFakeで検証する。
     *
     * 本物のサーバーには接続しない。
     */
    private fun createCoordinator() =
        MigrationLocalCommitCoordinator(
            dataStaging = dataStaging,
            dataStore = dataStore,
            identityStaging = identityStaging,
            officialIdentity = officialIdentity,
            migrationStateStore = migrationStateStore,
            commitStateStore = commitStateStore,
            stagedDeviceActivation = activation,
            verifyOfficialIdentity = { identity ->

                officialVerifyCalls++

                if (identity != newIdentity) {
                    Result.failure(
                        IllegalStateException(
                            "正式identityが一致しません"
                        )
                    )
                } else {
                    officialVerificationResult
                }
            }
        )

    @After
    fun tearDown() {
        if (::testScope.isInitialized) {
            testScope.cancel()
        }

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

    private fun migrationData() = MigrationData(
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
                body = "Migrated message",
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

    private suspend fun prepare() {
        // 既存データ
        database.contactDao().upsert(
            ContactEntity(
                deviceId = "old-contact",
                name = "Old Contact",
                publicKey = "old-public-key",
                isVerified = true,
                createdAt = 1000L
            )
        )

        // 暗号化一時保存
        dataStaging.stage(
            sessionId = sessionId,
            data = migrationData()
        )

        // 正式認証成功状態
        migrationStateStore.save(
            MigrationState(
                sessionId = sessionId,
                stage = MigrationStage.DEVICE_VERIFIED,
                newDeviceId = newIdentity.deviceId,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    private fun tokenSha256(token: String): String {
        return MessageDigest
            .getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
    }

    /**
     * identity切り替え直後に終了した状態を再現する。
     *
     * Room置換は完了済み。
     * 正式identityは新端末。
     * 仮保存identityは削除済み。
     * 状態記録だけROOM_APPLIEDのまま。
     */
    private suspend fun simulateCrashAfterIdentityCommit() {
        prepare()

        // Room置換完了を再現
        dataStore.replaceData(migrationData())

        // 正式identity切り替え完了を再現
        officialIdentity.value = newIdentity
        identityStaging.pending.value = null

        // 状態保存前に終了した状態を再現
        commitStateStore.save(
            MigrationLocalCommitState(
                sessionId = sessionId,
                newDeviceId = newIdentity.deviceId,
                stage = MigrationLocalCommitStage.ROOM_APPLIED,
                tokenSha256 = tokenSha256(newIdentity.token)
            )
        )
    }

    @Test
    fun successfulCommit() = runBlocking {
        prepare()

        val result = coordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isSuccess)

        // 既存データが置換された
        assertNull(
            database.contactDao()
                .getByDeviceId("old-contact")
        )

        assertNotNull(
            database.contactDao()
                .getByDeviceId("new-contact")
        )

        // 正式identityへ切り替わった
        assertEquals(
            newIdentity,
            officialIdentity.value
        )

        // 確定状態が保存された
        assertEquals(
            MigrationLocalCommitStage.IDENTITY_COMMITTED,
            commitStateStore.state.first()?.stage
        )

        assertEquals(1, identityStaging.commitCalls)
    }

    @Test
    fun missingStagedDataDoesNotReplaceRoom() = runBlocking {
        prepare()

        // テスト専用の一時データだけ削除
        dataStaging.clear(sessionId)

        val result = coordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isFailure)

        // 元のデータが残る
        assertNotNull(
            database.contactDao()
                .getByDeviceId("old-contact")
        )

        assertNull(
            database.contactDao()
                .getByDeviceId("new-contact")
        )

        assertEquals(
            oldIdentity,
            officialIdentity.value
        )

        assertEquals(0, identityStaging.commitCalls)
    }

    @Test
    fun verificationFailureDoesNotReplaceRoom() = runBlocking {
        prepare()

        apiClient.verificationResult = Result.failure(
            IllegalStateException("unauthorized")
        )

        val result = coordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isFailure)

        assertNotNull(
            database.contactDao()
                .getByDeviceId("old-contact")
        )

        assertEquals(
            oldIdentity,
            officialIdentity.value
        )

        assertEquals(0, identityStaging.commitCalls)
    }

    @Test
    fun identityCommitFailureKeepsRoomAppliedState() = runBlocking {
        prepare()

        identityStaging.failCommit = true

        val result = coordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isFailure)

        // Room置換は完了している
        assertNotNull(
            database.contactDao()
                .getByDeviceId("new-contact")
        )

        // 正式identityは旧端末のまま
        assertEquals(
            oldIdentity,
            officialIdentity.value
        )

        // 再開できる状態が保存されている
        assertEquals(
            MigrationLocalCommitStage.ROOM_APPLIED,
            commitStateStore.state.first()?.stage
        )
    }

    @Test
    fun retryAfterIdentityCommitFailure() = runBlocking {
        prepare()

        identityStaging.failCommit = true

        val firstResult = coordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(firstResult.isFailure)

        // 失敗原因を取り除いて再実行
        identityStaging.failCommit = false

        val secondResult = coordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(secondResult.isSuccess)

        assertEquals(
            newIdentity,
            officialIdentity.value
        )

        assertEquals(
            MigrationLocalCommitStage.IDENTITY_COMMITTED,
            commitStateStore.state.first()?.stage
        )
    }

    @Test
    fun differentDeviceIdIsRejected() = runBlocking {
        prepare()

        val result = coordinator.execute(
            sessionId,
            "wrong-device"
        )

        assertTrue(result.isFailure)

        assertNotNull(
            database.contactDao()
                .getByDeviceId("old-contact")
        )

        assertEquals(
            oldIdentity,
            officialIdentity.value
        )
    }

    @Test
    fun committedStateWithWrongTokenIsRejected() = runBlocking {
        prepare()

        // 確定済み状態を再現
        commitStateStore.save(
            MigrationLocalCommitState(
                sessionId = sessionId,
                newDeviceId = newIdentity.deviceId,
                stage = MigrationLocalCommitStage.IDENTITY_COMMITTED,
                tokenSha256 = tokenSha256(newIdentity.token)
            )
        )

        // deviceIdは同じだがtokenが異なる
        officialIdentity.value = DeviceIdentity(
            deviceId = newIdentity.deviceId,
            token = "wrong-token"
        )

        val result = coordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isFailure)

        // 認証情報を勝手に書き換えない
        assertEquals(
            "wrong-token",
            officialIdentity.value?.token
        )
    }

    @Test
    fun secondExecutionDoesNotCommitAgain() = runBlocking {
        prepare()

        assertTrue(
            coordinator.execute(
                sessionId,
                newIdentity.deviceId
            ).isSuccess
        )

        assertTrue(
            coordinator.execute(
                sessionId,
                newIdentity.deviceId
            ).isSuccess
        )

        assertEquals(
            1,
            identityStaging.commitCalls
        )

        assertEquals(
            MigrationLocalCommitStage.IDENTITY_COMMITTED,
            commitStateStore.state.first()?.stage
        )
    }

    /**
     * 追加テスト1：
     * identity切り替え直後の終了から復旧できる。
     */
    @Test
    fun recoveryAfterCrashImmediatelyAfterIdentityCommit() = runBlocking {
        simulateCrashAfterIdentityCommit()

        // 再起動を想定してCoordinatorを再作成
        val recreatedCoordinator = createCoordinator()

        val result = recreatedCoordinator.execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isSuccess)

        assertEquals(
            MigrationLocalCommitStage.IDENTITY_COMMITTED,
            commitStateStore.state.first()?.stage
        )

        assertEquals(
            newIdentity,
            officialIdentity.value
        )

        // 正式identityで再認証した
        assertEquals(1, officialVerifyCalls)

        // identityを再commitしていない
        assertEquals(0, identityStaging.commitCalls)
    }

    /**
     * 追加テスト2：
     * 復旧時にtokenが異なる場合は停止する。
     */
    @Test
    fun recoveryRejectsWrongOfficialToken() = runBlocking {
        simulateCrashAfterIdentityCommit()

        officialIdentity.value = DeviceIdentity(
            deviceId = newIdentity.deviceId,
            token = "wrong-token"
        )

        val result = createCoordinator().execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isFailure)

        assertEquals(
            MigrationLocalCommitStage.ROOM_APPLIED,
            commitStateStore.state.first()?.stage
        )

        // token不一致なのでサーバー認証もしない
        assertEquals(0, officialVerifyCalls)
    }

    /**
     * 追加テスト3：
     * 復旧時のサーバー認証に失敗したら状態を進めない。
     */
    @Test
    fun recoveryStopsWhenOfficialVerificationFails() = runBlocking {
        simulateCrashAfterIdentityCommit()

        officialVerificationResult = Result.failure(
            IllegalStateException("unauthorized")
        )

        val result = createCoordinator().execute(
            sessionId,
            newIdentity.deviceId
        )

        assertTrue(result.isFailure)

        assertEquals(1, officialVerifyCalls)

        assertEquals(
            MigrationLocalCommitStage.ROOM_APPLIED,
            commitStateStore.state.first()?.stage
        )

        // 正式identityは勝手に変更しない
        assertEquals(
            newIdentity,
            officialIdentity.value
        )
    }

    private class FakeIdentityStaging(
        private val officialIdentity: MutableStateFlow<DeviceIdentity?>,
        initial: StagedMigrationIdentity?
    ) : MigrationIdentityStaging {

        val pending = MutableStateFlow(initial)

        override val pendingMigrationIdentity:
                StateFlow<StagedMigrationIdentity?> = pending

        var commitCalls = 0
        var failCommit = false

        override suspend fun stageMigrationIdentity(
            sessionId: String,
            identity: DeviceIdentity
        ) {
            pending.value = StagedMigrationIdentity(
                sessionId = sessionId,
                identity = identity
            )
        }

        override suspend fun commitMigrationIdentity(
            sessionId: String
        ) {
            commitCalls++

            if (failCommit) {
                throw IllegalStateException(
                    "Simulated identity commit failure"
                )
            }

            val staged = pending.value
                ?: error("仮保存identityがありません")

            check(staged.sessionId == sessionId)

            officialIdentity.value = staged.identity
            pending.value = null
        }

        override suspend fun discardMigrationIdentity(
            sessionId: String
        ) {
            error("確定処理中にdiscardしてはいけません")
        }
    }

    private class FakeServerRepository(
        initial: ServerSettings?
    ) : ServerSettingsRepository {

        private val current = MutableStateFlow(initial)

        override val settings: StateFlow<ServerSettings?> =
            current

        override suspend fun save(settings: ServerSettings) {
            current.value = settings
        }
    }

    private class FakeApiClient : ApiClient {

        var verificationResult: Result<Unit> =
            Result.success(Unit)

        override suspend fun verifyDevice(
            server: ServerSettings,
            token: String
        ): Result<Unit> {
            return verificationResult
        }

        override suspend fun healthz(
            server: ServerSettings
        ): Result<Unit> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun registerDevice(
            server: ServerSettings,
            name: String,
            publicKey: String
        ): Result<RegisteredDevice> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun getDevice(
            server: ServerSettings,
            deviceId: String
        ): Result<RemoteDevice> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun createMigrationSession(
            server: ServerSettings,
            token: String
        ): Result<MigrationSessionInfo> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }

        override suspend fun claimMigrationSession(
            server: ServerSettings,
            sessionId: String,
            secret: String
        ): Result<ClaimedMigration> {
            return Result.failure(
                UnsupportedOperationException()
            )
        }
    }
}