package com.example.iaii.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class VoiceOption(
    val id: String,
    val name: String,
    val detail: String = ""
)

enum class VoiceModelTestStatus(val labelPt: String) {
    UNTESTED("Não testado"),
    OK("OK"),
    QUOTA_LIMIT("Quota/429"),
    AUTH_ERROR("Chave inválida"),
    UNSUPPORTED("Sem suporte"),
    ERROR("Erro")
}

data class VoiceModelInfo(
    val id: String,
    val displayName: String,
    val supportsText: Boolean,
    val supportsAudioTts: Boolean,
    val supportsAudioInput: Boolean = false,
    val supportsVision: Boolean = false,
    val supportsRealtime: Boolean = false,
    val status: VoiceModelTestStatus = VoiceModelTestStatus.UNTESTED,
    val latencyMs: Long = 0L,
    val errorMessage: String = ""
)

data class VoiceBatchTestResult(
    val models: List<VoiceModelInfo>,
    val voices: List<VoiceOption>,
    val summary: String,
    val fatalError: String? = null
)

enum class VoiceProviderPreset(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val defaultVoiceId: String,
    val requiresApiKey: Boolean,
    val healthPath: String,
    val supportsExternalTts: Boolean,
    val audioExtension: String = "mp3"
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
    GEMINI(
        id = "gemini",
        displayName = "Gemini (Voz Natural)",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash-preview-tts",
        defaultVoiceId = "Kore",
        requiresApiKey = true,
        healthPath = "/models?pageSize=100",
        supportsExternalTts = true,
        audioExtension = "wav"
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
    data class Ok(
        val message: String,
        val latencyMs: Long,
        val voices: List<VoiceOption> = emptyList(),
        val models: List<VoiceModelInfo> = emptyList()
    ) : VoiceConnectionResult

    data class Error(val message: String) : VoiceConnectionResult
}

sealed interface VoiceSynthesisResult {
    data class AudioFile(val file: File) : VoiceSynthesisResult
    data class Error(val message: String) : VoiceSynthesisResult
}

/**
 * Integração real HTTPS para motores de voz externos opcionais:
 * - Suporta Gemini Native Audio TTS (PCM 24kHz -> WAV), OpenAI/Custom /audio/speech e ElevenLabs.
 * - Pagina todos os modelos da API Gemini (`nextPageToken`) e testa capacidades reais de texto e áudio.
 * - Nunca inventa vozes, nunca simula sucesso e nunca esconde erros reais de quota/chave.
 */
object VoiceApiTester {

    const val VOICE_API_KEY_SLOT = "voice_api_engine"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private const val MAX_PAGINATION_PAGES = 30
    private const val MAX_AUTO_TEST_MODELS = 14
    private const val QUOTA_PACING_MS = 220L

    val openAiStandardVoices = listOf(
        VoiceOption("nova", "Nova", "Natural / clara"),
        VoiceOption("alloy", "Alloy", "Equilibrada"),
        VoiceOption("echo", "Echo", "Masculina suave"),
        VoiceOption("fable", "Fable", "Expressiva"),
        VoiceOption("onyx", "Onyx", "Grave"),
        VoiceOption("shimmer", "Shimmer", "Brilhante")
    )

    val geminiStandardVoices = listOf(
        VoiceOption("Kore", "Kore", "Firme / clara"),
        VoiceOption("Puck", "Puck", "Animada"),
        VoiceOption("Charon", "Charon", "Informativa"),
        VoiceOption("Fenrir", "Fenrir", "Expressiva"),
        VoiceOption("Aoede", "Aoede", "Natural / suave"),
        VoiceOption("Leda", "Leda", "Jovem"),
        VoiceOption("Orus", "Orus", "Equilibrada"),
        VoiceOption("Zephyr", "Zephyr", "Brilhante")
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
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

        if (preset == VoiceProviderPreset.GEMINI) {
            val start = System.currentTimeMillis()
            val (models, errorMsg) = fetchAllGeminiModels(cleanUrl, cleanKey)
            val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            if (errorMsg != null) {
                return@withContext VoiceConnectionResult.Error(errorMsg)
            }
            val ttsCount = models.count { it.supportsAudioTts }
            val textCount = models.count { it.supportsText }
            val info = if (model.isNotBlank() && models.any { it.id.equals(model.trim(), ignoreCase = true) }) {
                "Ligação Gemini confirmada. \"$model\" disponível ($ttsCount TTS, $textCount texto)."
            } else {
                "Ligação Gemini confirmada (${models.size} modelos: $ttsCount áudio/TTS, $textCount texto)."
            }
            return@withContext VoiceConnectionResult.Ok(
                message = info,
                latencyMs = latency,
                voices = geminiStandardVoices,
                models = models
            )
        }

        val endpoint = cleanUrl + preset.healthPath
        val requestBuilder = Request.Builder().url(endpoint).get()
        applyAuthHeader(requestBuilder, preset, cleanKey)

        val start = System.currentTimeMillis()
        try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                val body = response.body?.string().orEmpty()
                return@withContext when (response.code) {
                    in 200..299 -> {
                        val parsedVoices = parseVoices(preset, body)
                        val parsedModels = parseOpenAiStyleModels(body)
                        val info = summarizeResponse(preset, body, model, parsedVoices.size)
                        VoiceConnectionResult.Ok(info, latency, parsedVoices, parsedModels)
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

    /**
     * Consulta todos os modelos (com paginação completa), identifica capacidades reais de texto/áudio/voz
     * e testa automaticamente os modelos compatíveis respeitando quotas e parando em erros de autenticação.
     */
    suspend fun discoverAndTestAllModels(
        preset: VoiceProviderPreset,
        baseUrl: String,
        apiKey: String,
        onProgress: suspend (tested: Int, total: Int, currentModel: String) -> Unit = { _, _, _ -> }
    ): VoiceBatchTestResult = withContext(Dispatchers.IO) {
        if (!preset.requiresApiKey) {
            return@withContext VoiceBatchTestResult(
                models = emptyList(),
                voices = emptyList(),
                summary = "O motor nativo Android não precisa de API Key nem consulta remota."
            )
        }
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext VoiceBatchTestResult(
                models = emptyList(),
                voices = emptyList(),
                summary = "Introduz a API Key antes de testar todos os modelos.",
                fatalError = "API Key em falta."
            )
        }
        val cleanUrl = baseUrl.trim().ifBlank { preset.defaultBaseUrl }.trimEnd('/')
        if (!cleanUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext VoiceBatchTestResult(
                models = emptyList(),
                voices = emptyList(),
                summary = "O URL base deve começar com https://.",
                fatalError = "URL HTTPS inválido."
            )
        }

        when (preset) {
            VoiceProviderPreset.GEMINI -> {
                onProgress(0, 0, "A listar todos os modelos Gemini...")
                val (discovered, err) = fetchAllGeminiModels(cleanUrl, cleanKey)
                if (err != null) {
                    return@withContext VoiceBatchTestResult(
                        models = emptyList(),
                        voices = emptyList(),
                        summary = err,
                        fatalError = err
                    )
                }
                if (discovered.isEmpty()) {
                    return@withContext VoiceBatchTestResult(
                        models = emptyList(),
                        voices = geminiStandardVoices,
                        summary = "Nenhum modelo devolvido pela API Gemini."
                    )
                }

                // Priorizar modelos de voz/TTS primeiro e depois modelos de texto recentes.
                val candidates = discovered
                    .filter { it.supportsAudioTts || it.supportsText }
                    .sortedWith(
                        compareByDescending<VoiceModelInfo> { it.supportsAudioTts }
                            .thenByDescending { it.id.contains("2.5") }
                            .thenByDescending { it.id.contains("flash") }
                            .thenBy { it.id }
                    )
                    .take(MAX_AUTO_TEST_MODELS)

                val resultsById = discovered.associateBy { it.id }.toMutableMap()
                var okTts = 0
                var okText = 0
                var quotaCount = 0
                var authStopped = false

                candidates.forEachIndexed { index, info ->
                    if (authStopped) return@forEachIndexed
                    onProgress(index, candidates.size, info.id)
                    val tested = if (info.supportsAudioTts) {
                        probeGeminiTtsModel(cleanUrl, cleanKey, info)
                    } else {
                        probeGeminiTextModel(cleanUrl, cleanKey, info)
                    }
                    resultsById[info.id] = tested
                    when (tested.status) {
                        VoiceModelTestStatus.OK -> {
                            if (tested.supportsAudioTts) okTts++ else okText++
                        }
                        VoiceModelTestStatus.QUOTA_LIMIT -> quotaCount++
                        VoiceModelTestStatus.AUTH_ERROR -> authStopped = true
                        else -> Unit
                    }
                    if (index < candidates.lastIndex && !authStopped) {
                        delay(QUOTA_PACING_MS)
                    }
                }
                onProgress(candidates.size, candidates.size, "Concluído")

                val sortedFinal = resultsById.values.sortedWith(
                    compareByDescending<VoiceModelInfo> { it.status == VoiceModelTestStatus.OK && it.supportsAudioTts }
                        .thenByDescending { it.supportsAudioTts }
                        .thenByDescending { it.status == VoiceModelTestStatus.OK }
                        .thenByDescending { it.supportsText }
                        .thenBy { it.id }
                )

                val summary = buildString {
                    append("${discovered.size} modelos listados (${candidates.size} testados): ")
                    append("$okTts voz/TTS OK, $okText texto OK")
                    if (quotaCount > 0) append(", $quotaCount com limite de quota (429)")
                    if (authStopped) append(" — interrompido por chave inválida")
                    append(".")
                }
                VoiceBatchTestResult(
                    models = sortedFinal,
                    voices = geminiStandardVoices,
                    summary = summary
                )
            }
            else -> {
                onProgress(0, 1, "A consultar ${preset.displayName}...")
                when (val conn = testConnection(preset, cleanUrl, cleanKey, preset.defaultModel)) {
                    is VoiceConnectionResult.Ok -> {
                        onProgress(1, 1, "Concluído")
                        VoiceBatchTestResult(
                            models = conn.models,
                            voices = conn.voices,
                            summary = "${conn.message} (${conn.latencyMs}ms)"
                        )
                    }
                    is VoiceConnectionResult.Error -> {
                        VoiceBatchTestResult(
                            models = emptyList(),
                            voices = emptyList(),
                            summary = conn.message,
                            fatalError = conn.message
                        )
                    }
                }
            }
        }
    }

    private fun fetchAllGeminiModels(
        cleanUrl: String,
        cleanKey: String
    ): Pair<List<VoiceModelInfo>, String?> {
        val collected = LinkedHashMap<String, VoiceModelInfo>()
        var pageToken: String? = null
        var pageCount = 0

        try {
            while (pageCount < MAX_PAGINATION_PAGES) {
                pageCount++
                val url = buildString {
                    append(cleanUrl)
                    append("/models?pageSize=100")
                    if (!pageToken.isNullOrBlank()) {
                        append("&pageToken=")
                        append(java.net.URLEncoder.encode(pageToken, "UTF-8"))
                    }
                }
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .header("x-goog-api-key", cleanKey)
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    when (response.code) {
                        in 200..299 -> {
                            val (pageModels, nextToken) = parseGeminiModelsPage(body)
                            pageModels.forEach { collected.putIfAbsent(it.id, it) }
                            pageToken = nextToken
                        }
                        401, 403 -> return emptyList<VoiceModelInfo>() to "API Key Gemini rejeitada (HTTP ${response.code})."
                        429 -> return emptyList<VoiceModelInfo>() to "Limite de quota Gemini atingido ao listar modelos (429)."
                        else -> return emptyList<VoiceModelInfo>() to "Falha ao listar modelos Gemini (HTTP ${response.code})."
                    }
                }
                if (pageToken.isNullOrBlank()) break
            }
            return collected.values.toList() to null
        } catch (e: Exception) {
            return emptyList<VoiceModelInfo>() to "Erro de rede Gemini: ${e.localizedMessage ?: "sem ligação"}"
        }
    }

    internal fun parseGeminiModelsPage(body: String): Pair<List<VoiceModelInfo>, String?> {
        val json = JSONObject(body)
        val arr = json.optJSONArray("models") ?: JSONArray()
        val list = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawName = obj.optString("name").trim()
                if (rawName.isEmpty()) continue
                val id = rawName.removePrefix("models/")
                val displayName = obj.optString("displayName").trim().ifBlank { id }
                val methods = obj.optJSONArray("supportedGenerationMethods")
                val methodList = buildList {
                    if (methods != null) {
                        for (m in 0 until methods.length()) {
                            add(methods.optString(m))
                        }
                    }
                }
                val canGenerate = methodList.any { it.equals("generateContent", ignoreCase = true) }
                val canBidi = methodList.any { it.equals("bidiGenerateContent", ignoreCase = true) }
                val lower = id.lowercase()
                val isExcluded = lower.contains("embedding") ||
                    lower.contains("aqa") ||
                    lower.contains("imagen") ||
                    lower.contains("veo") ||
                    lower.contains("robotics")
                val supportsRealtime = (canBidi || canGenerate) && !isExcluded && (
                    lower.contains("live") ||
                        lower.contains("native-audio") ||
                        lower.contains("realtime")
                    )
                val supportsAudioTts = (canGenerate || supportsRealtime) && !isExcluded && (
                    lower.contains("tts") ||
                        lower.contains("native-audio")
                    )
                val supportsAudioInput = (canGenerate || supportsRealtime) && !isExcluded && (
                    lower.contains("gemini-2") ||
                        lower.contains("gemini-1.5") ||
                        lower.contains("audio") ||
                        supportsRealtime
                    )
                val supportsVision = canGenerate && !isExcluded && !lower.contains("-tts") && (
                    lower.contains("gemini-1.5") ||
                        lower.contains("gemini-2") ||
                        lower.contains("gemini-3") ||
                        lower.contains("vision")
                    )
                val supportsText = canGenerate && !isExcluded && !lower.contains("-tts")

                if (supportsText || supportsAudioTts || supportsRealtime) {
                    add(
                        VoiceModelInfo(
                            id = id,
                            displayName = displayName,
                            supportsText = supportsText,
                            supportsAudioTts = supportsAudioTts,
                            supportsAudioInput = supportsAudioInput,
                            supportsVision = supportsVision,
                            supportsRealtime = supportsRealtime
                        )
                    )
                }
            }
        }
        val nextToken = json.optString("nextPageToken").trim().takeIf { it.isNotEmpty() }
        return list to nextToken
    }

    internal fun parseOpenAiStyleModels(body: String): List<VoiceModelInfo> {
        return try {
            val json = JSONObject(body)
            val arr = json.optJSONArray("data") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    if (id.isEmpty()) continue
                    val lower = id.lowercase()
                    val isTts = lower.contains("tts") || lower.contains("speech") || lower.contains("playai")
                    val isStt = lower.contains("whisper") || lower.contains("transcribe")
                    val isRealtime = lower.contains("realtime") || lower.contains("live")
                    val isVision = !isTts && !isStt && (
                        lower.contains("gpt-4o") ||
                            lower.contains("gpt-4.1") ||
                            lower.contains("vision") ||
                            lower.contains("omni")
                        )
                    val isText = !isTts && !isStt && !lower.contains("embedding") && !lower.contains("dall-e")
                    if (isTts || isStt || isText || isRealtime) {
                        add(
                            VoiceModelInfo(
                                id = id,
                                displayName = id,
                                supportsText = isText,
                                supportsAudioTts = isTts || isRealtime,
                                supportsAudioInput = isStt || isRealtime,
                                supportsVision = isVision,
                                supportsRealtime = isRealtime
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun probeGeminiTtsModel(
        cleanUrl: String,
        cleanKey: String,
        info: VoiceModelInfo
    ): VoiceModelInfo {
        val payload = buildGeminiTtsPayload(text = "Olá.", voiceName = "Kore")
        val request = Request.Builder()
            .url("$cleanUrl/models/${info.id}:generateContent")
            .header("x-goog-api-key", cleanKey)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        val start = System.currentTimeMillis()
        return try {
            client.newCall(request).execute().use { response ->
                val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                val body = response.body?.string().orEmpty()
                when (response.code) {
                    in 200..299 -> {
                        val audioParsed = extractGeminiInlineAudio(body)
                        if (audioParsed != null && audioParsed.first.size >= 128) {
                            info.copy(status = VoiceModelTestStatus.OK, latencyMs = latency)
                        } else {
                            info.copy(
                                status = VoiceModelTestStatus.UNSUPPORTED,
                                latencyMs = latency,
                                errorMessage = "Sem áudio inline na resposta."
                            )
                        }
                    }
                    401, 403 -> info.copy(
                        status = VoiceModelTestStatus.AUTH_ERROR,
                        latencyMs = latency,
                        errorMessage = "HTTP ${response.code}"
                    )
                    429 -> info.copy(
                        status = VoiceModelTestStatus.QUOTA_LIMIT,
                        latencyMs = latency,
                        errorMessage = "Quota atingida (429)"
                    )
                    400, 404 -> info.copy(
                        status = VoiceModelTestStatus.UNSUPPORTED,
                        latencyMs = latency,
                        errorMessage = "Não suporta TTS direto (HTTP ${response.code})"
                    )
                    else -> info.copy(
                        status = VoiceModelTestStatus.ERROR,
                        latencyMs = latency,
                        errorMessage = "HTTP ${response.code}"
                    )
                }
            }
        } catch (e: Exception) {
            info.copy(
                status = VoiceModelTestStatus.ERROR,
                errorMessage = e.localizedMessage ?: "Erro de rede"
            )
        }
    }

    private fun probeGeminiTextModel(
        cleanUrl: String,
        cleanKey: String,
        info: VoiceModelInfo
    ): VoiceModelInfo {
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", "OK"))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().put("maxOutputTokens", 4)
            )
        }.toString()
        val request = Request.Builder()
            .url("$cleanUrl/models/${info.id}:generateContent")
            .header("x-goog-api-key", cleanKey)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        val start = System.currentTimeMillis()
        return try {
            client.newCall(request).execute().use { response ->
                val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                when (response.code) {
                    in 200..299 -> info.copy(status = VoiceModelTestStatus.OK, latencyMs = latency)
                    401, 403 -> info.copy(
                        status = VoiceModelTestStatus.AUTH_ERROR,
                        latencyMs = latency,
                        errorMessage = "HTTP ${response.code}"
                    )
                    429 -> info.copy(
                        status = VoiceModelTestStatus.QUOTA_LIMIT,
                        latencyMs = latency,
                        errorMessage = "Quota atingida (429)"
                    )
                    400, 404 -> info.copy(
                        status = VoiceModelTestStatus.UNSUPPORTED,
                        latencyMs = latency,
                        errorMessage = "HTTP ${response.code}"
                    )
                    else -> info.copy(
                        status = VoiceModelTestStatus.ERROR,
                        latencyMs = latency,
                        errorMessage = "HTTP ${response.code}"
                    )
                }
            }
        } catch (e: Exception) {
            info.copy(
                status = VoiceModelTestStatus.ERROR,
                errorMessage = e.localizedMessage ?: "Erro de rede"
            )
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
            VoiceProviderPreset.GEMINI -> {
                val chosenModel = model.trim().ifBlank { preset.defaultModel }.removePrefix("models/")
                val chosenVoice = voiceId.trim().ifBlank { preset.defaultVoiceId.ifBlank { "Kore" } }
                val payload = buildGeminiTtsPayload(text = cleanText, voiceName = chosenVoice)
                Request.Builder()
                    .url("$cleanUrl/models/$chosenModel:generateContent")
                    .header("x-goog-api-key", cleanKey)
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
            }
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
                    val detail = when (response.code) {
                        401, 403 -> "chave inválida"
                        429 -> "quota atingida"
                        404 -> "modelo não encontrado"
                        else -> "HTTP ${response.code}"
                    }
                    return@withContext VoiceSynthesisResult.Error("Falha ao gerar voz natural ($detail).")
                }

                val finalBytes = if (preset == VoiceProviderPreset.GEMINI) {
                    val body = response.body?.string().orEmpty()
                    val parsed = extractGeminiInlineAudio(body)
                        ?: return@withContext VoiceSynthesisResult.Error("O modelo Gemini selecionado não devolveu áudio.")
                    val (rawAudio, sampleRate) = parsed
                    if (rawAudio.size < 256) {
                        return@withContext VoiceSynthesisResult.Error("Áudio Gemini vazio ou inválido.")
                    }
                    if (rawAudio.size >= 4 &&
                        rawAudio[0] == 'R'.code.toByte() &&
                        rawAudio[1] == 'I'.code.toByte() &&
                        rawAudio[2] == 'F'.code.toByte() &&
                        rawAudio[3] == 'F'.code.toByte()
                    ) {
                        rawAudio
                    } else {
                        pcm16ToWavBytes(rawAudio, sampleRate = sampleRate, channels = 1)
                    }
                } else {
                    response.body?.bytes()
                        ?: return@withContext VoiceSynthesisResult.Error("Resposta de áudio vazia.")
                }

                if (finalBytes.size < 256) {
                    return@withContext VoiceSynthesisResult.Error("Ficheiro de áudio inválido ou vazio.")
                }
                outputFile.parentFile?.mkdirs()
                outputFile.writeBytes(finalBytes)
                VoiceSynthesisResult.AudioFile(outputFile)
            }
        } catch (e: Exception) {
            VoiceSynthesisResult.Error("Erro ao sintetizar voz: ${e.localizedMessage ?: "falha de rede"}")
        }
    }

    internal fun buildGeminiTtsPayload(text: String, voiceName: String): String {
        return JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", text))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voiceName)
                            )
                        )
                    )
            )
        }.toString()
    }

    internal fun extractGeminiInlineAudio(responseBody: String): Pair<ByteArray, Int>? {
        return try {
            val json = JSONObject(responseBody)
            val candidates = json.optJSONArray("candidates") ?: return null
            for (c in 0 until candidates.length()) {
                val parts = candidates.optJSONObject(c)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts") ?: continue
                for (p in 0 until parts.length()) {
                    val inlineData = parts.optJSONObject(p)?.optJSONObject("inlineData") ?: continue
                    val dataB64 = inlineData.optString("data").trim()
                    if (dataB64.isEmpty()) continue
                    val mime = inlineData.optString("mimeType").lowercase()
                    val rateMatch = Regex("""rate=(\d+)""").find(mime)
                    val sampleRate = rateMatch?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(8000, 96000) ?: 24000
                    val bytes = decodeBase64Pure(dataB64)
                    if (bytes.isNotEmpty()) {
                        return bytes to sampleRate
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Envolve PCM linear 16-bit mono/estéreo num cabeçalho WAV padrão de 44 bytes
     * para reprodução nativa no MediaPlayer em API 24-37 sem dependências externas.
     */
    internal fun pcm16ToWavBytes(
        pcmData: ByteArray,
        sampleRate: Int = 24000,
        channels: Int = 1
    ): ByteArray {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcmData.size
        val riffChunkSize = 36 + dataSize
        val out = ByteArray(44 + dataSize)

        fun writeAscii(offset: Int, text: String) {
            for (i in text.indices) {
                out[offset + i] = text[i].code.toByte()
            }
        }

        fun writeIntLE(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
            out[offset + 2] = ((value shr 16) and 0xFF).toByte()
            out[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }

        fun writeShortLE(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }

        writeAscii(0, "RIFF")
        writeIntLE(4, riffChunkSize)
        writeAscii(8, "WAVE")
        writeAscii(12, "fmt ")
        writeIntLE(16, 16)
        writeShortLE(20, 1) // PCM
        writeShortLE(22, channels)
        writeIntLE(24, sampleRate)
        writeIntLE(28, byteRate)
        writeShortLE(32, blockAlign)
        writeShortLE(34, bitsPerSample)
        writeAscii(36, "data")
        writeIntLE(40, dataSize)
        System.arraycopy(pcmData, 0, out, 44, dataSize)
        return out
    }

    /**
     * Descodificador Base64 RFC 4648 em Kotlin puro (compatível com minSdk 24 e testes JVM).
     */
    internal fun decodeBase64Pure(input: String): ByteArray {
        val lookup = IntArray(128) { -1 }
        for (i in 'A'..'Z') lookup[i.code] = i.code - 'A'.code
        for (i in 'a'..'z') lookup[i.code] = i.code - 'a'.code + 26
        for (i in '0'..'9') lookup[i.code] = i.code - '0'.code + 52
        lookup['+'.code] = 62
        lookup['/'.code] = 63
        lookup['-'.code] = 62
        lookup['_'.code] = 63

        val filtered = ArrayList<Int>(input.length)
        for (ch in input) {
            val code = ch.code
            if (code == '='.code) break
            if (code in 0..127) {
                val valIdx = lookup[code]
                if (valIdx >= 0) filtered.add(valIdx)
            }
        }
        val out = ByteArray((filtered.size * 6) / 8)
        var buffer = 0
        var bitsLeft = 0
        var outIndex = 0
        for (v in filtered) {
            buffer = (buffer shl 6) or v
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                if (outIndex < out.size) {
                    out[outIndex++] = ((buffer shr bitsLeft) and 0xFF).toByte()
                }
            }
        }
        return out
    }

    internal fun parseVoices(preset: VoiceProviderPreset, body: String): List<VoiceOption> {
        return try {
            val json = JSONObject(body)
            when (preset) {
                VoiceProviderPreset.GEMINI -> geminiStandardVoices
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
            when (preset) {
                VoiceProviderPreset.GEMINI -> geminiStandardVoices
                VoiceProviderPreset.OPENAI -> openAiStandardVoices
                else -> emptyList()
            }
        }
    }

    private fun applyAuthHeader(
        builder: Request.Builder,
        preset: VoiceProviderPreset,
        cleanKey: String
    ) {
        when (preset) {
            VoiceProviderPreset.GEMINI -> builder.header("x-goog-api-key", cleanKey)
            VoiceProviderPreset.ELEVENLABS -> builder.header("xi-api-key", cleanKey)
            else -> builder.header("Authorization", "Bearer $cleanKey")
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
