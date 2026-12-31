package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DataStoreDeviceIdentityStore
import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 旧端末Cleanupの進行管理。
 *
 * VERIFIED
 * CLEANUP_STARTED
 * ROOM_CLEARED
 * KEY_CLEARED
 * IDENTITY_CLEARED
 * COMPLETED
 *
 * 削除処理は外部から注入する。
 * 未接続の場合は実行を拒否する。
 *
 * 本番削除処理は、最終テスト完了まで接続しない。
 */
class MigrationCleanupCoordinator(
    private val cleanupSession:
    Flow<DataStoreDeviceIdentityStore.CleanupSession?>,

    private val cleanupVerifiedState:
    Flow<DataStoreDeviceIdentityStore.CleanupVerifiedState?>,

    private val officialIdentity:
    Flow<DeviceIdentity?>,

    private val checkMigrationCompleted:
    suspend () -> Result<Boolean>,

    private val progressStore:
    MigrationCleanupProgressStore? = null,

    private val clearRoomData:
    (suspend () -> Unit)? = null,

    private val deleteDeviceKey:
    (suspend () -> Unit)? = null,

    private val deviceKeyExists:
    (suspend () -> Boolean)? = null,

    /**
     * 正式identity削除処理。
     *
     * 削除対象の旧端末IDを必ず渡す。
     *
     * DataStoreDeviceIdentityStoreの
     * clearOfficialIdentityForCleanup()を
     * 接続することを想定する。
     *
     * 削除対象の照合はDataStoreの
     * 同一トランザクション内でも実施する。
     */
    private val clearOfficialIdentity:
    (suspend (String) -> Unit)? = null
) {

    /**
     * 同一Coordinator内の削除処理を直列化する。
     *
     * プロセス間排他は保証しない。
     */
    private val cleanupMutex = Mutex()

    data class CleanupReadiness(
        val sessionId: String,
        val oldDeviceId: String,
        val ready: Boolean
    )

    enum class RecoveryStatus {
        NONE,
        REVERIFY_REQUIRED,
        INTERRUPTED,
        ROOM_CLEARED_NEEDS_REVIEW,
        KEY_CLEARED_NEEDS_REVIEW,
        IDENTITY_CLEARED_NEEDS_REVIEW,
        COMPLETED
    }

    data class RecoveryResult(
        val status: RecoveryStatus,
        val sessionId: String? = null,
        val oldDeviceId: String? = null
    )

    /**
     * サーバーとローカル情報の安全確認。
     *
     * 正式identityが存在する段階で使用する。
     */
    suspend fun inspectReadiness():
            Result<CleanupReadiness> {

        return safely {
            val session = requireCleanupSession()

            val identity = checkNotNull(
                officialIdentity.first()
            ) {
                "正式identityが存在しません"
            }

            check(identity.deviceId == session.oldDeviceId) {
                "現在の端末IDと旧端末IDが一致しません"
            }

            requireServerCompletion()

            requireVerifiedState(session)

            check(officialIdentity.first() == identity) {
                "確認中に端末identityが変更されました"
            }

            check(cleanupSession.first() == session) {
                "確認中にCleanupセッションが変更されました"
            }

            CleanupReadiness(
                sessionId = session.sessionId,
                oldDeviceId = session.oldDeviceId,
                ready = true
            )
        }
    }

    /**
     * VERIFIEDを保存する。
     *
     * 実データは削除しない。
     */
    suspend fun inspectAndRecordVerified():
            Result<CleanupReadiness> {

        return safely {
            val store = requireProgressStore()

            val readiness =
                inspectReadiness().getOrThrow()

            check(readiness.ready) {
                "Cleanup安全判定が完了していません"
            }

            val session = requireCleanupSession()

            val identity = checkNotNull(
                officialIdentity.first()
            ) {
                "正式identityが失われました"
            }

            check(
                session.sessionId == readiness.sessionId &&
                        session.oldDeviceId == readiness.oldDeviceId &&
                        identity.deviceId == readiness.oldDeviceId
            ) {
                "Cleanup対象端末の情報が変更されました"
            }

            saveAndVerify(
                store = store,
                sessionId = readiness.sessionId,
                oldDeviceId = readiness.oldDeviceId,
                stage = MigrationCleanupStage.VERIFIED
            )

            readiness
        }
    }

    /**
     * CLEANUP_STARTEDを保存する。
     *
     * この処理はデータを削除しない。
     */
    suspend fun recordCleanupStarted(
        sessionId: String,
        oldDeviceId: String,
        explicitlyConfirmed: Boolean
    ): Result<Unit> {

        return safely {
            requireConfirmation(explicitlyConfirmed)

            val store = requireProgressStore()

            val existing = checkNotNull(
                store.progress.first()
            ) {
                "Cleanup確認済み状態が保存されていません"
            }

            check(
                existing.sessionId == sessionId &&
                        existing.oldDeviceId == oldDeviceId
            ) {
                "保存済みCleanup対象と一致しません"
            }

            check(
                existing.stage == MigrationCleanupStage.VERIFIED ||
                        existing.stage == MigrationCleanupStage.CLEANUP_STARTED
            ) {
                "Cleanup開始できない進行段階です"
            }

            requireReadiness(
                sessionId,
                oldDeviceId
            )

            requireCleanupIdentityMatch(
                sessionId,
                oldDeviceId
            )

            saveAndVerify(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.CLEANUP_STARTED
            )
        }
    }

    /**
     * Room削除。
     *
     * CLEANUP_STARTEDからROOM_CLEAREDへ進める。
     *
     * 削除処理は冪等である必要がある。
     */
    suspend fun executeRoomCleanup(
        sessionId: String,
        oldDeviceId: String,
        explicitlyConfirmed: Boolean
    ): Result<Unit> = cleanupMutex.withLock {

        safely {
            requireConfirmation(explicitlyConfirmed)

            val store = requireProgressStore()

            val clear = checkNotNull(clearRoomData) {
                "Room削除処理が接続されていません"
            }

            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.CLEANUP_STARTED
            )

            requireReadiness(
                sessionId,
                oldDeviceId
            )

            requireCleanupIdentityMatch(
                sessionId,
                oldDeviceId
            )

            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.CLEANUP_STARTED
            )

            clear()

            saveAndVerify(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.ROOM_CLEARED
            )
        }
    }

    /**
     * 正式Keystore秘密鍵の削除。
     *
     * ROOM_CLEAREDからKEY_CLEAREDへ進める。
     *
     * 鍵削除後に状態保存が失敗しても、
     * 冪等な削除処理によって再試行できる。
     */
    suspend fun executeKeyCleanup(
        sessionId: String,
        oldDeviceId: String,
        explicitlyConfirmed: Boolean
    ): Result<Unit> = cleanupMutex.withLock {

        safely {
            requireConfirmation(explicitlyConfirmed)

            val store = requireProgressStore()

            val deleteKey = checkNotNull(deleteDeviceKey) {
                "秘密鍵削除処理が接続されていません"
            }

            val keyExists = checkNotNull(deviceKeyExists) {
                "秘密鍵存在確認処理が接続されていません"
            }

            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.ROOM_CLEARED
            )

            requireReadiness(
                sessionId,
                oldDeviceId
            )

            requireCleanupIdentityMatch(
                sessionId,
                oldDeviceId
            )

            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.ROOM_CLEARED
            )

            deleteKey()

            check(!keyExists()) {
                "秘密鍵がまだ存在しています"
            }

            saveAndVerify(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.KEY_CLEARED
            )
        }
    }

    /**
     * 正式identityを削除する。
     *
     * 必須条件：
     *
     * - 明示的な削除確認
     * - KEY_CLEARED保存済み
     * - CleanupToken一致
     * - サーバー正式移行完了
     * - CleanupVerifiedState一致
     * - 正式秘密鍵が存在しない
     *
     * 削除対象の旧端末IDを
     * clearOfficialIdentityへ渡す。
     *
     * identity削除後に状態保存が失敗した場合、
     * KEY_CLEAREDから再試行できる。
     */
    suspend fun executeIdentityCleanup(
        sessionId: String,
        oldDeviceId: String,
        explicitlyConfirmed: Boolean
    ): Result<Unit> = cleanupMutex.withLock {

        safely {
            requireConfirmation(explicitlyConfirmed)

            val store = requireProgressStore()

            val clearIdentity =
                checkNotNull(clearOfficialIdentity) {
                    "正式identity削除処理が接続されていません"
                }

            val keyExists =
                checkNotNull(deviceKeyExists) {
                    "秘密鍵存在確認処理が接続されていません"
                }

            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.KEY_CLEARED
            )

            /*
             * identityが削除済みでも
             * CleanupTokenでサーバー確認する。
             */
            requireCleanupSessionMatch(
                sessionId,
                oldDeviceId
            )

            requireServerCompletion()

            val session = requireCleanupSession()

            requireVerifiedState(session)

            /*
             * identityが存在する場合は
             * 必ず旧端末IDと一致させる。
             *
             * 削除済みなら再試行を許可する。
             */
            val identity = officialIdentity.first()

            check(
                identity == null ||
                        identity.deviceId == oldDeviceId
            ) {
                "削除対象ではない正式identityが存在します"
            }

            /*
             * 秘密鍵が残っている状態で
             * identityを削除してはいけない。
             */
            check(!keyExists()) {
                "正式秘密鍵が残っています"
            }

            /*
             * 削除直前に進行状態を再確認する。
             */
            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.KEY_CLEARED
            )

            requireCleanupSessionMatch(
                sessionId,
                oldDeviceId
            )

            /*
             * 旧端末IDを指定して正式identityを削除。
             *
             * DataStore側でも端末IDを照合する。
             *
             * CleanupTokenは削除しない。
             */
            clearIdentity(oldDeviceId)

            /*
             * 削除結果を確認する。
             */
            check(officialIdentity.first() == null) {
                "正式identityの削除を確認できませんでした"
            }

            check(!keyExists()) {
                "正式秘密鍵が再生成されています"
            }

            /*
             * 削除後もCleanupTokenが
             * 保持されていることを確認する。
             */
            requireCleanupSessionMatch(
                sessionId,
                oldDeviceId
            )

            /*
             * 削除成功後にだけ状態保存。
             */
            saveAndVerify(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.IDENTITY_CLEARED
            )
        }
    }

    /**
     * Cleanup完了を記録する。
     *
     * この処理はデータを削除しない。
     *
     * 必須条件：
     *
     * - IDENTITY_CLEARED保存済み
     * - サーバー正式移行完了
     * - CleanupToken一致
     * - CleanupVerifiedState一致
     * - 正式identityが存在しない
     * - 正式秘密鍵が存在しない
     *
     * Room削除については、
     * 先行するROOM_CLEARED記録を前提とする。
     */
    suspend fun executeCleanupCompletion(
        sessionId: String,
        oldDeviceId: String
    ): Result<Unit> = cleanupMutex.withLock {

        safely {
            val store = requireProgressStore()

            val keyExists =
                checkNotNull(deviceKeyExists) {
                    "秘密鍵存在確認処理が接続されていません"
                }

            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.IDENTITY_CLEARED
            )

            requireCleanupSessionMatch(
                sessionId,
                oldDeviceId
            )

            requireServerCompletion()

            val session = requireCleanupSession()

            requireVerifiedState(session)

            check(officialIdentity.first() == null) {
                "正式identityが残っています"
            }

            check(!keyExists()) {
                "正式秘密鍵が残っています"
            }

            requireProgress(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.IDENTITY_CLEARED
            )

            /*
             * 完了状態を永続保存する。
             *
             * CleanupTokenは保持する。
             */
            saveAndVerify(
                store,
                sessionId,
                oldDeviceId,
                MigrationCleanupStage.COMPLETED
            )
        }
    }

    /**
     * 再起動後の復旧判定。
     *
     * 読み取り専用。
     *
     * サーバー通信や削除処理は行わない。
     */
    suspend fun inspectRecovery():
            Result<RecoveryResult> {

        return safely {
            val store = requireProgressStore()

            val progress = store.progress.first()

            if (progress == null) {
                RecoveryResult(
                    status = RecoveryStatus.NONE
                )
            } else {
                check(
                    progress.sessionId.isNotBlank() &&
                            progress.oldDeviceId.isNotBlank()
                ) {
                    "保存済みCleanup対象情報が不正です"
                }

                val status = when (progress.stage) {

                    MigrationCleanupStage.VERIFIED ->
                        RecoveryStatus.REVERIFY_REQUIRED

                    MigrationCleanupStage.CLEANUP_STARTED ->
                        RecoveryStatus.INTERRUPTED

                    MigrationCleanupStage.ROOM_CLEARED ->
                        RecoveryStatus.ROOM_CLEARED_NEEDS_REVIEW

                    MigrationCleanupStage.KEY_CLEARED ->
                        RecoveryStatus.KEY_CLEARED_NEEDS_REVIEW

                    MigrationCleanupStage.IDENTITY_CLEARED ->
                        RecoveryStatus.IDENTITY_CLEARED_NEEDS_REVIEW

                    MigrationCleanupStage.COMPLETED ->
                        RecoveryStatus.COMPLETED
                }

                RecoveryResult(
                    status = status,
                    sessionId = progress.sessionId,
                    oldDeviceId = progress.oldDeviceId
                )
            }
        }
    }

    // =====================================================
    // 共通安全確認
    // =====================================================

    private suspend fun requireCleanupSession():
            DataStoreDeviceIdentityStore.CleanupSession {

        val session = checkNotNull(
            cleanupSession.first()
        ) {
            "CleanupTokenが保存されていません"
        }

        check(
            session.sessionId.isNotBlank() &&
                    session.oldDeviceId.isNotBlank() &&
                    session.cleanupToken.isNotBlank()
        ) {
            "CleanupToken情報が不正です"
        }

        return session
    }

    private suspend fun requireCleanupSessionMatch(
        sessionId: String,
        oldDeviceId: String
    ) {
        require(
            sessionId.isNotBlank() &&
                    oldDeviceId.isNotBlank()
        ) {
            "Cleanup対象情報が不正です"
        }

        val session = requireCleanupSession()

        check(
            session.sessionId == sessionId &&
                    session.oldDeviceId == oldDeviceId
        ) {
            "Cleanupセッションと削除対象が一致しません"
        }
    }

    private suspend fun requireVerifiedState(
        session: DataStoreDeviceIdentityStore.CleanupSession
    ) {
        val verified = checkNotNull(
            cleanupVerifiedState.first()
        ) {
            "移行完了確認済み状態がありません"
        }

        check(
            verified.sessionId == session.sessionId &&
                    verified.oldDeviceId == session.oldDeviceId
        ) {
            "移行完了確認済み状態が一致しません"
        }
    }

    private suspend fun requireServerCompletion() {

        val completed =
            checkMigrationCompleted().getOrThrow()

        check(completed) {
            "サーバーで移行完了を確認できません"
        }
    }

    private suspend fun requireReadiness(
        sessionId: String,
        oldDeviceId: String
    ) {
        val readiness =
            inspectReadiness().getOrThrow()

        check(
            readiness.ready &&
                    readiness.sessionId == sessionId &&
                    readiness.oldDeviceId == oldDeviceId
        ) {
            "Cleanup安全判定と対象が一致しません"
        }
    }

    private suspend fun requireCleanupIdentityMatch(
        sessionId: String,
        oldDeviceId: String
    ) {
        requireCleanupSessionMatch(
            sessionId,
            oldDeviceId
        )

        val identity = checkNotNull(
            officialIdentity.first()
        ) {
            "正式identityが存在しません"
        }

        check(identity.deviceId == oldDeviceId) {
            "正式identityの端末IDが一致しません"
        }

        val session = requireCleanupSession()

        requireVerifiedState(session)
    }

    private fun requireConfirmation(
        explicitlyConfirmed: Boolean
    ) {
        check(explicitlyConfirmed) {
            "Cleanup実行が明示的に確認されていません"
        }
    }

    private fun requireProgressStore():
            MigrationCleanupProgressStore {

        return checkNotNull(progressStore) {
            "Cleanup進行状態の保存先が接続されていません"
        }
    }

    private suspend fun requireProgress(
        store: MigrationCleanupProgressStore,
        sessionId: String,
        oldDeviceId: String,
        stage: MigrationCleanupStage
    ) {
        val progress = checkNotNull(
            store.progress.first()
        ) {
            "Cleanup進行状態がありません"
        }

        check(
            progress.sessionId == sessionId &&
                    progress.oldDeviceId == oldDeviceId &&
                    progress.stage == stage
        ) {
            "Cleanup進行状態または対象端末が一致しません"
        }
    }

    /**
     * 状態を保存し、読み戻して確認する。
     */
    private suspend fun saveAndVerify(
        store: MigrationCleanupProgressStore,
        sessionId: String,
        oldDeviceId: String,
        stage: MigrationCleanupStage
    ) {
        store.save(
            MigrationCleanupProgress(
                sessionId = sessionId,
                oldDeviceId = oldDeviceId,
                stage = stage
            )
        )

        requireProgress(
            store,
            sessionId,
            oldDeviceId,
            stage
        )
    }

    /**
     * CancellationExceptionは握りつぶさない。
     *
     * 通常の例外だけResult.failureへ変換する。
     */
    private suspend fun <T> safely(
        block: suspend () -> T
    ): Result<T> {

        return try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}