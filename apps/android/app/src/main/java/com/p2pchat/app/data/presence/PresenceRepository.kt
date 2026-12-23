package com.p2pchat.app.data.presence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 連絡先の公開オンライン状態（プレゼンス）と、自分の公開表示設定のサーバー同期を担当する。
 *
 * 実際の通信接続（WebSocket / P2P）の遮断は行わず、表示用の状態管理のみを扱う。
 */
interface PresenceRepository {
    /** 端末 ID ごとの公開オンライン状態。照会結果がない端末は map に含まれない。 */
    val onlineStatuses: StateFlow<Map<String, Boolean>>

    /** シグナリングと設定の監視を始める。アプリ起動時に 1 回呼ぶ。 */
    fun start()

    /** 連絡先の公開オンライン状態をサーバーへ問い合わせる。 */
    suspend fun refresh()

    object None : PresenceRepository {
        override val onlineStatuses: StateFlow<Map<String, Boolean>> = MutableStateFlow(emptyMap())
        override fun start() = Unit
        override suspend fun refresh() = Unit
    }
}
