package com.example.iaii.engines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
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
