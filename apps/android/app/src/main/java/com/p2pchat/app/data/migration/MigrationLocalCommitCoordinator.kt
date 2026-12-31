package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/**
 * 機種変更時のローカルデータ確定処理。
 *
 * 暗号化一時保存データをRoomへ反映し、
 * 仮保存identityを正式identityへ切り替える。
 *
 * 途中終了した場合は保存済み状態から再開する。
 *
 * サーバーの移行完了APIは呼ばない。
 * 旧端末の失効や一時保存データの削除も行わない。
 */
class MigrationLocalCommitCoordinator(
    private val dataStaging: MigrationDataStaging,
    private val dataStore: MigrationDataStore,
    private val identityStaging: MigrationIdentityStaging,
    private val officialIdentity: Flow<DeviceIdentity?>,
    private val migrationStateStore: MigrationStateStore,
    private val commitStateStore: MigrationLocalCommitStateStore,
    private val stagedDeviceActivation: MigrationStagedDeviceActivation,

    /**
     * 正式identityのtokenでサーバー認証を確認する。
     *
     * 未接続の場合、正式identityだけが残った状態からの
     * 自動復旧は行わない。
     */
    private val verifyOfficialIdentity:
    (suspend (DeviceIdentity) -> Result<Unit>)? = null
) {

    /**
     * 同一インスタンス内での確定処理の重複実行を防ぐ。
     */
    private val mutex = Mutex()

    /**
     * ローカル確定処理を実行・再開する。
     *
     * DEVICE_VERIFIED以降の状態でのみ実行できる。
     *
     * Room置換はトランザクション内で行われる。
     * 途中終了した場合は一時保存データから再実行する。
     */
    suspend fun execute(
        sessionId: String,
        newDeviceId: String
    ): Result<Unit> = mutex.withLock {

        if (sessionId.isBlank() || newDeviceId.isBlank()) {
            return@withLock Result.failure(
                IllegalArgumentException("移行情報が不正です")
            )
        }

        try {
            executeInternal(sessionId, newDeviceId)
            Result.success(Unit)

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun executeInternal(
        sessionId: String,
        newDeviceId: String
    ) {
        // 移行全体の状態を確認
        val migrationState = migrationStateStore.state.first()
            ?: error("機種変更の進行状態がありません")

        check(migrationState.sessionId == sessionId) {
            "移行セッションIDが一致しません"
        }

        check(migrationState.newDeviceId == newDeviceId) {
            "新端末IDが一致しません"
        }

        check(
            migrationState.stage == MigrationStage.DEVICE_VERIFIED ||
                    migrationState.stage == MigrationStage.MIGRATION_COMPLETED
        ) {
            "新端末の正式認証が完了していません"
        }

        // ローカル確定状態を確認
        val commitState = commitStateStore.state.first()

        if (commitState != null) {
            check(commitState.sessionId == sessionId) {
                "別の移行セッションが保存されています"
            }

            check(commitState.newDeviceId == newDeviceId) {
                "ローカル確定先の端末IDが一致しません"
            }
        }

        // すでに確定済みなら正式identityを照合
        if (
            commitState?.stage ==
            MigrationLocalCommitStage.IDENTITY_COMMITTED
        ) {
            checkOfficialIdentity(
                newDeviceId = newDeviceId,
                expectedTokenSha256 = commitState.tokenSha256
            )
            return
        }

        // Room置換完了後の復旧
        if (
            commitState?.stage ==
            MigrationLocalCommitStage.ROOM_APPLIED
        ) {
            resumeAfterRoomApplied(
                sessionId = sessionId,
                newDeviceId = newDeviceId,
                commitState = commitState
            )
            return
        }

        // 仮保存identityを確認
        val pending = getPendingIdentity(
            sessionId = sessionId,
            newDeviceId = newDeviceId
        )

        val tokenSha256 = sha256(pending.token)

        // すでに確定処理を開始している場合は照合値を確認
        if (commitState != null) {
            checkTokenHash(
                expected = commitState.tokenSha256,
                actual = tokenSha256
            )
        }

        // 仮保存tokenでサーバー認証を再確認
        stagedDeviceActivation.verify(
            sessionId
        ).getOrThrow()

        // 暗号化一時保存データを確認
        val migrationData = dataStaging.load(sessionId)
            ?: error("一時保存した移行データがありません")

        // 確定準備とtoken照合値を記録
        if (commitState == null) {
            commitStateStore.save(
                MigrationLocalCommitState(
                    sessionId = sessionId,
                    newDeviceId = newDeviceId,
                    stage = MigrationLocalCommitStage.PREPARED,
                    tokenSha256 = tokenSha256
                )
            )
        }

        // Room置換開始を記録
        commitStateStore.save(
            MigrationLocalCommitState(
                sessionId = sessionId,
                newDeviceId = newDeviceId,
                stage = MigrationLocalCommitStage.ROOM_APPLYING,
                tokenSha256 = tokenSha256
            )
        )

        // Roomデータをトランザクション内で置換
        //
        // ROOM_APPLYINGで途中終了した場合は、
        // 一時保存データから再実行する。
        dataStore.replaceData(migrationData)

        // Room置換完了を記録
        commitStateStore.save(
            MigrationLocalCommitState(
                sessionId = sessionId,
                newDeviceId = newDeviceId,
                stage = MigrationLocalCommitStage.ROOM_APPLIED,
                tokenSha256 = tokenSha256
            )
        )

        // 正式identityへ切り替え
        commitIdentity(
            sessionId = sessionId,
            newDeviceId = newDeviceId,
            expectedTokenSha256 = tokenSha256
        )
    }

    /**
     * Room置換完了後の復旧。
     *
     * 仮保存identityが残っていれば通常のcommitを再試行する。
     *
     * 仮保存identityが消えている場合は、
     * 正式identityと保存済みtoken照合値を確認し、
     * サーバー認証成功後に確定状態を記録する。
     */
    private suspend fun resumeAfterRoomApplied(
        sessionId: String,
        newDeviceId: String,
        commitState: MigrationLocalCommitState
    ) {
        val expectedHash = commitState.tokenSha256
            ?: error("保存済みtoken照合値がありません")

        val pending = identityStaging
            .pendingMigrationIdentity
            .first()

        if (pending != null) {

            check(pending.sessionId == sessionId) {
                "仮保存identityのセッションIDが一致しません"
            }

            check(pending.identity.deviceId == newDeviceId) {
                "仮保存identityの端末IDが一致しません"
            }

            checkTokenHash(
                expected = expectedHash,
                actual = sha256(pending.identity.token)
            )

            commitIdentity(
                sessionId = sessionId,
                newDeviceId = newDeviceId,
                expectedTokenSha256 = expectedHash
            )

            return
        }

        // 仮保存identityがない場合は、
        // 正式identityへの切り替えが完了している可能性がある。
        val current = checkOfficialIdentity(
            newDeviceId = newDeviceId,
            expectedTokenSha256 = expectedHash
        )

        // サーバー認証機能が未接続なら自動復旧しない
        val verify = verifyOfficialIdentity
            ?: error("正式identityの認証確認機能が接続されていません")

        // 正式tokenが現在も有効か確認
        verify(current).getOrThrow()

        // 正式identityとサーバー認証の確認に成功
        commitStateStore.save(
            MigrationLocalCommitState(
                sessionId = sessionId,
                newDeviceId = newDeviceId,
                stage = MigrationLocalCommitStage.IDENTITY_COMMITTED,
                tokenSha256 = expectedHash
            )
        )
    }

    /**
     * 仮保存identityを取得する。
     *
     * セッションIDと端末IDを確認する。
     */
    private suspend fun getPendingIdentity(
        sessionId: String,
        newDeviceId: String
    ): DeviceIdentity {

        val pending = identityStaging
            .pendingMigrationIdentity
            .first()
            ?: error("仮保存した認証情報がありません")

        check(pending.sessionId == sessionId) {
            "仮保存identityのセッションIDが一致しません"
        }

        check(pending.identity.deviceId == newDeviceId) {
            "仮保存identityの端末IDが一致しません"
        }

        check(pending.identity.token.isNotBlank()) {
            "仮保存した認証トークンがありません"
        }

        return pending.identity
    }

    /**
     * 仮保存identityを正式identityへ切り替える。
     *
     * deviceIdとtokenの両方を確認する。
     */
    private suspend fun commitIdentity(
        sessionId: String,
        newDeviceId: String,
        expectedTokenSha256: String
    ) {
        val pending = getPendingIdentity(
            sessionId = sessionId,
            newDeviceId = newDeviceId
        )

        checkTokenHash(
            expected = expectedTokenSha256,
            actual = sha256(pending.token)
        )

        val currentOfficial = officialIdentity.first()

        // すでに同じ認証情報へ切り替わっている場合
        if (currentOfficial == pending) {

            commitStateStore.save(
                MigrationLocalCommitState(
                    sessionId = sessionId,
                    newDeviceId = newDeviceId,
                    stage = MigrationLocalCommitStage.IDENTITY_COMMITTED,
                    tokenSha256 = expectedTokenSha256
                )
            )

            return
        }

        // 仮保存tokenで認証を再確認
        stagedDeviceActivation.verify(
            sessionId
        ).getOrThrow()

        // 正式identityへ切り替え
        identityStaging.commitMigrationIdentity(sessionId)

        // deviceIdとtokenの両方を確認
        val committed = officialIdentity.first()
            ?: error("正式identityがありません")

        check(committed == pending) {
            "正式identityへの切り替え結果が一致しません"
        }

        checkTokenHash(
            expected = expectedTokenSha256,
            actual = sha256(committed.token)
        )

        // identity確定完了を記録
        commitStateStore.save(
            MigrationLocalCommitState(
                sessionId = sessionId,
                newDeviceId = newDeviceId,
                stage = MigrationLocalCommitStage.IDENTITY_COMMITTED,
                tokenSha256 = expectedTokenSha256
            )
        )
    }

    /**
     * 正式identityを確認する。
     *
     * 保存済みtoken照合値との一致も確認する。
     */
    private suspend fun checkOfficialIdentity(
        newDeviceId: String,
        expectedTokenSha256: String?
    ): DeviceIdentity {

        val current = officialIdentity.first()
            ?: error("正式identityがありません")

        check(current.deviceId == newDeviceId) {
            "正式identityの端末IDが一致しません"
        }

        check(current.token.isNotBlank()) {
            "正式identityの認証トークンがありません"
        }

        checkTokenHash(
            expected = expectedTokenSha256,
            actual = sha256(current.token)
        )

        return current
    }

    /**
     * SHA-256照合値を比較する。
     *
     * 照合値が保存されていない場合は自動復旧しない。
     */
    private fun checkTokenHash(
        expected: String?,
        actual: String
    ) {
        check(expected != null) {
            "保存済みtoken照合値がありません"
        }

        check(
            MessageDigest.isEqual(
                expected.toByteArray(Charsets.US_ASCII),
                actual.toByteArray(Charsets.US_ASCII)
            )
        ) {
            "認証トークンの照合値が一致しません"
        }
    }

    /**
     * tokenのSHA-256照合値を生成する。
     *
     * tokenそのものは状態管理に保存しない。
     */
    private fun sha256(token: String): String {

        require(token.isNotBlank()) {
            "認証トークンがありません"
        }

        return MessageDigest
            .getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
    }
}