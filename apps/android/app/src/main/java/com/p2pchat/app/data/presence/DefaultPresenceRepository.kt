package com.p2pchat.app.data.presence

import com.p2pchat.app.data.contact.ContactRepository
import com.p2pchat.app.data.settings.AppPreferencesRepository
import com.p2pchat.app.data.signaling.IncomingSignal
import com.p2pchat.app.data.signaling.OutgoingSignal
import com.p2pchat.app.data.signaling.SignalingClient
import com.p2pchat.app.data.signaling.SignalingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [PresenceRepository] の実体。
 *
 * - WebSocket が `ready` になったときと、公開表示設定が変わったときに `presence` を送る。
 *   サーバー側の初期公開設定は非公開のため、非表示設定の再接続時に一瞬だけオンラインと見えない。
 * - `presence-query` は連絡先一覧の `deviceId` を [MAX_QUERY_IDS] 件ずつ分割して送信する。
 * - WebSocket が切断（`ready` 以外）された場合はキャッシュをクリアする。
 */
class DefaultPresenceRepository(
    private val signaling: SignalingClient,
    private val preferences: AppPreferencesRepository,
    private val contactRepository: ContactRepository,
    private val scope: CoroutineScope,
) : PresenceRepository {

    private val _onlineStatuses = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    override val onlineStatuses: StateFlow<Map<String, Boolean>> = _onlineStatuses.asStateFlow()

    private val started = AtomicBoolean(false)

    override fun start() {
        if (!started.compareAndSet(false, true)) return

        scope.launch {
            signaling.incoming
                .filterIsInstance<IncomingSignal.Presence>()
                .collect { signal ->
                    if (signaling.state.value is SignalingState.Ready) {
                        _onlineStatuses.update { it + signal.statuses }
                    }
                }
        }

        val readyFlow = signaling.state
            .map { it is SignalingState.Ready }
            .distinctUntilChanged()

        scope.launch {
            combine(readyFlow, preferences.onlineStatusVisible) { ready, visible -> ready to visible }
                .collect { (ready, visible) ->
                    if (ready) {
                        signaling.send(OutgoingSignal.Presence(visible = visible))
                    } else {
                        _onlineStatuses.value = emptyMap()
                    }
                }
        }

        scope.launch {
            val contactIdsFlow = contactRepository.observeContacts()
                .map { contacts -> contacts.map { it.deviceId }.filter { it.isNotBlank() }.distinct().sorted() }
                .distinctUntilChanged()
            combine(readyFlow, contactIdsFlow) { ready, ids -> ready to ids }
                .collect { (ready, ids) ->
                    if (ready) query(ids)
                }
        }
    }

    override suspend fun refresh() {
        if (signaling.state.value !is SignalingState.Ready) return
        val ids = contactRepository.observeContacts()
            .first()
            .map { it.deviceId }
            .filter { it.isNotBlank() }
            .distinct()
        query(ids)
    }

    private fun query(ids: List<String>) {
        if (ids.isEmpty()) {
            _onlineStatuses.value = emptyMap()
            return
        }
        val idSet = ids.toSet()
        _onlineStatuses.update { current -> current.filterKeys { it in idSet } }
        ids.chunked(MAX_QUERY_IDS).forEach { chunk ->
            signaling.send(OutgoingSignal.PresenceQuery(chunk))
        }
    }

    companion object {
        /** 設計書（6-3）の `presence-query` 1 回あたりの上限。 */
        const val MAX_QUERY_IDS = 200
    }
}
