package com.example.iaii.engines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit

enum class CloudflareConnectionState(val labelPt: String) {
    DISCONNECTED("Desligado"),
    CONNECTED("Ligado"),
    AUTH_ERROR("Erro de autenticação"),
    RATE_LIMITED("Limite atingido"),
    UNAVAILABLE("Serviço indisponível")
}

/**
 * Cliente Android para o backend Cloudflare Workers AI (Worker proxy).
 *
 * Segurança:
 * - O CLOUDFLARE_API_TOKEN NUNCA é guardado nem enviado pelo APK.
 * - O parâmetro `apiKey`, quando preenchido, é apenas o token opcional `WORKER_CLIENT_TOKEN`
 *   guardado encriptado no dispositivo para limitar o acesso ao Worker.
 * - Bloqueia URLs não-HTTPS e destinos locais/privados.
 * - Consulta apenas modelos reais devolvidos pelo Worker em `GET /models`.
 */
class CloudflareWorkerEngine(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
) : AiEngineProvider {

    override val engineType: EngineType = EngineType.CLOUDFLARE_WORKERS_AI

    override suspend fun complete(
        config: EngineConfig,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String
    ): EngineCompletionResult = withContext(Dispatchers.IO) {
        val workerUrl = normalizeAndValidateWorkerUrl(config.baseUrl)
            ?: return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "URL do Cloudflare Worker inválido. Configure um URL HTTPS público válido.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        val modelId = config.selectedModel.trim()
        if (modelId.isBlank()) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Selecione primeiro um modelo Cloudflare em Atualizar catálogo.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        }
        val payload = JSONObject().apply {
            put("model", modelId)
            put("system_prompt", systemPrompt)
            put("user_prompt", userPrompt)
            put("stream", false)
            put("max_tokens", 1200)
            put("temperature", 0.15)
        }
        executeChatRequest(workerUrl, config, apiKey, modelId, payload)
    }

    /**
     * Executa streaming SSE através do Worker Cloudflare quando suportado pelo modelo.
     * Caso o Worker responda em JSON normal, conclui de forma transparente e emite o reply.
     */
    suspend fun completeStreaming(
        config: EngineConfig,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        onReplyChunk: (String) -> Unit
    ): EngineCompletionResult = withContext(Dispatchers.IO) {
        val workerUrl = normalizeAndValidateWorkerUrl(config.baseUrl)
            ?: return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "URL do Cloudflare Worker inválido. Configure um URL HTTPS público válido.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        val modelId = config.selectedModel.trim()
        if (modelId.isBlank()) {
            return@withContext EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Selecione primeiro um modelo Cloudflare em Atualizar catálogo.",
                healthStatus = ModelHealthStatus.INCOMPATIBLE
            )
        }
        val payload = JSONObject().apply {
            put("model", modelId)
            put("system_prompt", systemPrompt)
            put("user_prompt", userPrompt)
            put("stream", true)
            put("max_tokens", 1200)
            put("temperature", 0.15)
        }
        val builder = Request.Builder()
            .url("$workerUrl/chat")
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "text/event-stream, application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer ${apiKey.trim()}")
        }

        val start = System.currentTimeMillis()
        var emittedAny = false
        val rawAccumulator = StringBuilder()
        val extractor = JsonReplyStreamExtractor { segment ->
            emittedAny = true
            onReplyChunk(segment)
        }

        try {
            httpClient.newCall(builder.build()).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (!response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    return@withContext mapHttpFailure(config, response.code, body)
                }

                if (contentType.contains("text/event-stream")) {
                    val stream = response.body?.byteStream()
                        ?: return@withContext EngineCompletionResult.Failure(
                            engineId = config.id,
                            engineName = config.displayName,
                            message = "Resposta de streaming vazia do Worker Cloudflare.",
                            healthStatus = ModelHealthStatus.UNAVAILABLE
                        )
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val current = line?.trim().orEmpty()
                            if (!current.startsWith("data:")) continue
                            val data = current.removePrefix("data:").trim()
                            if (data.isEmpty() || data == "[DONE]") continue
                            val delta = extractSseDelta(data)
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
                            message = "O modelo Cloudflare devolveu uma resposta vazia em streaming.",
                            healthStatus = ModelHealthStatus.UNAVAILABLE
                        )
                    }
                    return@withContext EngineCompletionResult.Success(
                        rawText = fullText,
                        engineId = config.id,
                        engineName = config.displayName,
                        modelUsed = modelId,
                        latencyMs = System.currentTimeMillis() - start
                    )
                }

                // Fallback transparente quando o Worker responde em JSON normal
                val body = response.body?.string().orEmpty()
                val text = parseJsonReply(body)
                if (text.isBlank()) {
                    return@withContext EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = "O modelo Cloudflare devolveu uma resposta vazia.",
                        healthStatus = ModelHealthStatus.UNAVAILABLE
                    )
                }
                extractor.feed(text)
                extractor.flush()
                EngineCompletionResult.Success(
                    rawText = text,
                    engineId = config.id,
                    engineName = config.displayName,
                    modelUsed = modelId,
                    latencyMs = System.currentTimeMillis() - start
                )
            }
        } catch (_: SocketTimeoutException) {
            if (!emittedAny) {
                return@withContext executeChatRequest(
                    workerUrl,
                    config,
                    apiKey,
                    modelId,
                    payload.put("stream", false)
                )
            }
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Tempo limite excedido no streaming do Worker Cloudflare.",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        } catch (e: IOException) {
            if (!emittedAny) {
                return@withContext executeChatRequest(
                    workerUrl,
                    config,
                    apiKey,
                    modelId,
                    payload.put("stream", false)
                )
            }
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Erro de rede ao contactar o Worker Cloudflare: ${e.localizedMessage ?: "sem ligação"}",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        }
    }

    override suspend fun testConnection(
        config: EngineConfig,
        apiKey: String
    ): EngineTestResult = withContext(Dispatchers.IO) {
        val workerUrl = normalizeAndValidateWorkerUrl(config.baseUrl)
            ?: return@withContext EngineTestResult(
                success = false,
                message = "Desligado: configure primeiro o URL HTTPS público do Cloudflare Worker.",
                latencyMs = 0L
            )
        val builder = Request.Builder()
            .url("$workerUrl/health")
            .get()
        if (apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer ${apiKey.trim()}")
        }
        val start = System.currentTimeMillis()
        try {
            httpClient.newCall(builder.build()).execute().use { response ->
                val latency = System.currentTimeMillis() - start
                val body = response.body?.string().orEmpty()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                val msg = obj?.optString("message", "").orEmpty()
                val state = classifyConnectionState(response.code, obj?.optString("status", "").orEmpty())
                if (response.isSuccessful && state == CloudflareConnectionState.CONNECTED) {
                    val models = runCatching { discoverCatalog(config, apiKey) }.getOrDefault(emptyList())
                    return@withContext EngineTestResult(
                        success = true,
                        message = if (models.isNotEmpty()) {
                            "Ligado ao Cloudflare Workers AI (${models.size} modelos disponíveis)."
                        } else {
                            msg.ifBlank { "Ligado ao Cloudflare Workers AI." }
                        },
                        latencyMs = latency,
                        discoveredModels = models.map { it.modelId }
                    )
                }
                EngineTestResult(
                    success = false,
                    message = "${state.labelPt}: ${msg.ifBlank { parseErrorMessage(body).ifBlank { "HTTP ${response.code}" } }}",
                    latencyMs = latency
                )
            }
        } catch (_: SocketTimeoutException) {
            EngineTestResult(false, "Serviço indisponível: tempo limite ao contactar o Worker Cloudflare.", 0L)
        } catch (e: IOException) {
            EngineTestResult(false, "Serviço indisponível: ${e.localizedMessage ?: "sem ligação"}.", 0L)
        }
    }

    override suspend fun discoverCatalog(
        config: EngineConfig,
        apiKey: String
    ): List<DiscoveredModel> = withContext(Dispatchers.IO) {
        val workerUrl = normalizeAndValidateWorkerUrl(config.baseUrl) ?: return@withContext emptyList()
        val builder = Request.Builder()
            .url("$workerUrl/models?include_tts=1")
            .get()
        if (apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer ${apiKey.trim()}")
        }
        try {
            httpClient.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                val body = response.body?.string().orEmpty()
                val root = JSONObject(body)
                val arr = root.optJSONArray("models") ?: return@withContext emptyList()
                val out = mutableListOf<DiscoveredModel>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id", "").trim()
                    if (id.isBlank()) continue
                    val supportsText = item.optBoolean("supports_text", false)
                    out.add(DiscoveredModel(modelId = id, supportsGeneration = supportsText))
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun probeModel(
        config: EngineConfig,
        apiKey: String,
        modelId: String
    ): ModelProbeResult = withContext(Dispatchers.IO) {
        val cleanModel = modelId.trim()
        val workerUrl = normalizeAndValidateWorkerUrl(config.baseUrl)
            ?: return@withContext ModelProbeResult(
                engineId = config.id,
                modelId = cleanModel,
                status = ModelHealthStatus.INCOMPATIBLE,
                latencyMs = 0L,
                message = "URL do Cloudflare Worker inválido."
            )
        val payload = JSONObject().apply {
            put("model", cleanModel)
            put("user_prompt", "Responde apenas: OK")
            put("max_tokens", 24)
            put("temperature", 0.0)
            put("stream", false)
        }
        return@withContext when (val res = executeChatRequest(workerUrl, config, apiKey, cleanModel, payload)) {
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

    private fun executeChatRequest(
        workerUrl: String,
        config: EngineConfig,
        apiKey: String,
        modelId: String,
        payload: JSONObject
    ): EngineCompletionResult {
        val builder = Request.Builder()
            .url("$workerUrl/chat")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer ${apiKey.trim()}")
        }
        val start = System.currentTimeMillis()
        return try {
            httpClient.newCall(builder.build()).execute().use { response ->
                val latency = System.currentTimeMillis() - start
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return mapHttpFailure(config, response.code, body)
                }
                val text = parseJsonReply(body)
                if (text.isBlank()) {
                    return EngineCompletionResult.Failure(
                        engineId = config.id,
                        engineName = config.displayName,
                        message = "O modelo Cloudflare devolveu uma resposta vazia.",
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
                message = "Tempo limite excedido ao contactar o Worker Cloudflare.",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        } catch (e: IOException) {
            EngineCompletionResult.Failure(
                engineId = config.id,
                engineName = config.displayName,
                message = "Erro de rede ao contactar o Worker Cloudflare: ${e.localizedMessage ?: "sem ligação"}",
                isTransient = true,
                healthStatus = ModelHealthStatus.UNAVAILABLE
            )
        }
    }

    private fun mapHttpFailure(config: EngineConfig, code: Int, body: String): EngineCompletionResult.Failure {
        val obj = runCatching { JSONObject(body) }.getOrNull()
        val backendStatus = obj?.optString("status", "").orEmpty()
        val detail = parseErrorMessage(body).ifBlank { "HTTP $code" }
        val connState = classifyConnectionState(code, backendStatus)
        val health = when (connState) {
            CloudflareConnectionState.AUTH_ERROR -> ModelHealthStatus.API_KEY_ERROR
            CloudflareConnectionState.RATE_LIMITED -> ModelHealthStatus.QUOTA_EXHAUSTED
            CloudflareConnectionState.UNAVAILABLE -> if (code == 400) ModelHealthStatus.INCOMPATIBLE else ModelHealthStatus.UNAVAILABLE
            CloudflareConnectionState.DISCONNECTED -> ModelHealthStatus.UNAVAILABLE
            CloudflareConnectionState.CONNECTED -> ModelHealthStatus.FUNCTIONAL
        }
        return EngineCompletionResult.Failure(
            engineId = config.id,
            engineName = config.displayName,
            message = "${connState.labelPt}: $detail",
            httpCode = code,
            isRateLimitOrQuota = connState == CloudflareConnectionState.RATE_LIMITED,
            isTransient = code == 429 || code == 500 || code == 502 || code == 503 || code == 504,
            healthStatus = health
        )
    }

    private fun parseJsonReply(body: String): String {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return ""
        val replyRaw = obj.optString("reply_raw", "")
        if (replyRaw.isNotBlank()) return replyRaw.trim()
        val result = obj.optJSONObject("result")
        if (result != null) {
            val r = result.optString("response", "")
            if (r.isNotBlank()) return r.trim()
        }
        return ""
    }

    private fun extractSseDelta(data: String): String {
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return ""
        val resp = obj.optString("response", "")
        if (resp.isNotEmpty()) return resp
        val delta = obj.optString("delta", "")
        if (delta.isNotEmpty()) return delta
        return obj.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("delta")
            ?.optString("content", "")
            .orEmpty()
    }

    private fun parseErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return body.take(120)
        return obj.optString("error", "")
            .ifBlank { obj.optString("message", "") }
            .replace(Regex("(?i)Bearer\\s+[A-Za-z0-9._\\-]+"), "Bearer [OCULTO]")
            .take(160)
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val ENGINE_ID = "cloudflare_worker"

        fun classifyConnectionState(httpCode: Int, backendStatus: String): CloudflareConnectionState {
            val st = backendStatus.lowercase()
            return when {
                st == "connected" && httpCode in 200..299 -> CloudflareConnectionState.CONNECTED
                st == "auth_error" || httpCode == 401 || httpCode == 403 -> CloudflareConnectionState.AUTH_ERROR
                st == "rate_limited" || httpCode == 429 -> CloudflareConnectionState.RATE_LIMITED
                st == "not_configured" -> CloudflareConnectionState.DISCONNECTED
                httpCode in 200..299 -> CloudflareConnectionState.CONNECTED
                else -> CloudflareConnectionState.UNAVAILABLE
            }
        }

        /**
         * Valida e normaliza o URL HTTPS do Worker Cloudflare, bloqueando endereços locais/privados.
         */
        fun normalizeAndValidateWorkerUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isEmpty() || !trimmed.startsWith("https://")) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            val host = uri.host?.lowercase()?.trim().orEmpty()
            if (host.isEmpty() || host == "localhost" || host.endsWith(".local")) return null
            if (isDisallowedIpLiteral(host)) return null
            return trimmed
        }

        private fun isDisallowedIpLiteral(host: String): Boolean {
            if (host == "127.0.0.1" || host == "0.0.0.0" || host == "::1" || host == "169.254.169.254") {
                return true
            }
            if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host)) {
                val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
                return addr.isAnyLocalAddress ||
                    addr.isLoopbackAddress ||
                    addr.isLinkLocalAddress ||
                    addr.isSiteLocalAddress
            }
            return false
        }
    }
}
