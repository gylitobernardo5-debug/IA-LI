package com.example.iaii.engines

enum class EngineType(
    val labelPt: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val requiresUserKey: Boolean
) {
    GOOGLE_GEMINI(
        labelPt = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash",
        requiresUserKey = true
    ),
    GROQ(
        labelPt = "Groq",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "llama-3.3-70b-versatile",
        requiresUserKey = true
    ),
    CEREBRAS(
        labelPt = "Cerebras",
        defaultBaseUrl = "https://api.cerebras.ai/v1",
        defaultModel = "llama3.1-8b",
        requiresUserKey = true
    ),
    OPENROUTER(
        labelPt = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "meta-llama/llama-3.3-70b-instruct",
        requiresUserKey = true
    ),
    HUGGINGFACE(
        labelPt = "Hugging Face",
        defaultBaseUrl = "https://router.huggingface.co/v1",
        defaultModel = "meta-llama/Llama-3.1-8B-Instruct",
        requiresUserKey = true
    ),
    CUSTOM_OPENAI(
        labelPt = "Compatível OpenAI",
        defaultBaseUrl = "https://api.example.com/v1",
        defaultModel = "",
        requiresUserKey = true
    )
}

data class EngineConfig(
    val id: String,
    val displayName: String,
    val type: EngineType,
    val baseUrl: String,
    val selectedModel: String,
    val enabled: Boolean,
    val priority: Int,
    val lastStatus: String = "Não testado",
    val lastLatencyMs: Long = 0L,
    val lastCheckedMs: Long = 0L,
    val cooldownUntilMs: Long = 0L,
    val availableModels: List<String> = emptyList(),
    val hasApiKey: Boolean = false,
    val maskedKey: String = ""
)

sealed interface EngineCompletionResult {
    data class Success(
        val rawText: String,
        val engineId: String,
        val engineName: String,
        val modelUsed: String,
        val latencyMs: Long,
        val isPlaceholder: Boolean = false,
        val notice: String? = null
    ) : EngineCompletionResult

    data class Failure(
        val engineId: String,
        val engineName: String,
        val message: String,
        val httpCode: Int = 0,
        val isRateLimitOrQuota: Boolean = false,
        val isTransient: Boolean = false
    ) : EngineCompletionResult
}

data class EngineTestResult(
    val success: Boolean,
    val message: String,
    val latencyMs: Long,
    val discoveredModels: List<String> = emptyList()
)

interface AiEngineProvider {
    val engineType: EngineType
    suspend fun complete(
        config: EngineConfig,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String
    ): EngineCompletionResult

    suspend fun testConnection(
        config: EngineConfig,
        apiKey: String
    ): EngineTestResult

    suspend fun listModels(
        config: EngineConfig,
        apiKey: String
    ): List<String>
}
