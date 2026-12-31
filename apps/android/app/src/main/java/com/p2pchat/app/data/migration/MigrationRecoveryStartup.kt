package com.p2pchat.app.data.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * アプリ起動時に機種変更の復旧状態を確認する。
 *
 * 判定結果を保持し、画面から参照できるようにする。
 * 旧端末の失効やデータ削除は実行しない。
 */
class MigrationRecoveryStartup(
    private val inspect: suspend () -> MigrationRecoveryResult
) {

    private val mutableState =
        MutableStateFlow<MigrationRecoveryStartupState>(
            MigrationRecoveryStartupState.NotChecked
        )

    val state: StateFlow<MigrationRecoveryStartupState> =
        mutableState

    /**
     * 復旧状態の確認を開始する。
     *
     * アプリ起動処理をブロックしない。
     */
    fun start(scope: CoroutineScope): Job {

        return scope.launch {

            mutableState.value =
                MigrationRecoveryStartupState.Checking

            try {
                val result = inspect()

                mutableState.value =
                    MigrationRecoveryStartupState.Finished(result)

            } catch (e: CancellationException) {
                throw e

            } catch (e: Exception) {
                mutableState.value =
                    MigrationRecoveryStartupState.Failed(e)
            }
        }
    }
}

/**
 * アプリ起動時の復旧確認状態。
 */
sealed interface MigrationRecoveryStartupState {

    data object NotChecked : MigrationRecoveryStartupState

    data object Checking : MigrationRecoveryStartupState

    data class Finished(
        val result: MigrationRecoveryResult
    ) : MigrationRecoveryStartupState

    data class Failed(
        val cause: Throwable
    ) : MigrationRecoveryStartupState
}