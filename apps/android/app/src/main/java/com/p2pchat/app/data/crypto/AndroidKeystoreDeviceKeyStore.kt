package com.p2pchat.app.data.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec

/**
 * Android KeystoreにP-256鍵ペアを保存する。
 *
 * - ECDH鍵共有用
 * - 秘密鍵はKeystore外へ取り出せない
 * - 既存鍵は再利用する
 * - Cleanup時の鍵削除に対応
 * - 新規鍵生成の許可判定に対応
 *
 * Cleanupの安全判定は呼び出し側が担当する。
 */
class AndroidKeystoreDeviceKeyStore(
    private val alias: String = DEFAULT_ALIAS,

    /**
     * 新規鍵生成の許可判定。
     *
     * falseの場合、鍵が存在しなくても生成しない。
     *
     * AppContainerではCleanup進行状態と接続する。
     *
     * 既存コードとの互換性のため、
     * 未指定時は従来の動作を維持する。
     *
     * 本番では必ず永続状態による判定を接続する。
     */
    private val canGenerateKey: () -> Boolean = { true }
) : DeviceKeyStore {

    /**
     * 公開鍵を取得する。
     *
     * 既存鍵があれば再利用する。
     *
     * 鍵が存在しない場合のみ、
     * 新規生成の許可を確認する。
     */
    @Synchronized
    override fun getOrCreatePublicKey(): PublicKey {

        val keyStore = loadKeyStore()

        if (!keyStore.containsAlias(alias)) {

            check(canGenerateKey()) {
                "この端末では新しい秘密鍵を生成できません"
            }

            /*
             * 許可された場合のみ新しい鍵を生成する。
             */
            generate()
        }

        /*
         * 生成後はKeystoreを再読み込みする。
         */
        val updatedKeyStore = loadKeyStore()

        val certificate = checkNotNull(
            updatedKeyStore.getCertificate(alias)
        ) {
            "端末の公開鍵を取得できません"
        }

        return certificate.publicKey
    }

    /**
     * 既存の秘密鍵を取得する。
     *
     * 新規生成は行わない。
     */
    override fun privateKey(): PrivateKey {

        val key = loadKeyStore().getKey(alias, null)

        return key as? PrivateKey
            ?: throw IllegalStateException(
                "端末の秘密鍵が存在しません"
            )
    }

    /**
     * 既存鍵の存在確認。
     *
     * 新しい鍵は生成しない。
     */
    @Synchronized
    fun hasExistingKey(): Boolean {

        return loadKeyStore().containsAlias(alias)
    }

    /**
     * Cleanup用の正式秘密鍵削除。
     *
     * このメソッド自身はサーバー確認を行わない。
     *
     * 呼び出し側は必ず以下を確認すること。
     *
     * - サーバー正式移行完了
     * - 旧端末ID一致
     * - ROOM_CLEARED保存済み
     * - 明示的な削除確認
     *
     * true:
     * 鍵を削除した。
     *
     * false:
     * 鍵が既に存在しなかった。
     *
     * 再削除は安全に実行できる。
     */
    @Synchronized
    fun deleteExistingKeyForCleanup(): Boolean {

        val keyStore = loadKeyStore()

        if (!keyStore.containsAlias(alias)) {
            return false
        }

        keyStore.deleteEntry(alias)

        check(!keyStore.containsAlias(alias)) {
            "Keystore鍵の削除を確認できませんでした"
        }

        return true
    }

    /**
     * P-256鍵ペアを生成する。
     *
     * 呼び出し元で生成許可を確認する。
     */
    private fun generate() {

        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_AGREE_KEY
        )
            .setAlgorithmParameterSpec(
                ECGenParameterSpec("secp256r1")
            )
            .build()

        KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            PROVIDER
        ).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    /**
     * Android Keystoreを読み込む。
     */
    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(PROVIDER).apply {
            load(null)
        }

    companion object {

        const val DEFAULT_ALIAS =
            "p2pchat_device_ec_p256"

        private const val PROVIDER =
            "AndroidKeyStore"
    }
}