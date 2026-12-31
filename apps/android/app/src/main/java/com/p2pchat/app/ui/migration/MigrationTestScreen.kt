package com.p2pchat.app.ui.migration

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.p2pchat.app.P2PChatApp
import com.p2pchat.app.data.migration.MigrationCleanupCoordinator
import com.p2pchat.app.data.migration.MigrationRealDataTransferTestHelper
import com.p2pchat.app.data.network.MigrationSessionInfo
import com.p2pchat.app.ui.qr.createQrBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

@Composable
fun MigrationTestScreen(
    onBack: () -> Unit,
    onScanClick: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as P2PChatApp

    val coordinator = app.container.migrationFlowCoordinator
    val cleanupCoordinator = app.container.migrationCleanupCoordinator

    val scope = rememberCoroutineScope()

    var sessionInfo by remember {
        mutableStateOf<MigrationSessionInfo?>(null)
    }

    var isLoading by remember {
        mutableStateOf(false)
    }

    var errorMessage by remember {
        mutableStateOf<String?>(null)
    }

    var connectionJob by remember {
        mutableStateOf<Job?>(null)
    }

    var connectionStatus by remember {
        mutableStateOf<String?>(null)
    }

    var showFormalConfirmation by remember {
        mutableStateOf(false)
    }

    // =====================================================
    // Cleanup UI状態
    // =====================================================

    var cleanupRecovery by remember {
        mutableStateOf<MigrationCleanupCoordinator.RecoveryResult?>(null)
    }

    var cleanupMessage by remember {
        mutableStateOf<String?>(null)
    }

    var cleanupError by remember {
        mutableStateOf<String?>(null)
    }

    var cleanupBusy by remember {
        mutableStateOf(true)
    }

    var showCleanupConfirmation by remember {
        mutableStateOf(false)
    }

    /**
     * 保存済みCleanup状態を読み取る。
     *
     * 削除・サーバー通信・進行状態変更は行わない。
     */
    suspend fun refreshCleanupRecovery() {
        cleanupRecovery =
            cleanupCoordinator.inspectRecovery().getOrThrow()
    }

    /**
     * 画面表示時にCleanup復旧状態を確認する。
     *
     * 自動削除は行わない。
     */
    LaunchedEffect(cleanupCoordinator) {
        cleanupBusy = true
        cleanupError = null

        try {
            refreshCleanupRecovery()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cleanupError =
                e.message ?: "Cleanup状態を読み取れませんでした"
        } finally {
            cleanupBusy = false
        }
    }

    DisposableEffect(coordinator) {
        onDispose {
            connectionJob?.cancel()
            coordinator.cancelOldDeviceMigration()
        }
    }

    // =====================================================
    // 正式移行の確認ダイアログ
    // =====================================================

    if (showFormalConfirmation) {
        AlertDialog(
            onDismissRequest = {
                showFormalConfirmation = false
            },
            title = {
                Text("正式な機種変更")
            },
            text = {
                Text(
                    "旧端末の連絡先とメッセージ履歴を新端末へ送信します。\n\n" +
                            "新端末の登録と承認も行われます。\n\n" +
                            "機種変更が完了するまでは、" +
                            "旧端末のデータを削除しないでください。\n\n" +
                            "続行しますか？"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showFormalConfirmation = false

                        val session = sessionInfo

                        if (
                            session != null &&
                            connectionJob?.isActive != true &&
                            connectionStatus == null
                        ) {
                            connectionStatus =
                                "正式な機種変更データを送信しています..."

                            errorMessage = null

                            connectionJob = scope.launch {
                                try {
                                    coordinator.sendFromOldDevice(session)

                                    connectionStatus =
                                        "正式データの送信と新端末の登録処理が終了しました。" +
                                                "\n機種変更全体の完了は新端末で確認してください。"

                                } catch (e: TimeoutCancellationException) {
                                    connectionStatus =
                                        "正式データ送信タイムアウト"

                                    errorMessage =
                                        "制限時間内に転送が完了しませんでした。"

                                } catch (e: CancellationException) {
                                    throw e

                                } catch (e: Exception) {
                                    connectionStatus =
                                        "正式データ送信失敗"

                                    errorMessage =
                                        e.message
                                            ?: "正式データの送信に失敗しました"
                                }
                            }
                        }
                    }
                ) {
                    Text("送信する")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showFormalConfirmation = false
                    }
                ) {
                    Text("キャンセル")
                }
            }
        )
    }

    // =====================================================
    // Cleanup削除確認ダイアログ
    // =====================================================

    if (showCleanupConfirmation) {
        val recovery = cleanupRecovery

        AlertDialog(
            onDismissRequest = {
                if (!cleanupBusy) {
                    showCleanupConfirmation = false
                }
            },
            title = {
                Text("旧端末Cleanupの確認")
            },
            text = {
                Text(
                    "機種変更後の旧端末データを削除します。\n\n" +
                            "削除対象には、連絡先・メッセージ履歴・" +
                            "正式秘密鍵・正式identityが含まれます。\n\n" +
                            "削除したデータは、この端末上では復元できません。\n\n" +
                            "新端末への移行が完了し、" +
                            "必要なデータが新端末に存在することを確認してください。\n\n" +
                            "Cleanupは保存済みの段階に従って進みます。\n" +
                            "今回実行するのは次の1段階だけです。\n\n" +
                            cleanupActionDescription(recovery?.status) +
                            "\n\n続行しますか？"
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !cleanupBusy,
                    onClick = {
                        showCleanupConfirmation = false

                        if (cleanupBusy) {
                            return@TextButton
                        }

                        cleanupBusy = true
                        cleanupError = null
                        cleanupMessage =
                            "Cleanup処理を確認しています..."

                        scope.launch {
                            try {
                                /*
                                 * 実行直前に永続状態を再取得する。
                                 *
                                 * ダイアログ表示時から状態が変化した場合、
                                 * 古い状態で削除を開始しない。
                                 */
                                val latest =
                                    cleanupCoordinator
                                        .inspectRecovery()
                                        .getOrThrow()

                                check(latest == recovery) {
                                    "Cleanup状態が変更されました。" +
                                            "状態を再確認してください。"
                                }

                                val sessionId = checkNotNull(
                                    latest.sessionId
                                ) {
                                    "CleanupセッションIDがありません"
                                }

                                val oldDeviceId = checkNotNull(
                                    latest.oldDeviceId
                                ) {
                                    "削除対象の旧端末IDがありません"
                                }

                                when (latest.status) {

                                    /*
                                     * VERIFIED保存済み。
                                     *
                                     * RecoveryStatusでは
                                     * REVERIFY_REQUIREDとして表現される。
                                     */
                                    MigrationCleanupCoordinator
                                        .RecoveryStatus.REVERIFY_REQUIRED -> {

                                        cleanupCoordinator
                                            .recordCleanupStarted(
                                                sessionId = sessionId,
                                                oldDeviceId = oldDeviceId,
                                                explicitlyConfirmed = true
                                            )
                                            .getOrThrow()

                                        cleanupMessage =
                                            "Cleanup開始状態を保存しました。" +
                                                    "次はRoomデータ削除です。"
                                    }

                                    /*
                                     * CLEANUP_STARTED保存済み。
                                     */
                                    MigrationCleanupCoordinator
                                        .RecoveryStatus.INTERRUPTED -> {

                                        cleanupCoordinator
                                            .executeRoomCleanup(
                                                sessionId = sessionId,
                                                oldDeviceId = oldDeviceId,
                                                explicitlyConfirmed = true
                                            )
                                            .getOrThrow()

                                        cleanupMessage =
                                            "旧端末のRoomデータ削除が完了しました。"
                                    }

                                    /*
                                     * ROOM_CLEARED保存済み。
                                     */
                                    MigrationCleanupCoordinator
                                        .RecoveryStatus.ROOM_CLEARED_NEEDS_REVIEW -> {

                                        cleanupCoordinator
                                            .executeKeyCleanup(
                                                sessionId = sessionId,
                                                oldDeviceId = oldDeviceId,
                                                explicitlyConfirmed = true
                                            )
                                            .getOrThrow()

                                        cleanupMessage =
                                            "正式Keystore秘密鍵の削除が完了しました。"
                                    }

                                    /*
                                     * KEY_CLEARED保存済み。
                                     */
                                    MigrationCleanupCoordinator
                                        .RecoveryStatus.KEY_CLEARED_NEEDS_REVIEW -> {

                                        cleanupCoordinator
                                            .executeIdentityCleanup(
                                                sessionId = sessionId,
                                                oldDeviceId = oldDeviceId,
                                                explicitlyConfirmed = true
                                            )
                                            .getOrThrow()

                                        cleanupMessage =
                                            "正式identityの削除が完了しました。"
                                    }

                                    /*
                                     * IDENTITY_CLEARED保存済み。
                                     */
                                    MigrationCleanupCoordinator
                                        .RecoveryStatus.IDENTITY_CLEARED_NEEDS_REVIEW -> {

                                        cleanupCoordinator
                                            .executeCleanupCompletion(
                                                sessionId = sessionId,
                                                oldDeviceId = oldDeviceId
                                            )
                                            .getOrThrow()

                                        cleanupMessage =
                                            "旧端末Cleanupが正式に完了しました。"
                                    }

                                    else -> {
                                        error(
                                            "現在の状態ではCleanupを実行できません"
                                        )
                                    }
                                }

                            } catch (e: CancellationException) {
                                throw e

                            } catch (e: Exception) {
                                cleanupError =
                                    e.message ?: "Cleanup処理に失敗しました"

                                cleanupMessage = null

                            } finally {
                                /*
                                 * 成功・失敗のどちらでも
                                 * 永続状態を再取得する。
                                 */
                                try {
                                    refreshCleanupRecovery()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    cleanupRecovery = null
                                    cleanupError =
                                        "Cleanup状態の再取得に失敗しました: " +
                                                (e.message ?: "不明なエラー")
                                }

                                cleanupBusy = false
                            }
                        }
                    }
                ) {
                    Text("この段階を実行")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !cleanupBusy,
                    onClick = {
                        showCleanupConfirmation = false
                    }
                ) {
                    Text("中止")
                }
            }
        )
    }

    // =====================================================
    // メイン画面
    // =====================================================

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        Text("機種変更テスト（旧端末）")

        Button(
            onClick = {
                if (!isLoading && sessionInfo == null) {
                    isLoading = true
                    errorMessage = null
                    connectionStatus = null

                    scope.launch {
                        try {
                            sessionInfo =
                                coordinator.startOldDeviceMigration()

                        } catch (e: CancellationException) {
                            throw e

                        } catch (e: Exception) {
                            errorMessage =
                                e.message ?: "セッション作成に失敗しました"

                        } finally {
                            isLoading = false
                        }
                    }
                }
            },
            enabled = !isLoading && sessionInfo == null,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (isLoading) "作成中..."
                else "移行セッションを作成"
            )
        }

        sessionInfo?.let { session ->

            Text("セッション作成成功")

            Text("セッションID")
            Text(session.sessionId)

            Text("有効期限")
            Text(session.expiresAt)

            Text("新端末でこのQRコードを読み取ってください")

            MigrationQrCode(session)

            // -------------------------------------------------
            // P2P接続テスト
            // -------------------------------------------------

            Button(
                onClick = {
                    if (
                        connectionJob?.isActive != true &&
                        connectionStatus == null
                    ) {
                        connectionStatus =
                            "P2P接続を待機しています..."

                        errorMessage = null

                        connectionJob = scope.launch {
                            try {
                                coordinator.testOldDeviceConnection(session)

                                connectionStatus =
                                    "P2P接続成功！DataChannelがOpenになりました。"

                            } catch (e: TimeoutCancellationException) {
                                connectionStatus =
                                    "P2P接続タイムアウト"

                                errorMessage =
                                    "接続確認がタイムアウトしました。"

                            } catch (e: CancellationException) {
                                throw e

                            } catch (e: Exception) {
                                connectionStatus =
                                    "P2P接続失敗"

                                errorMessage =
                                    e.message ?: "接続に失敗しました"
                            }
                        }
                    }
                },
                enabled = connectionJob?.isActive != true &&
                        connectionStatus == null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("P2P接続を待機")
            }

            // -------------------------------------------------
            // 相互認証テスト
            // -------------------------------------------------

            Button(
                onClick = {
                    if (
                        connectionJob?.isActive != true &&
                        connectionStatus == null
                    ) {
                        connectionStatus =
                            "相互認証を待機しています..."

                        errorMessage = null

                        connectionJob = scope.launch {
                            try {
                                coordinator.testOldDeviceAuthentication(
                                    session
                                )

                                connectionStatus =
                                    "相互認証成功！移行相手を確認できました。"

                            } catch (e: TimeoutCancellationException) {
                                connectionStatus =
                                    "相互認証タイムアウト"

                                errorMessage =
                                    "認証が制限時間内に完了しませんでした。"

                            } catch (e: CancellationException) {
                                throw e

                            } catch (e: Exception) {
                                connectionStatus =
                                    "相互認証失敗"

                                errorMessage =
                                    "認証に失敗しました。接続状態を確認してください。"
                            }
                        }
                    }
                },
                enabled = connectionJob?.isActive != true &&
                        connectionStatus == null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("相互認証を待機")
            }

            // -------------------------------------------------
            // テストデータ転送
            // -------------------------------------------------

            Button(
                onClick = {
                    if (
                        connectionJob?.isActive != true &&
                        connectionStatus == null
                    ) {
                        connectionStatus =
                            "テストデータ送信を待機しています..."

                        errorMessage = null

                        connectionJob = scope.launch {
                            try {
                                coordinator.testOldDeviceTransfer(session)

                                connectionStatus =
                                    "テストデータ転送成功！新端末からACKを受信しました。"

                            } catch (e: TimeoutCancellationException) {
                                connectionStatus =
                                    "テストデータ転送タイムアウト"

                                errorMessage =
                                    "制限時間内に転送が完了しませんでした。"

                            } catch (e: CancellationException) {
                                throw e

                            } catch (e: Exception) {
                                connectionStatus =
                                    "テストデータ転送失敗"

                                errorMessage =
                                    "転送に失敗しました。接続状態を確認してください。"
                            }
                        }
                    }
                },
                enabled = connectionJob?.isActive != true &&
                        connectionStatus == null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("テストデータ送信を待機")
            }

            // -------------------------------------------------
            // テスト専用Room転送
            // -------------------------------------------------

            Button(
                onClick = {
                    if (
                        connectionJob?.isActive != true &&
                        connectionStatus == null
                    ) {
                        connectionStatus =
                            "テスト用Roomデータ送信を待機しています..."

                        errorMessage = null

                        connectionJob = scope.launch {
                            try {
                                val helper =
                                    MigrationRealDataTransferTestHelper(
                                        context
                                    )

                                coordinator.testOldDeviceRealDataTransfer(
                                    sessionInfo = session,
                                    helper = helper
                                )

                                connectionStatus =
                                    "テスト用Roomデータ転送成功！新端末から保存完了ACKを受信しました。"

                            } catch (e: TimeoutCancellationException) {
                                connectionStatus =
                                    "テスト用Roomデータ転送タイムアウト"

                                errorMessage =
                                    "制限時間内に転送が完了しませんでした。"

                            } catch (e: CancellationException) {
                                throw e

                            } catch (e: Exception) {
                                connectionStatus =
                                    "テスト用Roomデータ転送失敗"

                                errorMessage =
                                    e.message
                                        ?: "Roomデータの転送に失敗しました"
                            }
                        }
                    }
                },
                enabled = connectionJob?.isActive != true &&
                        connectionStatus == null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("テスト用Roomデータ送信を待機")
            }

            // -------------------------------------------------
            // 正式な機種変更
            // -------------------------------------------------

            Text("正式な機種変更")

            Text(
                "旧端末の正式データを新端末へ送信します。" +
                        "新端末側の正式受信処理と合わせて使用してください。"
            )

            Button(
                onClick = {
                    showFormalConfirmation = true
                },
                enabled = connectionJob?.isActive != true &&
                        connectionStatus == null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("正式な機種変更データを送信")
            }

            connectionStatus?.let { status ->
                Text(status)
            }

            Text(
                text = when {
                    connectionJob == null ->
                        "診断：Job未作成"

                    connectionJob?.isActive == true ->
                        "診断：Job実行中"

                    connectionJob?.isCancelled == true ->
                        "診断：Jobキャンセル済み"

                    connectionJob?.isCompleted == true ->
                        "診断：Job終了済み"

                    else ->
                        "診断：Job開始待ち"
                }
            )

            OutlinedButton(
                onClick = {
                    connectionJob?.cancel()
                    connectionJob = null

                    coordinator.cancelOldDeviceMigration()

                    sessionInfo = null
                    connectionStatus = null
                    errorMessage = null
                    showFormalConfirmation = false
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("キャンセル")
            }
        }

        errorMessage?.let { message ->
            Text("エラー: $message")
        }

        // =====================================================
        // 旧端末Cleanup
        // =====================================================

        Text("旧端末Cleanup")

        Text(
            "機種変更が正式に完了した後、" +
                    "旧端末の連絡先・メッセージ履歴・" +
                    "秘密鍵・identityを安全な順序で削除します。"
        )

        if (cleanupBusy) {
            CircularProgressIndicator()
        }

        Text(
            "Cleanup状態: " +
                    cleanupStatusDescription(cleanupRecovery?.status)
        )

        cleanupRecovery?.let { recovery ->

            recovery.sessionId?.let {
                Text("CleanupセッションID: $it")
            }

            recovery.oldDeviceId?.let {
                Text("削除対象端末ID: $it")
            }
        }

        cleanupMessage?.let {
            Text(it)
        }

        cleanupError?.let {
            Text("Cleanupエラー: $it")
        }

        OutlinedButton(
            onClick = {
                if (!cleanupBusy) {
                    cleanupBusy = true
                    cleanupError = null
                    cleanupMessage = null

                    scope.launch {
                        try {
                            refreshCleanupRecovery()

                            cleanupMessage =
                                "保存済みCleanup状態を確認しました。"

                        } catch (e: CancellationException) {
                            throw e

                        } catch (e: Exception) {
                            cleanupRecovery = null
                            cleanupError =
                                e.message ?: "Cleanup状態の確認に失敗しました"

                        } finally {
                            cleanupBusy = false
                        }
                    }
                }
            },
            enabled = !cleanupBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Cleanup状態を再確認")
        }

        /*
         * NONEの場合のみサーバー完了確認を行う。
         *
         * VERIFIED保存後は
         * REVERIFY_REQUIREDとして復旧判定される。
         *
         * この操作では実データを削除しない。
         */
        if (
            cleanupRecovery?.status ==
            MigrationCleanupCoordinator.RecoveryStatus.NONE
        ) {
            Button(
                onClick = {
                    if (!cleanupBusy) {
                        cleanupBusy = true
                        cleanupError = null
                        cleanupMessage =
                            "サーバーの移行完了と旧端末IDを確認しています..."

                        scope.launch {
                            try {
                                val readiness =
                                    cleanupCoordinator
                                        .inspectAndRecordVerified()
                                        .getOrThrow()

                                check(readiness.ready) {
                                    "Cleanup安全確認が完了していません"
                                }

                                cleanupMessage =
                                    "サーバー移行完了・旧端末ID照合が成功しました。" +
                                            "Cleanup実行前の確認状態を保存しました。"

                            } catch (e: CancellationException) {
                                throw e

                            } catch (e: Exception) {
                                cleanupError =
                                    e.message
                                        ?: "Cleanup安全確認に失敗しました"

                                cleanupMessage = null

                            } finally {
                                try {
                                    refreshCleanupRecovery()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    cleanupRecovery = null
                                    cleanupError =
                                        "Cleanup状態の再取得に失敗しました: " +
                                                (e.message ?: "不明なエラー")
                                }

                                cleanupBusy = false
                            }
                        }
                    }
                },
                enabled = !cleanupBusy &&
                        connectionJob?.isActive != true,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("サーバー完了・Cleanup安全確認")
            }
        }

        /*
         * 保存済み段階が実行可能な場合だけ
         * Cleanup確認ダイアログを表示する。
         *
         * 1回の確認につき1段階のみ進める。
         */
        val cleanupExecutable =
            when (cleanupRecovery?.status) {

                MigrationCleanupCoordinator.RecoveryStatus.REVERIFY_REQUIRED,
                MigrationCleanupCoordinator.RecoveryStatus.INTERRUPTED,
                MigrationCleanupCoordinator.RecoveryStatus.ROOM_CLEARED_NEEDS_REVIEW,
                MigrationCleanupCoordinator.RecoveryStatus.KEY_CLEARED_NEEDS_REVIEW,
                MigrationCleanupCoordinator.RecoveryStatus.IDENTITY_CLEARED_NEEDS_REVIEW ->
                    true

                else -> false
            }

        if (cleanupExecutable) {
            Text(
                cleanupActionDescription(
                    cleanupRecovery?.status
                )
            )

            Button(
                onClick = {
                    showCleanupConfirmation = true
                },
                enabled = !cleanupBusy &&
                        connectionJob?.isActive != true,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("次のCleanup段階を確認")
            }
        }

        if (
            cleanupRecovery?.status ==
            MigrationCleanupCoordinator.RecoveryStatus.COMPLETED
        ) {
            Text(
                "旧端末Cleanupは完了しています。" +
                        "削除処理を再実行する必要はありません。"
            )
        }

        // =====================================================
        // 画面遷移
        // =====================================================

        if (sessionInfo == null) {
            OutlinedButton(
                onClick = onScanClick,
                enabled = !isLoading && !cleanupBusy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("新端末：移行用QRコードを読み取る")
            }
        }

        OutlinedButton(
            onClick = onBack,
            enabled = !cleanupBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("戻る")
        }
    }
}

/**
 * Cleanupの保存済み状態を画面表示用に変換する。
 */
private fun cleanupStatusDescription(
    status: MigrationCleanupCoordinator.RecoveryStatus?
): String {

    return when (status) {

        null ->
            "未取得"

        MigrationCleanupCoordinator.RecoveryStatus.NONE ->
            "Cleanup記録なし"

        MigrationCleanupCoordinator.RecoveryStatus.REVERIFY_REQUIRED ->
            "VERIFIED保存済み・Cleanup開始待ち"

        MigrationCleanupCoordinator.RecoveryStatus.INTERRUPTED ->
            "Cleanup開始済み・Room削除待ち"

        MigrationCleanupCoordinator.RecoveryStatus.ROOM_CLEARED_NEEDS_REVIEW ->
            "Room削除済み・秘密鍵削除待ち"

        MigrationCleanupCoordinator.RecoveryStatus.KEY_CLEARED_NEEDS_REVIEW ->
            "秘密鍵削除済み・identity削除待ち"

        MigrationCleanupCoordinator.RecoveryStatus.IDENTITY_CLEARED_NEEDS_REVIEW ->
            "identity削除済み・完了記録待ち"

        MigrationCleanupCoordinator.RecoveryStatus.COMPLETED ->
            "Cleanup完了"
    }
}

/**
 * 次のCleanup操作を説明する。
 *
 * この関数は表示専用。
 * 削除処理は実行しない。
 */
private fun cleanupActionDescription(
    status: MigrationCleanupCoordinator.RecoveryStatus?
): String {

    return when (status) {

        MigrationCleanupCoordinator.RecoveryStatus.REVERIFY_REQUIRED ->
            "Cleanup開始状態を保存します。データは削除しません。"

        MigrationCleanupCoordinator.RecoveryStatus.INTERRUPTED ->
            "旧端末のRoomデータを削除します。"

        MigrationCleanupCoordinator.RecoveryStatus.ROOM_CLEARED_NEEDS_REVIEW ->
            "旧端末の正式Keystore秘密鍵を削除します。"

        MigrationCleanupCoordinator.RecoveryStatus.KEY_CLEARED_NEEDS_REVIEW ->
            "旧端末の正式identityを削除します。"

        MigrationCleanupCoordinator.RecoveryStatus.IDENTITY_CLEARED_NEEDS_REVIEW ->
            "Cleanup完了状態を保存します。"

        MigrationCleanupCoordinator.RecoveryStatus.COMPLETED ->
            "Cleanupは完了しています。"

        else ->
            "現在はCleanupを実行できません。"
    }
}

/**
 * 移行セッション情報をQRコードに変換する。
 *
 * secretは認証情報なので、
 * ログや通常のテキストには出力しない。
 */
@Composable
private fun MigrationQrCode(
    session: MigrationSessionInfo
) {

    val migrationUrl = remember(
        session.sessionId,
        session.secret
    ) {
        Uri.Builder()
            .scheme("p2pchat")
            .authority("migration")
            .appendQueryParameter(
                "sessionId",
                session.sessionId
            )
            .appendQueryParameter(
                "secret",
                session.secret
            )
            .build()
            .toString()
    }

    val qrResult by produceState<Result<ImageBitmap>?>(
        initialValue = null,
        migrationUrl
    ) {
        value = try {
            Result.success(
                withContext(Dispatchers.Default) {
                    createQrBitmap(migrationUrl)
                        .asImageBitmap()
                }
            )

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    when {
        qrResult == null -> {
            CircularProgressIndicator()
        }

        qrResult!!.isSuccess -> {
            Image(
                bitmap = qrResult!!.getOrThrow(),
                contentDescription = "機種変更用QRコード",
                modifier = Modifier.size(280.dp)
            )
        }

        else -> {
            Text("QRコードの生成に失敗しました")
        }
    }
}