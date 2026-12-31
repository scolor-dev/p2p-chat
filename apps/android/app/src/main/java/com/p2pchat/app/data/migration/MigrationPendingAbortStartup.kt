package com.p2pchat.app.data.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * アプリ起動時に保存済みの中止要求を再試行する。
 *
 * 中止成功時だけ保存済み要求を削除する。
 * 旧端末の失効やデータ削除は行わない。
 */
class MigrationPendingAbortStartup(
    private val retryPending: suspend () -> Result<Unit>
) {

    companion object {
        private const val TAG = "MigrationAbortStartup"
    }

    fun start(scope: CoroutineScope): Job {

        println("$TAG: STARTUP_CALLED")

        return scope.launch {

            println("$TAG: RECOVERY_STARTED")

            try {
                val result = retryPending()

                if (result.isSuccess) {
                    println("$TAG: RECOVERY_COMPLETED")
                } else {
                    println("$TAG: RECOVERY_FAILED")
                }

            } catch (e: CancellationException) {

                println("$TAG: RECOVERY_CANCELLED")

                throw e

            } catch (_: Exception) {

                println("$TAG: RECOVERY_EXCEPTION")

                // 中止要求はDataStoreに残す。
                // 次回起動時に再試行する。
            }
        }
    }
}