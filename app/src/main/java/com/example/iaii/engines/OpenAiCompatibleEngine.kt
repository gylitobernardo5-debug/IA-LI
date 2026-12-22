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
 * Cliente real compatível com o formato OpenAI Chat Completions & /models
 * utilizado por Groq, Cerebras, OpenRouter, Hugging Face Router e fornecedores
 * compatíveis adicionados pelo utilizador.
 * Não inclui chaves de API nem faz chamadas diretas à API REST do Google Gemini.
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
                message = "Chave de API não configurada para ${config.displayName}."
            )
        }
        val cleanBase = sanitizeHttpsBaseUrl(config.baseUrl)
            ?: return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "URL base inválida para ${config.displayName}. Utilize HTTPS."
            )
        if (config.selectedModel.isBlank()) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Selecione ou indique um modelo válido para ${config.displayName}."
            )
        }

        val payload = JSONObject().apply {
            put("model", config.selectedModel)
            put("temperature", 0.15)
            put("max_tokens", 1200)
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
        try {
            httpClient.newCall(request).execute().use { response ->
                val latency = System.currentTimeMillis() - start
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val code = response.code
                    val isRateLimit = code == 429
                    val isTransient = code == 429 || code == 502 || code == 503 || code == 504
                    val errDetail = parseErrorMessage(body).ifBlank { "HTTP $code" }
                    return@withContext EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = when (code) {
                            401, 403 -> "Chave inválida ou sem permissão ($errDetail)."
                            404 -> "Modelo ou endpoint não encontrado ($errDetail)."
                            429 -> "Limite de pedidos ou quota atingido ($errDetail)."
                            else -> "Falha no motor ${config.displayName}: $errDetail"
                        },
                        httpCode = code,
                        isRateLimitOrQuota = isRateLimit,
                        isTransient = isTransient
                    )
                }

                val text = extractMessageContent(body)
                if (text.isBlank()) {
                    return@withContext EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = "${config.displayName} devolveu uma resposta vazia."
                    )
                }

                EngineCompletionResult.Success(
                    rawText = text,
                    engineId = config.id,
                    engineName = config.displayName,
                    modelUsed = config.selectedModel,
                    latencyMs = latency
                )
            }
        } catch (e: SocketTimeoutException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Tempo limite excedido ao contactar ${config.displayName}.",
                isTransient = true
            )
        } catch (e: IOException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Erro de rede ao contactar ${config.displayName}: ${e.localizedMessage ?: "sem ligação"}",
                isTransient = true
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
                message = "URL base inválida. Utilize HTTPS (ex: https://api.groq.com/openai/v1).",
                latencyMs = 0L
            )

        val start = System.currentTimeMillis()
        try {
            val models = listModels(config, apiKey)
            val latency = System.currentTimeMillis() - start
            if (models.isNotEmpty()) {
                return@withContext EngineTestResult(
                    success = true,
                    message = "Ligação confirmada (${models.size} modelos disponíveis).",
                    latencyMs = latency,
                    discoveredModels = models
                )
            }
        } catch (_: Exception) {
            // Alguns fornecedores compatíveis podem não expor /models — tentar ping curto.
        }

        val probe = complete(
            config = config,
            apiKey = apiKey,
            systemPrompt = "Responda apenas com OK.",
            userPrompt = "Teste de ligação."
        )
        val latency = System.currentTimeMillis() - start
        when (probe) {
            is EngineCompletionResult.Success -> EngineTestResult(
                success = true,
                message = "Ligação confirmada via modelo ${probe.modelUsed}.",
                latencyMs = latency
            )
            is EngineCompletionResult.Failure -> EngineTestResult(
                success = false,
                message = probe.message,
                latencyMs = latency
            )
        }
    }

    override suspend fun listModels(
        config: EngineConfig,
        apiKey: String
    ): List<String> = withContext(Dispatchers.IO) {
        val cleanBase = sanitizeHttpsBaseUrl(config.baseUrl) ?: return@withContext emptyList()
        if (apiKey.isBlank()) return@withContext emptyList()
        val request = Request.Builder()
            .url("$cleanBase/models")
            .addHeader("Authorization", "Bearer $apiKey")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext emptyList()
            val body = response.body?.string().orEmpty()
            parseModelsList(body)
        }
    }

    private fun extractMessageContent(jsonBody: String): String {
        val root = JSONObject(jsonBody)
        val choices = root.optJSONArray("choices") ?: return ""
        if (choices.length() == 0) return ""
        val message = choices.optJSONObject(0)?.optJSONObject("message") ?: return ""
        return message.optString("content", "").trim()
    }

    private fun parseModelsList(jsonBody: String): List<String> {
        val root = JSONObject(jsonBody)
        val data = root.optJSONArray("data") ?: return emptyList()
        val models = mutableListOf<String>()
        for (i in 0 until data.length()) {
            val id = data.optJSONObject(i)?.optString("id", "").orEmpty().trim()
            if (id.isNotEmpty()) models.add(id)
        }
        return models.distinct().sorted().take(80)
    }

    private fun parseErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val root = JSONObject(body)
            val errObj = root.optJSONObject("error")
            errObj?.optString("message", "").orEmpty()
                .ifBlank { root.optString("message", "") }
                .take(140)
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
