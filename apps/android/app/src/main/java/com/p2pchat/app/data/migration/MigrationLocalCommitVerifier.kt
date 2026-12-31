package com.p2pchat.app.data.migration

import com.p2pchat.app.data.device.DeviceIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import java.security.MessageDigest

/**
 * 機種変更のローカル確定状態を確認する。
 *
 * Room置換と正式identityへの切り替えが
 * 完了していることを確認するための部品。
 *
 * このクラス自身は以下を実行しない。
 *
 * ・Roomデータの変更
 * ・正式identityの変更
 * ・サーバーへの移行完了要求
 * ・旧端末の失効
 */
class MigrationLocalCommitVerifier(
    private val commitStateStore: MigrationLocalCommitStateStore,
    private val officialIdentity: Flow<DeviceIdentity?>
) {

    /**
     * ローカル確定が完了しているか確認する。
     *
     * 保存済みの状態、セッションID、deviceId、
     * tokenのSHA-256照合値を確認する。
     *
     * すべて一致した場合のみtrueを返す。
     */
    suspend fun isComplete(
        sessionId: String,
        newDeviceId: String
    ): Boolean {

        if (
            sessionId.isBlank() ||
            newDeviceId.isBlank()
        ) {
            return false
        }

        return try {
            val state = commitStateStore.state.first()
                ?: return false

            // ローカル確定が完了していること
            if (
                state.stage !=
                MigrationLocalCommitStage.IDENTITY_COMMITTED
            ) {
                return false
            }

            // 移行セッションIDの一致確認
            if (state.sessionId != sessionId) {
                return false
            }

            // 新端末IDの一致確認
            if (state.newDeviceId != newDeviceId) {
                return false
            }

            // 保存済みtoken照合値を確認
            val expectedHash = state.tokenSha256
                ?: return false

            if (!expectedHash.matches(Regex("[0-9a-f]{64}"))) {
                return false
            }

            // 正式identityを取得
            val identity = officialIdentity.first()
                ?: return false

            if (identity.deviceId != newDeviceId) {
                return false
            }

            if (identity.token.isBlank()) {
                return false
            }

            // 正式tokenのSHA-256を計算
            val actualHash = MessageDigest
                .getInstance("SHA-256")
                .digest(
                    identity.token.toByteArray(Charsets.UTF_8)
                )

            val expectedBytes = ByteArray(32) { index ->
                expectedHash.substring(
                    index * 2,
                    index * 2 + 2
                ).toInt(16).toByte()
            }

            // token照合値の一致確認
            MessageDigest.isEqual(
                expectedBytes,
                actualHash
            )

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            false
        }
    }
}