package com.p2pchat.app.data.crypto

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID

/**
 * Cleanup用Android Keystoreテスト。
 *
 * テスト専用aliasだけを使用する。
 *
 * 正式端末鍵は生成・削除・変更しない。
 *
 * 本番Cleanup処理には接続しない。
 */
@RunWith(AndroidJUnit4::class)
class AndroidKeystoreCleanupTest {

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
        }

    /**
     * テスト専用aliasを生成する。
     */
    private fun createTestAlias(): String =
        "p2pchat_cleanup_test_${UUID.randomUUID()}"

    /**
     * テスト専用鍵を安全に後片付けする。
     *
     * テスト失敗時にも実行する。
     */
    private fun deleteTestKey(alias: String) {
        val keyStore = loadKeyStore()

        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
    }

    /**
     * 既存テスト。
     *
     * テスト専用鍵の生成・削除を確認する。
     */
    @Test
    fun testKeyCanBeCreatedAndDeleted() {

        val alias = createTestAlias()

        try {
            assertFalse(
                loadKeyStore().containsAlias(alias)
            )

            val testKeyStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias
                )

            testKeyStore.getOrCreatePublicKey()

            assertTrue(
                loadKeyStore().containsAlias(alias)
            )

            deleteTestKey(alias)

            assertFalse(
                loadKeyStore().containsAlias(alias)
            )

        } finally {
            deleteTestKey(alias)
        }
    }

    /**
     * 新規鍵生成が許可されている場合。
     *
     * 初回登録相当の動作を確認する。
     */
    @Test
    fun allowedKeyGenerationCreatesKey() {

        val alias = createTestAlias()

        try {
            var permissionChecks = 0

            val testKeyStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias,
                    canGenerateKey = {
                        permissionChecks++
                        true
                    }
                )

            assertFalse(testKeyStore.hasExistingKey())

            testKeyStore.getOrCreatePublicKey()

            assertTrue(testKeyStore.hasExistingKey())
            assertEquals(1, permissionChecks)

        } finally {
            deleteTestKey(alias)
        }
    }

    /**
     * 新規鍵生成が禁止されている場合。
     *
     * Cleanup中・失効済み旧端末を想定する。
     */
    @Test
    fun deniedKeyGenerationDoesNotCreateKey() {

        val alias = createTestAlias()

        try {
            var permissionChecks = 0

            val testKeyStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias,
                    canGenerateKey = {
                        permissionChecks++
                        false
                    }
                )

            val result = runCatching {
                testKeyStore.getOrCreatePublicKey()
            }

            assertTrue(result.isFailure)
            assertEquals(1, permissionChecks)

            assertFalse(testKeyStore.hasExistingKey())
            assertFalse(loadKeyStore().containsAlias(alias))

        } finally {
            deleteTestKey(alias)
        }
    }

    /**
     * 既存鍵がある場合は新規生成しない。
     *
     * 生成禁止状態でも既存鍵の取得は可能。
     *
     * これは現在のKeystore実装の仕様を確認する。
     */
    @Test
    fun existingKeyDoesNotTriggerGenerationCheck() {

        val alias = createTestAlias()

        try {
            val initialStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias,
                    canGenerateKey = { true }
                )

            val originalPublicKey =
                initialStore.getOrCreatePublicKey()

            assertTrue(initialStore.hasExistingKey())

            var permissionChecks = 0

            val restrictedStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias,
                    canGenerateKey = {
                        permissionChecks++
                        false
                    }
                )

            val existingPublicKey =
                restrictedStore.getOrCreatePublicKey()

            assertTrue(
                originalPublicKey.encoded.contentEquals(
                    existingPublicKey.encoded
                )
            )

            assertEquals(0, permissionChecks)

        } finally {
            deleteTestKey(alias)
        }
    }

    /**
     * 鍵削除後も生成禁止状態を維持する。
     *
     * Cleanup後の旧端末で
     * 秘密鍵が再生成されないことを確認する。
     */
    @Test
    fun deletedKeyCannotBeRegeneratedWhenDenied() {

        val alias = createTestAlias()

        try {
            var generationAllowed = true

            val testKeyStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias,
                    canGenerateKey = {
                        generationAllowed
                    }
                )

            // 初回生成は許可。
            testKeyStore.getOrCreatePublicKey()

            assertTrue(testKeyStore.hasExistingKey())

            // Cleanup相当の削除。
            assertTrue(
                testKeyStore.deleteExistingKeyForCleanup()
            )

            assertFalse(testKeyStore.hasExistingKey())

            // Cleanup後は生成禁止。
            generationAllowed = false

            val result = runCatching {
                testKeyStore.getOrCreatePublicKey()
            }

            assertTrue(result.isFailure)
            assertFalse(testKeyStore.hasExistingKey())

            // 同じ鍵を再削除しても安全。
            assertFalse(
                testKeyStore.deleteExistingKeyForCleanup()
            )

        } finally {
            deleteTestKey(alias)
        }
    }

    /**
     * 新しいKeystoreインスタンスでも
     * 生成禁止状態を適用できる。
     *
     * アプリ再起動相当の動作を確認する。
     *
     * 実際のプロセス再起動ではない。
     */
    @Test
    fun recreatedKeyStoreStillRejectsGeneration() {

        val alias = createTestAlias()

        try {
            val initialStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias,
                    canGenerateKey = { true }
                )

            initialStore.getOrCreatePublicKey()

            assertTrue(initialStore.hasExistingKey())

            initialStore.deleteExistingKeyForCleanup()

            assertFalse(initialStore.hasExistingKey())

            // 新しいインスタンスを生成。
            val recreatedStore =
                AndroidKeystoreDeviceKeyStore(
                    alias = alias,
                    canGenerateKey = { false }
                )

            val result = runCatching {
                recreatedStore.getOrCreatePublicKey()
            }

            assertTrue(result.isFailure)
            assertFalse(recreatedStore.hasExistingKey())

        } finally {
            deleteTestKey(alias)
        }
    }
}