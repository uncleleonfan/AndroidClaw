package com.androidclaw.core.data.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 本地敏感数据保护端口：数据库口令与 API Key 的静态加密。
 * 每次加密使用独立随机 IV，密文编码为 Base64(version || ivLength || iv || ciphertext)。
 */
interface SecureStore {
    fun getOrCreateDatabasePassphrase(): ByteArray
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
}

class AndroidKeystoreSecureStore(context: Context) : SecureStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encryptBytes(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain)
        val packed = ByteArray(2 + iv.size + ciphertext.size)
        packed[0] = FORMAT_VERSION
        packed[1] = iv.size.toByte()
        iv.copyInto(packed, destinationOffset = 2)
        ciphertext.copyInto(packed, destinationOffset = 2 + iv.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decryptBytes(encoded: String): ByteArray {
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        require(packed.size > 2 && packed[0] == FORMAT_VERSION) { "Unsupported secret format" }
        val ivLength = packed[1].toInt() and 0xFF
        require(ivLength in 12..16 && packed.size > 2 + ivLength) { "Malformed secret payload" }
        val iv = packed.copyOfRange(2, 2 + ivLength)
        val ciphertext = packed.copyOfRange(2 + ivLength, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    override fun encrypt(plaintext: String): String = encryptBytes(plaintext.toByteArray(Charsets.UTF_8))

    override fun decrypt(ciphertext: String): String? = runCatching {
        decryptBytes(ciphertext).toString(Charsets.UTF_8)
    }.getOrNull()

    override fun getOrCreateDatabasePassphrase(): ByteArray {
        val stored = prefs.getString(KEY_DATABASE_PASSPHRASE, null)
        if (stored != null) return decryptBytes(stored)
        synchronized(this) {
            val again = prefs.getString(KEY_DATABASE_PASSPHRASE, null)
            if (again != null) return decryptBytes(again)
            val passphrase = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val ok = prefs.edit()
                .putString(KEY_DATABASE_PASSPHRASE, encryptBytes(passphrase))
                .commit()
            check(ok) { "Unable to persist database passphrase" }
            return passphrase
        }
    }

    companion object {
        const val PREFS_NAME = "androidclaw_secrets"
        private const val KEY_DATABASE_PASSPHRASE = "database_passphrase_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "androidclaw_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val FORMAT_VERSION: Byte = 1
    }
}
