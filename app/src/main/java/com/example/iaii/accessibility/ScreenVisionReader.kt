package com.example.iaii.accessibility

import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

sealed interface VisionReadResult {
    data class Success(val textSummary: String, val engineUsed: String) : VisionReadResult
    data class Unavailable(val reason: String) : VisionReadResult
    data class Error(val reason: String) : VisionReadResult
}

/**
 * Leitor visual / OCR opcional por IA (zero dependências nativas extras, compatível com armeabi-v7a).
 * Envia uma imagem JPEG efémera em memória APENAS quando o utilizador ativou explicitamente
 * a leitura visual nas Definições e a árvore de acessibilidade está vazia ou ilegível.
 * Nunca inventa texto nem mascara falhas.
 */
object ScreenVisionReader {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    private val ocrPrompt = """
        Lê este ecrã de telemóvel Android de forma objetiva em português.
        Devolve apenas o que está REALMENTE visível, sem inventar elementos:
        1. Aplicação ou ecrã provável.
        2. Textos, títulos, resultados ou opções numeradas visíveis.
        3. Botões principais (ex.: Instalar, Abrir, Cancelar, Pesquisar, Desinstalar).
        4. Eventuais erros, carregamentos ou pedidos de login/confirmação.
        Se a imagem estiver preta ou ilegível, responde exatamente: ECRA_ILEGIVEL.
    """.trimIndent()

    suspend fun readScreenshotWithEngine(
        jpegBase64: String,
        engine: EngineConfig?,
        apiKey: String
    ): VisionReadResult {
        if (jpegBase64.isBlank()) {
            return VisionReadResult.Error("Captura de ecrã vazia.")
        }
        if (engine == null || !engine.enabled || apiKey.isBlank()) {
            return VisionReadResult.Unavailable(
                "Nenhum motor de IA com chave configurada está disponível para leitura visual (OCR/IA)."
            )
        }
        val model = engine.selectedModel.trim().ifBlank { engine.type.defaultModel.trim() }
        if (model.isBlank()) {
            return VisionReadResult.Unavailable("O motor ${engine.displayName} não tem modelo selecionado.")
        }

        return withContext(Dispatchers.IO) {
            when (engine.type) {
                EngineType.GOOGLE_GEMINI -> callGeminiVision(engine, model, apiKey, jpegBase64)
                EngineType.OPENROUTER, EngineType.CUSTOM_OPENAI, EngineType.GROQ, EngineType.HUGGINGFACE ->
                    callOpenAiCompatibleVision(engine, model, apiKey, jpegBase64)
                EngineType.CEREBRAS, EngineType.CLOUDFLARE_WORKERS_AI -> VisionReadResult.Unavailable(
                    "O motor ${engine.displayName} não suporta leitura visual de capturas neste modo."
                )
            }
        }
    }

    private fun callGeminiVision(
        engine: EngineConfig,
        model: String,
        apiKey: String,
        jpegBase64: String
    ): VisionReadResult {
        val rawBase = engine.baseUrl.trimEnd('/').ifBlank { EngineType.GOOGLE_GEMINI.defaultBaseUrl }
        val apiBase = if (rawBase.endsWith("/v1beta") || rawBase.endsWith("/v1")) rawBase else "$rawBase/v1beta"
        val normalizedModel = model.removePrefix("models/")
        val urlStr = "$apiBase/models/$normalizedModel:generateContent?key=${java.net.URLEncoder.encode(apiKey, "UTF-8")}"
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", ocrPrompt))
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", "image/jpeg")
                                        .put("data", jpegBase64)
                                )
                            )
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().put("temperature", 0.1).put("maxOutputTokens", 450)
            )
        }.toString()

        return executePost(urlStr, body, emptyMap(), engine.displayName) { raw ->
            parseGeminiVisionResponse(raw)
        }
    }

    private fun callOpenAiCompatibleVision(
        engine: EngineConfig,
        model: String,
        apiKey: String,
        jpegBase64: String
    ): VisionReadResult {
        val base = engine.baseUrl.trimEnd('/')
        if (base.isBlank() || !base.startsWith("https://")) {
            return VisionReadResult.Error("URL HTTPS inválido para ${engine.displayName}.")
        }
        val urlStr = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val contentArr = JSONArray()
            .put(JSONObject().put("type", "text").put("text", ocrPrompt))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64")
                    )
            )
        val body = JSONObject().apply {
            put("model", model)
            put("temperature", 0.1)
            put("max_tokens", 450)
            put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", contentArr)
                )
            )
        }.toString()

        return executePost(
            urlStr = urlStr,
            body = body,
            headers = mapOf("Authorization" to "Bearer $apiKey"),
            engineName = engine.displayName
        ) { raw ->
            parseOpenAiVisionResponse(raw)
        }
    }

    private fun executePost(
        urlStr: String,
        body: String,
        headers: Map<String, String>,
        engineName: String,
        parser: (String) -> String?
    ): VisionReadResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                return VisionReadResult.Error(
                    "Falha na leitura visual via $engineName (HTTP $code)."
                )
            }
            val parsed = parser(raw)?.trim().orEmpty()
            if (parsed.isBlank() || parsed.equals("ECRA_ILEGIVEL", ignoreCase = true)) {
                return VisionReadResult.Error("O ecrã capturado estava preto, protegido ou ilegível.")
            }
            VisionReadResult.Success(textSummary = parsed, engineUsed = engineName)
        } catch (e: Exception) {
            VisionReadResult.Error(
                "Erro de rede ou resposta na leitura visual ($engineName): ${e.localizedMessage ?: "indisponível"}"
            )
        } finally {
            conn?.disconnect()
        }
    }

    internal fun parseGeminiVisionResponse(rawJson: String): String? {
        return try {
            val root = JSONObject(rawJson)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return null
            buildString {
                for (i in 0 until parts.length()) {
                    val txt = parts.optJSONObject(i)?.optString("text").orEmpty()
                    if (txt.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(txt.trim())
                    }
                }
            }.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseOpenAiVisionResponse(rawJson: String): String? {
        return try {
            val root = JSONObject(rawJson)
            val message = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message") ?: return null
            val content = message.optString("content").trim()
            content.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }
}
