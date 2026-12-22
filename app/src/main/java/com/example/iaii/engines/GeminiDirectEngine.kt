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
 * Cliente direto para a API REST do Google Gemini utilizando a API Key
 * configurada pelo próprio utilizador (armazenada localmente com encriptação AES-256).
 * Envia a chave no cabeçalho x-goog-api-key (nunca na URL) para evitar exposição em logs.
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
                message = "Chave de API do Google Gemini não configurada."
            )
        }
        val cleanBase = config.baseUrl.trim().trimEnd('/').ifBlank { EngineType.GOOGLE_GEMINI.defaultBaseUrl }
        if (!cleanBase.startsWith("https://")) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "URL base inválida para Google Gemini. Utilize HTTPS."
            )
        }
        val modelId = config.selectedModel.trim().removePrefix("models/")
            .ifBlank { EngineType.GOOGLE_GEMINI.defaultModel }

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().apply {
                    put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt))
                    )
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
            .url("$cleanBase/models/$modelId:generateContent")
            .addHeader("x-goog-api-key", apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val start = System.currentTimeMillis()
        try {
            httpClient.newCall(request).execute().use { response ->
                val latency = System.currentTimeMillis() - start
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val code = response.code
                    val errDetail = parseErrorMessage(body).ifBlank { "HTTP $code" }
                    return@withContext EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = when (code) {
                            400 -> "Pedido inválido ou modelo incompatível ($errDetail)."
                            401, 403 -> "Chave Gemini inválida ou sem permissão ($errDetail)."
                            404 -> "Modelo Gemini \"$modelId\" não encontrado ($errDetail)."
                            429 -> "Limite de pedidos ou quota Gemini atingido ($errDetail)."
                            else -> "Falha no Google Gemini: $errDetail"
                        },
                        httpCode = code,
                        isRateLimitOrQuota = code == 429,
                        isTransient = code == 429 || code == 500 || code == 503 || code == 504
                    )
                }

                val text = extractCandidateText(body)
                if (text.isBlank()) {
                    return@withContext EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = "O Google Gemini devolveu uma resposta vazia."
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
        } catch (e: SocketTimeoutException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Tempo limite excedido ao contactar o Google Gemini.",
                isTransient = true
            )
        } catch (e: IOException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Erro de rede ao contactar o Google Gemini: ${e.localizedMessage ?: "sem ligação"}",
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
                message = "Introduza e guarde a sua API Key do Google Gemini antes de testar.",
                latencyMs = 0L
            )
        }
        val start = System.currentTimeMillis()
        try {
            val models = listModels(config, apiKey)
            val latency = System.currentTimeMillis() - start
            if (models.isNotEmpty()) {
                return@withContext EngineTestResult(
                    success = true,
                    message = "Google Gemini ligado (${models.size} modelos disponíveis).",
                    latencyMs = latency,
                    discoveredModels = models
                )
            }
        } catch (_: Exception) {
            // Tentar ping direto com generateContent caso /models falhe
        }

        val probe = complete(
            config = config,
            apiKey = apiKey,
            systemPrompt = "Responde apenas JSON válido: {\"ok\":true}",
            userPrompt = "Teste de ligação."
        )
        val latency = System.currentTimeMillis() - start
        when (probe) {
            is EngineCompletionResult.Success -> EngineTestResult(
                success = true,
                message = "Ligação confirmada com ${probe.modelUsed}.",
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
        val cleanBase = config.baseUrl.trim().trimEnd('/').ifBlank { EngineType.GOOGLE_GEMINI.defaultBaseUrl }
        if (!cleanBase.startsWith("https://") || apiKey.isBlank()) return@withContext emptyList()

        val request = Request.Builder()
            .url("$cleanBase/models")
            .addHeader("x-goog-api-key", apiKey.trim())
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext emptyList()
            val body = response.body?.string().orEmpty()
            parseModelsList(body)
        }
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

    private fun parseModelsList(jsonBody: String): List<String> {
        val root = JSONObject(jsonBody)
        val models = root.optJSONArray("models") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until models.length()) {
            val obj = models.optJSONObject(i) ?: continue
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
            if (!supportsGenerate) continue
            val name = obj.optString("name", "").trim().removePrefix("models/")
            if (name.startsWith("gemini")) {
                result.add(name)
            }
        }
        return result.distinct().sorted().take(40)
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
