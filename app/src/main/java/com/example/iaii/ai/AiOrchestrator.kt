package com.example.iaii.ai

import com.example.iaii.applications.InstalledApp
import com.example.iaii.engines.EngineCompletionResult
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineRegistry
import com.example.iaii.engines.EngineTestResult
import com.example.iaii.engines.EngineType
import com.example.iaii.execution.ActionPlan
import com.example.iaii.execution.ActionPlanParser
import com.example.iaii.execution.ChatTurn
import com.example.iaii.execution.PlanParseResult
import com.example.iaii.storage.ErrorLogDao
import com.example.iaii.storage.ErrorLogEntity
import com.example.iaii.storage.PreferencesRepository

interface AiRepository {
    suspend fun planCommand(
        command: String,
        sanitizedScreenSummary: String?,
        relevantApps: List<InstalledApp>,
        recentHistory: List<ChatTurn>
    ): AiPlanOutcome

    suspend fun testEngine(engineId: String): EngineTestResult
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

/**
 * Orquestra múltiplos motores de IA com seleção manual ou automática,
 * gestão de cooldown por quota/429, registo de erros e fallback seguro.
 */
class AiOrchestrator(
    private val engineRegistry: EngineRegistry,
    private val preferencesRepository: PreferencesRepository,
    private val errorLogDao: ErrorLogDao? = null
) : AiRepository {

    override suspend fun planCommand(
        command: String,
        sanitizedScreenSummary: String?,
        relevantApps: List<InstalledApp>,
        recentHistory: List<ChatTurn>
    ): AiPlanOutcome {
        engineRegistry.ensureDefaultsSeeded()
        val settings = preferencesRepository.settings.value
        val allConfigs = engineRegistry.getAllConfigs()
        val now = System.currentTimeMillis()

        val candidates = selectOrderedCandidates(
            configs = allConfigs,
            autoSelect = settings.autoSelectEngine,
            manualEngineId = settings.manualEngineId,
            autoFallback = settings.autoFallbackEnabled,
            nowMs = now
        )

        if (candidates.isEmpty()) {
            return AiPlanOutcome.AllFailed(
                message = "Nenhum motor de IA está configurado e ativo. Adicione uma chave em Motores (Groq, Cerebras, OpenRouter, Hugging Face ou personalizado).",
                attemptLog = listOf("Nenhum motor elegível disponível.")
            )
        }

        val userPrompt = PromptBuilder.buildUserPrompt(
            command = command,
            sanitizedScreenSummary = sanitizedScreenSummary,
            relevantApps = relevantApps,
            recentHistory = recentHistory
        )

        val attempts = mutableListOf<String>()
        var lastError = "Falha desconhecida ao contactar motores de IA."

        for ((index, config) in candidates.withIndex()) {
            val provider = engineRegistry.providerFor(config.type)
            val apiKey = if (config.type.requiresUserKey) {
                engineRegistry.getApiKey(config.id)
            } else {
                ""
            }

            if (config.type.requiresUserKey && apiKey.isBlank()) {
                attempts.add("${config.displayName}: sem chave configurada")
                continue
            }

            when (val result = provider.complete(config, apiKey, PromptBuilder.SYSTEM_PROMPT, userPrompt)) {
                is EngineCompletionResult.Success -> {
                    when (val parsed = ActionPlanParser.parse(result.rawText)) {
                        is PlanParseResult.Valid -> {
                            engineRegistry.updateConfig(
                                config.copy(
                                    lastStatus = if (result.isPlaceholder) "Requer Firebase" else "Operacional",
                                    lastLatencyMs = result.latencyMs,
                                    lastCheckedMs = now,
                                    cooldownUntilMs = 0L
                                )
                            )
                            val enriched = parsed.plan.copy(
                                engineName = result.engineName,
                                modelUsed = result.modelUsed,
                                isPlaceholder = result.isPlaceholder,
                                notice = result.notice
                            )
                            attempts.add("${config.displayName}: OK (${result.latencyMs}ms)")
                            return AiPlanOutcome.Success(
                                plan = enriched,
                                fallbackUsed = index > 0,
                                attemptLog = attempts
                            )
                        }
                        is PlanParseResult.Invalid -> {
                            lastError = "${config.displayName}: ${parsed.reason}"
                            attempts.add(lastError)
                            logError("AI/${config.id}", lastError, "INVALID_SCHEMA")
                        }
                    }
                }
                is EngineCompletionResult.Failure -> {
                    lastError = "${config.displayName}: ${result.message}"
                    attempts.add(lastError)
                    val cooldown = if (result.isRateLimitOrQuota) now + RATE_LIMIT_COOLDOWN_MS else config.cooldownUntilMs
                    engineRegistry.updateConfig(
                        config.copy(
                            lastStatus = if (result.isRateLimitOrQuota) "Limite atingido" else "Erro (${result.httpCode})",
                            lastCheckedMs = now,
                            cooldownUntilMs = cooldown
                        )
                    )
                    logError("AI/${config.id}", result.message, if (result.httpCode > 0) "HTTP_${result.httpCode}" else "ENGINE_ERROR")
                }
            }
        }

        return AiPlanOutcome.AllFailed(
            message = "Todos os motores falharam. Último erro: $lastError",
            attemptLog = attempts
        )
    }

    override suspend fun testEngine(engineId: String): EngineTestResult {
        engineRegistry.ensureDefaultsSeeded()
        val config = engineRegistry.getAllConfigs().firstOrNull { it.id == engineId }
            ?: return EngineTestResult(false, "Motor não encontrado.", 0L)
        val provider = engineRegistry.providerFor(config.type)
        val apiKey = if (config.type.requiresUserKey) engineRegistry.getApiKey(engineId) else ""
        val result = provider.testConnection(config, apiKey)
        val mergedModels = if (result.discoveredModels.isNotEmpty()) {
            result.discoveredModels
        } else {
            config.availableModels
        }
        val selectedModel = if (config.selectedModel.isBlank() && mergedModels.isNotEmpty()) {
            mergedModels.first()
        } else {
            config.selectedModel
        }
        engineRegistry.updateConfig(
            config.copy(
                selectedModel = selectedModel,
                availableModels = mergedModels,
                lastStatus = if (result.success) "Operacional" else "Falha no teste",
                lastLatencyMs = result.latencyMs,
                lastCheckedMs = System.currentTimeMillis(),
                cooldownUntilMs = if (result.success) 0L else config.cooldownUntilMs
            )
        )
        if (!result.success) {
            logError("EngineTest/$engineId", result.message, "TEST_FAIL")
        }
        return result
    }

    internal fun selectOrderedCandidates(
        configs: List<EngineConfig>,
        autoSelect: Boolean,
        manualEngineId: String,
        autoFallback: Boolean,
        nowMs: Long
    ): List<EngineConfig> {
        val enabled = configs.filter { it.enabled }
        val configuredReal = enabled.filter {
            (!it.type.requiresUserKey || it.hasApiKey) && it.cooldownUntilMs <= nowMs
        }.sortedBy { it.priority }

        val ordered = if (!autoSelect) {
            val manual = enabled.firstOrNull { it.id == manualEngineId }
            buildList {
                if (manual != null) add(manual)
                if (autoFallback) {
                    addAll(configuredReal.filter { it.id != manualEngineId })
                }
            }
        } else {
            configuredReal
        }
        return ordered.distinctBy { it.id }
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
    }
}
