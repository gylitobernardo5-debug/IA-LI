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
import java.util.concurrent.TimeUnit

/**
 * Cliente real compatível com OpenAI Chat Completions & /models
 * para Groq, Cerebras, OpenRouter, Hugging Face Router e fornecedores personalizados.
 * Devolve o catálogo COMPLETO retornado pela API (sem truncamento artificial).
 */
class OpenAiCompatibleEngine(
    override val engineType: EngineType,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
) : AiEngineProvider {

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
                message = "Chave de API não configurada para ${config.displayName}.",
                healthStatus = ModelHealthStatus.API_KEY_ERROR
            )
        }
        val cleanBase = sanitizeHttpsBaseUrl(config.baseUrl)
            ?: return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "URL base inválida para ${config.displayName}. Utilize HTTPS.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        if (config.selectedModel.isBlank()) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Selecione um modelo válido para ${config.displayName}.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        }

        executeChatRequest(
            cleanBase = cleanBase,
            config = config,
            apiKey = apiKey,
            modelId = config.selectedModel,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            maxTokens = 1200
        )
    }

    override suspend fun probeModel(
        config: EngineConfig,
        apiKey: String,
        modelId: String
    ): ModelProbeResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext ModelProbeResult(
                engineId = config.id,
                modelId = modelId,
                status = ModelHealthStatus.API_KEY_ERROR,
                latencyMs = 0L,
                message = "Sem API Key configurada."
            )
        }
        val cleanBase = sanitizeHttpsBaseUrl(config.baseUrl)
            ?: return@withContext ModelProbeResult(
                engineId = config.id,
                modelId = modelId,
                status = ModelHealthStatus.INCOMPATIBLE,
                latencyMs = 0L,
                message = "URL base inválida."
            )

        if (!isLikelyTextGenerationModel(modelId)) {
            return@withContext ModelProbeResult(
                engineId = config.id,
                modelId = modelId,
                status = ModelHealthStatus.INCOMPATIBLE,
                latencyMs = 0L,
                message = "Modelo de áudio/imagem/embedding não compatível com planeamento textual."
            )
        }

        when (
            val res = executeChatRequest(
                cleanBase = cleanBase,
                config = config,
                apiKey = apiKey,
                modelId = modelId,
                systemPrompt = "Responde apenas OK.",
                userPrompt = "Ping",
                maxTokens = 20
            )
        ) {
            is EngineCompletionResult.Success -> ModelProbeResult(
                engineId = config.id,
                modelId = modelId,
                status = ModelHealthStatus.FUNCTIONAL,
                latencyMs = res.latencyMs,
                message = "Respondeu em ${res.latencyMs}ms."
            )
            is EngineCompletionResult.Failure -> ModelProbeResult(
                engineId = config.id,
                modelId = modelId,
                status = res.healthStatus,
                latencyMs = 0L,
                message = res.message
            )
        }
    }

    private fun executeChatRequest(
        cleanBase: String,
        config: EngineConfig,
        apiKey: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int
    ): EngineCompletionResult {
        val payload = JSONObject().apply {
            put("model", modelId)
            put("temperature", 0.15)
            put("max_tokens", maxTokens)
            put(
                "messages",
                JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", userPrompt)
                    })
                }
            )
        }

        val request = Request.Builder()
            .url("$cleanBase/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .apply {
                if (engineType == EngineType.OPENROUTER) {
                    addHeader("X-Title", "IA Ii Android Assistant")
                }
            }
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
                            ModelHealthStatus.API_KEY_ERROR -> "Chave inválida ou sem permissão ($errDetail)."
                            ModelHealthStatus.QUOTA_EXHAUSTED -> "Quota ou limite de pedidos atingido ($errDetail)."
                            ModelHealthStatus.INCOMPATIBLE -> "Modelo incompatível ($errDetail)."
                            else -> "Modelo indisponível ($errDetail)."
                        },
                        httpCode = code,
                        isRateLimitOrQuota = status == ModelHealthStatus.QUOTA_EXHAUSTED,
                        isTransient = code == 429 || code == 502 || code == 503 || code == 504,
                        healthStatus = status
                    )
                }

                val text = extractMessageContent(body)
                if (text.isBlank()) {
                    return EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = "${config.displayName} devolveu uma resposta vazia.",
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
                message = "Tempo limite excedido ao contactar ${config.displayName}.",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        } catch (e: IOException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Erro de rede ao contactar ${config.displayName}: ${e.localizedMessage ?: "sem ligação"}",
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
                message = "Configure uma chave de API antes de testar.",
                latencyMs = 0L
            )
        }
        val cleanBase = sanitizeHttpsBaseUrl(config.baseUrl)
            ?: return@withContext EngineTestResult(
                success = false,
                message = "URL base inválida. Utilize HTTPS.",
                latencyMs = 0L
            )

        val start = System.currentTimeMillis()
        val catalog = discoverCatalog(config, apiKey)
        val latency = System.currentTimeMillis() - start
        if (catalog.isNotEmpty()) {
            val compatCount = catalog.count { it.supportsGeneration }
            return@withContext EngineTestResult(
                success = true,
                message = "Ligação confirmada (${catalog.size} modelos no catálogo, $compatCount compatíveis).",
                latencyMs = latency,
                discoveredModels = catalog.map { it.modelId }
            )
        }

        val probe = probeModel(config, apiKey, config.selectedModel)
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
        val cleanBase = sanitizeHttpsBaseUrl(config.baseUrl) ?: return@withContext emptyList()
        if (apiKey.isBlank()) return@withContext emptyList()
        val request = Request.Builder()
            .url("$cleanBase/models")
            .addHeader("Authorization", "Bearer $apiKey")
            .get()
            .build()
        return@withContext try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                val body = response.body?.string().orEmpty()
                parseCatalog(body)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun parseCatalog(jsonBody: String): List<DiscoveredModel> {
        val root = JSONObject(jsonBody)
        val data = root.optJSONArray("data") ?: return emptyList()
        val seen = LinkedHashMap<String, DiscoveredModel>()
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            if (id.isNotEmpty()) {
                val arch = obj.optJSONObject("architecture")
                val modality = arch?.optString("modality", "").orEmpty().lowercase()
                val compatible = isLikelyTextGenerationModel(id) &&
                    (modality.isBlank() || modality.contains("->text"))
                seen[id] = DiscoveredModel(modelId = id, supportsGeneration = compatible)
            }
        }
        return seen.values.sortedWith(
            compareByDescending<DiscoveredModel> { it.supportsGeneration }.thenBy { it.modelId }
        )
    }

    private fun isLikelyTextGenerationModel(modelId: String): Boolean {
        val lower = modelId.lowercase()
        val blocked = listOf(
            "whisper", "tts", "embed", "rerank", "dall-e", "stable-diffusion",
            "flux", "guard", "moderation", "audio-only", "speech"
        )
        return blocked.none { lower.contains(it) }
    }

    private fun classifyHttpStatus(code: Int, detail: String): ModelHealthStatus {
        val lower = detail.lowercase()
        return when {
            code == 401 || code == 403 -> ModelHealthStatus.API_KEY_ERROR
            code == 429 || lower.contains("quota") || lower.contains("rate limit") || lower.contains("insufficient_quota") ->
                ModelHealthStatus.QUOTA_EXHAUSTED
            code == 400 || lower.contains("not a chat model") || lower.contains("unsupported") ->
                ModelHealthStatus.INCOMPATIBLE
            else -> ModelHealthStatus.UNAVAILABLE
        }
    }

    private fun extractMessageContent(jsonBody: String): String {
        val root = JSONObject(jsonBody)
        val choices = root.optJSONArray("choices") ?: return ""
        if (choices.length() == 0) return ""
        val message = choices.optJSONObject(0)?.optJSONObject("message") ?: return ""
        return message.optString("content", "").trim()
    }

    private fun parseErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val root = JSONObject(body)
            val errObj = root.optJSONObject("error")
            errObj?.optString("message", "").orEmpty()
                .ifBlank { root.optString("message", "") }
                .take(150)
        } catch (_: Exception) {
            body.take(100)
        }
    }

    private fun sanitizeHttpsBaseUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (!trimmed.startsWith("https://")) return null
        return trimmed
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
