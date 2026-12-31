package com.p2pchat.app.data.device

import com.p2pchat.app.data.crypto.DeviceKeyStore
import com.p2pchat.app.data.crypto.PublicKeyEncoder
import com.p2pchat.app.data.network.ApiClient
import com.p2pchat.app.data.network.ApiException
import com.p2pchat.app.data.settings.ServerSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * 端末の登録とidentity管理。
 *
 * 通常登録：
 * 鍵の準備 → POST /devices → identity保存
 *
 * 機種変更：
 * 新端末の鍵生成・認証情報保存
 *
 * Cleanup済み旧端末の再登録防止にも対応する。
 */
class DefaultDeviceRepository(
    private val keyStore: DeviceKeyStore,
    private val apiClient: ApiClient,
    private val identityStore: DeviceIdentityStore,

    private val ioDispatcher: CoroutineDispatcher =
        Dispatchers.Default,

    /**
     * この端末で登録操作を許可するか判定する。
     *
     * true:
     * 通常登録・機種変更用鍵準備を許可。
     *
     * false:
     * Cleanup中・失効済み端末として拒否。
     *
     * 判定失敗時も登録を許可しない。
     *
     * AppContainerから永続Cleanup状態を接続する。
     *
     * 既存コードとの互換性のため初期値はtrue。
     * 本番では必ず判定処理を接続する。
     */
    private val canRegisterDevice:
    suspend () -> Boolean = { true }
) : DeviceRepository {

    /**
     * 通常登録の二重実行を防ぐ。
     */
    private val registerLock = Mutex()

    override val identity: Flow<DeviceIdentity?>
        get() = identityStore.identity

    /**
     * 通常のidentity削除。
     *
     * Keystore秘密鍵は削除しない。
     *
     * Cleanup専用削除は別の処理で管理する。
     */
    override suspend fun clearIdentity() {
        registerLock.withLock {
            withContext(ioDispatcher + NonCancellable) {
                identityStore.clear()
            }
        }
    }

    /**
     * 登録操作の許可確認。
     *
     * 判定中に例外が発生した場合は拒否する。
     *
     * CancellationExceptionは伝播させる。
     */
    private suspend fun requireRegistrationAllowed() {

        val allowed = canRegisterDevice()

        check(allowed) {
            "この端末では新しい端末登録が許可されていません"
        }
    }

    /**
     * 通常の端末登録。
     *
     * Cleanup中・失効済み端末では実行しない。
     *
     * 登録開始前とidentity保存前に
     * 許可状態を確認する。
     */
    override suspend fun register(
        server: ServerSettings,
        name: String
    ): Result<DeviceIdentity> =
        registerLock.withLock {

            /*
             * 既存identityを返す前にも確認する。
             *
             * 失効済み旧端末を正常登録済みとして
             * 扱わないため。
             */
            try {
                requireRegistrationAllowed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock Result.failure(e)
            }

            identityStore.identity.first()?.let {
                return@withLock Result.success(it)
            }

            /*
             * 公開鍵を準備する。
             *
             * Keystore側にも新規生成の許可判定を設ける。
             */
            val publicKey = try {
                withContext(ioDispatcher) {
                    PublicKeyEncoder.toBase64(
                        keyStore.getOrCreatePublicKey()
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock Result.failure(
                    RegistrationException.KeyFailed(e)
                )
            }

            /*
             * サーバー登録前に再確認する。
             */
            try {
                requireRegistrationAllowed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock Result.failure(e)
            }

            val registered = apiClient.registerDevice(
                server,
                name,
                publicKey
            ).getOrElse { e ->

                if (e is CancellationException) {
                    throw e
                }

                return@withLock Result.failure(
                    if (e is ApiException) {
                        RegistrationException.Rejected(
                            e.status,
                            e.code,
                            e.serverMessage
                        )
                    } else {
                        RegistrationException.Network(e)
                    }
                )
            }

            val identity = DeviceIdentity(
                registered.deviceId,
                registered.token
            )

            /*
             * サーバー通信中にCleanup状態が
             * 変更された場合も保存を拒否する。
             */
            try {
                requireRegistrationAllowed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock Result.failure(e)
            }

            try {
                /*
                 * tokenはこのレスポンスでしか返らない。
                 *
                 * 保存処理はキャンセルされても
                 * 最後まで実行する。
                 */
                withContext(ioDispatcher + NonCancellable) {
                    identityStore.save(identity)
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock Result.failure(
                    RegistrationException.StorageFailed(e)
                )
            }

            Result.success(identity)
        }

    /**
     * 機種変更用に公開鍵を準備する。
     *
     * 新端末では許可する。
     *
     * Cleanup中・失効済み旧端末では拒否する。
     */
    override suspend fun prepareMigrationPublicKey():
            Result<String> {

        return try {
            requireRegistrationAllowed()

            val publicKey = withContext(ioDispatcher) {
                PublicKeyEncoder.toBase64(
                    keyStore.getOrCreatePublicKey()
                )
            }

            /*
             * 鍵準備中にCleanup状態が変更された
             * 場合も成功扱いにしない。
             */
            requireRegistrationAllowed()

            Result.success(publicKey)

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(
                RegistrationException.KeyFailed(e)
            )
        }
    }

    /**
     * 機種変更で受け取った新端末の
     * 認証情報を正式保存する。
     *
     * 通常登録と同じMutexを使用する。
     *
     * Cleanup中の旧端末への保存は禁止する。
     */
    override suspend fun saveMigratedIdentity(
        deviceId: String,
        token: String
    ): Result<DeviceIdentity> = registerLock.withLock {

        if (
            deviceId.isBlank() ||
            token.isBlank()
        ) {
            return@withLock Result.failure(
                IllegalArgumentException(
                    "移行先端末の認証情報が不正です"
                )
            )
        }

        try {
            requireRegistrationAllowed()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withLock Result.failure(e)
        }

        /*
         * 既存identityを勝手に上書きしない。
         */
        val existing = identityStore.identity.first()

        if (existing != null) {

            if (
                existing.deviceId == deviceId &&
                existing.token == token
            ) {
                return@withLock Result.success(existing)
            }

            return@withLock Result.failure(
                IllegalStateException(
                    "すでに端末が登録されています"
                )
            )
        }

        val migratedIdentity = DeviceIdentity(
            deviceId,
            token
        )

        try {
            /*
             * 保存直前にも登録許可を確認する。
             */
            requireRegistrationAllowed()

            withContext(ioDispatcher + NonCancellable) {
                identityStore.save(migratedIdentity)
            }

            Result.success(migratedIdentity)

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(
                RegistrationException.StorageFailed(e)
            )
        }
    }
}