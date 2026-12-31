package com.example.iaii.execution

import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.accessibility.PrivacySanitizer
import com.example.iaii.ai.AiPlanOutcome
import com.example.iaii.ai.AiRepository
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.applications.AppFuzzyMatcher
import com.example.iaii.applications.AppMatchResult
import com.example.iaii.media.LocalSearchResult
import com.example.iaii.media.MusicControlManager
import com.example.iaii.navigation.ChoiceResolution
import com.example.iaii.navigation.ConversationContext
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.NavigationDecision
import com.example.iaii.navigation.NavigationMemoryManager
import com.example.iaii.navigation.ResolvedIntent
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

import kotlinx.coroutines.withContext

data class AssistantSnapshotUi(
    val state: AssistantState = AssistantState.READY,
    val statusMessage: String = "Pronto para receber comandos por voz ou texto.",
    val lastTranscript: String = "",
    val lastReply: String = "",
    val activeEngineLabel: String = "",
    val activeNotice: String? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    val pendingChoice: PendingChoice? = null,
    val queuedCount: Int = 0,
    val isContinuousLoopActive: Boolean = false,
    val isSpeaking: Boolean = false,
    val taskState: TaskState? = null,
    val activeTaskSummary: String = "",
    val missions: List<MissionRecord> = emptyList(),
    val activeMissionState: MissionState? = null
)

/**
 * Coordena o ciclo autónomo completo:
 * OBSERVAR -> COMPREENDER -> PLANEAR -> EXECUTAR -> VERIFICAR -> CONTINUAR.
 * Nunca para depois de apenas abrir uma aplicação quando o utilizador pediu uma
 * tarefa multi-passo (ex.: procurar e instalar na Play Store, pesquisar no YouTube).
 */
class ExecutionCoordinator(
    private val aiRepository: AiRepository,
    private val appDiscoveryManager: AppDiscoveryManager,
    private val preferencesRepository: PreferencesRepository,
    private val commandQueue: CommandQueue,
    private val commandLogDao: CommandLogDao,
    private val errorLogDao: ErrorLogDao,
    private val speechOutputManager: SpeechOutputManager? = null,
    private val onCommandLifecycleStarted: (() -> Unit)? = null,
    private val onCommandLifecycleFinished: (() -> Unit)? = null,
    private val onStopListeningRequested: (() -> Unit)? = null,
    private val visionFallbackReader: (suspend () -> String?)? = null,
    private val failureMemoryManager: FailureMemoryManager? = null,
    private val musicControlManager: MusicControlManager? = null,
    private val navigationMemoryManager: NavigationMemoryManager? = null,
    val autonomousDeviceAgent: AutonomousDeviceAgent = AutonomousDeviceAgent(
        appDiscoveryManager = appDiscoveryManager,
        navigationMemoryManager = navigationMemoryManager
    )
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val smartWorkflows = SmartWorkflows(
        appDiscoveryManager = appDiscoveryManager,
        failureMemoryManager = failureMemoryManager,
        navigationMemoryManager = navigationMemoryManager
    )
    val taskStateMachine = TaskStateMachine()
    @Volatile
    private var isTaskPaused: Boolean = false
    private var executionJob: Job? = null
    private val conversationHistory = ArrayDeque<ChatTurn>()
    private var conversationContext = ConversationContext()
    private var remainingActions: ArrayDeque<PlannedAction> = ArrayDeque()
    private var currentCommandText: String = ""
    private var currentEngineUsed: String = ""
    private var currentExecutedCount: Int = 0
    private var currentAutonomousStep: Int = 1
    private var currentGoalCompleted: Boolean = true
    private var currentStepOutcomes: MutableList<String> = mutableListOf()

    private val _uiState = MutableStateFlow(AssistantSnapshotUi())
    val uiState: StateFlow<AssistantSnapshotUi> = _uiState.asStateFlow()

    val state: StateFlow<AssistantState> = commandQueue.state

    fun submitCommand(commandText: String) {
        val clean = commandText.trim()
        if (clean.isEmpty()) return

        // Intercepção prioritária: paragem imediata, interromper fala ou desligar microfone contínuo.
        val intent = IntentUnderstanding.understand(clean, conversationContext)
        when (intent) {
            ResolvedIntent.EmergencyStop -> {
                emergencyStop("Comando de paragem recebido: execução interrompida.")
                return
            }
            ResolvedIntent.CancelInstallOrTask -> {
                val hasCancelBtn = smartWorkflows.hasActivePlayStoreCancelButton()
                taskStateMachine.cancel("Cancelada pelo utilizador.")
                val msg = if (hasCancelBtn) {
                    "Tarefa cancelada e pedido de cancelamento enviado à Play Store."
                } else {
                    "Tarefa e ações pendentes canceladas."
                }
                emergencyStop(msg)
                if (hasCancelBtn) {
                    scope.launch { smartWorkflows.cancelActivePlayStoreInstall() }
                }
                return
            }
            ResolvedIntent.PauseTask -> {
                pauseCurrentTask()
                return
            }
            ResolvedIntent.ResumeTask -> {
                resumeCurrentTask()
                return
            }
            ResolvedIntent.InterruptSpeech -> {
                interruptSpeaking("Fala interrompida. Estou a escutar.")
                return
            }
            ResolvedIntent.StopListening -> {
                onStopListeningRequested?.invoke()
                commandQueue.setState(AssistantState.READY)
                _uiState.value = _uiState.value.copy(
                    state = AssistantState.READY,
                    pendingChoice = null,
                    statusMessage = "Escuta contínua desligada.",
                    lastReply = "Microfone desligado."
                )
                return
            }
            is ResolvedIntent.SmallTalkOrQuestion -> {
                // Conversa durante tarefa ativa: responde imediatamente SEM cancelar nem reiniciar a tarefa!
                if (executionJob?.isActive == true || isTaskPaused) {
                    recordHistory("user", clean)
                    recordHistory("assistant", intent.quickLocalReply)
                    _uiState.value = _uiState.value.copy(
                        lastReply = intent.quickLocalReply,
                        statusMessage = intent.quickLocalReply
                    )
                    if (preferencesRepository.settings.value.ttsEnabled) {
                        speechOutputManager?.speak(intent.quickLocalReply)
                    }
                    return
                }
            }
            else -> Unit
        }

        // Se a IA GG estiver a aguardar uma escolha numerada por voz (ex.: "O primeiro", "O último", "Nenhum", "Cancela")
        val waitingChoice = _uiState.value.pendingChoice
        if (waitingChoice != null) {
            when (val resolution = IntentUnderstanding.resolveChoiceAction(clean, waitingChoice.options)) {
                is ChoiceResolution.Selected -> {
                    selectPendingChoiceOption(resolution.option)
                    return
                }
                ChoiceResolution.RejectNone -> {
                    _uiState.value = _uiState.value.copy(
                        pendingChoice = null,
                        state = AssistantState.READY,
                        statusMessage = "Está bem, não escolhi nenhuma opção. Queres pesquisar outro nome ou continuar a conversar?",
                        lastReply = "Está bem, não escolhi nenhuma opção. Queres pesquisar outro nome ou continuar a conversar?"
                    )
                    taskStateMachine.cancel("Utilizador rejeitou opções apresentadas.")
                    commandQueue.setState(AssistantState.READY)
                    if (preferencesRepository.settings.value.ttsEnabled) {
                        speechOutputManager?.speak("Está bem, não escolhi nenhuma opção. Queres pesquisar outro nome?")
                    }
                    return
                }
                ChoiceResolution.SearchAnother -> {
                    _uiState.value = _uiState.value.copy(
                        pendingChoice = null,
                        state = AssistantState.READY,
                        statusMessage = "Está bem! Diz-me o nome do outro resultado ou app que queres pesquisar.",
                        lastReply = "Diz-me o nome que queres pesquisar agora."
                    )
                    taskStateMachine.cancel("Utilizador pediu nova pesquisa.")
                    commandQueue.setState(AssistantState.READY)
                    if (preferencesRepository.settings.value.ttsEnabled) {
                        speechOutputManager?.speak("Está bem! Diz-me o nome que queres pesquisar agora.")
                    }
                    return
                }
                ChoiceResolution.Cancel -> {
                    taskStateMachine.cancel("Cancelado durante escolha.")
                    emergencyStop("Escolha cancelada. Estou pronto para conversar ou ajudar.")
                    return
                }
                ChoiceResolution.Unmatched -> {
                    // Se não for uma escolha da lista e for conversa/novo comando, limpa a lista pendente.
                    _uiState.value = _uiState.value.copy(pendingChoice = null)
                }
            }
        }

        val isBusy = executionJob?.isActive == true
        val priority = autonomousDeviceAgent.inferPriority(clean)
        val cleanForQueue = autonomousDeviceAgent.stripQueuePrefix(clean)
        val missionEnq = autonomousDeviceAgent.missionQueue.enqueue(
            rawCommand = cleanForQueue,
            priority = priority,
            isCurrentlyExecuting = isBusy
        )
        if (missionEnq is MissionEnqueueResult.Rejected) {
            _uiState.value = _uiState.value.copy(
                statusMessage = missionEnq.reason,
                missions = autonomousDeviceAgent.missions.value
            )
            onCommandLifecycleFinished?.invoke()
            return
        }
        val missionAck = (missionEnq as MissionEnqueueResult.Added).acknowledgementPt

        when (val enq = commandQueue.enqueue(cleanForQueue)) {
            is EnqueueResult.Rejected -> {
                autonomousDeviceAgent.missionQueue.cancelMission(missionEnq.mission.id, enq.reason)
                _uiState.value = _uiState.value.copy(
                    statusMessage = enq.reason,
                    missions = autonomousDeviceAgent.missions.value
                )
                onCommandLifecycleFinished?.invoke()
            }
            is EnqueueResult.Added -> {
                _uiState.value = _uiState.value.copy(
                    lastTranscript = clean,
                    queuedCount = commandQueue.size(),
                    missions = autonomousDeviceAgent.missions.value,
                    lastReply = if (isBusy) missionAck else _uiState.value.lastReply,
                    statusMessage = if (isBusy) missionAck else "A compreender pedido..."
                )
                if (isBusy && preferencesRepository.settings.value.ttsEnabled) {
                    speechOutputManager?.speak(missionAck)
                }
                if (!isBusy) {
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
                currentStepOutcomes.add("${pending.action.action.wireName}: $resultMsg")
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
        currentGoalCompleted = true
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
        currentGoalCompleted = true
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
        onCommandLifecycleFinished?.invoke()
    }

    fun interruptSpeaking(statusMsg: String = "Fala interrompida. Podes falar.") {
        speechOutputManager?.stop()
        _uiState.value = _uiState.value.copy(
            isSpeaking = false,
            statusMessage = statusMsg
        )
        onCommandLifecycleFinished?.invoke()
    }

    fun setSpeakingState(active: Boolean) {
        _uiState.value = _uiState.value.copy(isSpeaking = active)
    }

    fun pauseCurrentTask(reason: String = "Está bem, pus a tarefa em pausa. Diz \"GG, continua\" quando quiseres retomar.") {
        if (!taskStateMachine.context.isActive && executionJob?.isActive != true) {
            val idleMsg = "Não há nenhuma tarefa ativa para pausar. Estou aqui se quiseres conversar."
            _uiState.value = _uiState.value.copy(statusMessage = idleMsg, lastReply = idleMsg)
            if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(idleMsg)
            return
        }
        isTaskPaused = true
        val ctx = taskStateMachine.pause(reason)
        commandQueue.setState(AssistantState.PAUSED)
        _uiState.value = _uiState.value.copy(
            state = AssistantState.PAUSED,
            statusMessage = reason,
            lastReply = reason,
            taskState = ctx.currentState,
            activeTaskSummary = "${ctx.currentState.labelPt} · ${ctx.targetAppName.ifBlank { "tarefa" }}"
        )
        if (preferencesRepository.settings.value.ttsEnabled) {
            speechOutputManager?.speak(reason)
        }
    }

    fun resumeCurrentTask() {
        if (!isTaskPaused && taskStateMachine.context.currentState != TaskState.PAUSED) {
            val idleMsg = "Não há nenhuma tarefa em pausa. Podes dizer-me o que queres fazer."
            _uiState.value = _uiState.value.copy(statusMessage = idleMsg, lastReply = idleMsg)
            if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(idleMsg)
            return
        }
        isTaskPaused = false
        val ctx = taskStateMachine.resume()
        commandQueue.setState(AssistantState.EXECUTING)
        val msg = "Está bem, vou continuar a tarefa (${ctx.currentState.labelPt})."
        _uiState.value = _uiState.value.copy(
            state = AssistantState.EXECUTING,
            statusMessage = msg,
            lastReply = msg,
            taskState = ctx.currentState,
            activeTaskSummary = "${ctx.currentState.labelPt} · ${ctx.targetAppName.ifBlank { "tarefa" }}"
        )
        if (preferencesRepository.settings.value.ttsEnabled) {
            speechOutputManager?.speak(msg)
        }
    }

    fun selectPendingChoiceOption(option: ChoiceOption) {
        val pending = _uiState.value.pendingChoice ?: return
        _uiState.value = _uiState.value.copy(pendingChoice = null)
        executionJob?.cancel()
        executionJob = scope.launch {
            try {
                onCommandLifecycleStarted?.invoke()
                commandQueue.setState(AssistantState.EXECUTING)
                updateStatus("A selecionar número ${option.index}: ${option.label}...")
                val outcome = if (pending.actionKind == PendingChoice.ACTION_OPEN_SEARCH_RESULT) {
                    smartWorkflows.selectAndOpenSearchResult(
                        option = option,
                        appName = pending.appName,
                        onStatus = { updateStatus(it) },
                        onNarrate = { line ->
                            _uiState.value = _uiState.value.copy(lastReply = line, statusMessage = line)
                            if (preferencesRepository.settings.value.ttsEnabled) {
                                speechOutputManager?.speak(line)
                            }
                        },
                        stateMachine = taskStateMachine
                    )
                } else {
                    smartWorkflows.selectAndInstallPlayStoreOption(
                        option = option,
                        appQuery = pending.query,
                        onStatus = { updateStatus(it) },
                        onNarrate = { line ->
                            _uiState.value = _uiState.value.copy(lastReply = line, statusMessage = line)
                            if (preferencesRepository.settings.value.ttsEnabled) {
                                speechOutputManager?.speak(line)
                            }
                        },
                        stateMachine = taskStateMachine,
                        isPausedProvider = { isTaskPaused }
                    )
                }
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                if (preferencesRepository.settings.value.ttsEnabled) {
                    speechOutputManager?.speak(outcome.message)
                }
                finishCommand(if (outcome.success) "CONCLUIDO" else "ERRO", outcome.message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(e.localizedMessage ?: "Falha ao selecionar opção.")
            }
        }
    }

    fun emergencyStop(customMessage: String = "Paragem de emergência executada. Fila limpa.") {
        executionJob?.cancel()
        executionJob = null
        isTaskPaused = false
        remainingActions.clear()
        currentGoalCompleted = true
        taskStateMachine.cancel(customMessage)
        autonomousDeviceAgent.missionQueue.cancelAllActiveAndQueued(customMessage)
        commandQueue.clearAllAndReset(AssistantState.READY)
        speechOutputManager?.stop()
        _uiState.value = _uiState.value.copy(
            state = AssistantState.READY,
            statusMessage = customMessage,
            lastReply = customMessage,
            pendingConfirmation = null,
            pendingChoice = null,
            queuedCount = 0,
            isContinuousLoopActive = false,
            isSpeaking = false,
            taskState = TaskState.CANCELLED,
            activeTaskSummary = "",
            missions = autonomousDeviceAgent.missions.value,
            activeMissionState = MissionState.CANCELLED
        )
    }

    fun cancelMissionById(missionId: String) {
        val wasActive = autonomousDeviceAgent.activeMission.value?.id == missionId
        if (wasActive) {
            emergencyStop("Missão cancelada pelo utilizador.")
        } else {
            autonomousDeviceAgent.missionQueue.cancelMission(missionId, "Cancelada pelo utilizador.")
            _uiState.value = _uiState.value.copy(
                missions = autonomousDeviceAgent.missions.value,
                statusMessage = "Missão removida da fila."
            )
        }
    }

    fun setListeningState(active: Boolean, partialText: String = "") {
        if (executionJob?.isActive == true && active && !_uiState.value.isContinuousLoopActive) {
            return
        }
        val nextState = if (active) AssistantState.LISTENING else AssistantState.READY
        if (!_uiState.value.isContinuousLoopActive) {
            commandQueue.setState(nextState)
        }
        _uiState.value = _uiState.value.copy(
            state = if (_uiState.value.isContinuousLoopActive && active) AssistantState.LISTENING else nextState,
            lastTranscript = if (partialText.isNotBlank()) partialText else _uiState.value.lastTranscript,
            statusMessage = if (active) {
                if (partialText.isNotBlank()) "A ouvir: $partialText" else "A ouvir continuamente..."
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

    fun setVoiceNotice(message: String) {
        _uiState.value = _uiState.value.copy(
            activeNotice = message,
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
            onCommandLifecycleFinished?.invoke()
            return
        }
        currentCommandText = next.text
        currentExecutedCount = 0
        currentEngineUsed = ""
        currentAutonomousStep = 1
        currentGoalCompleted = true
        currentStepOutcomes.clear()
        autonomousDeviceAgent.missionQueue.startNext()

        executionJob = scope.launch {
            try {
                // 1) COMPREENSÃO NATURAL DIRETA: conversa normal, escolhas, ambiguidades e workflows multi-passo.
                commandQueue.setState(AssistantState.UNDERSTANDING)
                val effectiveCommandText = preferencesRepository.resolveCommandCorrection(next.text) ?: next.text
                val directIntent = IntentUnderstanding.understand(effectiveCommandText, conversationContext)
                if (directIntent !is ResolvedIntent.RepeatLastAction) {
                    conversationContext = conversationContext.withCommand(next.text)
                }
                when (directIntent) {
                    is ResolvedIntent.OpenApp -> conversationContext = conversationContext.withApp(directIntent.appName, null).withAwaitingMusicArtist(false)
                    is ResolvedIntent.PlayStoreInstall -> conversationContext = conversationContext.withApp("Play Store", SmartWorkflows.PLAY_STORE_PACKAGE).withSearch(directIntent.appName).withAwaitingMusicArtist(false)
                    is ResolvedIntent.SearchInApp -> conversationContext = conversationContext.withApp(directIntent.appName, null).withSearch(directIntent.query).withAwaitingMusicArtist(false)
                    ResolvedIntent.AskMusicArtist -> conversationContext = conversationContext.withAwaitingMusicArtist(true)
                    is ResolvedIntent.PlayMusicSmart -> if (directIntent.query.isNotBlank()) {
                        conversationContext = conversationContext.withMusic(directIntent.query, artist = directIntent.artistHint)
                    }
                    else -> conversationContext = conversationContext.withAwaitingMusicArtist(false)
                }
                if (directIntent !is ResolvedIntent.ContinuousVideo) {
                    onCommandLifecycleStarted?.invoke()
                }
                when (directIntent) {
                    ResolvedIntent.AskMusicArtist -> {
                        val ask = "Qual é o cantor que queres ouvir?"
                        commandQueue.setState(AssistantState.AWAITING_CHOICE)
                        autonomousDeviceAgent.missionQueue.updateActive(MissionState.COMPLETED, "A aguardar cantor")
                        recordHistory("user", next.text)
                        recordHistory("assistant", ask)
                        _uiState.value = _uiState.value.copy(
                            state = AssistantState.AWAITING_CHOICE,
                            lastReply = ask,
                            statusMessage = ask,
                            activeEngineLabel = "Conversa Natural",
                            missions = autonomousDeviceAgent.missions.value,
                            activeMissionState = MissionState.COMPLETED
                        )
                        if (preferencesRepository.settings.value.ttsEnabled) {
                            speechOutputManager?.speak(ask)
                        }
                        commandQueue.completeActive()
                        onCommandLifecycleFinished?.invoke()
                        return@launch
                    }
                    is ResolvedIntent.SmallTalkOrQuestion -> {
                        commandQueue.setState(AssistantState.RESPONDING)
                        autonomousDeviceAgent.missionQueue.updateActive(MissionState.COMPLETED, "Resposta entregue")
                        recordHistory("user", next.text)
                        recordHistory("assistant", directIntent.quickLocalReply)
                        _uiState.value = _uiState.value.copy(
                            state = AssistantState.RESPONDING,
                            lastReply = directIntent.quickLocalReply,
                            statusMessage = directIntent.quickLocalReply,
                            activeEngineLabel = "Conversa Natural",
                            missions = autonomousDeviceAgent.missions.value,
                            activeMissionState = MissionState.COMPLETED
                        )
                        if (preferencesRepository.settings.value.ttsEnabled) {
                            speechOutputManager?.speak(directIntent.quickLocalReply)
                        }
                        finishCommand("CONCLUIDO", directIntent.quickLocalReply)
                        return@launch
                    }
                    is ResolvedIntent.AmbiguousApp -> {
                        val question = "Queres dizer ${directIntent.suggestion} ou outra aplicação?"
                        commandQueue.setState(AssistantState.AWAITING_CHOICE)
                        autonomousDeviceAgent.missionQueue.updateActive(MissionState.COMPLETED, "A aguardar clarificação")
                        recordHistory("assistant", question)
                        _uiState.value = _uiState.value.copy(
                            state = AssistantState.AWAITING_CHOICE,
                            lastReply = question,
                            statusMessage = question,
                            missions = autonomousDeviceAgent.missions.value,
                            activeMissionState = MissionState.COMPLETED
                        )
                        if (preferencesRepository.settings.value.ttsEnabled) {
                            speechOutputManager?.speak(question)
                        }
                        commandQueue.completeActive()
                        onCommandLifecycleFinished?.invoke()
                        return@launch
                    }
                    else -> Unit
                }
                val directPlan = IntentUnderstanding.toActionPlan(directIntent)
                val targetAppHint = when (directIntent) {
                    is ResolvedIntent.PlayStoreInstall -> "Play Store"
                    is ResolvedIntent.SearchInApp -> directIntent.appName
                    is ResolvedIntent.OpenApp -> directIntent.appName
                    is ResolvedIntent.ConverseWithAiApp -> directIntent.appName
                    ResolvedIntent.FacebookLikeVisible -> "Facebook"
                    else -> ""
                }
                taskStateMachine.startTask(
                    originalCommand = next.text,
                    interpretedIntent = directIntent::class.simpleName.orEmpty(),
                    targetAppName = targetAppHint,
                    finalGoal = next.text
                )
                taskStateMachine.transition(TaskState.UNDERSTANDING, "Intenção compreendida")
                if (directPlan != null) {
                    applyPlanAndRun(directPlan, fallbackUsed = false)
                    return@launch
                }

                // 2) CICLO AUTÓNOMO COM IA: OBSERVAR -> PLANEAR -> EXECUTAR -> VERIFICAR -> CONTINUAR
                planAndExecuteAutonomousStep()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(e.localizedMessage ?: "Erro inesperado ao processar comando.")
            }
        }
    }

    private suspend fun planAndExecuteAutonomousStep() {
        commandQueue.setState(AssistantState.PLANNING)
        _uiState.value = _uiState.value.copy(
            state = AssistantState.PLANNING,
            lastTranscript = currentCommandText,
            statusMessage = if (currentAutonomousStep == 1) {
                "A observar ecrã e planear tarefa..."
            } else {
                "A continuar tarefa (passo $currentAutonomousStep/$MAX_AUTONOMOUS_STEPS)..."
            },
            queuedCount = commandQueue.size()
        )

        val (screenSummary, relevantApps) = withContext(Dispatchers.Default) {
            val accessibility = IaIiAccessibilityService.instance
            val rawSnapshot = accessibility?.captureCurrentSnapshot()
            val sanitizedSnapshot = rawSnapshot?.let { PrivacySanitizer.sanitizeSnapshot(it) }
            val summary = sanitizedSnapshot?.toCompactTextSummary()

            val allApps = appDiscoveryManager.getAllApps()
            val apps = AppFuzzyMatcher.findRelevantCandidates(currentCommandText, allApps, limit = 6)
                .map { it.app }
            summary to apps
        }

        if (currentAutonomousStep == 1) {
            recordHistory("user", currentCommandText)
        }

        val streamSessionId = if (preferencesRepository.settings.value.ttsEnabled && currentAutonomousStep == 1) {
            speechOutputManager?.beginStreamingSpeech()
        } else {
            null
        }
        var streamedAnyChunk = false
        val outcome = try {
            aiRepository.planCommand(
                command = currentCommandText,
                sanitizedScreenSummary = screenSummary,
                relevantApps = relevantApps,
                recentHistory = conversationHistory.toList(),
                stepIndex = currentAutonomousStep,
                maxSteps = MAX_AUTONOMOUS_STEPS,
                previousStepOutcomes = currentStepOutcomes.toList(),
                taskStateSummary = taskStateMachine.context.toPromptContext(),
                onReplyChunk = if (streamSessionId != null) {
                    { chunk ->
                        streamedAnyChunk = true
                        speechOutputManager?.enqueueStreamingChunk(streamSessionId, chunk)
                    }
                } else {
                    null
                }
            )
        } finally {
            if (streamSessionId != null) {
                speechOutputManager?.finishStreamingSpeech(streamSessionId)
            }
        }
        when (outcome) {
            is AiPlanOutcome.AllFailed -> {
                if (streamSessionId != null && !streamedAnyChunk) {
                    speechOutputManager?.stop()
                }
                handleFailure(outcome.message)
            }
            is AiPlanOutcome.Success -> applyPlanAndRun(outcome.plan, outcome.fallbackUsed, alreadyStreamedSpeech = streamedAnyChunk)
        }
    }

    private suspend fun applyPlanAndRun(plan: ActionPlan, fallbackUsed: Boolean, alreadyStreamedSpeech: Boolean = false) {
        currentEngineUsed = "${plan.engineName} (${plan.modelUsed})"
        currentGoalCompleted = plan.goalCompleted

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
            statusMessage = if (fallbackUsed) {
                "Motor alternativo acionado: ${plan.engineName}."
            } else {
                replyText
            }
        )

        // Evita pedidos TTS duplicados: workflows multi-passo já falam o resultado final verificado,
        // e respostas em streaming já começaram a falar enquanto eram geradas.
        val isWorkflowThatSpeaksResult = plan.actions.any {
            it.action == ActionType.PLAYSTORE_INSTALL ||
                it.action == ActionType.SEARCH_IN_APP ||
                it.action == ActionType.CONVERSE_WITH_APP ||
                it.action == ActionType.LIKE_VISIBLE_POSTS ||
                it.action == ActionType.SETTINGS_UNINSTALL_APP
        }
        if (preferencesRepository.settings.value.ttsEnabled && currentAutonomousStep == 1 && !alreadyStreamedSpeech && !isWorkflowThatSpeaksResult) {
            speechOutputManager?.speak(replyText)
        }

        if (plan.needsClarification || plan.actions.isEmpty()) {
            finishCommand("CONCLUIDO", replyText)
            return
        }

        remainingActions = ArrayDeque(plan.actions)
        continueRemainingActions()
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
                    commandQueue.setState(AssistantState.AWAITING_AUTHORIZATION)
                    autonomousDeviceAgent.missionQueue.updateActive(
                        MissionState.WAITING_SYSTEM_CONFIRMATION,
                        validation.category.labelPt
                    )
                    _uiState.value = _uiState.value.copy(
                        state = AssistantState.AWAITING_AUTHORIZATION,
                        statusMessage = "A aguardar autorização: ${validation.category.labelPt}",
                        pendingConfirmation = PendingConfirmation(
                            commandText = currentCommandText,
                            action = action,
                            riskLabel = validation.category.labelPt,
                            reason = validation.reason
                        ),
                        missions = autonomousDeviceAgent.missions.value,
                        activeMissionState = MissionState.WAITING_SYSTEM_CONFIRMATION
                    )
                    if (preferencesRepository.settings.value.ttsEnabled) {
                        speechOutputManager?.speak("Preciso da tua autorização para ${validation.category.labelPt}.")
                    }
                    return
                }
                is ActionValidationResult.Approved -> {
                    commandQueue.setState(AssistantState.EXECUTING)
                    autonomousDeviceAgent.missionQueue.updateActive(
                        MissionState.RUNNING,
                        "${action.action.wireName} ${action.target}".trim()
                    )
                    updateStatus("A executar: ${action.action.wireName} ${action.target}".trim())
                    val result = executeSingleAction(action)
                    currentExecutedCount++
                    currentStepOutcomes.add("${action.action.wireName}: $result")
                    commandQueue.setState(AssistantState.VERIFYING)
                    autonomousDeviceAgent.missionQueue.updateActive(MissionState.VERIFYING, result.take(64))
                    updateStatus(result)
                    delay(320L)
                }
            }
        }

        // VERIFICAR -> CONTINUAR: se o plano marcou goal_completed=false e há limite restante,
        // observa o novo ecrã e prossegue até concluir o objetivo do utilizador!
        val isDirectWorkflow = currentEngineUsed.startsWith("Compreensão Natural")
        if (!currentGoalCompleted &&
            !isDirectWorkflow &&
            currentAutonomousStep < MAX_AUTONOMOUS_STEPS &&
            IaIiAccessibilityService.instance != null
        ) {
            currentAutonomousStep++
            delay(650L)
            planAndExecuteAutonomousStep()
            return
        }

        val finalSummary = _uiState.value.lastReply.ifBlank { "Operação concluída." }
        if (preferencesRepository.settings.value.ttsEnabled && currentAutonomousStep > 1) {
            speechOutputManager?.speak(finalSummary)
        }
        finishCommand("CONCLUIDO", finalSummary)
    }

    private suspend fun executeSingleAction(action: PlannedAction): String {
        val service = IaIiAccessibilityService.instance
        return when (action.action) {
            ActionType.OPEN_APP -> {
                val fgPkg = service?.captureCurrentSnapshot()?.packageName.orEmpty()
                val apps = appDiscoveryManager.getAllApps()
                when (val match = AppFuzzyMatcher.resolve(action.target, apps)) {
                    is AppMatchResult.Exact -> {
                        if (fgPkg.equals(match.app.packageName, ignoreCase = true) ||
                            taskStateMachine.context.shouldSkipOpenApp(fgPkg)
                        ) {
                            taskStateMachine.confirmAppOpen(match.app.label, match.app.packageName)
                            "${match.app.label} já está aberta."
                        } else {
                            taskStateMachine.transition(TaskState.OPENING_APP, "A abrir ${match.app.label}")
                            val launched = appDiscoveryManager.launchApp(match.app.packageName)
                            if (launched) {
                                taskStateMachine.confirmAppOpen(match.app.label, match.app.packageName)
                                "Aplicação aberta: ${match.app.label}."
                            } else {
                                "Não foi possível abrir ${match.app.label}."
                            }
                        }
                    }
                    is AppMatchResult.Ambiguous -> {
                        val names = match.candidates.joinToString(", ") { it.label }
                        remainingActions.clear()
                        currentGoalCompleted = true
                        "Encontrei várias aplicações parecidas: $names. Qual pretendes abrir?"
                    }
                    AppMatchResult.NotFound -> {
                        val direct = appDiscoveryManager.launchApp(action.target)
                        if (direct) {
                            taskStateMachine.confirmAppOpen(action.target, action.target)
                            "Aplicação aberta."
                        } else {
                            "Não encontrei a aplicação \"${action.target}\"."
                        }
                    }
                }
            }
            ActionType.FIND_AND_CLICK -> {
                if (service == null) {
                    "Serviço de Acessibilidade desativado. Ative-o nas Definições."
                } else if (taskStateMachine.context.isTargetAppReferenceForbidden(action.target)) {
                    // Correção prioritária: nunca procurar nem clicar na própria app alvo já aberta!
                    "A aplicação \"${taskStateMachine.context.targetAppName}\" já está aberta e confirmada. A avançar para a próxima etapa."
                } else {
                    val found = findWithSmartNavigation(service, action.target)
                    taskStateMachine.recordAction("find_and_click(${action.target})=$found")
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
                val activeVisionFallback: (suspend () -> String?)? =
                    if (preferencesRepository.settings.value.allowScreenCaptureOcr) visionFallbackReader else null
                val outcome = smartWorkflows.runPlayStoreInstall(
                    appName = action.target,
                    onStatus = { updateStatus(it) },
                    onNarrate = { line ->
                        _uiState.value = _uiState.value.copy(lastReply = line, statusMessage = line)
                        if (preferencesRepository.settings.value.ttsEnabled) {
                            speechOutputManager?.speak(line)
                        }
                    },
                    autoSelectFirst = action.direction.equals("auto_first", ignoreCase = true),
                    stateMachine = taskStateMachine,
                    isPausedProvider = { isTaskPaused },
                    visionFallback = activeVisionFallback
                )
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                if (preferencesRepository.settings.value.ttsEnabled) {
                    speechOutputManager?.speak(outcome.message)
                }
                if (outcome.awaitingChoice.isNotEmpty()) {
                    remainingActions.clear()
                    currentGoalCompleted = true
                    val choice = PendingChoice(
                        contextLabel = "Play Store",
                        appName = "Play Store",
                        query = action.target,
                        options = outcome.awaitingChoice,
                        installAfterOpen = true,
                        actionKind = PendingChoice.ACTION_PLAYSTORE_INSTALL
                    )
                    commandQueue.setState(AssistantState.AWAITING_CHOICE)
                    _uiState.value = _uiState.value.copy(
                        state = AssistantState.AWAITING_CHOICE,
                        pendingChoice = choice,
                        statusMessage = outcome.message
                    )
                }
                outcome.message
            }
            ActionType.SEARCH_IN_APP -> {
                val dir = action.direction.lowercase()
                val openFirst = dir == "open_first" || dir == "open_first_short"
                val preferShort = dir == "open_first_short"
                val activeVisionFallback: (suspend () -> String?)? =
                    if (preferencesRepository.settings.value.allowScreenCaptureOcr) visionFallbackReader else null
                val outcome = smartWorkflows.runSearchInApp(
                    appTarget = action.target,
                    query = action.text,
                    openFirstResult = openFirst,
                    preferShort = preferShort,
                    onStatus = { updateStatus(it) },
                    onNarrate = { line ->
                        _uiState.value = _uiState.value.copy(lastReply = line, statusMessage = line)
                        if (preferencesRepository.settings.value.ttsEnabled) {
                            speechOutputManager?.speak(line)
                        }
                    },
                    visionFallback = activeVisionFallback
                )
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                if (preferencesRepository.settings.value.ttsEnabled) {
                    speechOutputManager?.speak(outcome.message)
                }
                if (outcome.awaitingChoice.isNotEmpty()) {
                    remainingActions.clear()
                    currentGoalCompleted = true
                    val choice = PendingChoice(
                        contextLabel = action.target,
                        appName = action.target,
                        query = action.text,
                        options = outcome.awaitingChoice,
                        installAfterOpen = false,
                        actionKind = PendingChoice.ACTION_OPEN_SEARCH_RESULT
                    )
                    commandQueue.setState(AssistantState.AWAITING_CHOICE)
                    _uiState.value = _uiState.value.copy(
                        state = AssistantState.AWAITING_CHOICE,
                        pendingChoice = choice,
                        statusMessage = outcome.message
                    )
                }
                outcome.message
            }
            ActionType.SETTINGS_UNINSTALL_APP -> {
                val outcome = smartWorkflows.runSettingsUninstallApp(
                    appName = action.target,
                    onStatus = { updateStatus(it) },
                    onNarrate = { line ->
                        _uiState.value = _uiState.value.copy(lastReply = line, statusMessage = line)
                        if (preferencesRepository.settings.value.ttsEnabled) {
                            speechOutputManager?.speak(line)
                        }
                    },
                    stateMachine = taskStateMachine,
                    isPausedProvider = { isTaskPaused }
                )
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                if (preferencesRepository.settings.value.ttsEnabled) {
                    speechOutputManager?.speak(outcome.message)
                }
                outcome.message
            }
            ActionType.CONVERSE_WITH_APP -> {
                _uiState.value = _uiState.value.copy(isContinuousLoopActive = true)
                val outcome = try {
                    smartWorkflows.runConverseWithAiApp(
                        appTarget = action.target,
                        initialGreeting = action.text.ifBlank { "Olá! Tudo bem contigo?" },
                        aiReplyGenerator = { otherReply, _ ->
                            val prompt = "Estás a conversar diretamente com a app ${action.target} pelo telemóvel do utilizador. " +
                                "Ela respondeu: \"${otherReply.take(450)}\". " +
                                "Escreve uma resposta curta e natural em português de Moçambique no campo 'reply' (máximo 1 frase), com actions=[] e goal_completed=true."
                            when (
                                val res = aiRepository.planCommand(
                                    command = prompt,
                                    sanitizedScreenSummary = null,
                                    relevantApps = emptyList(),
                                    recentHistory = emptyList()
                                )
                            ) {
                                is AiPlanOutcome.Success -> res.plan.reply.take(220)
                                is AiPlanOutcome.AllFailed -> null
                            }
                        },
                        maxTurns = 4,
                        onStatus = { updateStatus(it) }
                    )
                } finally {
                    _uiState.value = _uiState.value.copy(isContinuousLoopActive = false)
                }
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                if (preferencesRepository.settings.value.ttsEnabled) {
                    speechOutputManager?.speak(outcome.message)
                }
                outcome.message
            }
            ActionType.LIKE_VISIBLE_POSTS -> {
                val outcome = smartWorkflows.runFacebookLikeVisible(maxLikes = 5) { updateStatus(it) }
                _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                if (preferencesRepository.settings.value.ttsEnabled) {
                    speechOutputManager?.speak(outcome.message)
                }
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
            ActionType.PLAY_MUSIC_LOCAL -> {
                val query = action.text.trim()
                val sourcePref = action.target.ifBlank { preferencesRepository.settings.value.preferredMusicSource }
                val musicMgr = musicControlManager
                val tryLocal = (sourcePref == "local" || sourcePref == "auto") && musicMgr != null
                if (tryLocal) {
                    if (!musicMgr.hasAudioReadPermission()) {
                        if (sourcePref == "local") {
                            "Preciso da permissão de Áudio para procurar músicas nos teus ficheiros."
                        } else {
                            // Fallback transparente para YouTube quando permissão local não foi concedida
                            val fallbackQuery = query.ifBlank { "música" }
                            val outcome = smartWorkflows.runSearchInApp(
                                appTarget = "YouTube",
                                query = fallbackQuery,
                                openFirstResult = true,
                                onStatus = { updateStatus(it) },
                                onNarrate = { line ->
                                    if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(line)
                                }
                            )
                            _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                            outcome.message
                        }
                    } else {
                        when (val localRes = withContext(Dispatchers.IO) { musicMgr.searchLocalAudio(query) }) {
                            is LocalSearchResult.Tracks -> {
                                if (localRes.items.isNotEmpty()) {
                                    val msg = musicMgr.playLocalTracks(localRes.items, 0)
                                    if (query.isNotBlank()) conversationContext = conversationContext.withMusic(query)
                                    _uiState.value = _uiState.value.copy(lastReply = msg)
                                    if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(msg)
                                    msg
                                } else if (sourcePref == "local") {
                                    val msg = if (query.isBlank()) {
                                        "Não encontrei músicas guardadas nos teus ficheiros."
                                    } else {
                                        "Não encontrei \"$query\" nos teus ficheiros de música."
                                    }
                                    _uiState.value = _uiState.value.copy(lastReply = msg)
                                    if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(msg)
                                    msg
                                } else {
                                    val fallbackQuery = query.ifBlank { "música" }
                                    val outcome = smartWorkflows.runSearchInApp(
                                        appTarget = "YouTube",
                                        query = fallbackQuery,
                                        openFirstResult = true,
                                        onStatus = { updateStatus(it) },
                                        onNarrate = { line ->
                                            if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(line)
                                        }
                                    )
                                    _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                                    outcome.message
                                }
                            }
                            is LocalSearchResult.PermissionRequired -> {
                                _uiState.value = _uiState.value.copy(lastReply = localRes.message)
                                if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(localRes.message)
                                localRes.message
                            }
                            is LocalSearchResult.Error -> {
                                _uiState.value = _uiState.value.copy(lastReply = localRes.message)
                                if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(localRes.message)
                                localRes.message
                            }
                        }
                    }
                } else {
                    val fallbackQuery = query.ifBlank { "música" }
                    val outcome = smartWorkflows.runSearchInApp(
                        appTarget = "YouTube",
                        query = fallbackQuery,
                        openFirstResult = true,
                        onStatus = { updateStatus(it) },
                        onNarrate = { line ->
                            if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(line)
                        }
                    )
                    _uiState.value = _uiState.value.copy(lastReply = outcome.message)
                    outcome.message
                }
            }
            ActionType.MEDIA_CONTROL -> {
                val mgr = musicControlManager
                val res = when (action.target.lowercase()) {
                    "pause" -> mgr?.pauseMedia() ?: "Controlo de música indisponível."
                    "resume" -> mgr?.resumeMedia() ?: "Controlo de música indisponível."
                    "next" -> mgr?.nextTrack() ?: "Controlo de música indisponível."
                    "previous" -> mgr?.previousTrack() ?: "Controlo de música indisponível."
                    "stop" -> mgr?.stopMedia() ?: "Controlo de música indisponível."
                    else -> "Comando de música não reconhecido."
                }
                _uiState.value = _uiState.value.copy(lastReply = res)
                if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(res)
                res
            }
            ActionType.VOLUME_CONTROL -> {
                val mgr = musicControlManager
                val increase = action.target.equals("up", ignoreCase = true)
                val res = mgr?.adjustVolume(increase) ?: "Controlo de volume indisponível."
                _uiState.value = _uiState.value.copy(lastReply = res)
                if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(res)
                res
            }
            ActionType.REPEAT_LAST_ACTION -> {
                val prev = conversationContext.lastCommandText
                if (prev.isNullOrBlank()) {
                    "Ainda não há nenhum pedido anterior para repetir."
                } else {
                    submitCommand(prev)
                    "A repetir: \"$prev\"."
                }
            }
            ActionType.GO_BACK_CONTEXT -> {
                val backOk = service?.performBack() == true
                if (backOk) {
                    "Voltei ao ecrã anterior."
                } else {
                    val prevPkg = conversationContext.previousAppPackage
                    if (!prevPkg.isNullOrBlank() && appDiscoveryManager.launchApp(prevPkg)) {
                        "Voltei à aplicação anterior."
                    } else {
                        "Serviço de Acessibilidade necessário para voltar atrás."
                    }
                }
            }
            ActionType.SYSTEM_SETTING_TOGGLE -> {
                val setting = action.target.ifBlank { "settings" }
                val opened = appDiscoveryManager.openSystemSetting(setting)
                val msg = if (opened) {
                    if (action.direction == "off") {
                        "Abri as definições de $setting. Confirma ou toca no interruptor para desligar."
                    } else {
                        "Abri as definições de $setting. Confirma ou toca no interruptor para ligar."
                    }
                } else {
                    "Não consegui abrir as definições de $setting neste dispositivo."
                }
                _uiState.value = _uiState.value.copy(lastReply = msg)
                if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(msg)
                msg
            }
            ActionType.SEARCH_LOCAL_FILES -> {
                val kind = action.target.ifBlank { "pdf" }
                val opened = appDiscoveryManager.openFileSearch(kind)
                val msg = if (opened) {
                    "Abri o seletor de ficheiros para procurares os teus ficheiros ${kind.uppercase()}."
                } else {
                    "Não encontrei uma aplicação de gestão de ficheiros para procurar ${kind.uppercase()}."
                }
                _uiState.value = _uiState.value.copy(lastReply = msg)
                if (preferencesRepository.settings.value.ttsEnabled) speechOutputManager?.speak(msg)
                msg
            }
        }
    }

    private suspend fun findWithSmartNavigation(
        service: IaIiAccessibilityService,
        target: String
    ): Boolean {
        if (taskStateMachine.context.isTargetAppReferenceForbidden(target)) {
            return false
        }
        val normTarget = target.trim().lowercase()
        if (normTarget in setOf("pesquisar", "search", "procurar", "lupa")) {
            if (service.findAndClickSearch()) return true
        }
        if (service.findAndClickWithFallback(target)) return true

        val initialPkg = service.captureCurrentSnapshot()?.packageName.orEmpty()
        val learnedSelectors = autonomousDeviceAgent.getLearnedSelectors(initialPkg)
        val navigator = SmartNavigator(
            maxSteps = preferencesRepository.settings.value.maxNavigationSteps,
            preferredSelectors = learnedSelectors
        )
        while (true) {
            val snapshot = service.captureCurrentSnapshot() ?: return false
            if (taskStateMachine.recordStepSignatureAndDetectCycle("${snapshot.packageName}:${snapshot.fingerprint}:$normTarget")) {
                updateStatus("Ciclo de navegação detetado. A interromper repetição sem progresso.")
                autonomousDeviceAgent.recordNavigationRecovery(
                    appPackage = snapshot.packageName,
                    appLabel = "",
                    intentKey = normTarget,
                    screenStage = "cycle_guard",
                    errorNote = "Ciclo repetido detetado",
                    recoveryStrategy = "abort_loop"
                )
                return false
            }
            when (val decision = navigator.decideNext(snapshot, target)) {
                is NavigationDecision.Found -> {
                    val label = decision.element.displayLabel.ifBlank { target }
                    val clicked = service.findAndClickWithFallback(label)
                    if (clicked) {
                        autonomousDeviceAgent.recordNavigationSuccess(
                            appPackage = snapshot.packageName,
                            appLabel = "",
                            intentKey = normTarget,
                            screenStage = snapshot.currentTab?.label.orEmpty(),
                            workingSelector = label,
                            strategyUsed = "smart_navigator"
                        )
                    }
                    return clicked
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
        if (status == "CONCLUIDO") {
            taskStateMachine.complete(summary)
            autonomousDeviceAgent.missionQueue.updateActive(MissionState.COMPLETED, summary.take(64))
        } else {
            taskStateMachine.fail(summary)
            autonomousDeviceAgent.missionQueue.updateActive(MissionState.FAILED, summary.take(64), failureReason = summary)
        }
        isTaskPaused = false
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
            isContinuousLoopActive = false,
            taskState = if (status == "CONCLUIDO") TaskState.COMPLETED else TaskState.FAILED,
            activeTaskSummary = "",
            missions = autonomousDeviceAgent.missions.value,
            activeMissionState = if (status == "CONCLUIDO") MissionState.COMPLETED else MissionState.FAILED
        )
        processNextInQueue()
    }

    private suspend fun handleFailure(message: String) {
        taskStateMachine.fail(message)
        autonomousDeviceAgent.missionQueue.updateActive(MissionState.FAILED, "Falhou", failureReason = message)
        isTaskPaused = false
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
            isContinuousLoopActive = false,
            taskState = TaskState.FAILED,
            activeTaskSummary = "",
            missions = autonomousDeviceAgent.missions.value,
            activeMissionState = MissionState.FAILED
        )
        if (preferencesRepository.settings.value.ttsEnabled) {
            speechOutputManager?.speak(message)
        }
        commandQueue.completeActive()
        onCommandLifecycleFinished?.invoke()
    }

    private fun updateStatus(message: String) {
        val ctx = taskStateMachine.context
        _uiState.value = _uiState.value.copy(
            state = commandQueue.state.value,
            statusMessage = message,
            taskState = ctx.currentState.takeIf { ctx.taskId.isNotBlank() },
            activeTaskSummary = if (ctx.isActive) {
                "${ctx.currentState.labelPt}${if (ctx.targetAppName.isNotBlank()) " · ${ctx.targetAppName}" else ""}"
            } else {
                ""
            },
            missions = autonomousDeviceAgent.missions.value,
            activeMissionState = autonomousDeviceAgent.activeMission.value?.state
        )
    }

    private fun recordHistory(role: String, text: String) {
        if (text.isBlank()) return
        conversationHistory.addLast(ChatTurn(role, text))
        while (conversationHistory.size > 8) {
            conversationHistory.removeFirst()
        }
    }

    companion object {
        const val MAX_AUTONOMOUS_STEPS = 8
    }
}
