package com.example.iaii.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class VoiceOption(
    val id: String,
    val name: String,
    val detail: String = ""
)

enum class VoiceProviderPreset(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val defaultVoiceId: String,
    val requiresApiKey: Boolean,
    val healthPath: String,
    val supportsExternalTts: Boolean
) {
    ANDROID_NATIVE(
        id = "android_native",
        displayName = "Android Nativo (Sem chave)",
        defaultBaseUrl = "",
        defaultModel = "pt-MZ",
        defaultVoiceId = "",
        requiresApiKey = false,
        healthPath = "",
        supportsExternalTts = false
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI TTS / Whisper",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "tts-1",
        defaultVoiceId = "nova",
        requiresApiKey = true,
        healthPath = "/models",
        supportsExternalTts = true
    ),
    ELEVENLABS(
        id = "elevenlabs",
        displayName = "ElevenLabs (Voz Natural)",
        defaultBaseUrl = "https://api.elevenlabs.io/v1",
        defaultModel = "eleven_multilingual_v2",
        defaultVoiceId = "",
        requiresApiKey = true,
        healthPath = "/voices",
        supportsExternalTts = true
    ),
    GROQ(
        id = "groq",
        displayName = "Groq Whisper / Audio",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "whisper-large-v3-turbo",
        defaultVoiceId = "",
        requiresApiKey = true,
        healthPath = "/models",
        supportsExternalTts = false
    ),
    CUSTOM(
        id = "custom",
        displayName = "Personalizado (OpenAI HTTPS)",
        defaultBaseUrl = "",
        defaultModel = "tts-1",
        defaultVoiceId = "alloy",
        requiresApiKey = true,
        healthPath = "/models",
        supportsExternalTts = true
    );

    companion object {
        fun fromId(id: String): VoiceProviderPreset {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ANDROID_NATIVE
        }
    }
}

sealed interface VoiceConnectionResult {
    data class Ok(val message: String, val latencyMs: Long, val voices: List<VoiceOption> = emptyList()) : VoiceConnectionResult
    data class Error(val message: String) : VoiceConnectionResult
}

sealed interface VoiceSynthesisResult {
    data class AudioFile(val file: File) : VoiceSynthesisResult
    data class Error(val message: String) : VoiceSynthesisResult
}

/**
 * Integração real HTTPS para motores de voz externos opcionais:
 * - Testa ligação real ao fornecedor.
 * - Obtém vozes reais disponíveis (ElevenLabs /voices; OpenAI vozes padrão oficiais).
 * - Sintetiza fala natural em MP3 real via ElevenLabs ou OpenAI/Custom /audio/speech.
 * Nunca inventa vozes falsas ou simula sucesso.
 */
object VoiceApiTester {

    const val VOICE_API_KEY_SLOT = "voice_api_engine"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    val openAiStandardVoices = listOf(
        VoiceOption("nova", "Nova", "Natural / clara"),
        VoiceOption("alloy", "Alloy", "Equilibrada"),
        VoiceOption("echo", "Echo", "Masculina suave"),
        VoiceOption("fable", "Fable", "Expressiva"),
        VoiceOption("onyx", "Onyx", "Grave"),
        VoiceOption("shimmer", "Shimmer", "Brilhante")
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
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
                        val parsedVoices = parseVoices(preset, body)
                        val info = summarizeResponse(preset, body, model, parsedVoices.size)
                        VoiceConnectionResult.Ok(info, latency, parsedVoices)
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

    suspend fun synthesizeSpeech(
        preset: VoiceProviderPreset,
        baseUrl: String,
        apiKey: String,
        model: String,
        voiceId: String,
        text: String,
        outputFile: File
    ): VoiceSynthesisResult = withContext(Dispatchers.IO) {
        if (!preset.supportsExternalTts) {
            return@withContext VoiceSynthesisResult.Error("Este fornecedor não expõe síntese TTS direta.")
        }
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext VoiceSynthesisResult.Error("API Key de voz em falta.")
        }
        val cleanUrl = baseUrl.trim().ifBlank { preset.defaultBaseUrl }.trimEnd('/')
        if (!cleanUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext VoiceSynthesisResult.Error("URL HTTPS inválido para síntese de voz.")
        }
        val cleanText = text.trim().take(420)
        if (cleanText.isEmpty()) {
            return@withContext VoiceSynthesisResult.Error("Texto vazio.")
        }

        val request = when (preset) {
            VoiceProviderPreset.ELEVENLABS -> {
                val chosenVoice = voiceId.trim().ifBlank {
                    return@withContext VoiceSynthesisResult.Error("Seleciona primeiro uma voz real em \"Testar ligação\".")
                }
                val payload = JSONObject().apply {
                    put("text", cleanText)
                    put("model_id", model.trim().ifBlank { preset.defaultModel })
                }.toString()
                Request.Builder()
                    .url("$cleanUrl/text-to-speech/$chosenVoice")
                    .header("xi-api-key", cleanKey)
                    .header("Accept", "audio/mpeg")
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
            }
            VoiceProviderPreset.OPENAI, VoiceProviderPreset.CUSTOM -> {
                val chosenVoice = voiceId.trim().ifBlank { preset.defaultVoiceId.ifBlank { "nova" } }
                val payload = JSONObject().apply {
                    put("model", model.trim().ifBlank { preset.defaultModel.ifBlank { "tts-1" } })
                    put("voice", chosenVoice)
                    put("input", cleanText)
                    put("response_format", "mp3")
                }.toString()
                Request.Builder()
                    .url("$cleanUrl/audio/speech")
                    .header("Authorization", "Bearer $cleanKey")
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
            }
            else -> return@withContext VoiceSynthesisResult.Error("TTS externo não suportado para este fornecedor.")
        }

        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext VoiceSynthesisResult.Error("Falha ao gerar voz natural (HTTP ${response.code}).")
                }
                val bytes = response.body?.bytes()
                    ?: return@withContext VoiceSynthesisResult.Error("Resposta de áudio vazia.")
                if (bytes.size < 256) {
                    return@withContext VoiceSynthesisResult.Error("Ficheiro de áudio inválido ou vazio.")
                }
                outputFile.parentFile?.mkdirs()
                outputFile.writeBytes(bytes)
                VoiceSynthesisResult.AudioFile(outputFile)
            }
        } catch (e: Exception) {
            VoiceSynthesisResult.Error("Erro ao sintetizar voz: ${e.localizedMessage ?: "falha de rede"}")
        }
    }

    internal fun parseVoices(preset: VoiceProviderPreset, body: String): List<VoiceOption> {
        return try {
            val json = JSONObject(body)
            when (preset) {
                VoiceProviderPreset.ELEVENLABS -> {
                    val arr = json.optJSONArray("voices") ?: return emptyList()
                    buildList {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val id = obj.optString("voice_id").trim()
                            val name = obj.optString("name").trim()
                            val labels = obj.optJSONObject("labels")
                            val detail = listOfNotNull(
                                labels?.optString("accent")?.takeIf { it.isNotBlank() },
                                labels?.optString("gender")?.takeIf { it.isNotBlank() }
                            ).joinToString(" · ")
                            if (id.isNotEmpty() && name.isNotEmpty()) {
                                add(VoiceOption(id = id, name = name, detail = detail))
                            }
                        }
                    }
                }
                VoiceProviderPreset.OPENAI -> openAiStandardVoices
                VoiceProviderPreset.CUSTOM -> openAiStandardVoices
                else -> emptyList()
            }
        } catch (_: Exception) {
            if (preset == VoiceProviderPreset.OPENAI) openAiStandardVoices else emptyList()
        }
    }

    private fun summarizeResponse(
        preset: VoiceProviderPreset,
        body: String,
        requestedModel: String,
        voicesCount: Int
    ): String {
        return try {
            val json = JSONObject(body)
            when (preset) {
                VoiceProviderPreset.ELEVENLABS ->
                    "Ligação confirmada ($voicesCount voz(es) real(is) pronta(s) a selecionar)."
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
