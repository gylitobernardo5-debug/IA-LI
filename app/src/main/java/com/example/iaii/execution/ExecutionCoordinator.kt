package com.example.iaii.execution

import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.accessibility.PrivacySanitizer
import com.example.iaii.ai.AiPlanOutcome
import com.example.iaii.ai.AiRepository
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.applications.AppFuzzyMatcher
import com.example.iaii.applications.AppMatchResult
import com.example.iaii.navigation.NavigationDecision
import com.example.iaii.navigation.SmartNavigator
import com.example.iaii.navigation.SmartWorkflows
import com.example.iaii.storage.CommandLogDao
import com.example.iaii.storage.CommandLogEntity
import com.example.iaii.storage.ErrorLogDao
import com.example.iaii.storage.ErrorLogEntity
import com.example.iaii.storage.PreferencesRepository
import com.example.iaii.voice.SpeechOutputManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class AssistantSnapshotUi(
    val state: AssistantState = AssistantState.READY,
    val statusMessage: String = "Pronto para receber comandos por voz ou texto.",
    val lastTranscript: String = "",
    val lastReply: String = "",
    val activeEngineLabel: String = "",
    val activeNotice: String? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    val queuedCount: Int = 0,
    val isContinuousLoopActive: Boolean = false
)

/**
 * Coordena o ciclo completo:
 * VOZ/TEXTO -> FILA -> (PARAR prioritário) -> CONTEXTO -> PLANO -> VALIDAÇÃO -> SEGURANÇA
 * -> EXECUÇÃO (incluindo workflows Play Store, Likes Facebook, Vídeos contínuos) -> PRONTO.
 */
class ExecutionCoordinator(
    private val aiRepository: AiRepository,
    private val appDiscoveryManager: AppDiscoveryManager,
    private val preferencesRepository: PreferencesRepository,
    private val commandQueue: CommandQueue,
    private val commandLogDao: CommandLogDao,
    private val errorLogDao: ErrorLogDao,
    private val speechOutputManager: SpeechOutputManager? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val smartWorkflows = SmartWorkflows(appDiscoveryManager)
    private var executionJob: Job? = null
    private val conversationHistory = ArrayDeque<ChatTurn>()
    private var remainingActions: ArrayDeque<PlannedAction> = ArrayDeque()
    private var currentCommandText: String = ""
    private var currentEngineUsed: String = ""
    private var currentExecutedCount: Int = 0

    private val _uiState = MutableStateFlow(AssistantSnapshotUi())
    val uiState: StateFlow<AssistantSnapshotUi> = _uiState.asStateFlow()

    val state: StateFlow<AssistantState> = commandQueue.state

    fun submitCommand(commandText: String) {
        val clean = commandText.trim()
        if (clean.isEmpty()) return

        // Prioridade máxima: comando de paragem interrompe imediatamente loops contínuos e fila.
        if (SmartWorkflows.isEmergencyStopPhrase(clean)) {
            emergencyStop("Comando de paragem recebido: execução interrompida.")
            return
        }

        when (val enq = commandQueue.enqueue(clean)) {
            is EnqueueResult.Rejected -> {
                _uiState.value = _uiState.value.copy(statusMessage = enq.reason)
            }
            is EnqueueResult.Added -> {
                _uiState.value = _uiState.value.copy(
                    lastTranscript = clean,
                    queuedCount = commandQueue.size(),
                    statusMessage = if (executionJob?.isActive == true) {
                        "Comando adicionado à fila (posição ${enq.position})."
                    } else {
                        "A iniciar processamento..."
                    }
                )
                if (executionJob?.isActive != true) {
                    processNextInQueue()
                }
            }
        }
    }

    fun confirmPendingAction() {
        val pending = _uiState.value.pendingConfirmation ?: return
        _uiState.value = _uiState.value.copy(pendingConfirmation = null)
        executionJob = scope.launch {
            try {
                commandQueue.setState(AssistantState.EXECUTING)
                updateStatus("A executar ação confirmada...")
                val resultMsg = executeSingleAction(pending.action)
                currentExecutedCount++
                commandQueue.setState(AssistantState.VERIFYING)
                updateStatus(resultMsg)
                continueRemainingActions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(e.localizedMessage ?: "Falha ao executar ação confirmada.")
            }
        }
    }

    fun denyPendingAction() {
        val pending = _uiState.value.pendingConfirmation ?: return
        _uiState.value = _uiState.value.copy(pendingConfirmation = null)
        remainingActions.clear()
        val msg = "Ação cancelada pelo utilizador (${pending.riskLabel})."
        scope.launch {
            commandLogDao.insert(
                CommandLogEntity(
                    commandText = currentCommandText.ifBlank { pending.commandText },
                    engineUsed = currentEngineUsed,
                    status = "CANCELADO",
                    summary = msg,
                    actionsCount = currentExecutedCount,
                    timestampMs = System.currentTimeMillis()
                )
            )
        }
        commandQueue.completeActive()
        commandQueue.setState(AssistantState.READY)
        _uiState.value = _uiState.value.copy(
            state = AssistantState.READY,
            statusMessage = msg,
            lastReply = msg,
            queuedCount = commandQueue.size(),
            isContinuousLoopActive = false
        )
        processNextInQueue()
    }

    fun cancelCurrent() {
        executionJob?.cancel()
        executionJob = null
        remainingActions.clear()
        commandQueue.completeActive()
        commandQueue.setState(AssistantState.READY)
        _uiState.value = _uiState.value.copy(
            state = AssistantState.READY,
            statusMessage = "Operação cancelada. Pronto.",
            pendingConfirmation = null,
            queuedCount = commandQueue.size(),
            isContinuousLoopActive = false
        )
        speechOutputManager?.stop()
    }

    fun emergencyStop(customMessage: String = "Paragem de emergência executada. Fila limpa.") {
        executionJob?.cancel()
        executionJob = null
        remainingActions.clear()
        commandQueue.clearAllAndReset(AssistantState.READY)
        speechOutputManager?.stop()
        _uiState.value = _uiState.value.copy(
            state = AssistantState.READY,
            statusMessage = customMessage,
            lastReply = customMessage,
            pendingConfirmation = null,
            queuedCount = 0,
            isContinuousLoopActive = false
        )
    }

    fun setListeningState(active: Boolean, partialText: String = "") {
        // Se um loop contínuo estiver ativo e o utilizador começar a ouvir, permite dizer PARAR sem matar
        // antes do reconhecimento; só cancela execuções normais ao iniciar nova escuta.
        if (executionJob?.isActive == true && active && !_uiState.value.isContinuousLoopActive) {
            cancelCurrent()
        }
        val nextState = if (active) AssistantState.LISTENING else AssistantState.READY
        if (!_uiState.value.isContinuousLoopActive) {
            commandQueue.setState(nextState)
        }
        _uiState.value = _uiState.value.copy(
            state = if (_uiState.value.isContinuousLoopActive && active) AssistantState.LISTENING else nextState,
            lastTranscript = if (partialText.isNotBlank()) partialText else _uiState.value.lastTranscript,
            statusMessage = if (active) {
                if (partialText.isNotBlank()) "A ouvir: $partialText" else "A ouvir em Português..."
            } else {
                if (_uiState.value.isContinuousLoopActive) {
                    "Loop de vídeos ativo — diz PARAR para interromper."
                } else {
                    "Pronto para receber comandos por voz ou texto."
                }
            }
        )
    }

    fun setVoiceError(message: String) {
        if (_uiState.value.isContinuousLoopActive) {
            _uiState.value = _uiState.value.copy(statusMessage = message)
            return
        }
        commandQueue.setState(AssistantState.ERROR)
        _uiState.value = _uiState.value.copy(
            state = AssistantState.ERROR,
            statusMessage = message
        )
    }

    private fun processNextInQueue() {
        val next = commandQueue.pollNext() ?: run {
            commandQueue.setState(AssistantState.READY)
            _uiState.value = _uiState.value.copy(
                state = AssistantState.READY,
                queuedCount = 0,
                isContinuousLoopActive = false
            )
            return
        }
        currentCommandText = next.text
        currentExecutedCount = 0
        currentEngineUsed = ""

        executionJob = scope.launch {
            try {
                commandQueue.setState(AssistantState.PLANNING)
                _uiState.value = _uiState.value.copy(
                    state = AssistantState.PLANNING,
                    lastTranscript = next.text,
                    statusMessage = "A interpretar pedido e estrutura acessível...",
                    queuedCount = commandQueue.size()
                )

                val accessibility = IaIiAccessibilityService.instance
                val rawSnapshot = accessibility?.captureCurrentSnapshot()
                val sanitizedSnapshot = rawSnapshot?.let { PrivacySanitizer.sanitizeSnapshot(it) }
                val screenSummary = sanitizedSnapshot?.toCompactTextSummary()

                val allApps = appDiscoveryManager.getAllApps()
                val relevantApps = AppFuzzyMatcher.findRelevantCandidates(next.text, allApps, limit = 6)
                    .map { it.app }

                recordHistory("user", next.text)

                when (val outcome = aiRepository.planCommand(
                    command = next.text,
                    sanitizedScreenSummary = screenSummary,
                    relevantApps = relevantApps,
                    recentHistory = conversationHistory.toList()
                )) {
                    is AiPlanOutcome.AllFailed -> {
                        handleFailure(outcome.message)
                    }
                    is AiPlanOutcome.Success -> {
                        val plan = outcome.plan
                        currentEngineUsed = "${plan.engineName} (${plan.modelUsed})"
                        val replyText = if (plan.needsClarification && plan.clarificationQuestion.isNotBlank()) {
                            plan.clarificationQuestion
                        } else {
                            plan.reply
                        }
                        recordHistory("assistant", replyText)

                        _uiState.value = _uiState.value.copy(
                            activeEngineLabel = currentEngineUsed,
                            lastReply = replyText,
                            activeNotice = plan.notice,
                            statusMessage = if (outcome.fallbackUsed) {
                                "Motor alternativo acionado: ${plan.engineName}."
                            } else {
                                replyText
                            }
                        )

                        if (preferencesRepository.settings.value.ttsEnabled) {
                            speechOutputManager?.speak(replyText)
                        }

                        if (plan.needsClarification || plan.actions.isEmpty()) {
                            finishCommand("CONCLUIDO", replyText)
                            return@launch
                        }

                        remainingActions = ArrayDeque(plan.actions)
                        continueRemainingActions()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(e.localizedMessage ?: "Erro inesperado ao processar comando.")
            }
        }
    }

    private suspend fun continueRemainingActions() {
        val currentSettings = preferencesRepository.settings.value
        val enforceConfirm = currentSettings.requireConfirmationForSensitive
        val autonomousMode = currentSettings.autonomousMode
        val screenContext = IaIiAccessibilityService.currentSnapshot.value?.toCompactTextSummary(20).orEmpty()

        while (remainingActions.isNotEmpty()) {
            val action = remainingActions.removeFirst()
            if (action.action == ActionType.STOP_LOOP) {
                emergencyStop("Execução contínua interrompida.")
                return
            }

            when (
                val validation = ActionValidator.validate(
                    action = action,
                    screenContext = screenContext,
                    enforceConfirmation = enforceConfirm,
                    autonomousMode = autonomousMode
                )
            ) {
                is ActionValidationResult.Rejected -> {
                    handleFailure("Ação bloqueada por segurança: ${validation.reason}")
                    return
                }
                is ActionValidationResult.NeedsConfirmation -> {
                    commandQueue.setState(AssistantState.VERIFYING)
                    _uiState.value = _uiState.value.copy(
                        state = AssistantState.VERIFYING,
                        statusMessage = "Confirmação necessária: ${validation.category.labelPt}",
                        pendingConfirmation = PendingConfirmation(
                            commandText = currentCommandText,
                            action = action,
                            riskLabel = validation.category.labelPt,
                            reason = validation.reason
                        )
                    )
                    return
                }
                is ActionValidationResult.Approved -> {
                    commandQueue.setState(AssistantState.EXECUTING)
                    updateStatus("A executar: ${action.action.wireName} ${action.target}".trim())
                    val result = executeSingleAction(action)
                    currentExecutedCount++
                    commandQueue.setState(AssistantState.VERIFYING)
                    updateStatus(result)
                    delay(260L)
                }
            }
        }

        finishCommand("CONCLUIDO", _uiState.value.lastReply.ifBlank { "Operação concluída." })
    }

    private suspend fun executeSingleAction(action: PlannedAction): String {
        val service = IaIiAccessibilityService.instance
        return when (action.action) {
            ActionType.OPEN_APP -> {
                val apps = appDiscoveryManager.getAllApps()
                when (val match = AppFuzzyMatcher.resolve(action.target, apps)) {
                    is AppMatchResult.Exact -> {
                        val launched = appDiscoveryManager.launchApp(match.app.packageName)
                        if (launched) "Aplicação aberta: ${match.app.label}."
                        else "Não foi possível abrir ${match.app.label}."
                    }
                    is AppMatchResult.Ambiguous -> {
                        val names = match.candidates.joinToString(", ") { it.label }
                        remainingActions.clear()
                        "Encontrei várias aplicações parecidas: $names. Qual pretendes abrir?"
                    }
                    AppMatchResult.NotFound -> {
                        val direct = appDiscoveryManager.launchApp(action.target)
                        if (direct) "Aplicação aberta." else "Não encontrei a aplicação \"${action.target}\"."
                    }
                }
            }
            ActionType.FIND_AND_CLICK -> {
                if (service == null) {
                    "Serviço de Acessibilidade desativado. Ative-o nas Definições."
                } else {
                    val found = findWithSmartNavigation(service, action.target)
                    if (found) "Elemento \"${action.target}\" acionado."
                    else "Não foi possível localizar \"${action.target}\" neste ecrã."
                }
            }
            ActionType.LONG_CLICK -> {
                if (service == null) "Serviço de Acessibilidade desativado."
                else if (service.findAndClickWithFallback(action.target, longClick = true)) {
                    "Toque longo executado em \"${action.target}\"."
                } else {
                    "Não encontrei \"${action.target}\" para toque longo."
                }
            }
            ActionType.TYPE_TEXT -> {
                if (service == null) "Serviço de Acessibilidade desativado."
                else if (service.typeText(action.target, action.text)) "Texto introduzido."
                else "Não encontrei um campo editável no ecrã atual."
            }
            ActionType.SCROLL -> {
                if (service == null) "Serviço de Acessibilidade desativado."
                else if (service.scroll(action.direction.ifBlank { "down" })) "Página deslocada."
                else "Não foi possível deslocar nesta direção."
            }
            ActionType.SWIPE -> {
                if (service == null) "Serviço de Acessibilidade desativado."
                else if (service.performSwipe(action.direction.ifBlank { "down" })) "Gesto executado."
                else "Gesto cancelado pelo sistema."
            }
            ActionType.BACK -> {
                if (service?.performBack() == true) "Voltou ao ecrã anterior."
                else "Serviço de Acessibilidade necessário para voltar."
            }
            ActionType.HOME -> {
                if (service?.performHome() == true) "Voltou ao ecrã inicial."
                else "Serviço de Acessibilidade necessário para ir ao início."
            }
            ActionType.READ_SCREEN -> {
                val snap = service?.captureCurrentSnapshot()
                if (snap == null) "Acessibilidade inativa ou ecrã protegido."
                else "Ecrã lido via árvore acessível (${snap.elements.size} elementos, ${snap.tabs.size} separadores)."
            }
            ActionType.WAIT -> {
                val ms = action.timeoutMs.coerceIn(200L, 10_000L)
                delay(ms)
                "Aguardou ${ms}ms."
            }
            ActionType.VERIFY_ELEMENT -> {
                val snap = service?.captureCurrentSnapshot()
                val found = snap?.elements?.any {
                    it.displayLabel.contains(action.target, ignoreCase = true)
                } == true
                if (found) "Elemento \"${action.target}\" verificado."
                else "Elemento \"${action.target}\" não visível neste momento."
            }
            ActionType.PLAYSTORE_INSTALL -> {
                val outcome = smartWorkflows.runPlayStoreInstall(action.target) { updateStatus(it) }
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                outcome.message
            }
            ActionType.LIKE_VISIBLE_POSTS -> {
                val outcome = smartWorkflows.runFacebookLikeVisible(maxLikes = 5) { updateStatus(it) }
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                outcome.message
            }
            ActionType.CONTINUOUS_VIDEO_NEXT -> {
                _uiState.value = _uiState.value.copy(isContinuousLoopActive = true)
                val interval = if (action.timeoutMs > 0L) action.timeoutMs else 4500L
                val outcome = try {
                    smartWorkflows.runContinuousVideoLoop(
                        mode = action.direction.ifBlank { "next" },
                        intervalMs = interval,
                        onStatus = { updateStatus(it) }
                    )
                } finally {
                    _uiState.value = _uiState.value.copy(isContinuousLoopActive = false)
                }
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                outcome.message
            }
            ActionType.STOP_LOOP -> {
                _uiState.value = _uiState.value.copy(isContinuousLoopActive = false)
                "Loop interrompido."
            }
        }
    }

    private suspend fun findWithSmartNavigation(
        service: IaIiAccessibilityService,
        target: String
    ): Boolean {
        val normTarget = target.trim().lowercase()
        if (normTarget in setOf("pesquisar", "search", "procurar", "lupa")) {
            if (service.findAndClickSearch()) return true
        }
        if (service.findAndClickWithFallback(target)) return true

        val navigator = SmartNavigator(maxSteps = preferencesRepository.settings.value.maxNavigationSteps)
        while (true) {
            val snapshot = service.captureCurrentSnapshot() ?: return false
            when (val decision = navigator.decideNext(snapshot, target)) {
                is NavigationDecision.Found -> {
                    val label = decision.element.displayLabel.ifBlank { target }
                    return service.findAndClickWithFallback(label)
                }
                is NavigationDecision.Scroll -> {
                    updateStatus(decision.reason)
                    val ok = service.scroll(decision.direction)
                    if (!ok) service.performSwipe(decision.direction)
                    delay(350L)
                }
                is NavigationDecision.SwitchTab -> {
                    updateStatus(decision.reason)
                    service.findAndClickWithFallback(decision.label)
                    delay(350L)
                }
                is NavigationDecision.Exhausted -> {
                    updateStatus(decision.reason)
                    return false
                }
            }
        }
    }

    private suspend fun finishCommand(status: String, summary: String) {
        commandLogDao.insert(
            CommandLogEntity(
                commandText = currentCommandText,
                engineUsed = currentEngineUsed,
                status = status,
                summary = summary.take(260),
                actionsCount = currentExecutedCount,
                timestampMs = System.currentTimeMillis()
            )
        )
        commandQueue.completeActive()
        commandQueue.setState(AssistantState.READY)
        _uiState.value = _uiState.value.copy(
            state = AssistantState.READY,
            statusMessage = summary,
            queuedCount = commandQueue.size(),
            isContinuousLoopActive = false
        )
        processNextInQueue()
    }

    private suspend fun handleFailure(message: String) {
        commandQueue.setState(AssistantState.ERROR)
        errorLogDao.insert(
            ErrorLogEntity(
                module = "Execution",
                message = message.take(300),
                code = "EXEC_ERROR",
                timestampMs = System.currentTimeMillis()
            )
        )
        commandLogDao.insert(
            CommandLogEntity(
                commandText = currentCommandText,
                engineUsed = currentEngineUsed,
                status = "ERRO",
                summary = message.take(260),
                actionsCount = currentExecutedCount,
                timestampMs = System.currentTimeMillis()
            )
        )
        _uiState.value = _uiState.value.copy(
            state = AssistantState.ERROR,
            statusMessage = message,
            lastReply = message,
            queuedCount = commandQueue.size(),
            isContinuousLoopActive = false
        )
        commandQueue.completeActive()
    }

    private fun updateStatus(message: String) {
        _uiState.value = _uiState.value.copy(
            state = commandQueue.state.value,
            statusMessage = message
        )
    }

    private fun recordHistory(role: String, text: String) {
        if (text.isBlank()) return
        conversationHistory.addLast(ChatTurn(role, text))
        while (conversationHistory.size > 8) {
            conversationHistory.removeFirst()
        }
    }
}
