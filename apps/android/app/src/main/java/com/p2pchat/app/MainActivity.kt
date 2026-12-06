package com.p2pchat.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.p2pchat.app.ui.navigation.AppNavGraph
import com.p2pchat.app.ui.request.ConnectionRequestHost
import com.p2pchat.app.ui.theme.P2PChatTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // スクリーンショット・画面録画・最近のアプリ一覧のサムネイルに画面の内容を残さない。
        // Compose の Dialog は既定（SecureFlagPolicy.Inherit）でこのフラグを引き継ぐ。
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            P2PChatTheme {
                AppNavGraph()
                // どの画面にいても出す
                ConnectionRequestHost()
            }
        }
    }
}
