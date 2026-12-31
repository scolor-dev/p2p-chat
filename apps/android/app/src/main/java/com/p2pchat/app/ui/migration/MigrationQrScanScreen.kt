package com.p2pchat.app.ui.migration

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.p2pchat.app.P2PChatApp
import com.p2pchat.app.data.migration.MigrationRealDataTransferTestHelper
import com.p2pchat.app.data.migration.MigrationStage
import com.p2pchat.app.ui.qr.CameraPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 新端末で機種変更用QRコードを読み取る画面。
 *
 * 開発用の接続・認証・データ転送テストを維持する。
 *
 * 正式移行の入口と確認ダイアログを追加する。
 * 正式移行は、受信→LocalCommit→安全確認→最終完了の順で実行する。
 *
 * アプリ起動時の機種変更復旧案内を表示する。
 * 復旧案内の表示によってデータ変更は行わない。
 *
 * 完了処理の手動再試行は、明示的な確認後にのみ実行する。
 *
 * QR情報が失われた場合も、保存済みの移行状態から
 * LocalCommitを手動で再開できる。
 */
@Composable
fun MigrationQrScanScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as P2PChatApp
    val coordinator = app.container.migrationFlowCoordinator
    val deviceRepository = app.container.deviceRepository
    val scope = rememberCoroutineScope()

    // アプリ起動時に確認された復旧状態を監視する。
    // MigrationRecoveryStartupはP2PChatAppで起動済み。
    // この画面から復旧処理を重複実行しない。
    // 案内の表示だけではRoom置換や旧端末失効は実行しない。
    val recoveryNotice by app.container.migrationRecoveryNoticeProvider.notice
        .collectAsState(initial = null)

    // 完了APIのUI側安全ゲート。最終的な判定はMigrationCompletionStepでも実施する。
    val migrationState by app.container.migrationStateStore.state.collectAsState(initial = null)
    val localCommitState by app.container.migrationLocalCommitStateStore.state.collectAsState(initial = null)
    val officialIdentity by deviceRepository.identity.collectAsState(initial = null)
    val pendingIdentity by app.container.migrationIdentityStaging.pendingMigrationIdentity
        .collectAsState(initial = null)

    val verifiedSession = migrationState?.takeIf {
        it.stage == MigrationStage.DEVICE_VERIFIED && !it.newDeviceId.isNullOrBlank()
    }
    val verifiedDeviceId = verifiedSession?.newDeviceId

    val isLocalCommitComplete by produceState(
        initialValue = false,
        verifiedSession?.sessionId,
        verifiedDeviceId,
        localCommitState,
        officialIdentity,
        pendingIdentity
    ) {
        value = false
        val sessionId = verifiedSession?.sessionId
        val deviceId = verifiedDeviceId
        if (sessionId != null && deviceId != null && pendingIdentity == null) {
            value = app.container.migrationLocalCommitVerifier.isComplete(sessionId, deviceId)
        }
    }

    val canComplete = verifiedSession != null &&
            verifiedDeviceId != null &&
            officialIdentity?.deviceId == verifiedDeviceId &&
            pendingIdentity == null && isLocalCommitComplete

    // 再起動後のLocalCommit復旧条件。
    // QR情報には依存せず、永続保存された状態だけを使用する。
    // 実際の確定処理でもCoordinatorが安全条件を再確認する。
    val canResumeLocalCommit = verifiedSession != null &&
            verifiedDeviceId != null &&
            !isLocalCommitComplete &&
            (
                    pendingIdentity != null ||
                            localCommitState != null
                    ) &&
            (
                    pendingIdentity == null ||
                            (
                                    pendingIdentity?.sessionId == verifiedSession.sessionId &&
                                            pendingIdentity?.identity?.deviceId == verifiedDeviceId
                                    )
                    ) &&
            (
                    localCommitState == null ||
                            (
                                    localCommitState?.sessionId == verifiedSession.sessionId &&
                                            localCommitState?.newDeviceId == verifiedDeviceId
                                    )
                    )

    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    var qrData by remember { mutableStateOf<MigrationQrData?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var connectionJob by remember { mutableStateOf<Job?>(null) }
    var connectionStatus by remember { mutableStateOf<String?>(null) }
    var authenticationStage by remember { mutableStateOf<String?>(null) }
    var showReplaceConfirmation by remember { mutableStateOf(false) }
    var formalMigrationConfirmed by remember { mutableStateOf(false) }
    var showCommitConfirmation by remember { mutableStateOf(false) }
    var showCompletionConfirmation by remember { mutableStateOf(false) }
    var showRecoveryConfirmation by remember { mutableStateOf(false) }
    var isBusy by remember { mutableStateOf(false) }

    val registrationState by produceState<MigrationRegistrationStatus>(
        initialValue = MigrationRegistrationStatus.Loading,
        deviceRepository
    ) {
        value = try {
            if (deviceRepository.identity.first() == null) {
                MigrationRegistrationStatus.NotRegistered
            } else {
                MigrationRegistrationStatus.Registered
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            MigrationRegistrationStatus.Error
        }
    }

    LaunchedEffect(Unit) {
        if (!hasPermission) launcher.launch(Manifest.permission.CAMERA)
    }
    DisposableEffect(Unit) {
        onDispose { connectionJob?.cancel() }
    }

    if (showReplaceConfirmation) {
        AlertDialog(
            onDismissRequest = { showReplaceConfirmation = false },
            title = { Text("データ引き継ぎの確認") },
            text = {
                Text(
                    "この端末はすでに登録されています。\n\n" +
                            "機種変更を実行すると、現在の連絡先、メッセージ履歴、" +
                            "端末の認証情報が引き継いだデータに置き換わります。\n\n" +
                            "現在のデータは復元できなくなる可能性があります。\n\n続行しますか？"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showReplaceConfirmation = false
                    formalMigrationConfirmed = true
                }) { Text("データを置き換えて続行") }
            },
            dismissButton = {
                TextButton(onClick = { showReplaceConfirmation = false }) { Text("キャンセル") }
            }
        )
    }

    if (showCommitConfirmation) {
        LocalCommitConfirmationDialog(
            onDismiss = { showCommitConfirmation = false },
            onConfirm = {
                showCommitConfirmation = false

                val state = migrationState
                val deviceId = state?.newDeviceId

                if (!isBusy && canResumeLocalCommit &&
                    state != null && deviceId != null &&
                    state.stage == MigrationStage.DEVICE_VERIFIED
                ) {
                    isBusy = true
                    connectionStatus = "新端末のデータを確定しています..."
                    errorMessage = null

                    connectionJob = scope.launch {
                        try {
                            // UIの状態だけに依存せず、
                            // 実行直前に保存済み状態を再確認する。
                            val latestState = app.container.migrationStateStore.state.first()
                            val latestCommit = app.container.migrationLocalCommitStateStore.state.first()
                            val latestPending = app.container.migrationIdentityStaging
                                .pendingMigrationIdentity.first()

                            check(
                                latestState?.sessionId == state.sessionId &&
                                        latestState.stage == MigrationStage.DEVICE_VERIFIED &&
                                        latestState.newDeviceId == deviceId
                            ) {
                                "保存済みの移行状態が変更されています"
                            }

                            check(
                                latestCommit == null ||
                                        (
                                                latestCommit.sessionId == state.sessionId &&
                                                        latestCommit.newDeviceId == deviceId
                                                )
                            ) {
                                "別の移行セッションのLocalCommit状態が残っています"
                            }

                            check(
                                latestPending == null ||
                                        (
                                                latestPending.sessionId == state.sessionId &&
                                                        latestPending.identity.deviceId == deviceId
                                                )
                            ) {
                                "仮保存identityが移行状態と一致しません"
                            }

                            check(latestCommit != null || latestPending != null) {
                                "復旧に必要な保存済み情報がありません"
                            }

                            coordinator.commitLocalMigration(
                                sessionId = state.sessionId,
                                newDeviceId = deviceId
                            ).getOrThrow()

                            connectionStatus = "新端末のデータと認証情報を確定しました。"

                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            connectionStatus = "ローカル確定失敗"
                            errorMessage = e.message ?: "データの確定に失敗しました"
                        } finally {
                            isBusy = false
                        }
                    }
                }
            }
        )
    }

    if (showCompletionConfirmation) {
        AlertDialog(
            onDismissRequest = { showCompletionConfirmation = false },
            title = { Text("機種変更を最終完了") },
            text = {
                Text("新端末のデータ確定を確認しました。サーバーに機種変更の完了を通知します。" +
                        "この操作により旧端末が失効します。新端末でデータを確認済みの場合のみ続行してください。")
            },
            confirmButton = {
                TextButton(onClick = {
                    showCompletionConfirmation = false
                    val state = migrationState
                    val identity = officialIdentity
                    val deviceId = state?.newDeviceId
                    if (!isBusy && canComplete && state != null && deviceId != null && identity != null) {
                        isBusy = true
                        connectionStatus = "サーバー側の機種変更を完了しています..."
                        errorMessage = null
                        connectionJob = scope.launch {
                            try {
                                check(app.container.migrationLocalCommitVerifier.isComplete(state.sessionId, deviceId)) {
                                    "ローカル確定の確認に失敗しました"
                                }
                                coordinator.completeOnNewDevice(
                                    sessionId = state.sessionId,
                                    newDeviceId = deviceId,
                                    newDeviceToken = identity.token
                                ).getOrThrow()

                                check(app.container.migrationStateStore.state.first()?.stage ==
                                        MigrationStage.MIGRATION_COMPLETED) {
                                    "サーバー側の完了を確認できませんでした"
                                }
                                connectionStatus = "機種変更が完了しました。"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                connectionStatus = "機種変更の最終完了に失敗しました"
                                errorMessage = e.message ?: "完了処理に失敗しました。手動復旧を確認してください。"
                            } finally {
                                isBusy = false
                            }
                        }
                    }
                }) { Text("旧端末を失効して完了") }
            },
            dismissButton = {
                TextButton(onClick = { showCompletionConfirmation = false }) { Text("キャンセル") }
            }
        )
    }

    if (showRecoveryConfirmation) {
        AlertDialog(
            onDismissRequest = { showRecoveryConfirmation = false },
            title = { Text("機種変更の完了処理を再試行") },
            text = {
                Text("保存済みの移行状態と正式認証情報を再確認して、サーバー側の完了を再試行します。" +
                        "成功すると旧端末は失効します。続行しますか？")
            },
            confirmButton = {
                TextButton(onClick = {
                    showRecoveryConfirmation = false
                    if (!isBusy && canComplete) {
                        isBusy = true
                        connectionStatus = "機種変更の完了処理を再試行しています..."
                        errorMessage = null
                        connectionJob = scope.launch {
                            try {
                                app.container.migrationRecoveryCoordinator.resumeCompletion().getOrThrow()
                                connectionStatus = "機種変更の完了処理が終了しました。"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                connectionStatus = "機種変更の完了処理を再試行できませんでした"
                                errorMessage = e.message ?: "復旧処理に失敗しました"
                            } finally {
                                isBusy = false
                            }
                        }
                    }
                }) { Text("再試行する") }
            },
            dismissButton = {
                TextButton(onClick = { showRecoveryConfirmation = false }) { Text("キャンセル") }
            }
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("機種変更用QRコード読み取り")

        // -------------------------------------------------
        // アプリ起動時の機種変更復旧案内
        // -------------------------------------------------
        recoveryNotice?.let { notice ->
            MigrationRecoveryNoticeContent(
                notice = notice,
                canRetry = canComplete && !isBusy,
                onRetry = { showRecoveryConfirmation = true }
            )
        }

        // -------------------------------------------------
        // 再起動後のLocalCommit復旧
        // -------------------------------------------------
        // QR情報が失われても保存済み状態から再開できる。
        // 表示だけではデータを変更しない。
        LocalCommitRecoveryControls(
            canResume = canResumeLocalCommit,
            isBusy = isBusy,
            onClick = { showCommitConfirmation = true }
        )

        // 起動時の復旧案内がない場合も、永続状態から手動復旧を選べる。
        if (recoveryNotice == null && canComplete) {
            OutlinedButton(
                onClick = { showRecoveryConfirmation = true },
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("機種変更の完了処理を再試行") }
        }

        when {
            qrData != null -> {
                Text("QRコードを読み取りました！")
                Text("セッションID：${qrData?.sessionId}")
                Text("移行情報の取得に成功しました。")
                if (migrationState?.stage != MigrationStage.MIGRATION_COMPLETED) {
                    Text("※ 正式なデータ移行の完了はまだ確認されていません。")
                }

                // -------------------------------------------------
                // 開発用：P2P接続テスト
                // -------------------------------------------------
                Button(
                    onClick = {
                        val data = qrData
                        if (data != null && !isBusy && connectionStatus == null) {
                            isBusy = true
                            connectionStatus = "P2P接続中..."
                            errorMessage = null
                            connectionJob = scope.launch {
                                try {
                                    coordinator.testNewDeviceConnection(
                                        sessionId = data.sessionId, secret = data.secret
                                    )
                                    connectionStatus = "P2P接続成功！DataChannelがOpenになりました。"
                                } catch (e: TimeoutCancellationException) {
                                    connectionStatus = "P2P接続タイムアウト"
                                    errorMessage = "接続が制限時間内に完了しませんでした。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    connectionStatus = "P2P接続失敗"
                                    errorMessage = "接続に失敗しました。サーバー設定と旧端末の待機状態を確認してください。"
                                } finally { isBusy = false }
                            }
                        }
                    },
                    enabled = !isBusy && connectionStatus == null,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("P2P接続テスト開始") }

                // -------------------------------------------------
                // 開発用：相互認証テスト
                // -------------------------------------------------
                Button(
                    onClick = {
                        val data = qrData
                        if (data != null && !isBusy && connectionStatus == null) {
                            isBusy = true
                            connectionStatus = "相互認証中..."
                            authenticationStage = "開始準備中"
                            errorMessage = null
                            connectionJob = scope.launch {
                                try {
                                    coordinator.testNewDeviceAuthentication(
                                        sessionId = data.sessionId,
                                        secret = data.secret,
                                        onStageChanged = { stage -> authenticationStage = stage }
                                    )
                                    connectionStatus = "相互認証成功！移行相手を確認できました。"
                                } catch (e: TimeoutCancellationException) {
                                    connectionStatus = "相互認証タイムアウト"
                                    errorMessage = "制限時間内に処理が完了しませんでした。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    connectionStatus = "相互認証失敗"
                                    errorMessage = when (e.message) {
                                        "P2P接続が確立されていません" -> "診断：認証開始前にP2P接続が切れています"
                                        "認証開始メッセージを送信できません" -> "診断：AUTH_HELLOの送信失敗"
                                        "認証開始メッセージが不正です" -> "診断：AUTH_HELLOの検証失敗"
                                        "AUTH_HELLO_TYPE_MISMATCH" -> "診断：認証メッセージの種類が違います"
                                        "AUTH_HELLO_SESSION_MISMATCH" -> "診断：セッションIDが一致しません"
                                        "AUTH_HELLO_ROLE_MISMATCH" -> "診断：端末の役割が一致しません"
                                        "認証証明を送信できません" -> "診断：AUTH_PROOFの送信失敗"
                                        "認証証明メッセージが不正です" -> "診断：AUTH_PROOFの検証失敗"
                                        "移行相手の認証に失敗しました" -> "診断：HMAC証明の検証失敗"
                                        else -> "診断：その他の認証エラー（${e.javaClass.simpleName}）"
                                    }
                                } finally { isBusy = false }
                            }
                        }
                    },
                    enabled = !isBusy && connectionStatus == null,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("相互認証テスト開始") }

                // -------------------------------------------------
                // 開発用：テストデータ転送
                // -------------------------------------------------
                Button(
                    onClick = {
                        val data = qrData
                        if (data != null && !isBusy && connectionStatus == null) {
                            isBusy = true
                            connectionStatus = "テストデータ受信中..."
                            errorMessage = null
                            connectionJob = scope.launch {
                                try {
                                    coordinator.testNewDeviceTransfer(
                                        sessionId = data.sessionId, secret = data.secret
                                    )
                                    connectionStatus = "テストデータ転送成功！受信内容を確認し、ACKを送信しました。"
                                } catch (e: TimeoutCancellationException) {
                                    connectionStatus = "テストデータ転送タイムアウト"
                                    errorMessage = "制限時間内に転送が完了しませんでした。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    connectionStatus = "テストデータ転送失敗"
                                    errorMessage = "転送に失敗しました。旧端末の待機状態を確認してください。"
                                } finally { isBusy = false }
                            }
                        }
                    },
                    enabled = !isBusy && connectionStatus == null,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("テストデータ受信開始") }

                // -------------------------------------------------
                // 開発用：テスト専用Roomへのデータ移行
                // -------------------------------------------------
                Button(
                    onClick = {
                        val data = qrData
                        if (data != null && !isBusy && connectionStatus == null) {
                            isBusy = true
                            connectionStatus = "テスト用Roomデータ受信中..."
                            errorMessage = null
                            connectionJob = scope.launch {
                                try {
                                    val helper = MigrationRealDataTransferTestHelper(context)
                                    val receivedData = coordinator.testNewDeviceRealDataTransfer(
                                        sessionId = data.sessionId,
                                        secret = data.secret,
                                        helper = helper
                                    )
                                    connectionStatus = "テスト用Roomデータ移行成功！" +
                                            "\n連絡先：${receivedData.contacts.size}件" +
                                            "\nメッセージ：${receivedData.messages.size}件" +
                                            "\n保存内容の検証も成功しました。"
                                } catch (e: TimeoutCancellationException) {
                                    connectionStatus = "テスト用Roomデータ転送タイムアウト"
                                    errorMessage = "制限時間内に転送が完了しませんでした。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    connectionStatus = "テスト用Roomデータ移行失敗"
                                    errorMessage = e.message ?: "Roomデータの受信・保存に失敗しました"
                                } finally { isBusy = false }
                            }
                        }
                    },
                    enabled = !isBusy && connectionStatus == null,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("テスト用Roomデータ受信開始") }

                // -------------------------------------------------
                // 正式な機種変更
                // -------------------------------------------------
                Text("正式な機種変更")
                when (registrationState) {
                    MigrationRegistrationStatus.Loading -> Text("端末の登録状態を確認しています...")
                    MigrationRegistrationStatus.Registered -> Text("この端末は登録済みです。")
                    MigrationRegistrationStatus.NotRegistered -> Text("この端末は未登録です。")
                    MigrationRegistrationStatus.Error -> Text("端末の登録状態を確認できませんでした。")
                }

                if (!formalMigrationConfirmed) {
                    Button(
                        onClick = {
                            when (registrationState) {
                                MigrationRegistrationStatus.Registered -> showReplaceConfirmation = true
                                MigrationRegistrationStatus.NotRegistered -> formalMigrationConfirmed = true
                                else -> Unit
                            }
                        },
                        enabled = !isBusy && registrationState != MigrationRegistrationStatus.Loading &&
                                registrationState != MigrationRegistrationStatus.Error,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("正式な機種変更へ進む") }
                } else {
                    Text("機種変更の実行を承認しました。")

                    // -------------------------------------------------
                    // 正式受信：暗号化一時保存と新端末登録
                    // -------------------------------------------------
                    Button(
                        onClick = {
                            val data = qrData
                            if (data != null && !isBusy && connectionStatus == null &&
                                migrationState?.sessionId != data.sessionId
                            ) {
                                isBusy = true
                                connectionStatus = "正式な機種変更データを受信中..."
                                errorMessage = null
                                connectionJob = scope.launch {
                                    try {
                                        coordinator.receiveOnNewDevice(
                                            sessionId = data.sessionId,
                                            secret = data.secret,
                                            deviceName = android.os.Build.MODEL
                                        )
                                        connectionStatus = "正式データの暗号化一時保存と新端末登録が完了しました。"
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        connectionStatus = "正式データ受信失敗"
                                        errorMessage = e.message ?: "正式データの受信に失敗しました"
                                    } finally { isBusy = false }
                                }
                            }
                        },
                        enabled = !isBusy && connectionStatus == null &&
                                migrationState?.sessionId != qrData?.sessionId,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("正式な機種変更データを受信") }

                    // -------------------------------------------------
                    // LocalCommit：Roomと正式identityの確定
                    // -------------------------------------------------
                    Text("新端末のデータ確定")
                    Text("正式認証後に、一時保存データをRoomへ反映し、仮保存した認証情報を正式な認証情報へ切り替えます。")
                    Button(
                        onClick = { showCommitConfirmation = true },
                        enabled = !isBusy && canResumeLocalCommit &&
                                migrationState?.sessionId == qrData?.sessionId,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("新端末のデータを確定") }

                    // -------------------------------------------------
                    // サーバー側の移行完了
                    // -------------------------------------------------
                    Text("機種変更の最終確定")
                    Text("LocalCommitの成功と正式identityの一致を確認した後に、旧端末の失効を伴う最終完了を実行します。")
                    Button(
                        onClick = { showCompletionConfirmation = true },
                        enabled = !isBusy && canComplete &&
                                migrationState?.sessionId == qrData?.sessionId,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("機種変更を完了する") }

                    OutlinedButton(
                        onClick = { formalMigrationConfirmed = false },
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("画面上の正式移行操作を閉じる") }
                    Text("※ この操作はサーバー側のpending登録を中止しません。")
                }

                if (migrationState?.stage == MigrationStage.MIGRATION_COMPLETED) {
                    Text("機種変更は完了済みです。")
                }
                connectionStatus?.let { Text(it) }
                authenticationStage?.let { Text("診断：$authenticationStage") }
                errorMessage?.let { Text(it) }
            }

            !hasPermission -> {
                Text("カメラの使用許可が必要です。")
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                    Text("カメラを許可")
                }
            }

            else -> {
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    CameraPreview(onQrScanned = { content ->
                        if (qrData == null) {
                            val parsed = parseMigrationQr(content)
                            if (parsed != null) {
                                qrData = parsed
                                errorMessage = null
                            } else {
                                errorMessage = "機種変更用のQRコードではありません。"
                            }
                        }
                    })
                }
                errorMessage?.let { Text(it) }
            }
        }

        // QR再読み取りなしの復旧結果も表示する。
        if (qrData == null) {
            connectionStatus?.let { Text(it) }
            errorMessage?.let { Text(it) }
        }

        Button(
            onClick = { connectionJob?.cancel(); onBack() },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) { Text("戻る") }
    }
}

/**
 * QR情報を使わないLocalCommit復旧ボタン。
 * 表示とクリック通知のみを担当し、データの変更は行わない。
 */
@Composable
internal fun LocalCommitRecoveryControls(
    canResume: Boolean,
    isBusy: Boolean,
    onClick: () -> Unit
) {
    if (!canResume) return

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("保存済みの機種変更があります")
        Text(
            "新端末の認証状態と保存済みの移行情報を確認しました。" +
                    "LocalCommitを手動で実行・再開できます。" +
                    "確定すると現在の連絡先とメッセージ履歴が置き換わる可能性があります。"
        )
        OutlinedButton(
            onClick = onClick,
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("保存済みの機種変更を再開")
        }
    }
}

/**
 * LocalCommitの確認ダイアログ。
 * 実行前の安全確認と確定処理は呼び出し側で行う。
 */
@Composable
internal fun LocalCommitConfirmationDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新端末のデータを確定") },
        text = {
            Text(
                "保存済みの移行状態を確認してLocalCommitを実行・再開します。\n\n" +
                        "暗号化一時保存したデータで、この端末の連絡先とメッセージ履歴を置き換えます。" +
                        "端末の正式な認証情報も切り替えます。\n\n" +
                        "元のデータを復元できない可能性があります。続行しますか？"
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("確定する") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("キャンセル") }
        }
    )
}

/** 新端末の登録状態。 */
private enum class MigrationRegistrationStatus {
    Loading, NotRegistered, Registered, Error
}

/**
 * 機種変更の復旧案内を表示する。
 * 表示専用のComposable。Room置換やサーバー通信は行わない。
 * 再試行操作は呼び出し側で安全条件を確認する。
 */
@Composable
private fun MigrationRecoveryNoticeContent(
    notice: MigrationRecoveryNotice,
    canRetry: Boolean = false,
    onRetry: () -> Unit = {}
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("機種変更の状態")
        Text(notice.title)
        Text(notice.message)
        Text("機種変更の復旧操作")
        Text("ローカル確定と正式認証情報を確認できた場合のみ、手動で完了処理を再試行できます。")
        Button(
            onClick = onRetry,
            enabled = canRetry,
            modifier = Modifier.fillMaxWidth()
        ) { Text("機種変更の完了処理を再試行") }
    }
}

/**
 * 開発用Preview。
 * 実際の移行状態や正式identityは変更しない。
 * サーバー通信も実行しない。
 */
@Preview(name = "機種変更の復旧案内", showBackground = true)
@Composable
private fun MigrationRecoveryNoticePreview() {
    Column(modifier = Modifier.padding(16.dp)) {
        MigrationRecoveryNoticeContent(
            notice = MigrationRecoveryNotice(
                title = "新端末の認証を確認しました",
                message = "新端末の正式認証が確認できました。" +
                        "ただし、機種変更全体の完了はまだ確認されていません。" +
                        "旧端末のデータは削除しないでください。"
            )
        )
    }
}