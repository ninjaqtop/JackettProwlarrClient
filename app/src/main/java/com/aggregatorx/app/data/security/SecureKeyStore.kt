package com.aggregatorx.app.data.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted on-device storage for the two OpenRouter API keys (primary and
 * fallback), selected model, and optional OpenRouter-compatible base URL.
 *
 * Values are sealed with AES/GCM using a 256-bit key that is generated inside
 * the Android Keystore and never leaves it, so no API key is ever persisted
 * to disk in plaintext. This replaces the removed embedded Llama model as the
 * secure credential layer of the app.
 */
class SecureKeyStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getPrimaryApiKey(): String = decrypt(KEY_PRIMARY)

    fun getFallbackApiKey(): String = decrypt(KEY_FALLBACK)

    fun setPrimaryApiKey(value: String) = encrypt(KEY_PRIMARY, value.trim())

    fun setFallbackApiKey(value: String) = encrypt(KEY_FALLBACK, value.trim())

    fun isConfigured(): Boolean =
        getPrimaryApiKey().isNotBlank() || getFallbackApiKey().isNotBlank()

    fun getModelName(): String =
        prefs.getString(KEY_MODEL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL

    fun setModelName(value: String) {
        val trimmed = value.trim()
        prefs.edit().putString(KEY_MODEL, trimmed.ifBlank { DEFAULT_MODEL }).apply()
    }

    /**
     * OpenRouter-compatible API base (no trailing slash required).
     * Defaults to the official OpenRouter host. Must resolve to
     * `{base}/chat/completions` for chat completions.
     */
    fun getBaseUrl(): String =
        prefs.getString(KEY_BASE_URL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL

    fun setBaseUrl(value: String) {
        val trimmed = value.trim().trimEnd('/')
        prefs.edit().putString(
            KEY_BASE_URL,
            if (trimmed.isBlank() || trimmed == DEFAULT_BASE_URL) null else trimmed
        ).apply()
    }

    /** Removes every stored secret (keys, model override, base URL). */
    fun clearAll() {
        prefs.edit().clear().apply()
    }

    // ── AES/GCM sealing helpers ────────────────────────────────────────

    private fun decrypt(prefKey: String): String {
        val sealed = prefs.getString(prefKey, null)?.takeIf { it.isNotBlank() } ?: return ""
        return runCatching {
            val raw = Base64.decode(sealed, Base64.NO_WRAP)
            require(raw.size > IV_SIZE) { "sealed payload too short" }
            val iv = raw.copyOfRange(0, IV_SIZE)
            val ciphertext = raw.copyOfRange(IV_SIZE, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun encrypt(prefKey: String, plain: String) {
        if (plain.isBlank()) {
            prefs.edit().remove(prefKey).apply()
            return
        }
        val sealed = runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
        }.getOrNull()
        if (sealed != null) {
            prefs.edit().putString(prefKey, sealed).apply()
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(MASTER_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        /** Default OpenRouter model used when the user has not chosen one. */
        const val DEFAULT_MODEL = "openai/gpt-4o-mini"

        /** Official OpenRouter chat API root (without /chat/completions). */
        const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"

        private const val PREFS_NAME = "aggregatorx_secure_keys"
        private const val MASTER_KEY_ALIAS = "aggregatorx_master_aes_key"
        private const val KEY_PRIMARY = "openrouter_key_primary"
        private const val KEY_FALLBACK = "openrouter_key_fallback"
        private const val KEY_MODEL = "openrouter_model"
        private const val KEY_BASE_URL = "openrouter_base_url"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128
    }
}
