package com.example.iaii.execution

import com.example.iaii.storage.FailureMemoryDao
import com.example.iaii.storage.FailureMemoryEntity
import kotlinx.coroutines.flow.Flow

/**
 * Memória local persistente de falhas e estratégias bem-sucedidas.
 * Nunca guarda palavras-passe, códigos de autenticação ou texto sensível.
 * Uma estratégia antiga nunca substitui a verificação do estado atual do ecrã.
 */
class FailureMemoryManager(
    private val dao: FailureMemoryDao
) {
    fun observeRecent(): Flow<List<FailureMemoryEntity>> = dao.observeRecent()

    suspend fun recordFailure(
        taskType: String,
        appPackage: String,
        appLabel: String,
        stage: String,
        failureKind: String,
        attemptedStrategy: String
    ) {
        val safeTask = sanitizeField(taskType)
        val safePkg = sanitizeField(appPackage)
        val safeStage = sanitizeField(stage)
        val safeStrategy = sanitizeField(attemptedStrategy)
        val now = System.currentTimeMillis()
        val existing = dao.findEntry(safeTask, safePkg, safeStage, safeStrategy)
        if (existing != null) {
            dao.upsert(
                existing.copy(
                    failureKind = sanitizeField(failureKind),
                    failureCount = existing.failureCount + 1,
                    lastAttemptMs = now
                )
            )
        } else {
            dao.upsert(
                FailureMemoryEntity(
                    taskType = safeTask,
                    appPackage = safePkg,
                    appLabel = sanitizeField(appLabel),
                    stage = safeStage,
                    failureKind = sanitizeField(failureKind),
                    attemptedStrategy = safeStrategy,
                    successfulStrategy = "",
                    failureCount = 1,
                    successCount = 0,
                    lastAttemptMs = now
                )
            )
        }
    }

    suspend fun recordSuccess(
        taskType: String,
        appPackage: String,
        appLabel: String,
        stage: String,
        strategyUsed: String
    ) {
        val safeTask = sanitizeField(taskType)
        val safePkg = sanitizeField(appPackage)
        val safeStage = sanitizeField(stage)
        val safeStrategy = sanitizeField(strategyUsed)
        val now = System.currentTimeMillis()
        val existing = dao.findEntry(safeTask, safePkg, safeStage, safeStrategy)
        if (existing != null) {
            dao.upsert(
                existing.copy(
                    successfulStrategy = safeStrategy,
                    successCount = existing.successCount + 1,
                    lastAttemptMs = now
                )
            )
        } else {
            dao.upsert(
                FailureMemoryEntity(
                    taskType = safeTask,
                    appPackage = safePkg,
                    appLabel = sanitizeField(appLabel),
                    stage = safeStage,
                    failureKind = "",
                    attemptedStrategy = safeStrategy,
                    successfulStrategy = safeStrategy,
                    failureCount = 0,
                    successCount = 1,
                    lastAttemptMs = now
                )
            )
        }
    }

    /**
     * Escolhe a melhor estratégia para a etapa atual tendo em conta falhas anteriores
     * e estratégias que já funcionaram. Sempre revalidada no ecrã real.
     */
    suspend fun recommendStrategy(
        taskType: String,
        appPackage: String,
        stage: String,
        availableStrategies: List<String> = DEFAULT_STRATEGIES
    ): String {
        if (availableStrategies.isEmpty()) return STRATEGY_ACCESSIBILITY_TREE
        val history = dao.getForContext(sanitizeField(taskType), sanitizeField(appPackage), sanitizeField(stage))
        return selectBestStrategy(history, availableStrategies)
    }

    suspend fun shouldPreferOcrFallback(taskType: String, appPackage: String, stage: String): Boolean {
        val best = recommendStrategy(
            taskType = taskType,
            appPackage = appPackage,
            stage = stage,
            availableStrategies = listOf(STRATEGY_ACCESSIBILITY_TREE, STRATEGY_OCR_VISION)
        )
        return best == STRATEGY_OCR_VISION
    }

    suspend fun clearAll() {
        dao.clear()
    }

    companion object {
        const val STRATEGY_ACCESSIBILITY_TREE = "accessibility_tree"
        const val STRATEGY_OCR_VISION = "ocr_vision_authorized"
        const val STRATEGY_SCROLL_RETRY = "scroll_retry"
        const val STRATEGY_BOUNDS_CLICK = "bounds_click"

        val DEFAULT_STRATEGIES = listOf(
            STRATEGY_ACCESSIBILITY_TREE,
            STRATEGY_OCR_VISION,
            STRATEGY_SCROLL_RETRY,
            STRATEGY_BOUNDS_CLICK
        )

        private val sensitiveRegex = Regex(
            """(password|senha|palavra[\s-]*passe|pin|otp|token|bearer|api[\s_-]*key|secret|\b\d{6,}\b)""",
            RegexOption.IGNORE_CASE
        )

        fun sanitizeField(raw: String): String {
            val cleaned = raw.trim().take(80)
            return if (sensitiveRegex.containsMatchIn(cleaned)) "[omitido]" else cleaned
        }

        fun selectBestStrategy(
            history: List<FailureMemoryEntity>,
            availableStrategies: List<String>
        ): String {
            if (availableStrategies.isEmpty()) return STRATEGY_ACCESSIBILITY_TREE
            if (history.isEmpty()) return availableStrategies.first()

            val byStrategy = history.associateBy { it.attemptedStrategy }
            return availableStrategies.maxByOrNull { strategy ->
                val rec = byStrategy[strategy]
                if (rec == null) {
                    // Estratégia ainda não falhada tem preferência sobre uma que já falhou repetidamente
                    10
                } else {
                    (rec.successCount * 20) - (rec.failureCount * 15)
                }
            } ?: availableStrategies.first()
        }
    }
}
