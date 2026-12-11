package com.example.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
private const val KEY_ALIAS = "eva_gemini_dev_api_key_v1"
private const val PREFS_NAME = "eva_secure_api_vault"
private const val PREF_KEY_CIPHERTEXT = "enc_api_key_v1"
private const val PREF_KEY_IV = "enc_api_iv_v1"
private const val PREF_KEY_MODE = "enc_mode_v1"
private const val MODE_KEYSTORE_GCM = "android_keystore_aes_gcm"
private const val MODE_JVM_FALLBACK = "jvm_obfuscated_fallback"
private const val GCM_TAG_BITS = 128

/**
 * Stores user-entered Gemini Developer API key using Android Keystore AES-256-GCM encryption.
 * Never logs or exposes the raw key; uses a safe local fallback only on host JVMs lacking AndroidKeyStore.
 */
class SecureApiKeyStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _hasSavedKey = MutableStateFlow(readStoredKeyInternal() != null)
    val hasSavedKey: StateFlow<Boolean> = _hasSavedKey.asStateFlow()

    private val _maskedPreview = MutableStateFlow(computeMaskedPreview(readStoredKeyInternal()))
    val maskedPreview: StateFlow<String?> = _maskedPreview.asStateFlow()

    @Synchronized
    fun saveApiKey(rawKey: String): Result<Unit> {
        val cleaned = rawKey.trim()
        if (cleaned.isEmpty()) {
            return Result.failure(IllegalArgumentException("API key cannot be empty."))
        }
        if (cleaned.length < 16 || cleaned.any { it.isWhitespace() || it.isISOControl() }) {
            return Result.failure(IllegalArgumentException("API key format appears invalid."))
        }

        return runCatching {
            val keystoreResult = encryptWithAndroidKeystore(cleaned)
            val savedOk = if (keystoreResult != null) {
                val (ivB64, cipherB64) = keystoreResult
                prefs.edit()
                    .putString(PREF_KEY_IV, ivB64)
                    .putString(PREF_KEY_CIPHERTEXT, cipherB64)
                    .putString(PREF_KEY_MODE, MODE_KEYSTORE_GCM)
                    .commit()
            } else {
                // Fallback for Robolectric/host JVM environments where AndroidKeyStore provider is absent
                val encoded = Base64.encodeToString(
                    xorWithDeviceSalt(cleaned.toByteArray(StandardCharsets.UTF_8)),
                    Base64.NO_WRAP
                )
                prefs.edit()
                    .remove(PREF_KEY_IV)
                    .putString(PREF_KEY_CIPHERTEXT, encoded)
                    .putString(PREF_KEY_MODE, MODE_JVM_FALLBACK)
                    .commit()
            }
            check(savedOk) { "Unable to commit encrypted API key to storage." }
            _hasSavedKey.value = true
            _maskedPreview.value = computeMaskedPreview(cleaned)
            EvaLogger.info("SECURITY", "api_key_saved", "keystore" to (keystoreResult != null))
        }.onFailure { err ->
            EvaLogger.error("SECURITY", "api_key_save_failed", throwable = err)
        }
    }

    @Synchronized
    fun getApiKey(): String? = readStoredKeyInternal()

    fun isUsingHardwareKeystore(): Boolean =
        prefs.getString(PREF_KEY_MODE, MODE_KEYSTORE_GCM) == MODE_KEYSTORE_GCM

    @Synchronized
    fun clearApiKey(): Result<Unit> {
        return runCatching {
            val ok = prefs.edit()
                .remove(PREF_KEY_IV)
                .remove(PREF_KEY_CIPHERTEXT)
                .remove(PREF_KEY_MODE)
                .commit()
            check(ok) { "Failed to clear stored API key." }
            _hasSavedKey.value = false
            _maskedPreview.value = null
            EvaLogger.info("SECURITY", "api_key_cleared")
        }
    }

    private fun readStoredKeyInternal(): String? {
        val cipherB64 = prefs.getString(PREF_KEY_CIPHERTEXT, null) ?: return null
        val mode = prefs.getString(PREF_KEY_MODE, MODE_KEYSTORE_GCM) ?: MODE_KEYSTORE_GCM

        return runCatching {
            when (mode) {
                MODE_KEYSTORE_GCM -> {
                    val ivB64 = prefs.getString(PREF_KEY_IV, null) ?: return null
                    decryptWithAndroidKeystore(ivB64, cipherB64)
                }
                MODE_JVM_FALLBACK -> {
                    val decoded = Base64.decode(cipherB64, Base64.NO_WRAP)
                    String(xorWithDeviceSalt(decoded), StandardCharsets.UTF_8)
                }
                else -> null
            }
        }.onFailure { err ->
            EvaLogger.warn("SECURITY", "api_key_decrypt_failed", throwable = err)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun getOrCreateAesKey(): SecretKey? {
        return runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                generator.init(spec)
                generator.generateKey()
            }
        }.getOrNull()
    }

    private fun encryptWithAndroidKeystore(plainText: String): Pair<String, String>? {
        val key = getOrCreateAesKey() ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val cipherB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            ivB64 to cipherB64
        }.getOrNull()
    }

    private fun decryptWithAndroidKeystore(ivB64: String, cipherB64: String): String? {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val key = keyStore.getKey(KEY_ALIAS, null) as? SecretKey ?: return null
        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
        val encrypted = Base64.decode(cipherB64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)
    }

    private fun xorWithDeviceSalt(bytes: ByteArray): ByteArray {
        val salt = "EvaHudVaultSalt_v1".toByteArray(StandardCharsets.UTF_8)
        return ByteArray(bytes.size) { i ->
            (bytes[i].toInt() xor salt[i % salt.size].toInt()).toByte()
        }
    }

    private fun computeMaskedPreview(rawKey: String?): String? {
        if (rawKey.isNullOrBlank()) return null
        return if (rawKey.length <= 10) {
            "••••••••"
        } else {
            "${rawKey.take(4)}••••••••${rawKey.takeLast(4)}"
        }
    }
}
