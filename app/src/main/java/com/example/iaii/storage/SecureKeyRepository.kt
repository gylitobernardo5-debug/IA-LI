package com.example.iaii.storage

import android.content.Context
import android.content.SharedPreferences
import com.example.iaii.security.KeyStoreCryptoManager
import com.example.iaii.security.SecretCipher

/**
 * Repositório seguro de chaves de API por motor de IA.
 * Cada chave é encriptada individualmente com AES-256-GCM no Android Keystore.
 */
class SecureKeyRepository(
    context: Context,
    private val cipher: SecretCipher = KeyStoreCryptoManager()
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveApiKey(engineId: String, apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            removeApiKey(engineId)
            return
        }
        val encrypted = cipher.encrypt(trimmed)
        prefs.edit().putString(keyFor(engineId), encrypted).apply()
    }

    fun getApiKey(engineId: String): String {
        val encrypted = prefs.getString(keyFor(engineId), null) ?: return ""
        return cipher.decrypt(encrypted)
    }

    fun hasApiKey(engineId: String): Boolean {
        return getApiKey(engineId).isNotBlank()
    }

    fun getMaskedKey(engineId: String): String {
        return KeyStoreCryptoManager.maskKey(getApiKey(engineId))
    }

    fun removeApiKey(engineId: String) {
        prefs.edit().remove(keyFor(engineId)).apply()
    }

    private fun keyFor(engineId: String): String = "enc_key_$engineId"

    companion object {
        const val PREFS_NAME = "iaii_secure_keys"
    }
}
