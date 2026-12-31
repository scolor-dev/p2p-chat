package com.p2pchat.app.data.migration

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 機種変更データを暗号化して一時保存する。
 *
 * 正式なRoomデータは変更しない。
 * 認証情報や旧端末の状態も変更しない。
 *
 * アプリ再起動後も同じセッションのデータを復元できる。
 */
class MigrationDataStaging(
    context: Context
) {

    companion object {
        private const val FILE_NAME = "migration_data_staging"
        private const val KEY_ALIAS = "migration_data_staging_aes"
        private const val FORMAT_VERSION = 1

        private const val MAX_DATA_SIZE = 10 * 1024 * 1024
        private const val MAX_SESSION_ID_LENGTH = 256

        private const val IV_SIZE = 12
        private const val TAG_SIZE_BITS = 128

        private const val MAX_FILE_SIZE =
            MAX_DATA_SIZE + 4096
    }

    private val atomicFile = AtomicFile(
        File(context.applicationContext.filesDir, FILE_NAME)
    )

    private val mutex = Mutex()

    /**
     * 受信した機種変更データを暗号化して保存する。
     *
     * 別セッションの保存済みデータは上書きしない。
     * 同一セッション・同一データの再保存は許可する。
     */
    suspend fun stage(
        sessionId: String,
        data: MigrationData
    ) = mutex.withLock {
        withContext(Dispatchers.IO) {
            validateSessionId(sessionId)

            val plain = Json.encodeToString(data)
                .toByteArray(Charsets.UTF_8)

            require(plain.size <= MAX_DATA_SIZE) {
                "移行データが大きすぎます"
            }

            val existing = readStoredData()

            if (existing != null) {
                check(existing.sessionId == sessionId) {
                    "別の移行セッションのデータが保存されています"
                }

                val existingPlain = decrypt(
                    sessionId = existing.sessionId,
                    iv = existing.iv,
                    encrypted = existing.encrypted
                )

                check(existingPlain.contentEquals(plain)) {
                    "同じセッションに異なる移行データが保存されています"
                }

                return@withContext
            }

            val cipher = Cipher.getInstance(
                "AES/GCM/NoPadding"
            )

            cipher.init(
                Cipher.ENCRYPT_MODE,
                getOrCreateKey()
            )

            cipher.updateAAD(
                sessionId.toByteArray(Charsets.UTF_8)
            )

            val iv = cipher.iv

            check(iv.size == IV_SIZE) {
                "暗号化IVの長さが不正です"
            }

            val encrypted = cipher.doFinal(plain)

            val bytes = ByteArrayOutputStream().use { output ->
                DataOutputStream(output).use { stream ->
                    stream.writeInt(FORMAT_VERSION)
                    stream.writeUTF(sessionId)

                    stream.writeInt(iv.size)
                    stream.write(iv)

                    stream.writeInt(encrypted.size)
                    stream.write(encrypted)
                }

                output.toByteArray()
            }

            check(bytes.size <= MAX_FILE_SIZE) {
                "一時保存ファイルが大きすぎます"
            }

            var outputStream: java.io.FileOutputStream? = null

            try {
                outputStream = atomicFile.startWrite()
                outputStream.write(bytes)
                atomicFile.finishWrite(outputStream)
            } catch (e: Exception) {
                if (outputStream != null) {
                    atomicFile.failWrite(outputStream)
                }

                throw e
            }
        }
    }

    /**
     * 指定セッションの保存済みデータを復元する。
     *
     * 保存されていなければnull。
     * セッション不一致や復号失敗は例外にする。
     */
    suspend fun load(
        sessionId: String
    ): MigrationData? = mutex.withLock {
        withContext(Dispatchers.IO) {
            validateSessionId(sessionId)

            val stored = readStoredData()
                ?: return@withContext null

            check(stored.sessionId == sessionId) {
                "移行セッションIDが一致しません"
            }

            val plain = decrypt(
                sessionId = stored.sessionId,
                iv = stored.iv,
                encrypted = stored.encrypted
            )

            check(plain.size <= MAX_DATA_SIZE) {
                "復元した移行データが大きすぎます"
            }

            Json.decodeFromString<MigrationData>(
                plain.toString(Charsets.UTF_8)
            )
        }
    }

    /**
     * 指定セッションの一時保存データを削除する。
     *
     * 別セッションのデータは削除しない。
     * Roomデータや正式identityは変更しない。
     */
    suspend fun clear(
        sessionId: String
    ) = mutex.withLock {
        withContext(Dispatchers.IO) {
            validateSessionId(sessionId)

            val stored = readStoredData()
                ?: return@withContext

            check(stored.sessionId == sessionId) {
                "移行セッションIDが一致しません"
            }

            atomicFile.delete()
        }
    }

    /**
     * 保存ファイルを読み取る。
     *
     * 不完全なファイルや不正な形式は例外にする。
     */
    private fun readStoredData(): StoredData? {
        if (!atomicFile.baseFile.exists() &&
            !File(atomicFile.baseFile.path + ".bak").exists()
        ) {
            return null
        }

        val bytes = atomicFile.openRead().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)

            while (true) {
                val count = input.read(buffer)

                if (count == -1) break

                check(output.size() + count <= MAX_FILE_SIZE) {
                    "一時保存ファイルが大きすぎます"
                }

                output.write(buffer, 0, count)
            }

            output.toByteArray()
        }

        return DataInputStream(
            ByteArrayInputStream(bytes)
        ).use { stream ->

            val version = stream.readInt()

            check(version == FORMAT_VERSION) {
                "一時保存データの形式が不正です"
            }

            val sessionId = stream.readUTF()
            validateSessionId(sessionId)

            val ivLength = stream.readInt()

            check(ivLength == IV_SIZE) {
                "暗号化IVの長さが不正です"
            }

            val iv = ByteArray(ivLength)
            stream.readFully(iv)

            val encryptedLength = stream.readInt()

            check(
                encryptedLength in 16..(MAX_DATA_SIZE + 16)
            ) {
                "暗号化データのサイズが不正です"
            }

            val encrypted = ByteArray(encryptedLength)
            stream.readFully(encrypted)

            check(stream.read() == -1) {
                "一時保存ファイルに余分なデータがあります"
            }

            StoredData(
                sessionId = sessionId,
                iv = iv,
                encrypted = encrypted
            )
        }
    }

    /**
     * Android KeystoreのAES-GCM鍵を取得する。
     * 存在しなければ新規作成する。
     */
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)

        val existing = keyStore.getKey(
            KEY_ALIAS,
            null
        ) as? SecretKey

        if (existing != null) {
            return existing
        }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(
                KeyProperties.BLOCK_MODE_GCM
            )
            .setEncryptionPaddings(
                KeyProperties.ENCRYPTION_PADDING_NONE
            )
            .setKeySize(256)
            .build()

        generator.init(spec)

        return generator.generateKey()
    }

    /**
     * 保存済みデータを復号する。
     *
     * セッションIDをAADとして検証する。
     */
    private fun decrypt(
        sessionId: String,
        iv: ByteArray,
        encrypted: ByteArray
    ): ByteArray {

        val cipher = Cipher.getInstance(
            "AES/GCM/NoPadding"
        )

        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateKey(),
            GCMParameterSpec(TAG_SIZE_BITS, iv)
        )

        cipher.updateAAD(
            sessionId.toByteArray(Charsets.UTF_8)
        )

        return cipher.doFinal(encrypted)
    }

    private fun validateSessionId(sessionId: String) {
        require(
            sessionId.isNotBlank() &&
                    sessionId.length <= MAX_SESSION_ID_LENGTH
        ) {
            "移行セッションIDが不正です"
        }
    }

    private data class StoredData(
        val sessionId: String,
        val iv: ByteArray,
        val encrypted: ByteArray
    )
}