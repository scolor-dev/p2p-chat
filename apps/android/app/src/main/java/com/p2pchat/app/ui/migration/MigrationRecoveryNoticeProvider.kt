package com.p2pchat.app.ui.migration

import com.p2pchat.app.data.migration.MigrationRecoveryStartupState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * 機種変更の復旧状態をUI向けの案内情報に変換する。
 *
 * 復旧判定やデータ変更は行わない。
 * UIはnoticeを監視するだけで案内内容を取得できる。
 */
class MigrationRecoveryNoticeProvider(
    recoveryState: StateFlow<MigrationRecoveryStartupState>
) {

    val notice: Flow<MigrationRecoveryNotice?> =
        recoveryState
            .map { state ->
                migrationRecoveryNotice(state)
            }
            .distinctUntilChanged()
}