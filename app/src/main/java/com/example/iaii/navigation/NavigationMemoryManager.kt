package com.example.iaii.navigation

import com.example.iaii.storage.NavigationMemoryDao
import com.example.iaii.storage.NavigationMemoryEntity
import kotlinx.coroutines.flow.Flow

/**
 * Memória persistente de navegação em Room para a IA GG aprender:
 * - que aplicações usa e que caminhos funcionam
 * - botões/seletores reais encontrados por ecrã/etapa
 * - alterações de interface e erros ocorridos
 * - estratégias de recuperação bem-sucedidas
 *
 * Nunca guarda palavras-passe, PINs, códigos OTP, tokens nem chaves API.
 */
class NavigationMemoryManager(
    private val dao: NavigationMemoryDao
) {
    fun observeRecent(): Flow<List<NavigationMemoryEntity>> = dao.observeRecent()

    suspend fun recordSuccess(
        appPackage: String,
        appLabel: String,
        intentKey: String,
        screenStage: String,
        workingSelector: String,
        strategyUsed: String
    ) {
        val pkg = appPackage.trim()
        val intent = sanitizeText(intentKey).take(80)
        val stage = sanitizeText(screenStage).take(60)
        val selector = sanitizeText(workingSelector).take(120)
        val strategy = sanitizeText(strategyUsed).take(80)
        if (pkg.isBlank() || intent.isBlank()) return

        val now = System.currentTimeMillis()
        val existing = dao.findEntry(pkg, intent, stage)
        if (existing != null) {
            val interfaceChanged = existing.workingSelector.isNotBlank() &&
                selector.isNotBlank() &&
                !existing.workingSelector.equals(selector, ignoreCase = true)
            dao.upsert(
                existing.copy(
                    appLabel = appLabel.ifBlank { existing.appLabel },
                    workingSelector = selector.ifBlank { existing.workingSelector },
                    strategyUsed = strategy.ifBlank { existing.strategyUsed },
                    interfaceChanged = interfaceChanged || existing.interfaceChanged,
                    successCount = existing.successCount + 1,
                    lastUpdatedMs = now
                )
            )
        } else {
            dao.upsert(
                NavigationMemoryEntity(
                    appPackage = pkg,
                    appLabel = appLabel.trim(),
                    intentKey = intent,
                    screenStage = stage,
                    workingSelector = selector,
                    strategyUsed = strategy,
                    errorNote = "",
                    recoveryStrategy = "",
                    interfaceChanged = false,
                    successCount = 1,
                    failureCount = 0,
                    lastUpdatedMs = now
                )
            )
        }
    }

    suspend fun recordErrorAndRecovery(
        appPackage: String,
        appLabel: String,
        intentKey: String,
        screenStage: String,
        errorNote: String,
        recoveryStrategy: String = ""
    ) {
        val pkg = appPackage.trim()
        val intent = sanitizeText(intentKey).take(80)
        val stage = sanitizeText(screenStage).take(60)
        if (pkg.isBlank() || intent.isBlank()) return

        val cleanErr = sanitizeText(errorNote).take(180)
        val cleanRecovery = sanitizeText(recoveryStrategy).take(120)
        val now = System.currentTimeMillis()
        val existing = dao.findEntry(pkg, intent, stage)
        if (existing != null) {
            dao.upsert(
                existing.copy(
                    appLabel = appLabel.ifBlank { existing.appLabel },
                    errorNote = cleanErr,
                    recoveryStrategy = cleanRecovery.ifBlank { existing.recoveryStrategy },
                    failureCount = existing.failureCount + 1,
                    lastUpdatedMs = now
                )
            )
        } else {
            dao.upsert(
                NavigationMemoryEntity(
                    appPackage = pkg,
                    appLabel = appLabel.trim(),
                    intentKey = intent,
                    screenStage = stage,
                    workingSelector = "",
                    strategyUsed = "",
                    errorNote = cleanErr,
                    recoveryStrategy = cleanRecovery,
                    interfaceChanged = false,
                    successCount = 0,
                    failureCount = 1,
                    lastUpdatedMs = now
                )
            )
        }
    }

    suspend fun getPreferredSelectors(appPackage: String, limit: Int = 6): List<String> {
        if (appPackage.isBlank()) return emptyList()
        return dao.getForApp(appPackage.trim())
            .filter { it.workingSelector.isNotBlank() && it.successCount > 0 }
            .sortedByDescending { it.successCount - it.failureCount }
            .map { it.workingSelector }
            .distinct()
            .take(limit)
    }

    suspend fun getSummaryForApp(appPackage: String): String {
        if (appPackage.isBlank()) return ""
        val entries = dao.getForApp(appPackage.trim()).take(4)
        if (entries.isEmpty()) return ""
        return entries.joinToString("; ") { e ->
            buildString {
                append(e.intentKey)
                if (e.workingSelector.isNotBlank()) append(" -> \"${e.workingSelector}\"")
                if (e.interfaceChanged) append(" [UI alterada]")
                if (e.recoveryStrategy.isNotBlank()) append(" (recup: ${e.recoveryStrategy})")
            }
        }
    }

    suspend fun clearAll() {
        dao.clear()
    }

    companion object {
        private val secretPatterns = listOf(
            Regex("""(?i)\b(password|palavra[\s-]*passe|senha|pin|otp|codigo\s*de\s*verificacao|token|bearer|api[\s_-]*key|cvv|secret)\s*[:=]?\s*\S+"""),
            Regex("""\b(AIza[0-9A-Za-z_\-]{12,}|sk-[0-9A-Za-z_\-]{12,})\b"""),
            Regex("""\b(?:\d[ -]*?){13,19}\b""")
        )

        /**
         * Remove qualquer dado sensível antes de gravar memória persistente.
         */
        fun sanitizeText(raw: String): String {
            var clean = raw.trim()
            if (clean.isEmpty()) return ""
            for (pattern in secretPatterns) {
                clean = pattern.replace(clean, "[REDACTADO]")
            }
            return clean.replace(Regex("""\s+"""), " ").trim()
        }
    }
}
