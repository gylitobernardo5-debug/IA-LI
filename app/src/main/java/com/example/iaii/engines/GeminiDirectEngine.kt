package com.example.iaii.engines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Cliente direto para a API REST do Google Gemini utilizando a API Key
 * configurada pelo utilizador (enviada no cabeçalho x-goog-api-key).
 * Descobre TODOS os modelos paginados via nextPageToken sem limites artificiais.
 */
class GeminiDirectEngine(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
) : AiEngineProvider {

    override val engineType: EngineType = EngineType.GOOGLE_GEMINI

    override suspend fun complete(
        config: EngineConfig,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String
    ): EngineCompletionResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Chave de API do Google Gemini não configurada.",
                healthStatus = ModelHealthStatus.API_KEY_ERROR
            )
        }
        val cleanBase = config.baseUrl.trim().trimEnd('/').ifBlank { EngineType.GOOGLE_GEMINI.defaultBaseUrl }
        if (!cleanBase.startsWith("https://")) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "URL base inválida para Google Gemini. Utilize HTTPS.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        }
        val modelId = config.selectedModel.trim().removePrefix("models/")
            .ifBlank { EngineType.GOOGLE_GEMINI.defaultModel }

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                }
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.15)
                    put("maxOutputTokens", 1400)
                    put("responseMimeType", "application/json")
                }
            )
        }

        executeGenerateRequest(cleanBase, config, apiKey, modelId, payload)
    }

    /**
     * Executa streaming SSE real (`:streamGenerateContent?alt=sse`) para que a voz natural
     * comece a falar a primeira frase enquanto o Gemini continua a gerar o restante da resposta.
     * Caso o endpoint devolva 400/404/não suportado, cai automaticamente para `complete(...)`.
     */
    suspend fun completeStreaming(
        config: EngineConfig,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        onReplyChunk: (String) -> Unit
    ): EngineCompletionResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Chave de API do Google Gemini não configurada.",
                healthStatus = ModelHealthStatus.API_KEY_ERROR
            )
        }
        val cleanBase = config.baseUrl.trim().trimEnd('/').ifBlank { EngineType.GOOGLE_GEMINI.defaultBaseUrl }
        if (!cleanBase.startsWith("https://")) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "URL base inválida para Google Gemini. Utilize HTTPS.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        }
        val modelId = config.selectedModel.trim().removePrefix("models/")
            .ifBlank { EngineType.GOOGLE_GEMINI.defaultModel }

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                }
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.15)
                    put("maxOutputTokens", 1400)
                    put("responseMimeType", "application/json")
                }
            )
        }

        val request = Request.Builder()
            .url("$cleanBase/models/$modelId:streamGenerateContent?alt=sse")
            .addHeader("x-goog-api-key", apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val start = System.currentTimeMillis()
        var emittedAny = false
        val rawAccumulator = StringBuilder()
        val extractor = JsonReplyStreamExtractor { segment ->
            emittedAny = true
            onReplyChunk(segment)
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val code = response.code
                    val errBody = response.body?.string().orEmpty()
                    if (!emittedAny && (code == 400 || code == 404)) {
                        return@withContext executeGenerateRequest(cleanBase, config, apiKey, modelId, payload)
                    }
                    val errDetail = parseErrorMessage(errBody).ifBlank { "HTTP $code" }
                    val status = classifyHttpStatus(code, errDetail)
                    return@withContext EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = when (status) {
                            ModelHealthStatus.API_KEY_ERROR -> "Chave Gemini inválida ou sem permissão ($errDetail)."
                            ModelHealthStatus.QUOTA_EXHAUSTED -> "Quota ou limite Gemini atingido ($errDetail)."
                            ModelHealthStatus.INCOMPATIBLE -> "Modelo incompatível com texto ($errDetail)."
                            else -> "Modelo indisponível ($errDetail)."
                        },
                        httpCode = code,
                        isRateLimitOrQuota = status == ModelHealthStatus.QUOTA_EXHAUSTED,
                        isTransient = code == 429 || code == 500 || code == 503 || code == 504,
                        healthStatus = status
                    )
                }

                val stream = response.body?.byteStream()
                    ?: return@withContext executeGenerateRequest(cleanBase, config, apiKey, modelId, payload)

                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val current = line?.trim().orEmpty()
                        if (!current.startsWith("data:")) continue
                        val data = current.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue
                        val delta = runCatching { extractCandidateText(data) }.getOrDefault("")
                        if (delta.isNotEmpty()) {
                            rawAccumulator.append(delta)
                            extractor.feed(delta)
                        }
                    }
                }
                extractor.flush()

                val fullText = rawAccumulator.toString().trim()
                if (fullText.isBlank()) {
                    return@withContext EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = "O modelo devolveu uma resposta vazia em streaming.",
                        healthStatus = ModelHealthStatus.UNAVAILABLE
                    )
                }

                EngineCompletionResult.Success(
                    rawText = fullText,
                    engineId = config.id,
                    engineName = config.displayName,
                    modelUsed = modelId,
                    latencyMs = System.currentTimeMillis() - start
                )
            }
        } catch (_: SocketTimeoutException) {
            if (!emittedAny) {
                return@withContext executeGenerateRequest(cleanBase, config, apiKey, modelId, payload)
            }
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Tempo limite excedido ao receber streaming do Google Gemini.",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        } catch (e: IOException) {
            if (!emittedAny) {
                return@withContext executeGenerateRequest(cleanBase, config, apiKey, modelId, payload)
            }
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Erro de rede durante streaming do Google Gemini: ${e.localizedMessage ?: "sem ligação"}",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        }
    }

    override suspend fun probeModel(
        config: EngineConfig,
        apiKey: String,
        modelId: String
    ): ModelProbeResult = withContext(Dispatchers.IO) {
        val cleanModel = modelId.trim().removePrefix("models/")
        if (apiKey.isBlank()) {
            return@withContext ModelProbeResult(
                engineId = config.id,
                modelId = cleanModel,
                status = ModelHealthStatus.API_KEY_ERROR,
                latencyMs = 0L,
                message = "Sem API Key configurada."
            )
        }
        val cleanBase = config.baseUrl.trim().trimEnd('/').ifBlank { EngineType.GOOGLE_GEMINI.defaultBaseUrl }
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", "Responde apenas: OK")))
                    }
                )
            )
            put("generationConfig", JSONObject().put("maxOutputTokens", 24))
        }

        return@withContext when (val res = executeGenerateRequest(cleanBase, config, apiKey, cleanModel, payload)) {
            is EngineCompletionResult.Success -> ModelProbeResult(
                engineId = config.id,
                modelId = cleanModel,
                status = ModelHealthStatus.FUNCTIONAL,
                latencyMs = res.latencyMs,
                message = "Respondeu em ${res.latencyMs}ms."
            )
            is EngineCompletionResult.Failure -> ModelProbeResult(
                engineId = config.id,
                modelId = cleanModel,
                status = res.healthStatus,
                latencyMs = 0L,
                message = res.message
            )
        }
    }

    private fun executeGenerateRequest(
        cleanBase: String,
        config: EngineConfig,
        apiKey: String,
        modelId: String,
        payload: JSONObject
    ): EngineCompletionResult {
        val request = Request.Builder()
            .url("$cleanBase/models/$modelId:generateContent")
            .addHeader("x-goog-api-key", apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val start = System.currentTimeMillis()
        return try {
            httpClient.newCall(request).execute().use { response ->
                val latency = System.currentTimeMillis() - start
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val code = response.code
                    val errDetail = parseErrorMessage(body).ifBlank { "HTTP $code" }
                    val status = classifyHttpStatus(code, errDetail)
                    return EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = when (status) {
                            ModelHealthStatus.API_KEY_ERROR -> "Chave Gemini inválida ou sem permissão ($errDetail)."
                            ModelHealthStatus.QUOTA_EXHAUSTED -> "Quota ou limite Gemini atingido ($errDetail)."
                            ModelHealthStatus.INCOMPATIBLE -> "Modelo incompatível com texto ($errDetail)."
                            else -> "Modelo indisponível ($errDetail)."
                        },
                        httpCode = code,
                        isRateLimitOrQuota = status == ModelHealthStatus.QUOTA_EXHAUSTED,
                        isTransient = code == 429 || code == 500 || code == 503 || code == 504,
                        healthStatus = status
                    )
                }

                val text = extractCandidateText(body)
                if (text.isBlank()) {
                    return EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = "O modelo devolveu uma resposta vazia.",
                        healthStatus = ModelHealthStatus.UNAVAILABLE
                    )
                }

                EngineCompletionResult.Success(
                    rawText = text,
                    engineId = config.id,
                    engineName = config.displayName,
                    modelUsed = modelId,
                    latencyMs = latency
                )
            }
        } catch (_: SocketTimeoutException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Tempo limite excedido ao contactar o Google Gemini.",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        } catch (e: IOException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Erro de rede ao contactar o Google Gemini: ${e.localizedMessage ?: "sem ligação"}",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        }
    }

    override suspend fun testConnection(
        config: EngineConfig,
        apiKey: String
    ): EngineTestResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext EngineTestResult(
                success = false,
                message = "Introduza e guarde a sua API Key do Google Gemini antes de testar.",
                latencyMs = 0L
            )
        }
        val start = System.currentTimeMillis()
        val catalog = discoverCatalog(config, apiKey)
        val latency = System.currentTimeMillis() - start
        if (catalog.isNotEmpty()) {
            val compatCount = catalog.count { it.supportsGeneration }
            return@withContext EngineTestResult(
                success = true,
                message = "Google Gemini ligado (${catalog.size} modelos no catálogo, $compatCount compatíveis).",
                latencyMs = latency,
                discoveredModels = catalog.map { it.modelId }
            )
        }

        val probe = probeModel(config, apiKey, config.selectedModel.ifBlank { EngineType.GOOGLE_GEMINI.defaultModel })
        EngineTestResult(
            success = probe.status == ModelHealthStatus.FUNCTIONAL,
            message = probe.message,
            latencyMs = probe.latencyMs
        )
    }

    override suspend fun discoverCatalog(
        config: EngineConfig,
        apiKey: String
    ): List<DiscoveredModel> = withContext(Dispatchers.IO) {
        val cleanBase = config.baseUrl.trim().trimEnd('/').ifBlank { EngineType.GOOGLE_GEMINI.defaultBaseUrl }
        if (!cleanBase.startsWith("https://") || apiKey.isBlank()) return@withContext emptyList()

        val allModels = LinkedHashMap<String, DiscoveredModel>()
        var nextPageToken = ""
        var pages = 0

        while (pages < 30) {
            pages++
            val url = if (nextPageToken.isBlank()) {
                "$cleanBase/models?pageSize=100"
            } else {
                val enc = URLEncoder.encode(nextPageToken, "UTF-8")
                "$cleanBase/models?pageSize=100&pageToken=$enc"
            }
            val request = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", apiKey.trim())
                .get()
                .build()

            try {
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext allModels.values.toList()
                    val body = response.body?.string().orEmpty()
                    val root = JSONObject(body)
                    val models = root.optJSONArray("models") ?: return@withContext allModels.values.toList()
                    for (i in 0 until models.length()) {
                        val obj = models.optJSONObject(i) ?: continue
                        val name = obj.optString("name", "").trim().removePrefix("models/")
                        if (name.isBlank()) continue
                        val methods = obj.optJSONArray("supportedGenerationMethods")
                        var supportsGenerate = methods == null
                        if (methods != null) {
                            for (j in 0 until methods.length()) {
                                if (methods.optString(j) == "generateContent") {
                                    supportsGenerate = true
                                    break
                                }
                            }
                        }
                        allModels[name] = DiscoveredModel(modelId = name, supportsGeneration = supportsGenerate)
                    }
                    nextPageToken = root.optString("nextPageToken", "").trim()
                    if (nextPageToken.isBlank()) break
                }
            } catch (_: Exception) {
                break
            }
        }
        allModels.values.sortedWith(
            compareByDescending<DiscoveredModel> { it.supportsGeneration }.thenBy { it.modelId }
        )
    }

    private fun extractCandidateText(jsonBody: String): String {
        val root = JSONObject(jsonBody)
        val candidates = root.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val parts = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val partText = parts.optJSONObject(i)?.optString("text", "").orEmpty()
            if (partText.isNotEmpty()) sb.append(partText)
        }
        return sb.toString().trim()
    }

    private fun classifyHttpStatus(code: Int, detail: String): ModelHealthStatus {
        val lower = detail.lowercase()
        return when {
            code == 401 || code == 403 || lower.contains("api key") -> ModelHealthStatus.API_KEY_ERROR
            code == 429 || lower.contains("quota") || lower.contains("rate limit") -> ModelHealthStatus.QUOTA_EXHAUSTED
            code == 400 || lower.contains("not supported") || lower.contains("invalid argument") -> ModelHealthStatus.INCOMPATIBLE
            else -> ModelHealthStatus.UNAVAILABLE
        }
    }

    private fun parseErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val root = JSONObject(body)
            root.optJSONObject("error")?.optString("message", "").orEmpty().take(160)
        } catch (_: Exception) {
            body.take(100)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Extrai incrementalmente frases completas do campo `"reply":"..."` enquanto o JSON
 * ainda está a chegar via streaming SSE, respeitando escapes JSON e sequências `\uXXXX`.
 */
internal class JsonReplyStreamExtractor(
    private val onSegment: (String) -> Unit
) {
    private enum class State { SEARCH_KEY, IN_VALUE, IN_ESCAPE, IN_UNICODE, DONE }

    private val rawWindow = StringBuilder()
    private val pendingSpeech = StringBuilder()
    private val unicodeBuf = StringBuilder()
    private var state = State.SEARCH_KEY
    private var emittedCount = 0

    fun feed(chunk: String) {
        for (ch in chunk) {
            when (state) {
                State.SEARCH_KEY -> {
                    rawWindow.append(ch)
                    if (rawWindow.length > 256) {
                        rawWindow.delete(0, rawWindow.length - 128)
                    }
                    if (ch == '"' && REPLY_VALUE_START.containsMatchIn(rawWindow)) {
                        state = State.IN_VALUE
                        rawWindow.setLength(0)
                    }
                }
                State.IN_VALUE -> {
                    when (ch) {
                        '"' -> {
                            flush()
                            state = State.DONE
                        }
                        '\\' -> state = State.IN_ESCAPE
                        else -> appendDecoded(ch)
                    }
                }
                State.IN_ESCAPE -> {
                    when (ch) {
                        '"' -> { appendDecoded('"'); state = State.IN_VALUE }
                        '\\' -> { appendDecoded('\\'); state = State.IN_VALUE }
                        '/' -> { appendDecoded('/'); state = State.IN_VALUE }
                        'n' -> { appendDecoded(' '); state = State.IN_VALUE }
                        'r' -> { state = State.IN_VALUE }
                        't' -> { appendDecoded(' '); state = State.IN_VALUE }
                        'u' -> {
                            unicodeBuf.setLength(0)
                            state = State.IN_UNICODE
                        }
                        else -> { appendDecoded(ch); state = State.IN_VALUE }
                    }
                }
                State.IN_UNICODE -> {
                    unicodeBuf.append(ch)
                    if (unicodeBuf.length == 4) {
                        val code = unicodeBuf.toString().toIntOrNull(16)
                        if (code != null) appendDecoded(code.toChar())
                        state = State.IN_VALUE
                    }
                }
                State.DONE -> return
            }
        }
    }

    fun flush() {
        val tail = pendingSpeech.toString().trim().replace(Regex("""\s+"""), " ")
        pendingSpeech.setLength(0)
        if (tail.isNotEmpty()) {
            emittedCount++
            onSegment(tail)
        }
    }

    private fun appendDecoded(ch: Char) {
        pendingSpeech.append(ch)
        val minCharsForSentence = if (emittedCount == 0) 14 else 22
        val maxCharsBeforeClause = if (emittedCount == 0) 48 else 90
        val currentLen = pendingSpeech.length
        val isSentenceEnd = ch == '.' || ch == '!' || ch == '?' || ch == ';' || ch == ':' || ch == '…'
        val isClauseEnd = ch == ',' && currentLen >= maxCharsBeforeClause
        val isForcedBreak = ch == ' ' && currentLen >= if (emittedCount == 0) 72 else 140
        if ((isSentenceEnd && currentLen >= minCharsForSentence) || isClauseEnd || isForcedBreak) {
            flush()
        }
    }

    companion object {
        private val REPLY_VALUE_START = Regex(""""reply"\s*:\s*"$""")
    }
}
