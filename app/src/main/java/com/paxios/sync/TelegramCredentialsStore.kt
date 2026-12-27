package com.paxios.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores Telegram developer credentials encrypted with an AES key held by Android Keystore.
 * The key material never leaves the device's Keystore.
 */
object TelegramCredentialsStore {
    private const val PREFS = "people_sync_secure"
    private const val VALUE = "telegram_credentials"
    private const val DB_KEY_VALUE = "tdlib_database_key"
    private const val PHONE_VALUE = "telegram_phone"
    private const val REMEMBER_VALUE = "remember_telegram"
    private const val PHONE_VALUE = "telegram_phone"
    private const val REMEMBER_VALUE = "remember_telegram"
    private const val KEY_ALIAS = "people_sync_telegram_credentials_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12

    fun save(context: Context, apiId: String, apiHash: String): Boolean = try {
        require(apiId.isNotBlank() && apiHash.isNotBlank())
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal("$apiId:$apiHash".toByteArray(Charsets.UTF_8))
        val packed = ByteBuffer.allocate(cipher.iv.size + encrypted.size)
            .put(cipher.iv)
            .put(encrypted)
            .array()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(VALUE, Base64.encodeToString(packed, Base64.NO_WRAP))
            .commit()
    } catch (_: Exception) {
        false
    }

    fun load(context: Context): Pair<String, String>? = try {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(VALUE, null) ?: throw IllegalStateException("Credentials are not stored")
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        require(packed.size > IV_LENGTH)
        val buffer = ByteBuffer.wrap(packed)
        val iv = ByteArray(IV_LENGTH).also { buffer.get(it) }
        val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        val decoded = cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        val separator = decoded.indexOf(':')
        require(separator > 0 && separator < decoded.lastIndex)
        decoded.substring(0, separator) to decoded.substring(separator + 1)
    } catch (_: Exception) {
        null
    }


    fun savePhone(context: Context, phone: String): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(phone.toByteArray(Charsets.UTF_8))
        val packed = ByteBuffer.allocate(cipher.iv.size + encrypted.size).put(cipher.iv).put(encrypted).array()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PHONE_VALUE, Base64.encodeToString(packed, Base64.NO_WRAP)).commit()
    } catch (_: Exception) { false }

    fun loadPhone(context: Context): String = try {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PHONE_VALUE, null)
            ?: throw IllegalStateException("Phone is not stored")
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        val buffer = ByteBuffer.wrap(packed)
        val iv = ByteArray(IV_LENGTH).also { buffer.get(it) }
        val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    } catch (_: Exception) { "" }

    fun setRemembered(context: Context, remembered: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(REMEMBER_VALUE, remembered).apply()
    }

    fun isRemembered(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(REMEMBER_VALUE, false)
    fun savePhone(context: Context, phone: String): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(phone.toByteArray(Charsets.UTF_8))
        val packed = ByteBuffer.allocate(cipher.iv.size + encrypted.size).put(cipher.iv).put(encrypted).array()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PHONE_VALUE, Base64.encodeToString(packed, Base64.NO_WRAP)).commit()
    } catch (_: Exception) { false }

    fun loadPhone(context: Context): String = try {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PHONE_VALUE, null)
            ?: return ""
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        val buffer = ByteBuffer.wrap(packed)
        val iv = ByteArray(IV_LENGTH).also { buffer.get(it) }
        val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    } catch (_: Exception) { "" }

    fun setRemembered(context: Context, remembered: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(REMEMBER_VALUE, remembered).apply()
    }

    fun isRemembered(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(REMEMBER_VALUE, false)
    fun getOrCreateDatabaseKey(context: Context): ByteArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(DB_KEY_VALUE, null)
        if (saved != null) {
            try {
                val packed = Base64.decode(saved, Base64.NO_WRAP)
                val buffer = ByteBuffer.wrap(packed)
                val iv = ByteArray(IV_LENGTH).also { buffer.get(it) }
                val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
                return cipher.doFinal(ciphertext)
            } catch (_: Exception) {
                prefs.edit().remove(DB_KEY_VALUE).commit()
            }
        }
        val fresh = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(fresh)
        val packed = ByteBuffer.allocate(cipher.iv.size + encrypted.size).put(cipher.iv).put(encrypted).array()
        check(prefs.edit().putString(DB_KEY_VALUE, Base64.encodeToString(packed, Base64.NO_WRAP)).commit())
        return fresh
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(VALUE).remove(PHONE_VALUE).remove(REMEMBER_VALUE).commit()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
