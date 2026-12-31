package com.p2pchat.app.ui.navigation

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.core.util.Consumer
import androidx.navigation.navDeepLink
import com.p2pchat.app.notification.ChatDeepLink
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.p2pchat.app.P2PChatApp
import com.p2pchat.app.data.migration.MigrationCleanupCoordinator
import com.p2pchat.app.ui.addcontact.AddContactScreen
import com.p2pchat.app.ui.chat.ChatScreen
import com.p2pchat.app.ui.contacts.ContactsScreen
import com.p2pchat.app.ui.migration.MigrationQrScanScreen
import com.p2pchat.app.ui.migration.MigrationTestScreen
import com.p2pchat.app.ui.qr.QrScanScreen
import com.p2pchat.app.ui.qr.QrScreen
import com.p2pchat.app.ui.registration.RegistrationScreen
import com.p2pchat.app.ui.settings.SettingsScreen
import kotlin.coroutines.cancellation.CancellationException

/** 画面どうしのつながり。どの画面からどの画面へ移れるかは、ここだけに書く。 */
@Composable
fun AppNavGraph(startViewModel: StartViewModel = viewModel(factory = StartViewModel.Factory)) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val app = context.applicationContext as P2PChatApp
    val cleanupCoordinator = app.container.migrationCleanupCoordinator

    // 通知のタップ（既に開いている Activity への新しい Intent）で、その相手のチャットを開く
    val activity = context as? ComponentActivity
    DisposableEffect(activity, navController) {
        val listener = Consumer<Intent> { intent -> navController.handleDeepLink(intent) }
        activity?.addOnNewIntentListener(listener)
        onDispose { activity?.removeOnNewIntentListener(listener) }
    }

    // 登録済みかどうかが分かるまでは、何も表示しない（登録画面が一瞬見えるのを防ぐ）
    val start by startViewModel.start.collectAsStateWithLifecycle()
    val cleanupRecoveryResult by produceState<Result<MigrationCleanupCoordinator.RecoveryResult>?>(
        initialValue = null,
        cleanupCoordinator
    ) {
        value = try {
            cleanupCoordinator.inspectRecovery()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    val recoveryResult = cleanupRecoveryResult ?: return
    if (recoveryResult.isFailure) {
        Text("Cleanup\u72b6\u614b\u3092\u78ba\u8a8d\u3067\u304d\u307e\u305b\u3093\u3067\u3057\u305f\u3002\n" +
            "\u30a2\u30d7\u30ea\u3092\u518d\u8d77\u52d5\u3057\u3066\u78ba\u8a8d\u3057\u3066\u304f\u3060\u3055\u3044\u3002")
        return
    }

    val recovery = recoveryResult.getOrThrow()
    val cleanupCompleted =
        recovery.status == MigrationCleanupCoordinator.RecoveryStatus.COMPLETED
    val cleanupInProgress =
        recovery.status != MigrationCleanupCoordinator.RecoveryStatus.NONE &&
            !cleanupCompleted

    val startDestination: Any = when {
        cleanupInProgress -> MigrationTest
        cleanupCompleted -> Registration
        start == StartDestination.Loading -> return
        start == StartDestination.Registration -> Registration
        start == StartDestination.Contacts -> Contacts
        else -> return
    }

    // 再登録（身元が消えた）ら、登録画面へ戻す。戻る操作で元の画面には戻れないよう、スタックを空にする
    LaunchedEffect(startViewModel, navController, cleanupCoordinator) {
        startViewModel.identityCleared.collect {
            val latestRecovery = try {
                cleanupCoordinator.inspectRecovery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }

            if (latestRecovery.isFailure) return@collect

            val latest = latestRecovery.getOrThrow()
            val inProgress =
                latest.status != MigrationCleanupCoordinator.RecoveryStatus.NONE &&
                    latest.status != MigrationCleanupCoordinator.RecoveryStatus.COMPLETED
            if (inProgress) return@collect

            navController.navigate(Registration) {
                popUpTo(navController.graph.id) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    NavHost(navController = navController, startDestination = startDestination) {
        composable<Registration> {
            RegistrationScreen(
                onOpenSettings = { navController.navigate(Settings) },
                onRegistered = {
                    // 登録画面には戻れないようにして、連絡先一覧へ
                    navController.navigate(Contacts) { popUpTo<Registration> { inclusive = true } }
                },
            )
        }
        composable<Contacts> {
            ContactsScreen(
                onContactClick = { deviceId -> navController.navigate(Chat(deviceId)) },
                onQrClick = { navController.navigate(Qr) },
                onAddClick = { navController.navigate(AddContact) },
                onSettingsClick = { navController.navigate(Settings) },
            )
        }
        composable<Chat>(deepLinks = listOf(navDeepLink<Chat>(basePath = ChatDeepLink.BASE))) { entry ->
            ChatScreen(
                deviceId = entry.toRoute<Chat>().deviceId,
                onBack = { navController.popBackStack() },
            )
        }
        composable<AddContact> {
            AddContactScreen(
                onBack = { navController.popBackStack() },
                onAdded = { navController.popBackStack() },
            )
        }
        composable<Qr> {
            QrScreen(
                onBack = { navController.popBackStack() },
                onScanClick = { navController.navigate(QrScan) },
            )
        }
        composable<QrScan> { QrScanScreen(onBack = { navController.popBackStack() }) }
        composable<Settings> {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onMigrationTestClick = { navController.navigate(MigrationTest) },
            )
        }
        composable<MigrationTest> {
            MigrationTestScreen(
                onBack = { navController.popBackStack() },
                onScanClick = { navController.navigate(MigrationQrScan) },
            )
        }
        composable<MigrationQrScan> {
            MigrationQrScanScreen(onBack = { navController.popBackStack() })
        }
    }

    LaunchedEffect(cleanupInProgress, cleanupCompleted, navController) {
        when {
            cleanupInProgress -> navController.navigate(MigrationTest) {
                popUpTo(navController.graph.id) { inclusive = true }
                launchSingleTop = true
            }
            cleanupCompleted -> navController.navigate(Registration) {
                popUpTo(navController.graph.id) { inclusive = true }
                launchSingleTop = true
            }
        }
    }
}
