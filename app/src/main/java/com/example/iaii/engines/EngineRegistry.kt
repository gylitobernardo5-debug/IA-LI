package com.example.iaii.engines

import com.example.iaii.storage.EngineConfigDao
import com.example.iaii.storage.EngineConfigEntity
import com.example.iaii.storage.ModelCatalogDao
import com.example.iaii.storage.ModelCatalogEntity
import com.example.iaii.storage.SecureKeyRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Regista e gere fornecedores de IA e o catálogo persistente de TODOS os modelos
 * descobertos e respetivos resultados de teste individuais.
 */
class EngineRegistry(
    private val dao: EngineConfigDao,
    private val keyRepository: SecureKeyRepository,
    private val modelCatalogDao: ModelCatalogDao? = null
) {
    private val providers: Map<EngineType, AiEngineProvider> = mapOf(
        EngineType.GOOGLE_GEMINI to GeminiDirectEngine(),
        EngineType.GROQ to OpenAiCompatibleEngine(EngineType.GROQ),
        EngineType.CEREBRAS to OpenAiCompatibleEngine(EngineType.CEREBRAS),
        EngineType.OPENROUTER to OpenAiCompatibleEngine(EngineType.OPENROUTER),
        EngineType.HUGGINGFACE to OpenAiCompatibleEngine(EngineType.HUGGINGFACE),
        EngineType.CUSTOM_OPENAI to OpenAiCompatibleEngine(EngineType.CUSTOM_OPENAI),
        EngineType.CLOUDFLARE_WORKERS_AI to CloudflareWorkerEngine()
    )

    fun providerFor(type: EngineType): AiEngineProvider {
        return providers[type] ?: OpenAiCompatibleEngine(EngineType.CUSTOM_OPENAI)
    }

    fun observeConfigs(): Flow<List<EngineConfig>> {
        return dao.observeAll().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    fun observeModelCatalog(): Flow<Map<String, List<ModelCatalogItem>>> {
        val catalogDao = modelCatalogDao ?: return kotlinx.coroutines.flow.flowOf(emptyMap())
        return catalogDao.observeAll().map { entities ->
            entities.map { it.toDomain() }.groupBy { it.engineId }
        }
    }

    suspend fun getAllConfigs(): List<EngineConfig> {
        return dao.getAll().map { it.toDomain() }
    }

    suspend fun getCatalogForEngine(engineId: String): List<ModelCatalogItem> {
        return modelCatalogDao?.getForEngine(engineId)?.map { it.toDomain() } ?: emptyList()
    }

    suspend fun saveDiscoveredModels(engineId: String, discovered: List<DiscoveredModel>) {
        val catalogDao = modelCatalogDao ?: return
        val existingMap = catalogDao.getForEngine(engineId).associateBy { it.modelId }
        val updated = discovered.map { d ->
            val prev = existingMap[d.modelId]
            val initialStatus = if (!d.supportsGeneration) {
                ModelHealthStatus.INCOMPATIBLE.name
            } else {
                prev?.status ?: ModelHealthStatus.UNKNOWN.name
            }
            ModelCatalogEntity(
                engineId = engineId,
                modelId = d.modelId,
                status = initialStatus,
                latencyMs = prev?.latencyMs ?: 0L,
                errorMessage = if (!d.supportsGeneration) "Modelo não indicado para geração de texto." else prev?.errorMessage.orEmpty(),
                lastTestedMs = prev?.lastTestedMs ?: 0L,
                supportsGeneration = d.supportsGeneration,
                cooldownUntilMs = prev?.cooldownUntilMs ?: 0L
            )
        }
        if (updated.isNotEmpty()) {
            catalogDao.upsertAll(updated)
        }
    }

    suspend fun updateModelHealth(
        engineId: String,
        modelId: String,
        status: ModelHealthStatus,
        latencyMs: Long,
        errorMessage: String = "",
        cooldownUntilMs: Long = 0L
    ) {
        val catalogDao = modelCatalogDao ?: return
        val existing = catalogDao.getOne(engineId, modelId)
        catalogDao.upsert(
            ModelCatalogEntity(
                engineId = engineId,
                modelId = modelId,
                status = status.name,
                latencyMs = latencyMs,
                errorMessage = errorMessage.take(220),
                lastTestedMs = if (status == ModelHealthStatus.TESTING) existing?.lastTestedMs ?: 0L else System.currentTimeMillis(),
                supportsGeneration = existing?.supportsGeneration ?: (status != ModelHealthStatus.INCOMPATIBLE),
                cooldownUntilMs = cooldownUntilMs
            )
        )
    }

    suspend fun ensureDefaultsSeeded() {
        val existing = dao.getAll()
        if (existing.isNotEmpty()) {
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
                        lastStatus = if (keyRepository.hasApiKey(legacy.id)) legacy.lastStatus else "Sem chave"
                    )
                )
            }
            if (existing.none { it.id == CloudflareWorkerEngine.ENGINE_ID || it.engineType == EngineType.CLOUDFLARE_WORKERS_AI.name }) {
                dao.upsert(defaultCloudflareEntity())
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
                availableModelsCsv = ""
            ),
            EngineConfigEntity(
                id = "groq",
                displayName = "Groq",
                engineType = EngineType.GROQ.name,
                baseUrl = EngineType.GROQ.defaultBaseUrl,
                selectedModel = EngineType.GROQ.defaultModel,
                enabled = true,
                priority = 2,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = ""
            ),
            EngineConfigEntity(
                id = "cerebras",
                displayName = "Cerebras",
                engineType = EngineType.CEREBRAS.name,
                baseUrl = EngineType.CEREBRAS.defaultBaseUrl,
                selectedModel = EngineType.CEREBRAS.defaultModel,
                enabled = true,
                priority = 3,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = ""
            ),
            EngineConfigEntity(
                id = "openrouter",
                displayName = "OpenRouter",
                engineType = EngineType.OPENROUTER.name,
                baseUrl = EngineType.OPENROUTER.defaultBaseUrl,
                selectedModel = EngineType.OPENROUTER.defaultModel,
                enabled = true,
                priority = 4,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = ""
            ),
            EngineConfigEntity(
                id = "huggingface",
                displayName = "Hugging Face",
                engineType = EngineType.HUGGINGFACE.name,
                baseUrl = EngineType.HUGGINGFACE.defaultBaseUrl,
                selectedModel = EngineType.HUGGINGFACE.defaultModel,
                enabled = true,
                priority = 5,
                lastStatus = "Sem chave",
                lastLatencyMs = 0L,
                lastCheckedMs = 0L,
                cooldownUntilMs = 0L,
                availableModelsCsv = ""
            ),
            defaultCloudflareEntity()
        )
        dao.upsertAll(defaults)
    }

    private fun defaultCloudflareEntity(): EngineConfigEntity = EngineConfigEntity(
        id = CloudflareWorkerEngine.ENGINE_ID,
        displayName = "Cloudflare Workers AI",
        engineType = EngineType.CLOUDFLARE_WORKERS_AI.name,
        baseUrl = EngineType.CLOUDFLARE_WORKERS_AI.defaultBaseUrl,
        selectedModel = EngineType.CLOUDFLARE_WORKERS_AI.defaultModel,
        enabled = true,
        priority = 6,
        lastStatus = "Desligado",
        lastLatencyMs = 0L,
        lastCheckedMs = 0L,
        cooldownUntilMs = 0L,
        availableModelsCsv = ""
    )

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
        modelCatalogDao?.deleteForEngine(id)
        dao.deleteById(id)
    }

    fun getApiKey(engineId: String): String = keyRepository.getApiKey(engineId)

    fun saveApiKey(engineId: String, key: String) {
        keyRepository.saveApiKey(engineId, key)
    }

    private fun EngineConfigEntity.toDomain(): EngineConfig {
        val type = when (engineType) {
            "GEMINI_FIREBASE_PLACEHOLDER" -> EngineType.GOOGLE_GEMINI
            else -> EngineType.entries.firstOrNull { it.name == engineType } ?: EngineType.CUSTOM_OPENAI
        }
        val hasKey = keyRepository.hasApiKey(id)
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

    private fun ModelCatalogEntity.toDomain(): ModelCatalogItem = ModelCatalogItem(
        engineId = engineId,
        modelId = modelId,
        status = ModelHealthStatus.entries.firstOrNull { it.name == status } ?: ModelHealthStatus.UNKNOWN,
        latencyMs = latencyMs,
        errorMessage = errorMessage,
        lastTestedMs = lastTestedMs,
        supportsGeneration = supportsGeneration,
        cooldownUntilMs = cooldownUntilMs
    )
}
