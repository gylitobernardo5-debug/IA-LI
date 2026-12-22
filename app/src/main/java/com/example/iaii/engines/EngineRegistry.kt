package com.example.iaii.engines

import com.example.iaii.storage.EngineConfigDao
import com.example.iaii.storage.EngineConfigEntity
import com.example.iaii.storage.SecureKeyRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Regista e gere fornecedores de IA de forma modular.
 * Novos fornecedores compatíveis podem ser adicionados em tempo de execução
 * sem reconstruir a arquitetura.
 */
class EngineRegistry(
    private val dao: EngineConfigDao,
    private val keyRepository: SecureKeyRepository
) {
    private val providers: Map<EngineType, AiEngineProvider> = mapOf(
        EngineType.GOOGLE_GEMINI to GeminiDirectEngine(),
        EngineType.GROQ to OpenAiCompatibleEngine(EngineType.GROQ),
        EngineType.CEREBRAS to OpenAiCompatibleEngine(EngineType.CEREBRAS),
        EngineType.OPENROUTER to OpenAiCompatibleEngine(EngineType.OPENROUTER),
        EngineType.HUGGINGFACE to OpenAiCompatibleEngine(EngineType.HUGGINGFACE),
        EngineType.CUSTOM_OPENAI to OpenAiCompatibleEngine(EngineType.CUSTOM_OPENAI)
    )

    fun providerFor(type: EngineType): AiEngineProvider {
        return providers[type] ?: OpenAiCompatibleEngine(EngineType.CUSTOM_OPENAI)
    }

    fun observeConfigs(): Flow<List<EngineConfig>> {
        return dao.observeAll().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    suspend fun getAllConfigs(): List<EngineConfig> {
        return dao.getAll().map { it.toDomain() }
    }

    suspend fun ensureDefaultsSeeded() {
        val existing = dao.getAll()
        if (existing.isNotEmpty()) {
            // Migração automática caso exista um registo antigo do adaptador Firebase
            val legacy = existing.firstOrNull {
                it.id == "gemini_firebase" || it.engineType == "GEMINI_FIREBASE_PLACEHOLDER"
            }
            if (legacy != null) {
                dao.upsert(
                    legacy.copy(
                        displayName = "Google Gemini",
                        engineType = EngineType.GOOGLE_GEMINI.name,
                        baseUrl = EngineType.GOOGLE_GEMINI.defaultBaseUrl,
                        selectedModel = if (legacy.selectedModel.isBlank() || legacy.selectedModel == "firebase-ai-logic") {
                            EngineType.GOOGLE_GEMINI.defaultModel
                        } else {
                            legacy.selectedModel
                        },
                        priority = 1,
                        lastStatus = if (keyRepository.hasApiKey(legacy.id)) legacy.lastStatus else "Sem chave",
                        availableModelsCsv = legacy.availableModelsCsv.ifBlank {
                            "gemini-2.5-flash,gemini-2.5-pro,gemini-2.5-flash-lite"
                        }
                    )
                )
            }
            return
        }
        val defaults = listOf(
            EngineConfigEntity(
                id = "gemini_firebase",
                displayName = "Google Gemini",
                engineType = EngineType.GOOGLE_GEMINI.name,
                baseUrl = EngineType.GOOGLE_GEMINI.defaultBaseUrl,
                selectedModel = EngineType.GOOGLE_GEMINI.defaultModel,
                enabled = true,
                priority = 1,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = "gemini-2.5-flash,gemini-2.5-pro,gemini-2.5-flash-lite"
            ),
            EngineConfigEntity(
                id = "groq",
                displayName = "Groq",
                engineType = EngineType.GROQ.name,
                baseUrl = EngineType.GROQ.defaultBaseUrl,
                selectedModel = EngineType.GROQ.defaultModel,
                enabled = true,
                priority = 1,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = "llama-3.3-70b-versatile,llama-3.1-8b-instant"
            ),
            EngineConfigEntity(
                id = "cerebras",
                displayName = "Cerebras",
                engineType = EngineType.CEREBRAS.name,
                baseUrl = EngineType.CEREBRAS.defaultBaseUrl,
                selectedModel = EngineType.CEREBRAS.defaultModel,
                enabled = true,
                priority = 2,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = "llama3.1-8b,llama-3.3-70b"
            ),
            EngineConfigEntity(
                id = "openrouter",
                displayName = "OpenRouter",
                engineType = EngineType.OPENROUTER.name,
                baseUrl = EngineType.OPENROUTER.defaultBaseUrl,
                selectedModel = EngineType.OPENROUTER.defaultModel,
                enabled = true,
                priority = 3,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = "meta-llama/llama-3.3-70b-instruct,mistralai/mistral-7b-instruct"
            ),
            EngineConfigEntity(
                id = "huggingface",
                displayName = "Hugging Face",
                engineType = EngineType.HUGGINGFACE.name,
                baseUrl = EngineType.HUGGINGFACE.defaultBaseUrl,
                selectedModel = EngineType.HUGGINGFACE.defaultModel,
                enabled = true,
                priority = 4,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = "meta-llama/Llama-3.1-8B-Instruct,Qwen/Qwen2.5-7B-Instruct"
            )
        )
        dao.upsertAll(defaults)
    }

    suspend fun updateConfig(config: EngineConfig) {
        dao.upsert(config.toEntity())
    }

    suspend fun addCustomEngine(displayName: String, baseUrl: String, model: String, apiKey: String): EngineConfig {
        val safeId = "custom_${System.currentTimeMillis()}"
        val existing = dao.getAll()
        val config = EngineConfig(
            id = safeId,
            displayName = displayName.trim().ifBlank { "Motor Personalizado" },
            type = EngineType.CUSTOM_OPENAI,
            baseUrl = baseUrl.trim(),
            selectedModel = model.trim(),
            enabled = true,
            priority = (existing.maxOfOrNull { it.priority } ?: 5) + 1,
            lastStatus = if (apiKey.isNotBlank()) "Não testado" else "Sem chave",
            availableModels = if (model.isNotBlank()) listOf(model.trim()) else emptyList()
        )
        dao.upsert(config.toEntity())
        if (apiKey.isNotBlank()) {
            keyRepository.saveApiKey(safeId, apiKey)
        }
        return config.copy(
            hasApiKey = keyRepository.hasApiKey(safeId),
            maskedKey = keyRepository.getMaskedKey(safeId)
        )
    }

    suspend fun deleteCustomEngine(id: String) {
        if (!id.startsWith("custom_")) return
        keyRepository.removeApiKey(id)
        dao.deleteById(id)
    }

    fun getApiKey(engineId: String): String = keyRepository.getApiKey(engineId)

    fun saveApiKey(engineId: String, key: String) {
        keyRepository.saveApiKey(engineId, key)
    }

    private fun EngineConfigEntity.toDomain(): EngineConfig {
        val type = EngineType.entries.firstOrNull { it.name == engineType } ?: EngineType.CUSTOM_OPENAI
        val hasKey = if (type.requiresUserKey) keyRepository.hasApiKey(id) else false
        return EngineConfig(
            id = id,
            displayName = displayName,
            type = type,
            baseUrl = baseUrl,
            selectedModel = selectedModel,
            enabled = enabled,
            priority = priority,
            lastStatus = lastStatus,
            lastLatencyMs = lastLatencyMs,
            lastCheckedMs = lastCheckedMs,
            cooldownUntilMs = cooldownUntilMs,
            availableModels = availableModelsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() },
            hasApiKey = hasKey,
            maskedKey = if (hasKey) keyRepository.getMaskedKey(id) else ""
        )
    }

    private fun EngineConfig.toEntity(): EngineConfigEntity = EngineConfigEntity(
        id = id,
        displayName = displayName,
        engineType = type.name,
        baseUrl = baseUrl,
        selectedModel = selectedModel,
        enabled = enabled,
        priority = priority,
        lastStatus = lastStatus,
        lastLatencyMs = lastLatencyMs,
        lastCheckedMs = lastCheckedMs,
        cooldownUntilMs = cooldownUntilMs,
        availableModelsCsv = availableModels.joinToString(",")
    )
}
