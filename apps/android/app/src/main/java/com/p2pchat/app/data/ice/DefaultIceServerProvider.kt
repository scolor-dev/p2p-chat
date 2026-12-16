package com.p2pchat.app.data.ice

import com.p2pchat.app.data.device.DeviceRepository
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.IceServerEntry
import com.p2pchat.app.data.settings.ServerSettings
import com.p2pchat.app.data.settings.ServerSettingsRepository
import com.p2pchat.app.data.signaling.SignalingClient
import com.p2pchat.app.data.signaling.SignalingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [IceServerProvider] の実体。
 *
 * - シグナリングが `ready` になったら先読みする。裏で動くタイマーは持たず、使う直前（[refreshIfStale]）に期限を見る。
 *   開いている接続は [millisUntilRefresh] のときに ICE 再起動し、その直前に取り直す（[com.p2pchat.app.data.peer.DefaultPeerSession]）。
 * - 受け取った ICE サーバーの前に、公開 STUN を常に入れる。
 * - 期限は「受け取った時刻 + `ttlSeconds`」。端末の時計のずれに左右されないよう、[clock] は単調に進む時計を使う。
 * - 失敗したら、期限内のキャッシュがあればそれを使い続け、なければ公開 STUN だけにする。
 *   失敗のあと [failureBackoffMillis] の間は取り直さない（接続のたびにサーバーへ問い合わせないため）。
 * - 接続先のサーバーか端末（deviceId）が変わったら、キャッシュを捨てる。
 *
 * username / credential はログに出さない（[IceServerEntry.toString] でも伏せている）。
 */
class DefaultIceServerProvider(
    private val apiClient: ApiClient,
    private val deviceRepository: DeviceRepository,
    private val serverSettingsRepository: ServerSettingsRepository,
    private val signaling: SignalingClient,
    private val scope: CoroutineScope,
    /** true なら TURN の中継だけを使う（開発用。debug ビルドで `-PforceTurnRelay=true` のときだけ）。 */
    private val forceRelay: Boolean = false,
    /** ミリ秒の単調な時計。テストで差し替える。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val failureBackoffMillis: Long = FAILURE_BACKOFF_MILLIS,
) : IceServerProvider {

    /** 取得した結果。[refreshAt] を過ぎたら取り直し、[expiresAt] を過ぎたら使わない。 */
    private class Cached(val key: CacheKey, val servers: List<IceServerEntry>, val refreshAt: Long, val expiresAt: Long)

    /** キャッシュがどの接続先・どの端末のものか。 */
    private data class CacheKey(val host: String, val port: Int, val deviceId: String)

    private val started = AtomicBoolean(false)
    private val lock = Any()

    @Volatile private var cached: Cached? = null
    @Volatile private var lastFailureAt: Long? = null

    /** 今の接続先と端末。[start] の前は null（その間は取得結果をそのまま採用する）。 */
    @Volatile private var currentKey: CacheKey? = null

    private var inFlight: Deferred<Unit>? = null // lock の中でだけ読み書きする

    override val current: IceConfig
        get() = IceConfig(usableCache()?.servers ?: IceConfig.DEFAULT_STUN_SERVERS, relayOnly = forceRelay)

    override fun millisUntilRefresh(): Long? {
        val c = usableCache() ?: return null
        if (c.servers.none { it.credential != null }) return null // TURN が無い（STUN だけ）なら期限を気にしなくてよい
        return (c.refreshAt - clock()).coerceAtLeast(0L)
    }

    /** 期限内で、今の接続先・端末のキャッシュ。 */
    private fun usableCache(): Cached? = cached?.takeIf { clock() < it.expiresAt && it.key.matchesCurrent() }

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            combine(serverSettingsRepository.settings, deviceRepository.identity.map { it?.deviceId }) { server, id ->
                keyOf(server, id)
            }.distinctUntilChanged().collect { key ->
                synchronized(lock) {
                    if (currentKey != null && currentKey != key) {
                        cached = null
                        lastFailureAt = null
                    }
                    currentKey = key
                }
            }
        }
        scope.launch {
            signaling.state.filterIsInstance<SignalingState.Ready>().collect { refreshIfStale() }
        }
    }

    override suspend fun refreshIfStale() {
        if (!needsFetch(clock())) return
        val job = synchronized(lock) {
            inFlight?.takeIf { it.isActive } ?: scope.async { fetch() }.also { inFlight = it }
        }
        // 待つ側が取り消されても（接続の待ち時間の上限など）、取得そのものは scope で続けて結果を残す
        job.await()
    }

    private fun needsFetch(now: Long): Boolean {
        val c = cached
        if (c != null && c.key.matchesCurrent() && now < c.refreshAt) return false
        val failedAt = lastFailureAt
        return failedAt == null || now - failedAt >= failureBackoffMillis
    }

    private suspend fun fetch() {
        val server = serverSettingsRepository.settings.first()
        val identity = deviceRepository.identity.first()
        val key = keyOf(server, identity?.deviceId)
        if (server == null || identity == null || key == null) return // 未設定・未登録なら STUN のみのまま

        val startedAt = clock()
        if (!needsFetch(startedAt)) return

        val result = try {
            apiClient.getIceServers(server, identity.token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        synchronized(lock) {
            // 取得の最中に接続先や端末が変わっていたら、古い結果は捨てる
            if (currentKey != null && currentKey != key) return
            result.fold(
                onSuccess = { response ->
                    val ttlMillis = response.ttlSeconds * 1000
                    cached = Cached(
                        key = key,
                        // 公開 STUN は常に入れる（サーバーが TURN だけを返しても、直接つながる経路を探せるように）
                        servers = IceConfig.DEFAULT_STUN_SERVERS + response.iceServers,
                        refreshAt = startedAt + (ttlMillis * REFRESH_RATIO).toLong(),
                        expiresAt = startedAt + ttlMillis,
                    )
                    lastFailureAt = null
                },
                // 失敗の中身はログに出さない（応答に認証情報が混ざりうる）。期限内のキャッシュはそのまま使う
                onFailure = { lastFailureAt = startedAt },
            )
        }
    }

    private fun CacheKey.matchesCurrent(): Boolean = currentKey == null || this == currentKey

    private fun keyOf(server: ServerSettings?, deviceId: String?): CacheKey? =
        if (server == null || deviceId == null) null else CacheKey(server.host, server.port, deviceId)

    companion object {
        /** 期限のこの割合を過ぎたら取り直す。 */
        const val REFRESH_RATIO = 0.8

        /** 取得に失敗したあと、取り直さずに待つ時間。 */
        const val FAILURE_BACKOFF_MILLIS = 60_000L
    }
}
