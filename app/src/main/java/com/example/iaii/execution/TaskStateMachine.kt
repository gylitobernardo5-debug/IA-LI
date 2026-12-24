package com.example.iaii.execution

/**
 * Estados formais da máquina de estados para execução de tarefas no IA GG.
 * Garante que o motor saiba exatamente em que etapa está, não volte atrás para
 * reabrir ou pesquisar uma aplicação já confirmada e detecte ciclos.
 */
enum class TaskState(val labelPt: String) {
    RECEIVED("Recebida"),
    UNDERSTANDING("A compreender"),
    OPENING_APP("A abrir aplicação"),
    WAITING_APP("A aguardar aplicação"),
    INSPECTING_SCREEN("A inspecionar ecrã"),
    SEARCHING("A pesquisar"),
    WAITING_RESULTS("A aguardar resultados"),
    READING_RESULTS("A ler resultados"),
    SELECTING_RESULT("A selecionar resultado"),
    WAITING_USER_CHOICE("A aguardar escolha"),
    EXECUTING_ACTION("A executar ação"),
    WAITING_SYSTEM_CONFIRMATION("A aguardar confirmação"),
    VERIFYING("A verificar"),
    COMPLETED("Concluída"),
    PAUSED("Em pausa"),
    CANCELLED("Cancelada"),
    FAILED("Falhou")
}

data class TaskExecutionContext(
    val taskId: String = "",
    val originalCommand: String = "",
    val interpretedIntent: String = "",
    val targetAppName: String = "",
    val targetPackage: String = "",
    val finalGoal: String = "",
    val currentState: TaskState = TaskState.RECEIVED,
    val completedStages: List<String> = emptyList(),
    val relevantElementsSummary: String = "",
    val foundResults: List<String> = emptyList(),
    val userChoice: String = "",
    val performedActions: List<String> = emptyList(),
    val lastConfirmedState: String = "",
    val lastConfirmedPackage: String = "",
    val recoveryAttempts: Int = 0,
    val failureReason: String = "",
    val isPaused: Boolean = false,
    val appConfirmedOpen: Boolean = false,
    val searchConfirmedSubmitted: Boolean = false,
    val resultsConfirmedReady: Boolean = false,
    val installConfirmedStarted: Boolean = false,
    val recentSignatures: List<String> = emptyList()
) {
    val isActive: Boolean
        get() = taskId.isNotBlank() && currentState !in setOf(
            TaskState.COMPLETED,
            TaskState.CANCELLED,
            TaskState.FAILED
        )

    fun isStageCompleted(stage: String): Boolean {
        return completedStages.any { it.equals(stage, ignoreCase = true) }
    }

    /**
     * Impede o erro clássico: depois de a Play Store (ou outra app alvo) já estar
     * aberta e confirmada em primeiro plano, o motor NUNCA deve procurar nem clicar
     * no nome dessa aplicação como se fosse um botão ou app por abrir.
     */
    fun isTargetAppReferenceForbidden(candidateLabel: String): Boolean {
        if (!appConfirmedOpen) return false
        val cleanCandidate = normalizeSimple(candidateLabel)
        val cleanTarget = normalizeSimple(targetAppName)
        if (cleanCandidate.isEmpty() || cleanTarget.isEmpty()) return false
        if (cleanCandidate == cleanTarget) return true
        val targetAliases = buildSet {
            add(cleanTarget)
            if (cleanTarget.contains("play store") || cleanTarget == "playstore" || cleanTarget == "google play") {
                add("play store")
                add("playstore")
                add("google play")
                add("google play store")
                add("com.android.vending")
            }
            if (cleanTarget.contains("youtube")) {
                add("youtube")
                add("com.google.android.youtube")
            }
        }
        return cleanCandidate in targetAliases
    }

    fun shouldSkipOpenApp(currentForegroundPackage: String): Boolean {
        if (currentForegroundPackage.isBlank()) return false
        if (targetPackage.isNotBlank() && currentForegroundPackage.equals(targetPackage, ignoreCase = true)) {
            return true
        }
        return appConfirmedOpen &&
            lastConfirmedPackage.isNotBlank() &&
            currentForegroundPackage.equals(lastConfirmedPackage, ignoreCase = true)
    }

    fun toPromptContext(): String {
        if (taskId.isBlank()) return ""
        return buildString {
            appendLine("TAREFA_ID: $taskId")
            appendLine("ESTADO_ATUAL: ${currentState.name} (${currentState.labelPt})")
            if (targetAppName.isNotBlank()) {
                appendLine("APP_DE_DESTINO: $targetAppName" + if (appConfirmedOpen) " [JA_ABERTA_E_CONFIRMADA - NAO PROCURAR NEM REABRIR]" else "")
            }
            if (lastConfirmedPackage.isNotBlank()) {
                appendLine("PACOTE_EM_PRIMEIRO_PLANO_CONFIRMADO: $lastConfirmedPackage")
            }
            if (finalGoal.isNotBlank()) {
                appendLine("OBJECTIVO_FINAL_PENDENTE: $finalGoal")
            }
            if (completedStages.isNotEmpty()) {
                appendLine("ETAPAS_JA_CONCLUIDAS: ${completedStages.joinToString(" -> ")}")
            }
            if (foundResults.isNotEmpty()) {
                appendLine("RESULTADOS_REAIS_ENCONTRADOS: ${foundResults.joinToString(" | ")}")
            }
            if (userChoice.isNotBlank()) {
                appendLine("ESCOLHA_DO_UTILIZADOR: $userChoice")
            }
            if (performedActions.isNotEmpty()) {
                appendLine("ACCOES_JA_EXECUTADAS: ${performedActions.takeLast(8).joinToString("; ")}")
            }
            if (recoveryAttempts > 0) {
                appendLine("TENTATIVAS_DE_RECUPERACAO: $recoveryAttempts")
            }
            if (appConfirmedOpen && targetAppName.isNotBlank()) {
                appendLine("REGRA_CRITICA: $targetAppName ja esta aberta! Avanca para o proximo passo pendente. Nunca procures nem cliques em \"$targetAppName\".")
            }
        }.trim()
    }

    companion object {
        internal fun normalizeSimple(value: String): String {
            return value.trim().lowercase().replace(Regex("\\s+"), " ")
        }
    }
}

/**
 * Controlador determinístico e thread-safe do contexto da tarefa ativa.
 * Permite testes unitários completos sem emulador.
 */
class TaskStateMachine {
    private var seq: Long = 0L
    private var stateBeforePause: TaskState? = null

    @Volatile
    var context: TaskExecutionContext = TaskExecutionContext()
        private set

    @Synchronized
    fun startTask(
        originalCommand: String,
        interpretedIntent: String,
        targetAppName: String = "",
        targetPackage: String = "",
        finalGoal: String = originalCommand
    ): TaskExecutionContext {
        seq++
        stateBeforePause = null
        context = TaskExecutionContext(
            taskId = "task_$seq",
            originalCommand = originalCommand.trim(),
            interpretedIntent = interpretedIntent,
            targetAppName = targetAppName.trim(),
            targetPackage = targetPackage.trim(),
            finalGoal = finalGoal.trim(),
            currentState = TaskState.RECEIVED,
            lastConfirmedState = "Tarefa recebida"
        )
        return context
    }

    @Synchronized
    fun transition(newState: TaskState, note: String = ""): TaskExecutionContext {
        val current = context
        if (current.taskId.isBlank()) return current
        context = current.copy(
            currentState = newState,
            isPaused = newState == TaskState.PAUSED,
            lastConfirmedState = note.ifBlank { newState.labelPt }
        )
        return context
    }

    @Synchronized
    fun confirmAppOpen(appName: String, packageName: String): TaskExecutionContext {
        val current = context
        val stages = addUnique(current.completedStages, STAGE_OPEN_APP)
        context = current.copy(
            targetAppName = current.targetAppName.ifBlank { appName },
            targetPackage = current.targetPackage.ifBlank { packageName },
            lastConfirmedPackage = packageName,
            appConfirmedOpen = true,
            completedStages = stages,
            currentState = TaskState.INSPECTING_SCREEN,
            lastConfirmedState = "Aplicação confirmada em primeiro plano: $appName ($packageName)"
        )
        return context
    }

    @Synchronized
    fun confirmSearchSubmitted(query: String): TaskExecutionContext {
        val current = context
        val stages = addUnique(current.completedStages, STAGE_SEARCH)
        context = current.copy(
            searchConfirmedSubmitted = true,
            completedStages = stages,
            performedActions = addAction(current.performedActions, "pesquisou \"$query\""),
            currentState = TaskState.WAITING_RESULTS,
            lastConfirmedState = "Pesquisa submetida: $query"
        )
        return context
    }

    @Synchronized
    fun confirmResultsFound(results: List<String>): TaskExecutionContext {
        val current = context
        val stages = addUnique(current.completedStages, STAGE_RESULTS)
        context = current.copy(
            resultsConfirmedReady = true,
            foundResults = results.take(8),
            completedStages = stages,
            currentState = TaskState.READING_RESULTS,
            lastConfirmedState = "Encontrados ${results.size} resultado(s) reais"
        )
        return context
    }

    @Synchronized
    fun confirmUserChoice(choiceLabel: String): TaskExecutionContext {
        val current = context
        val stages = addUnique(current.completedStages, STAGE_SELECT_RESULT)
        context = current.copy(
            userChoice = choiceLabel,
            completedStages = stages,
            performedActions = addAction(current.performedActions, "selecionou \"$choiceLabel\""),
            currentState = TaskState.SELECTING_RESULT,
            lastConfirmedState = "Resultado selecionado: $choiceLabel"
        )
        return context
    }

    @Synchronized
    fun confirmInstallStarted(appLabel: String): TaskExecutionContext {
        val current = context
        val stages = addUnique(current.completedStages, STAGE_INSTALL_CLICKED)
        context = current.copy(
            installConfirmedStarted = true,
            completedStages = stages,
            performedActions = addAction(current.performedActions, "iniciou instalação de \"$appLabel\""),
            currentState = TaskState.VERIFYING,
            lastConfirmedState = "Instalação iniciada para $appLabel"
        )
        return context
    }

    @Synchronized
    fun recordAction(summary: String): TaskExecutionContext {
        val current = context
        context = current.copy(
            performedActions = addAction(current.performedActions, summary)
        )
        return context
    }

    @Synchronized
    fun updateScreenSummary(summary: String): TaskExecutionContext {
        val current = context
        context = current.copy(relevantElementsSummary = summary.take(800))
        return context
    }

    @Synchronized
    fun incrementRecovery(reason: String = ""): TaskExecutionContext {
        val current = context
        context = current.copy(
            recoveryAttempts = current.recoveryAttempts + 1,
            lastConfirmedState = reason.ifBlank { "Tentativa de recuperação ${current.recoveryAttempts + 1}" }
        )
        return context
    }

    /**
     * Deteta ciclos de navegação (ex.: repetir a mesma ação no mesmo ecrã 3 vezes).
     * Retorna true se um ciclo foi detetado e a navegação deve parar/reavaliar.
     */
    @Synchronized
    fun recordStepSignatureAndDetectCycle(signature: String): Boolean {
        val clean = signature.trim()
        if (clean.isEmpty()) return false
        val current = context
        val updated = (current.recentSignatures + clean).takeLast(MAX_SIGNATURES)
        context = current.copy(recentSignatures = updated)
        val occurrences = updated.count { it == clean }
        return occurrences >= CYCLE_REPEAT_THRESHOLD
    }

    @Synchronized
    fun pause(reason: String = "Tarefa em pausa pelo utilizador."): TaskExecutionContext {
        val current = context
        if (!current.isActive || current.currentState == TaskState.PAUSED) return current
        stateBeforePause = current.currentState
        context = current.copy(
            currentState = TaskState.PAUSED,
            isPaused = true,
            lastConfirmedState = reason
        )
        return context
    }

    @Synchronized
    fun resume(): TaskExecutionContext {
        val current = context
        if (current.currentState != TaskState.PAUSED) return current
        val target = stateBeforePause ?: TaskState.INSPECTING_SCREEN
        stateBeforePause = null
        context = current.copy(
            currentState = target,
            isPaused = false,
            lastConfirmedState = "Tarefa retomada: ${target.labelPt}"
        )
        return context
    }

    @Synchronized
    fun cancel(reason: String = "Cancelada pelo utilizador."): TaskExecutionContext {
        stateBeforePause = null
        val current = context
        context = current.copy(
            currentState = TaskState.CANCELLED,
            isPaused = false,
            failureReason = reason,
            lastConfirmedState = reason
        )
        return context
    }

    @Synchronized
    fun complete(summary: String): TaskExecutionContext {
        stateBeforePause = null
        val current = context
        val stages = addUnique(current.completedStages, STAGE_COMPLETED)
        context = current.copy(
            currentState = TaskState.COMPLETED,
            isPaused = false,
            completedStages = stages,
            lastConfirmedState = summary
        )
        return context
    }

    @Synchronized
    fun fail(reason: String): TaskExecutionContext {
        stateBeforePause = null
        val current = context
        context = current.copy(
            currentState = TaskState.FAILED,
            isPaused = false,
            failureReason = reason,
            lastConfirmedState = reason
        )
        return context
    }

    private fun addUnique(list: List<String>, stage: String): List<String> {
        return if (list.any { it.equals(stage, ignoreCase = true) }) list else list + stage
    }

    private fun addAction(list: List<String>, action: String): List<String> {
        return (list + action.take(120)).takeLast(12)
    }

    companion object {
        const val STAGE_OPEN_APP = "OPEN_APP_CONFIRMED"
        const val STAGE_SEARCH = "SEARCH_SUBMITTED"
        const val STAGE_RESULTS = "RESULTS_FOUND"
        const val STAGE_SELECT_RESULT = "RESULT_SELECTED"
        const val STAGE_INSTALL_CLICKED = "INSTALL_STARTED"
        const val STAGE_COMPLETED = "TASK_COMPLETED"

        private const val MAX_SIGNATURES = 10
        private const val CYCLE_REPEAT_THRESHOLD = 3
    }
}
