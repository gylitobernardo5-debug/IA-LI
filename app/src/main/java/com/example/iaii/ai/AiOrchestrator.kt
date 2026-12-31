package com.example.iaii.ai

import com.example.iaii.applications.InstalledApp
import com.example.iaii.engines.EngineCompletionResult
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineRegistry
import com.example.iaii.engines.EngineTestResult
import com.example.iaii.engines.ModelCapabilityCategory
import com.example.iaii.engines.ModelCatalogItem
import com.example.iaii.engines.ModelHealthStatus
import com.example.iaii.engines.ModelProbeResult
import com.example.iaii.execution.ActionPlan
import com.example.iaii.execution.ActionPlanParser
import com.example.iaii.execution.ChatTurn
import com.example.iaii.execution.PlanParseResult
import com.example.iaii.storage.ErrorLogDao
import com.example.iaii.storage.ErrorLogEntity
import com.example.iaii.storage.PreferencesRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface AiRepository {
    suspend fun planCommand(
        command: String,
        sanitizedScreenSummary: String?,
        relevantApps: List<InstalledApp>,
        recentHistory: List<ChatTurn>,
        stepIndex: Int = 1,
        maxSteps: Int = 8,
        previousStepOutcomes: List<String> = emptyList(),
        taskStateSummary: String = "",
        onReplyChunk: ((String) -> Unit)? = null
    ): AiPlanOutcome

    suspend fun testEngine(engineId: String): EngineTestResult
    suspend fun refreshCatalog(engineId: String): EngineTestResult
    suspend fun testSingleModel(engineId: String, modelId: String): ModelProbeResult
    suspend fun testAllModels(
        engineId: String,
        onProgress: (tested: Int, total: Int, currentModel: String) -> Unit
    ): String
}

sealed interface AiPlanOutcome {
    data class Success(
        val plan: ActionPlan,
        val fallbackUsed: Boolean,
        val attemptLog: List<String>
    ) : AiPlanOutcome

    data class AllFailed(
        val message: String,
        val attemptLog: List<String>
    ) : AiPlanOutcome
}

data class RoutingCandidate(
    val config: EngineConfig,
    val modelId: String,
    val verifiedFunctional: Boolean,
    val latencyMs: Long
)

data class AiAttemptRecord(
    val engineName: String,
    val modelId: String,
    val status: String,
    val latencyMs: Long,
    val fallbackUsed: Boolean,
    val errorSummary: String = "",
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Orquestra múltiplos motores de IA e seleção inteligente automática de modelos
 * efetivamente FUNCIONAIS (evita modelos indisponíveis, incompatíveis ou em quota esgotada).
 */
class AiOrchestrator(
    private val engineRegistry: EngineRegistry,
    private val preferencesRepository: PreferencesRepository,
    private val errorLogDao: ErrorLogDao? = null
) : AiRepository {

    private val _attemptHistory = MutableStateFlow<List<AiAttemptRecord>>(emptyList())
    val attemptHistory: StateFlow<List<AiAttemptRecord>> = _attemptHistory.asStateFlow()

    private fun recordAttempt(record: AiAttemptRecord) {
        _attemptHistory.value = (listOf(record) + _attemptHistory.value).take(MAX_ATTEMPT_HISTORY)
    }

    override suspend fun planCommand(
        command: String,
        sanitizedScreenSummary: String?,
        relevantApps: List<InstalledApp>,
        recentHistory: List<ChatTurn>,
        stepIndex: Int,
        maxSteps: Int,
        previousStepOutcomes: List<String>,
        taskStateSummary: String,
        onReplyChunk: ((String) -> Unit)?
    ): AiPlanOutcome {
        engineRegistry.ensureDefaultsSeeded()
        val settings = preferencesRepository.settings.value
        val allConfigs = engineRegistry.getAllConfigs()
        val now = System.currentTimeMillis()

        val catalogByEngine = allConfigs.associate { cfg ->
            cfg.id to engineRegistry.getCatalogForEngine(cfg.id)
        }

        val candidates = buildRoutingCandidates(
            configs = allConfigs,
            catalogByEngine = catalogByEngine,
            autoSelect = settings.autoSelectEngine,
            manualEngineId = settings.manualEngineId,
            autoFallback = settings.autoFallbackEnabled,
            nowMs = now
        )

        if (candidates.isEmpty()) {
            return AiPlanOutcome.AllFailed(
                message = "Nenhum motor ou modelo configurado e disponível. Adicione uma API Key em Motores e teste o catálogo.",
                attemptLog = listOf("Sem candidatos elegíveis.")
            )
        }

        val userPrompt = PromptBuilder.buildUserPrompt(
            command = command,
            sanitizedScreenSummary = sanitizedScreenSummary,
            relevantApps = relevantApps,
            recentHistory = recentHistory,
            stepIndex = stepIndex,
            maxSteps = maxSteps,
            previousStepOutcomes = previousStepOutcomes,
            taskStateSummary = taskStateSummary
        )

        val attempts = mutableListOf<String>()
        var lastError = "Falha desconhecida ao contactar motores de IA."

        val systemPrompt = PromptBuilder.effectiveSystemPrompt(
            customPrompt = settings.customPrompt,
            customPromptEnabled = settings.customPromptEnabled
        )

        for ((index, candidate) in candidates.withIndex()) {
            currentCoroutineContext().ensureActive()
            val config = candidate.config.copy(selectedModel = candidate.modelId)
            val provider = engineRegistry.providerFor(config.type)
            val apiKey = engineRegistry.getApiKey(config.id)

            if (config.type.requiresUserKey && apiKey.isBlank()) {
                attempts.add("${config.displayName}: sem chave")
                continue
            }
            if (config.type == com.example.iaii.engines.EngineType.CLOUDFLARE_WORKERS_AI &&
                com.example.iaii.engines.CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(config.baseUrl) == null
            ) {
                attempts.add("${config.displayName}: URL do Worker não configurado")
                continue
            }

            var result = when {
                provider is com.example.iaii.engines.GeminiDirectEngine && onReplyChunk != null ->
                    provider.completeStreaming(config, apiKey, systemPrompt, userPrompt, onReplyChunk)
                provider is com.example.iaii.engines.CloudflareWorkerEngine && onReplyChunk != null ->
                    provider.completeStreaming(config, apiKey, systemPrompt, userPrompt, onReplyChunk)
                else ->
                    provider.complete(config, apiKey, systemPrompt, userPrompt)
            }
            // Retry único apenas para falha transitória de rede/timeout (nunca para quota ou chave inválida)
            if (result is EngineCompletionResult.Failure &&
                result.healthStatus == ModelHealthStatus.UNAVAILABLE &&
                (result.httpCode == 0 || result.httpCode >= 500)
            ) {
                currentCoroutineContext().ensureActive()
                result = provider.complete(config, apiKey, systemPrompt, userPrompt)
            }

            when (result) {
                is EngineCompletionResult.Success -> {
                    when (val parsed = ActionPlanParser.parse(result.rawText)) {
                        is PlanParseResult.Valid -> {
                            engineRegistry.updateConfig(
                                candidate.config.copy(
                                    selectedModel = result.modelUsed,
                                    lastStatus = "Operacional",
                                    lastLatencyMs = result.latencyMs,
                                    lastCheckedMs = now,
                                    cooldownUntilMs = 0L
                                )
                            )
                            engineRegistry.updateModelHealth(
                                engineId = config.id,
                                modelId = result.modelUsed,
                                status = ModelHealthStatus.FUNCTIONAL,
                                latencyMs = result.latencyMs,
                                errorMessage = "",
                                cooldownUntilMs = 0L
                            )
                            val enriched = parsed.plan.copy(
                                engineName = result.engineName,
                                modelUsed = result.modelUsed
                            )
                            recordAttempt(
                                AiAttemptRecord(
                                    engineName = result.engineName,
                                    modelId = result.modelUsed,
                                    status = "OK",
                                    latencyMs = result.latencyMs,
                                    fallbackUsed = index > 0
                                )
                            )
                            attempts.add("${config.displayName}/${result.modelUsed}: OK (${result.latencyMs}ms)")
                            return AiPlanOutcome.Success(
                                plan = enriched,
                                fallbackUsed = index > 0,
                                attemptLog = attempts
                            )
                        }
                        is PlanParseResult.Invalid -> {
                            lastError = "${config.displayName}/${config.selectedModel}: ${parsed.reason}"
                            attempts.add(lastError)
                            recordAttempt(
                                AiAttemptRecord(
                                    engineName = config.displayName,
                                    modelId = config.selectedModel,
                                    status = "INVALID_SCHEMA",
                                    latencyMs = result.latencyMs,
                                    fallbackUsed = index > 0,
                                    errorSummary = parsed.reason.take(120)
                                )
                            )
                            logError("AI/${config.id}", lastError, "INVALID_SCHEMA")
                        }
                    }
                }
                is EngineCompletionResult.Failure -> {
                    val safeMsg = result.message.take(120)
                    lastError = "${config.displayName}/${config.selectedModel}: ${result.message}"
                    attempts.add(lastError)
                    recordAttempt(
                        AiAttemptRecord(
                            engineName = config.displayName,
                            modelId = config.selectedModel,
                            status = result.healthStatus.name,
                            latencyMs = 0L,
                            fallbackUsed = index > 0,
                            errorSummary = safeMsg
                        )
                    )
                    val cooldown = if (result.healthStatus == ModelHealthStatus.QUOTA_EXHAUSTED) {
                        now + RATE_LIMIT_COOLDOWN_MS
                    } else if (result.healthStatus == ModelHealthStatus.UNAVAILABLE) {
                        now + UNAVAILABLE_COOLDOWN_MS
                    } else {
                        0L
                    }
                    engineRegistry.updateModelHealth(
                        engineId = config.id,
                        modelId = config.selectedModel,
                        status = result.healthStatus,
                        latencyMs = 0L,
                        errorMessage = result.message,
                        cooldownUntilMs = cooldown
                    )
                    engineRegistry.updateConfig(
                        candidate.config.copy(
                            lastStatus = result.healthStatus.labelPt,
                            lastCheckedMs = now,
                            cooldownUntilMs = if (result.healthStatus == ModelHealthStatus.API_KEY_ERROR) 0L else cooldown
                        )
                    )
                    logError(
                        "AI/${config.id}",
                        "${config.selectedModel}: ${result.message}",
                        if (result.httpCode > 0) "HTTP_${result.httpCode}" else result.healthStatus.name
                    )
                }
            }
        }

        return AiPlanOutcome.AllFailed(
            message = "Todos os modelos tentados falharam. Último erro: $lastError",
            attemptLog = attempts
        )
    }

    override suspend fun testEngine(engineId: String): EngineTestResult {
        return refreshCatalog(engineId)
    }

    override suspend fun refreshCatalog(engineId: String): EngineTestResult {
        engineRegistry.ensureDefaultsSeeded()
        val config = engineRegistry.getAllConfigs().firstOrNull { it.id == engineId }
            ?: return EngineTestResult(false, "Motor não encontrado.", 0L)
        val provider = engineRegistry.providerFor(config.type)
        val apiKey = engineRegistry.getApiKey(engineId)
        if (config.type.requiresUserKey && apiKey.isBlank()) {
            return EngineTestResult(false, "Introduza e guarde a API Key antes de consultar modelos.", 0L)
        }
        if (config.type == com.example.iaii.engines.EngineType.CLOUDFLARE_WORKERS_AI &&
            com.example.iaii.engines.CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(config.baseUrl) == null
        ) {
            return EngineTestResult(false, "Configure primeiro o URL HTTPS do Cloudflare Worker.", 0L)
        }

        val start = System.currentTimeMillis()
        val discovered = provider.discoverCatalog(config, apiKey)
        val latency = System.currentTimeMillis() - start
        if (discovered.isNotEmpty()) {
            engineRegistry.saveDiscoveredModels(engineId, discovered)
            val compatibleCount = discovered.count { it.supportsGeneration }
            val nextSelected = if (config.selectedModel.isBlank() ||
                discovered.none { it.modelId == config.selectedModel }
            ) {
                discovered.firstOrNull { it.supportsGeneration }?.modelId ?: discovered.first().modelId
            } else {
                config.selectedModel
            }
            engineRegistry.updateConfig(
                config.copy(
                    selectedModel = nextSelected,
                    availableModels = discovered.map { it.modelId },
                    lastStatus = "Catálogo carregado (${discovered.size})",
                    lastLatencyMs = latency,
                    lastCheckedMs = System.currentTimeMillis()
                )
            )
            return EngineTestResult(
                success = true,
                message = "${config.displayName}: ${discovered.size} modelos encontrados ($compatibleCount compatíveis).",
                latencyMs = latency,
                discoveredModels = discovered.map { it.modelId }
            )
        }

        val fallbackTest = provider.testConnection(config, apiKey)
        engineRegistry.updateConfig(
            config.copy(
                lastStatus = if (fallbackTest.success) {
                    if (config.type == com.example.iaii.engines.EngineType.CLOUDFLARE_WORKERS_AI) "Ligado" else "Operacional"
                } else {
                    fallbackTest.message.substringBefore(":").take(32).ifBlank { "Falha no catálogo" }
                },
                lastLatencyMs = fallbackTest.latencyMs,
                lastCheckedMs = System.currentTimeMillis()
            )
        )
        if (!fallbackTest.success) {
            logError("Catalog/$engineId", fallbackTest.message, "CATALOG_FAIL")
        }
        return fallbackTest
    }

    override suspend fun testSingleModel(engineId: String, modelId: String): ModelProbeResult {
        val config = engineRegistry.getAllConfigs().firstOrNull { it.id == engineId }
            ?: return ModelProbeResult(engineId, modelId, ModelHealthStatus.UNAVAILABLE, 0L, "Motor não encontrado.")
        val provider = engineRegistry.providerFor(config.type)
        val apiKey = engineRegistry.getApiKey(engineId)
        engineRegistry.updateModelHealth(engineId, modelId, ModelHealthStatus.TESTING, 0L)

        val result = provider.probeModel(config, apiKey, modelId)
        val now = System.currentTimeMillis()
        val cooldown = when (result.status) {
            ModelHealthStatus.QUOTA_EXHAUSTED -> now + RATE_LIMIT_COOLDOWN_MS
            ModelHealthStatus.UNAVAILABLE -> now + UNAVAILABLE_COOLDOWN_MS
            else -> 0L
        }
        engineRegistry.updateModelHealth(
            engineId = engineId,
            modelId = modelId,
            status = result.status,
            latencyMs = result.latencyMs,
            errorMessage = result.message,
            cooldownUntilMs = cooldown
        )
        if (result.status == ModelHealthStatus.FUNCTIONAL) {
            engineRegistry.updateConfig(
                config.copy(
                    lastStatus = "Operacional",
                    lastLatencyMs = result.latencyMs,
                    lastCheckedMs = now
                )
            )
        }
        return result
    }

    override suspend fun testAllModels(
        engineId: String,
        onProgress: (tested: Int, total: Int, currentModel: String) -> Unit
    ): String {
        var catalog = engineRegistry.getCatalogForEngine(engineId)
        if (catalog.isEmpty()) {
            val refresh = refreshCatalog(engineId)
            if (!refresh.success) return refresh.message
            catalog = engineRegistry.getCatalogForEngine(engineId)
        }
        if (catalog.isEmpty()) {
            return "Nenhum modelo encontrado para testar."
        }

        val candidates = catalog.filter {
            it.supportsGeneration && it.category == ModelCapabilityCategory.INTELLIGENCE
        }
        val total = candidates.size
        var functionalCount = 0
        var quotaCount = 0
        var authErrors = 0
        var firstFunctional: String? = null

        for ((index, item) in candidates.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(index + 1, total, item.modelId)
            val probe = testSingleModel(engineId, item.modelId)
            when (probe.status) {
                ModelHealthStatus.FUNCTIONAL -> {
                    functionalCount++
                    if (firstFunctional == null) firstFunctional = item.modelId
                }
                ModelHealthStatus.QUOTA_EXHAUSTED -> quotaCount++
                ModelHealthStatus.API_KEY_ERROR -> {
                    authErrors++
                    // Se a própria API key for inválida, interromper imediatamente para poupar pedidos
                    break
                }
                else -> Unit
            }
        }

        if (firstFunctional != null) {
            val config = engineRegistry.getAllConfigs().firstOrNull { it.id == engineId }
            if (config != null) {
                engineRegistry.updateConfig(
                    config.copy(
                        selectedModel = firstFunctional,
                        lastStatus = "$functionalCount funcional(is) de $total",
                        lastCheckedMs = System.currentTimeMillis()
                    )
                )
            }
        }

        return if (authErrors > 0) {
            "Teste interrompido: erro de API Key detetado."
        } else {
            "Concluído: $functionalCount funcional(is), $quotaCount em quota esgotada, ${total - functionalCount - quotaCount} indisponíveis/incompatíveis."
        }
    }

    internal fun buildRoutingCandidates(
        configs: List<EngineConfig>,
        catalogByEngine: Map<String, List<ModelCatalogItem>>,
        autoSelect: Boolean,
        manualEngineId: String,
        autoFallback: Boolean,
        nowMs: Long
    ): List<RoutingCandidate> {
        val enabled = configs.filter { cfg ->
            if (!cfg.enabled) return@filter false
            if (cfg.type == com.example.iaii.engines.EngineType.CLOUDFLARE_WORKERS_AI) {
                com.example.iaii.engines.CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(cfg.baseUrl) != null
            } else {
                !cfg.type.requiresUserKey || cfg.hasApiKey
            }
        }
        val result = mutableListOf<RoutingCandidate>()

        fun appendEngineCandidates(cfg: EngineConfig, includePrimaryFirst: Boolean) {
            val catalog = catalogByEngine[cfg.id].orEmpty()
            val functional = catalog
                .filter { it.status == ModelHealthStatus.FUNCTIONAL && it.cooldownUntilMs <= nowMs }
                .sortedBy { if (it.latencyMs > 0) it.latencyMs else Long.MAX_VALUE }
            val reeval = catalog
                .filter {
                    it.supportsGeneration &&
                        it.status in setOf(ModelHealthStatus.UNKNOWN, ModelHealthStatus.QUOTA_EXHAUSTED, ModelHealthStatus.UNAVAILABLE) &&
                        it.cooldownUntilMs <= nowMs
                }

            if (includePrimaryFirst && cfg.selectedModel.isNotBlank()) {
                val primaryMeta = catalog.firstOrNull { it.modelId == cfg.selectedModel }
                val primaryBlocked = primaryMeta != null &&
                    (primaryMeta.status == ModelHealthStatus.API_KEY_ERROR ||
                        primaryMeta.status == ModelHealthStatus.INCOMPATIBLE ||
                        primaryMeta.cooldownUntilMs > nowMs)
                if (!primaryBlocked) {
                    result.add(
                        RoutingCandidate(
                            config = cfg,
                            modelId = cfg.selectedModel,
                            verifiedFunctional = primaryMeta?.status == ModelHealthStatus.FUNCTIONAL,
                            latencyMs = primaryMeta?.latencyMs ?: 0L
                        )
                    )
                }
            }

            functional.forEach { item ->
                result.add(RoutingCandidate(cfg, item.modelId, verifiedFunctional = true, latencyMs = item.latencyMs))
            }
            reeval.take(3).forEach { item ->
                result.add(RoutingCandidate(cfg, item.modelId, verifiedFunctional = false, latencyMs = item.latencyMs))
            }
            if (catalog.isEmpty() && cfg.selectedModel.isNotBlank()) {
                result.add(RoutingCandidate(cfg, cfg.selectedModel, verifiedFunctional = false, latencyMs = 0L))
            }
        }

        if (!autoSelect) {
            val manual = enabled.firstOrNull { it.id == manualEngineId }
            if (manual != null) appendEngineCandidates(manual, includePrimaryFirst = true)
            if (autoFallback) {
                enabled.filter { it.id != manualEngineId }
                    .sortedBy { it.priority }
                    .forEach { appendEngineCandidates(it, includePrimaryFirst = false) }
            }
        } else {
            // Prioridade 1: modelos efetivamente testados e FUNCIONAIS (menor latência primeiro)
            val allFunctional = enabled.flatMap { cfg ->
                catalogByEngine[cfg.id].orEmpty()
                    .filter { it.status == ModelHealthStatus.FUNCTIONAL && it.cooldownUntilMs <= nowMs }
                    .map { RoutingCandidate(cfg, it.modelId, verifiedFunctional = true, latencyMs = it.latencyMs) }
            }.sortedWith(compareBy<RoutingCandidate> { if (it.latencyMs > 0) it.latencyMs else Long.MAX_VALUE }.thenBy { it.config.priority })
            result.addAll(allFunctional)

            // Prioridade 2: reavaliar / modelos selecionados sem erro grave
            enabled.sortedBy { it.priority }.forEach { appendEngineCandidates(it, includePrimaryFirst = true) }
        }

        return result.distinctBy { "${it.config.id}::${it.modelId}" }
    }

    private suspend fun logError(module: String, message: String, code: String) {
        errorLogDao?.insert(
            ErrorLogEntity(
                module = module,
                message = message.take(300),
                code = code,
                timestampMs = System.currentTimeMillis()
            )
        )
    }

    companion object {
        const val RATE_LIMIT_COOLDOWN_MS = 60_000L
        const val UNAVAILABLE_COOLDOWN_MS = 30_000L
        private const val MAX_ATTEMPT_HISTORY = 25
    }
}
