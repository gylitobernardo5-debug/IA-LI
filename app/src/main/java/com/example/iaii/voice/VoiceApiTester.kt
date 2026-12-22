package com.example.iaii.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class VoiceProviderPreset(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val requiresApiKey: Boolean,
    val healthPath: String
) {
    ANDROID_NATIVE(
        id = "android_native",
        displayName = "Android Nativo (Sem chave)",
        defaultBaseUrl = "",
        defaultModel = "pt-MZ",
        requiresApiKey = false,
        healthPath = ""
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI Whisper / TTS",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "whisper-1",
        requiresApiKey = true,
        healthPath = "/models"
    ),
    GROQ(
        id = "groq",
        displayName = "Groq Whisper",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "whisper-large-v3-turbo",
        requiresApiKey = true,
        healthPath = "/models"
    ),
    ELEVENLABS(
        id = "elevenlabs",
        displayName = "ElevenLabs",
        defaultBaseUrl = "https://api.elevenlabs.io/v1",
        defaultModel = "eleven_multilingual_v2",
        requiresApiKey = true,
        healthPath = "/voices"
    ),
    CUSTOM(
        id = "custom",
        displayName = "Personalizado (HTTPS)",
        defaultBaseUrl = "",
        defaultModel = "",
        requiresApiKey = true,
        healthPath = "/models"
    );

    companion object {
        fun fromId(id: String): VoiceProviderPreset {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ANDROID_NATIVE
        }
    }
}

sealed interface VoiceConnectionResult {
    data class Ok(val message: String, val latencyMs: Long) : VoiceConnectionResult
    data class Error(val message: String) : VoiceConnectionResult
}

/**
 * Testa ligações HTTPS reais para motores de voz externos opcionais.
 * A aplicação continua a funcionar normalmente com reconhecimento e síntese
 * nativos Android mesmo sem nenhuma chave configurada nesta secção.
 */
object VoiceApiTester {

    const val VOICE_API_KEY_SLOT = "voice_api_engine"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    suspend fun testConnection(
        preset: VoiceProviderPreset,
        baseUrl: String,
        apiKey: String,
        model: String
    ): VoiceConnectionResult = withContext(Dispatchers.IO) {
        if (!preset.requiresApiKey) {
            return@withContext VoiceConnectionResult.Ok(
                "Motor nativo Android pronto para utilização local (sem chave necessária).",
                0L
            )
        }
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext VoiceConnectionResult.Error("Introduz a API Key do motor de voz antes de testar.")
        }
        val cleanUrl = baseUrl.trim().ifBlank { preset.defaultBaseUrl }.trimEnd('/')
        if (!cleanUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext VoiceConnectionResult.Error("Apenas ligações HTTPS seguras são permitidas.")
        }

        val endpoint = cleanUrl + preset.healthPath
        val requestBuilder = Request.Builder().url(endpoint).get()
        if (preset == VoiceProviderPreset.ELEVENLABS) {
            requestBuilder.header("xi-api-key", cleanKey)
        } else {
            requestBuilder.header("Authorization", "Bearer $cleanKey")
        }

        val start = System.currentTimeMillis()
        try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                val body = response.body?.string().orEmpty()
                return@withContext when (response.code) {
                    in 200..299 -> {
                        val info = summarizeResponse(preset, body, model)
                        VoiceConnectionResult.Ok(info, latency)
                    }
                    401, 403 -> VoiceConnectionResult.Error("API Key rejeitada pelo fornecedor (${response.code}).")
                    404 -> VoiceConnectionResult.Error("Endpoint não encontrado: $endpoint")
                    429 -> VoiceConnectionResult.Error("Quota ou limite de pedidos atingido (429).")
                    else -> VoiceConnectionResult.Error("Falha de ligação (HTTP ${response.code}).")
                }
            }
        } catch (e: Exception) {
            VoiceConnectionResult.Error("Erro de rede: ${e.localizedMessage ?: "sem ligação"}")
        }
    }

    private fun summarizeResponse(
        preset: VoiceProviderPreset,
        body: String,
        requestedModel: String
    ): String {
        return try {
            val json = JSONObject(body)
            when (preset) {
                VoiceProviderPreset.ELEVENLABS -> {
                    val count = json.optJSONArray("voices")?.length() ?: 0
                    "Ligação confirmada ($count voz(es) disponível(is))."
                }
                else -> {
                    val arr = json.optJSONArray("data")
                    val count = arr?.length() ?: 0
                    if (requestedModel.isNotBlank() && arr != null) {
                        var found = false
                        for (i in 0 until arr.length()) {
                            val id = arr.optJSONObject(i)?.optString("id").orEmpty()
                            if (id.equals(requestedModel.trim(), ignoreCase = true)) {
                                found = true
                                break
                            }
                        }
                        if (found) {
                            "Ligação confirmada. Modelo \"$requestedModel\" disponível ($count modelos)."
                        } else {
                            "Ligação confirmada ($count modelos), mas \"$requestedModel\" não foi listado."
                        }
                    } else {
                        "Ligação confirmada ($count modelos disponíveis)."
                    }
                }
            }
        } catch (_: Exception) {
            "Ligação confirmada."
        }
    }
}
