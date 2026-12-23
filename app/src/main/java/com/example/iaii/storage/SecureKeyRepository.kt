package com.example.iaii.storage

import android.content.Context
import android.content.SharedPreferences
import com.example.iaii.security.KeyStoreCryptoManager
import com.example.iaii.security.SecretCipher

import java.util.concurrent.ConcurrentHashMap

/**
 * Repositório seguro de chaves de API por motor de IA.
 * Cada chave é encriptada individualmente com AES-256-GCM no Android Keystore.
 * Mantém apenas cache em memória do estado (tem chave / versão mascarada) para
 * evitar chamadas IPC repetidas ao Keystore na thread principal ou em listas.
 */
class SecureKeyRepository(
    context: Context,
    private val cipher: SecretCipher = KeyStoreCryptoManager()
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val maskedCache = ConcurrentHashMap<String, String>()
    private val hasKeyCache = ConcurrentHashMap<String, Boolean>()

    fun saveApiKey(engineId: String, apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            removeApiKey(engineId)
            return
        }
        val encrypted = cipher.encrypt(trimmed)
        prefs.edit().putString(keyFor(engineId), encrypted).apply()
        hasKeyCache[engineId] = true
        maskedCache[engineId] = KeyStoreCryptoManager.maskKey(trimmed)
    }

    fun getApiKey(engineId: String): String {
        val encrypted = prefs.getString(keyFor(engineId), null) ?: run {
            hasKeyCache[engineId] = false
            maskedCache[engineId] = ""
            return ""
        }
        val decrypted = cipher.decrypt(encrypted)
        val present = decrypted.isNotBlank()
        hasKeyCache[engineId] = present
        maskedCache[engineId] = if (present) KeyStoreCryptoManager.maskKey(decrypted) else ""
        return decrypted
    }

    fun hasApiKey(engineId: String): Boolean {
        hasKeyCache[engineId]?.let { return it }
        val existsInPrefs = prefs.contains(keyFor(engineId))
        if (!existsInPrefs) {
            hasKeyCache[engineId] = false
            maskedCache[engineId] = ""
            return false
        }
        return getApiKey(engineId).isNotBlank()
    }

    fun getMaskedKey(engineId: String): String {
        maskedCache[engineId]?.let { return it }
        if (!prefs.contains(keyFor(engineId))) {
            hasKeyCache[engineId] = false
            maskedCache[engineId] = ""
            return ""
        }
        return KeyStoreCryptoManager.maskKey(getApiKey(engineId))
    }

    fun removeApiKey(engineId: String) {
        prefs.edit().remove(keyFor(engineId)).apply()
        hasKeyCache[engineId] = false
        maskedCache[engineId] = ""
    }

    private fun keyFor(engineId: String): String = "enc_key_$engineId"

    companion object {
        const val PREFS_NAME = "iaii_secure_keys"
    }
}
