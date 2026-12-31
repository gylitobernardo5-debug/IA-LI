package com.example.iaii

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.accessibility.PrivacySanitizer
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.applications.AppFuzzyMatcher
import com.example.iaii.applications.AppMatchResult
import com.example.iaii.applications.InstalledApp
import com.example.iaii.diagnostics.DeviceCompatibilityInfo
import com.example.iaii.diagnostics.DiagnosticItem
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineTestResult
import com.example.iaii.engines.ModelCatalogItem
import com.example.iaii.ai.AiAttemptRecord
import com.example.iaii.ai.PromptBuilder
import com.example.iaii.execution.AssistantSnapshotUi
import com.example.iaii.execution.ChoiceOption
import com.example.iaii.settings.FloatingButtonPosition
import com.example.iaii.settings.FloatingOverlayService
import com.example.iaii.storage.CommandLogEntity
import com.example.iaii.storage.ErrorLogEntity
import com.example.iaii.storage.FailureMemoryEntity
import com.example.iaii.storage.UserSettings
import com.example.iaii.voice.AudioInputSnapshot
import com.example.iaii.voice.NativeVoiceOption
import com.example.iaii.voice.VoiceApiTester
import com.example.iaii.voice.VoiceConnectionResult
import com.example.iaii.voice.VoiceEvent
import com.example.iaii.voice.VoiceModelCatalog
import com.example.iaii.voice.VoiceModelInfo
import com.example.iaii.voice.VoiceModelStatus
import com.example.iaii.voice.VoiceModelTestStatus
import com.example.iaii.voice.VoiceOption
import com.example.iaii.voice.VoiceProviderPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AppDestination(val route: String) {
    ASSISTANT("assistant"),
    PROMPT("prompt"),
    ENGINES("engines"),
    APPS("apps"),
    DIAGNOSTICS("diagnostics"),
    SETTINGS("settings")
}

data class BatchModelTestProgress(
    val engineId: String,
    val tested: Int,
    val total: Int,
    val currentModel: String
)

class MainViewModel(private val container: AppContainer) : ViewModel() {

    private val _currentDestination = MutableStateFlow(AppDestination.ASSISTANT)
    val currentDestination: StateFlow<AppDestination> = _currentDestination.asStateFlow()

    val assistantUi: StateFlow<AssistantSnapshotUi> = container.executionCoordinator.uiState
    val voiceEvent: StateFlow<VoiceEvent> = container.voiceRecognizerManager.state
    val settings: StateFlow<UserSettings> = container.preferencesRepository.settings
    val overlayRunning: StateFlow<Boolean> = FloatingOverlayService.isRunning
    val accessibilityConnected: StateFlow<Boolean> = IaIiAccessibilityService.isConnected
    val currentScreenSnapshot: StateFlow<ScreenSnapshot?> = IaIiAccessibilityService.currentSnapshot

    val engines: StateFlow<List<EngineConfig>> = container.engineRegistry.observeConfigs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val modelCatalog: StateFlow<Map<String, List<ModelCatalogItem>>> =
        container.engineRegistry.observeModelCatalog()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val installedApps: StateFlow<List<InstalledApp>> = container.appDiscoveryManager.observeApps()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val commandLogs: StateFlow<List<CommandLogEntity>> = container.database.commandLogDao()
        .observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val errorLogs: StateFlow<List<ErrorLogEntity>> = container.database.errorLogDao()
        .observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val failureMemories: StateFlow<List<FailureMemoryEntity>> = container.failureMemoryManager
        .observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val audioInputSnapshot: StateFlow<AudioInputSnapshot> = container.audioInputManager.snapshot
    val voiceModelStatus: StateFlow<VoiceModelStatus> = container.voiceModelManager.status
    val supertonicModelStatus: StateFlow<VoiceModelStatus> = container.voiceModelManager.supertonicStatus
    val aiAttemptHistory: StateFlow<List<AiAttemptRecord>> = container.aiOrchestrator.attemptHistory
    val voiceDiagnostics: StateFlow<com.example.iaii.voice.VoiceDiagnostics> = container.voiceModelManager.diagnostics
    val activeVoiceEngineLabel: StateFlow<String> = container.speechOutputManager.activeEngineLabel
    val nativeVoices: StateFlow<List<NativeVoiceOption>> = container.speechOutputManager.availableNativeVoices
    val voiceFallbackNotice: StateFlow<String?> = container.speechOutputManager.fallbackNotice
    val isVoiceSpeaking: StateFlow<Boolean> = container.speechOutputManager.isSpeaking

    private val _showVoiceMotorSheet = MutableStateFlow(false)
    val showVoiceMotorSheet: StateFlow<Boolean> = _showVoiceMotorSheet.asStateFlow()

    private val _engineFeedback = MutableStateFlow<String?>(null)
    val engineFeedback: StateFlow<String?> = _engineFeedback.asStateFlow()

    private val _testingEngineId = MutableStateFlow<String?>(null)
    val testingEngineId: StateFlow<String?> = _testingEngineId.asStateFlow()

    private val _testingSingleModelKey = MutableStateFlow<String?>(null)
    val testingSingleModelKey: StateFlow<String?> = _testingSingleModelKey.asStateFlow()

    private val _batchTestProgress = MutableStateFlow<BatchModelTestProgress?>(null)
    val batchTestProgress: StateFlow<BatchModelTestProgress?> = _batchTestProgress.asStateFlow()

    private var batchTestJob: Job? = null

    private val _voiceEngineFeedback = MutableStateFlow<String?>(null)
    val voiceEngineFeedback: StateFlow<String?> = _voiceEngineFeedback.asStateFlow()

    private val _testingVoiceEngine = MutableStateFlow(false)
    val testingVoiceEngine: StateFlow<Boolean> = _testingVoiceEngine.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    private val _discoveredVoiceModels = MutableStateFlow<List<VoiceModelInfo>>(emptyList())
    val discoveredVoiceModels: StateFlow<List<VoiceModelInfo>> = _discoveredVoiceModels.asStateFlow()

    private val _voiceTestProgress = MutableStateFlow<String?>(null)
    val voiceTestProgress: StateFlow<String?> = _voiceTestProgress.asStateFlow()

    private val _voiceKeyMasked = MutableStateFlow(loadVoiceMaskedKey())
    val voiceKeyMasked: StateFlow<String> = _voiceKeyMasked.asStateFlow()

    private val _appSearchQuery = MutableStateFlow("")
    val appSearchQuery: StateFlow<String> = _appSearchQuery.asStateFlow()

    private val _appResolutionNote = MutableStateFlow<String?>(null)
    val appResolutionNote: StateFlow<String?> = _appResolutionNote.asStateFlow()

    private val _customPromptFeedback = MutableStateFlow<String?>(null)
    val customPromptFeedback: StateFlow<String?> = _customPromptFeedback.asStateFlow()

    private val _diagnosticsTick = MutableStateFlow(0)

    val diagnostics: StateFlow<List<DiagnosticItem>> = combine(
        engines,
        installedApps,
        container.commandQueue.state,
        _diagnosticsTick
    ) { engList, appsList, _, _ ->
        container.diagnosticsManager.collectChecks(engList, container.commandQueue, appsList.size)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val deviceInfo: DeviceCompatibilityInfo = container.diagnosticsManager.collectDeviceInfo()

    fun navigateTo(destination: AppDestination) {
        _currentDestination.value = destination
        if (destination == AppDestination.DIAGNOSTICS) {
            refreshDiagnostics()
        }
    }

    fun refreshDiagnostics() {
        _diagnosticsTick.value++
    }

    // --- Voz e comandos ---

    fun startOrCancelVoice() {
        val current = container.commandQueue.state.value
        val voice = voiceEvent.value
        if (container.voiceRecognizerManager.isContinuousSessionActive() ||
            container.voiceRecognizerManager.isSessionActive() ||
            voice is VoiceEvent.Listening ||
            voice is VoiceEvent.Partial
        ) {
            container.voiceRecognizerManager.stop()
            container.executionCoordinator.setListeningState(false)
        } else if (current.name in setOf("PLANNING", "EXECUTING", "VERIFYING", "RECOVERING") &&
            !assistantUi.value.isContinuousLoopActive
        ) {
            container.executionCoordinator.cancelCurrent()
        } else {
            _engineFeedback.value = null
            // Resposta visual imediata ao toque antes de iniciar o serviço de voz.
            container.executionCoordinator.setListeningState(true)
            container.voiceRecognizerManager.startListening(
                languageTag = settings.value.languageTag,
                silenceTimeoutMs = settings.value.voiceSilenceTimeoutMs,
                continuous = settings.value.continuousVoiceMode
            )
        }
    }

    fun finishVoiceManually() {
        container.voiceRecognizerManager.finishManually()
    }

    fun repeatLastVoiceCommand() {
        if (!container.voiceRecognizerManager.repeatLast()) {
            val last = assistantUi.value.lastTranscript.trim()
            if (last.isNotEmpty()) {
                container.executionCoordinator.submitCommand(last)
            }
        }
    }

    fun submitTextCommand(command: String) {
        container.executionCoordinator.submitCommand(command)
    }

    fun emergencyStop() {
        container.voiceRecognizerManager.stop()
        container.executionCoordinator.emergencyStop()
    }

    fun interruptSpeaking() {
        container.executionCoordinator.interruptSpeaking()
    }

    fun selectPendingChoice(option: ChoiceOption) {
        container.executionCoordinator.selectPendingChoiceOption(option)
    }

    fun pauseCurrentTask() {
        container.executionCoordinator.pauseCurrentTask()
    }

    fun resumeCurrentTask() {
        container.executionCoordinator.resumeCurrentTask()
    }

    fun confirmPendingAction() {
        container.executionCoordinator.confirmPendingAction()
    }

    fun denyPendingAction() {
        container.executionCoordinator.denyPendingAction()
    }

    fun cancelMission(missionId: String) {
        container.executionCoordinator.cancelMissionById(missionId)
    }

    // --- Prompt personalizado ---

    fun saveCustomPrompt(promptText: String, enabled: Boolean = true) {
        val trimmed = promptText.trim()
        val effectiveEnabled = enabled && trimmed.isNotEmpty()
        container.preferencesRepository.update {
            it.copy(
                customPrompt = trimmed,
                customPromptEnabled = effectiveEnabled
            )
        }
        _customPromptFeedback.value = if (effectiveEnabled) {
            "Prompt personalizado guardado e aplicado às próximas conversas e tarefas."
        } else if (trimmed.isEmpty()) {
            "Instruções vazias — prompt personalizado desativado."
        } else {
            "Texto guardado (prompt personalizado desativado)."
        }
    }

    fun restoreDefaultCustomPrompt() {
        container.preferencesRepository.update {
            it.copy(
                customPrompt = PromptBuilder.DEFAULT_CUSTOM_PROMPT,
                customPromptEnabled = true
            )
        }
        _customPromptFeedback.value = "Prompt padrão restaurado e ativo."
    }

    fun clearCustomPrompt() {
        container.preferencesRepository.update {
            it.copy(
                customPrompt = "",
                customPromptEnabled = false
            )
        }
        _customPromptFeedback.value = "Instruções personalizadas apagadas."
    }

    fun setCustomPromptEnabled(enabled: Boolean) {
        val hasText = settings.value.customPrompt.isNotBlank()
        val next = enabled && hasText
        container.preferencesRepository.update {
            it.copy(customPromptEnabled = next)
        }
        _customPromptFeedback.value = when {
            enabled && !hasText -> "Escreve primeiro uma instrução ou usa «Restaurar padrão»."
            next -> "Prompt personalizado ativado."
            else -> "Prompt personalizado desativado."
        }
    }

    fun readAccessibleScreenNow(): String {
        val service = IaIiAccessibilityService.instance
            ?: return "O Serviço de Acessibilidade está desativado. Ative-o em Definições."
        val snapshot = service.captureCurrentSnapshot()
            ?: return "Não foi possível obter a estrutura do ecrã atual."
        return PrivacySanitizer.sanitizeSnapshot(snapshot).toCompactTextSummary()
    }

    // --- Motores de IA e catálogo completo ---

    fun setAutoSelectEngine(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(autoSelectEngine = enabled) }
    }

    fun setAutoFallback(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(autoFallbackEnabled = enabled) }
    }

    fun selectManualEngine(engineId: String) {
        container.preferencesRepository.update {
            it.copy(manualEngineId = engineId, autoSelectEngine = false)
        }
    }

    fun toggleEngineEnabled(config: EngineConfig, enabled: Boolean) {
        viewModelScope.launch {
            container.engineRegistry.updateConfig(config.copy(enabled = enabled))
        }
    }

    fun updateEngineModel(config: EngineConfig, model: String) {
        viewModelScope.launch {
            container.engineRegistry.updateConfig(config.copy(selectedModel = model.trim()))
            _engineFeedback.value = "Modelo selecionado para ${config.displayName}: ${model.trim()}."
        }
    }

    fun selectEngineModel(engineId: String, modelId: String) {
        val cfg = engines.value.firstOrNull { it.id == engineId } ?: return
        viewModelScope.launch {
            container.engineRegistry.updateConfig(cfg.copy(selectedModel = modelId.trim()))
            _engineFeedback.value = "Modelo ativo em ${cfg.displayName}: $modelId."
        }
    }

    fun saveEngineApiKey(config: EngineConfig, apiKey: String) {
        viewModelScope.launch {
            container.engineRegistry.saveApiKey(config.id, apiKey)
            val status = if (apiKey.isBlank()) "Sem chave" else "A descobrir modelos..."
            container.engineRegistry.updateConfig(
                config.copy(lastStatus = status, cooldownUntilMs = 0L)
            )
            if (apiKey.isBlank()) {
                _engineFeedback.value = "Chave removida de ${config.displayName}."
                refreshDiagnostics()
            } else {
                _engineFeedback.value = "Chave guardada de forma encriptada para ${config.displayName}. A consultar catálogo..."
                refreshEngineCatalog(config.id)
            }
        }
    }

    fun saveEngineBaseUrl(config: EngineConfig, rawUrl: String) {
        viewModelScope.launch {
            val cleaned = rawUrl.trim().trimEnd('/')
            if (cleaned.isNotEmpty() &&
                config.type == com.example.iaii.engines.EngineType.CLOUDFLARE_WORKERS_AI &&
                com.example.iaii.engines.CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(cleaned) == null
            ) {
                _engineFeedback.value = "URL inválido para Cloudflare Worker. Use um endereço HTTPS público válido (ex.: https://meu-worker.workers.dev)."
                return@launch
            }
            val nextStatus = if (cleaned.isBlank()) "Desligado" else "Configurado (não testado)"
            container.engineRegistry.updateConfig(
                config.copy(baseUrl = cleaned, lastStatus = nextStatus, cooldownUntilMs = 0L)
            )
            if (config.type == com.example.iaii.engines.EngineType.CLOUDFLARE_WORKERS_AI) {
                container.preferencesRepository.update {
                    it.copy(
                        cloudflareWorkerUrl = cleaned,
                        cloudflareConnectionStatus = if (cleaned.isBlank()) "Desligado" else "Não testado"
                    )
                }
            }
            _engineFeedback.value = if (cleaned.isBlank()) {
                "URL do ${config.displayName} limpo (Desligado)."
            } else {
                "URL guardado para ${config.displayName}. Carrega em Testar ligação."
            }
            refreshDiagnostics()
        }
    }

    fun testCloudflareConnection(engineId: String) {
        if (_testingEngineId.value == engineId) return
        viewModelScope.launch {
            _testingEngineId.value = engineId
            val cfg = engines.value.firstOrNull { it.id == engineId }
            if (cfg == null) {
                _testingEngineId.value = null
                return@launch
            }
            val provider = container.engineRegistry.providerFor(cfg.type)
            val optionalToken = container.engineRegistry.getApiKey(engineId)
            val testRes = provider.testConnection(cfg, optionalToken)
            val statusLabel = when {
                testRes.success -> "Ligado"
                testRes.message.startsWith("Erro de autenticação") -> "Erro de autenticação"
                testRes.message.startsWith("Limite atingido") -> "Limite atingido"
                testRes.message.startsWith("Desligado") -> "Desligado"
                else -> "Serviço indisponível"
            }
            container.engineRegistry.updateConfig(
                cfg.copy(
                    lastStatus = statusLabel,
                    lastLatencyMs = testRes.latencyMs,
                    lastCheckedMs = System.currentTimeMillis()
                )
            )
            container.preferencesRepository.update {
                it.copy(
                    cloudflareWorkerUrl = cfg.baseUrl,
                    cloudflareConnectionStatus = statusLabel
                )
            }
            if (testRes.success && testRes.discoveredModels.isNotEmpty()) {
                container.aiOrchestrator.refreshCatalog(engineId)
            }
            _engineFeedback.value = testRes.message
            _testingEngineId.value = null
            refreshDiagnostics()
        }
    }

    fun getCommandCorrectionCount(): Int = container.preferencesRepository.getAllCommandCorrections().size

    fun clearCommandCorrections(): Boolean {
        val cleared = container.preferencesRepository.clearCommandCorrections()
        _engineFeedback.value = if (cleared) {
            "Memória de correções de comandos apagada."
        } else {
            "Não foi possível apagar a memória de correções."
        }
        return cleared
    }

    fun refreshEngineCatalog(engineId: String) {
        if (_testingEngineId.value == engineId) return
        viewModelScope.launch {
            _testingEngineId.value = engineId
            val result: EngineTestResult = container.aiOrchestrator.refreshCatalog(engineId)
            if (engineId == com.example.iaii.engines.CloudflareWorkerEngine.ENGINE_ID) {
                val statusLabel = when {
                    result.success -> "Ligado"
                    result.message.startsWith("Erro de autenticação") -> "Erro de autenticação"
                    result.message.startsWith("Limite atingido") -> "Limite atingido"
                    result.message.contains("URL") -> "Desligado"
                    else -> "Serviço indisponível"
                }
                container.preferencesRepository.update { it.copy(cloudflareConnectionStatus = statusLabel) }
            }
            _engineFeedback.value = result.message
            _testingEngineId.value = null
            refreshDiagnostics()
        }
    }

    fun testEngine(engineId: String) {
        refreshEngineCatalog(engineId)
    }

    fun testSingleModel(engineId: String, modelId: String) {
        val key = "$engineId::$modelId"
        viewModelScope.launch {
            _testingSingleModelKey.value = key
            val result = container.aiOrchestrator.testSingleModel(engineId, modelId)
            _engineFeedback.value = "${modelId.substringAfterLast('/')}: ${result.status.labelPt} (${result.latencyMs}ms) — ${result.message}"
            _testingSingleModelKey.value = null
            refreshDiagnostics()
        }
    }

    fun testAllModels(engineId: String) {
        batchTestJob?.cancel()
        batchTestJob = viewModelScope.launch {
            try {
                _batchTestProgress.value = BatchModelTestProgress(engineId, 0, 0, "A preparar...")
                val summary = container.aiOrchestrator.testAllModels(engineId) { tested, total, currentModel ->
                    _batchTestProgress.value = BatchModelTestProgress(engineId, tested, total, currentModel)
                }
                _engineFeedback.value = summary
                refreshDiagnostics()
            } catch (_: CancellationException) {
                _engineFeedback.value = "Teste em lote interrompido pelo utilizador."
            } finally {
                _batchTestProgress.value = null
            }
        }
    }

    fun cancelBatchModelTest() {
        batchTestJob?.cancel()
        batchTestJob = null
        _batchTestProgress.value = null
    }

    fun addCustomEngine(name: String, baseUrl: String, model: String, apiKey: String) {
        viewModelScope.launch {
            if (!baseUrl.trim().startsWith("https://")) {
                _engineFeedback.value = "O URL base do motor personalizado deve começar com https://."
                return@launch
            }
            val created = container.engineRegistry.addCustomEngine(name, baseUrl, model, apiKey)
            _engineFeedback.value = "Motor personalizado adicionado."
            if (apiKey.isNotBlank()) {
                refreshEngineCatalog(created.id)
            }
            refreshDiagnostics()
        }
    }

    fun deleteCustomEngine(engineId: String) {
        viewModelScope.launch {
            container.engineRegistry.deleteCustomEngine(engineId)
            _engineFeedback.value = "Motor personalizado removido."
            refreshDiagnostics()
        }
    }

    fun clearEngineFeedback() {
        _engineFeedback.value = null
    }

    // --- Motores de Voz opcionais ---

    fun saveVoiceEngineConfig(
        providerId: String,
        baseUrl: String,
        model: String,
        voiceId: String,
        enabled: Boolean,
        newApiKey: String?
    ) {
        val preset = VoiceProviderPreset.fromId(providerId)
        val cleanUrl = baseUrl.trim().ifBlank { preset.defaultBaseUrl }
        if (preset.requiresApiKey && cleanUrl.isNotBlank() && !cleanUrl.startsWith("https://")) {
            _voiceEngineFeedback.value = "O URL do motor de voz deve começar com https://."
            return
        }
        container.preferencesRepository.update {
            it.copy(
                voiceEngineProvider = preset.id,
                voiceEngineBaseUrl = cleanUrl,
                voiceEngineModel = model.trim().ifBlank { preset.defaultModel },
                voiceEngineVoiceId = voiceId.trim().ifBlank { preset.defaultVoiceId },
                voiceEngineEnabled = enabled
            )
        }
        if (newApiKey != null) {
            if (newApiKey.isBlank()) {
                container.secureKeyRepository.removeApiKey(VoiceApiTester.VOICE_API_KEY_SLOT)
            } else {
                container.secureKeyRepository.saveApiKey(VoiceApiTester.VOICE_API_KEY_SLOT, newApiKey.trim())
            }
            _voiceKeyMasked.value = loadVoiceMaskedKey()
        }
        _voiceEngineFeedback.value = if (enabled) {
            "Configuração do motor de voz (${preset.displayName}) guardada."
        } else {
            "Motor de voz opcional desativado. A usar voz nativa Android."
        }
    }

    fun testVoiceApiConnection(
        providerId: String,
        baseUrl: String,
        model: String,
        typedApiKey: String
    ) {
        viewModelScope.launch {
            _testingVoiceEngine.value = true
            val preset = VoiceProviderPreset.fromId(providerId)
            val keyToUse = typedApiKey.trim().ifBlank {
                container.secureKeyRepository.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT)
            }
            when (val res = VoiceApiTester.testConnection(preset, baseUrl, keyToUse, model)) {
                is VoiceConnectionResult.Ok -> {
                    _availableVoices.value = res.voices
                    if (res.models.isNotEmpty()) {
                        _discoveredVoiceModels.value = res.models
                    }
                    if (res.voices.isNotEmpty() && settings.value.voiceEngineVoiceId.isBlank()) {
                        container.preferencesRepository.update {
                            it.copy(voiceEngineVoiceId = res.voices.first().id)
                        }
                    }
                    _voiceEngineFeedback.value = if (res.latencyMs > 0) {
                        "${res.message} (${res.latencyMs}ms)"
                    } else {
                        res.message
                    }
                }
                is VoiceConnectionResult.Error -> {
                    _availableVoices.value = emptyList()
                    _voiceEngineFeedback.value = res.message
                }
            }
            _testingVoiceEngine.value = false
        }
    }

    fun testAllVoiceModels(
        providerId: String,
        baseUrl: String,
        typedApiKey: String
    ) {
        if (_testingVoiceEngine.value) return
        viewModelScope.launch {
            _testingVoiceEngine.value = true
            _voiceTestProgress.value = "A iniciar descoberta e testes..."
            val preset = VoiceProviderPreset.fromId(providerId)
            val keyToUse = typedApiKey.trim().ifBlank {
                container.secureKeyRepository.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT)
            }
            val result = VoiceApiTester.discoverAndTestAllModels(
                preset = preset,
                baseUrl = baseUrl,
                apiKey = keyToUse
            ) { tested, total, currentModel ->
                _voiceTestProgress.value = if (total > 0) {
                    "A testar ($tested/$total): $currentModel"
                } else {
                    currentModel
                }
            }
            _discoveredVoiceModels.value = result.models
            if (result.voices.isNotEmpty()) {
                _availableVoices.value = result.voices
            }
            val bestTts = result.models.firstOrNull {
                it.status == VoiceModelTestStatus.OK && it.supportsAudioTts
            } ?: result.models.firstOrNull { it.supportsAudioTts }
            if (result.fatalError == null) {
                val workingTtsIds = result.models
                    .filter { it.status == VoiceModelTestStatus.OK && it.supportsAudioTts }
                    .map { it.id }
                container.preferencesRepository.update { current ->
                    val shouldUpdateModel = bestTts != null && (
                        current.voiceEngineProvider != preset.id ||
                            current.voiceEngineModel.isBlank() ||
                            result.models.none { it.id.equals(current.voiceEngineModel, ignoreCase = true) && it.status == VoiceModelTestStatus.OK }
                        )
                    current.copy(
                        voiceEngineProvider = preset.id,
                        voiceEngineBaseUrl = baseUrl.trim().ifBlank { preset.defaultBaseUrl },
                        voiceEngineModel = if (shouldUpdateModel && bestTts != null) bestTts.id else current.voiceEngineModel,
                        voiceEngineVoiceId = current.voiceEngineVoiceId.ifBlank {
                            result.voices.firstOrNull()?.id ?: preset.defaultVoiceId
                        },
                        voiceWorkingModelsCsv = workingTtsIds.joinToString(",")
                    )
                }
                if (typedApiKey.isNotBlank()) {
                    container.secureKeyRepository.saveApiKey(VoiceApiTester.VOICE_API_KEY_SLOT, typedApiKey.trim())
                    _voiceKeyMasked.value = loadVoiceMaskedKey()
                }
            }
            _voiceEngineFeedback.value = result.summary
            _voiceTestProgress.value = null
            _testingVoiceEngine.value = false
        }
    }

    fun previewVoiceEngine(
        providerId: String,
        baseUrl: String,
        model: String,
        voiceId: String,
        typedApiKey: String
    ) {
        viewModelScope.launch {
            _testingVoiceEngine.value = true
            val preset = VoiceProviderPreset.fromId(providerId)
            val keyToUse = typedApiKey.trim().ifBlank {
                container.secureKeyRepository.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT)
            }
            val msg = container.speechOutputManager.previewExternalVoice(
                preset = preset,
                baseUrl = baseUrl,
                apiKey = keyToUse,
                model = model,
                voiceId = voiceId
            )
            _voiceEngineFeedback.value = msg
            _testingVoiceEngine.value = false
        }
    }

    private fun loadVoiceMaskedKey(): String {
        return if (container.secureKeyRepository.hasApiKey(VoiceApiTester.VOICE_API_KEY_SLOT)) {
            container.secureKeyRepository.getMaskedKey(VoiceApiTester.VOICE_API_KEY_SLOT)
        } else {
            ""
        }
    }

    // --- Aplicações ---

    fun updateAppSearch(query: String) {
        _appSearchQuery.value = query
        if (query.isBlank()) {
            _appResolutionNote.value = null
            return
        }
        val match = AppFuzzyMatcher.resolve(query, installedApps.value)
        _appResolutionNote.value = when (match) {
            is AppMatchResult.Exact -> "Correspondência exata: ${match.app.label}"
            is AppMatchResult.Ambiguous -> "Ambíguo (${match.candidates.size}): ${match.candidates.joinToString(", ") { it.label }}"
            AppMatchResult.NotFound -> "Nenhuma aplicação encontrada para \"$query\"."
        }
    }

    fun refreshAppsIndex() {
        viewModelScope.launch {
            val count = container.appDiscoveryManager.refreshIndex()
            _appResolutionNote.value = "Índice atualizado: $count aplicações encontradas."
            refreshDiagnostics()
        }
    }

    fun launchApp(packageName: String) {
        val ok = container.appDiscoveryManager.launchApp(packageName)
        if (!ok) {
            _appResolutionNote.value = "Não foi possível abrir o pacote $packageName."
        }
    }

    // --- Diagnóstico e Definições ---

    fun clearErrorLogs() {
        viewModelScope.launch {
            container.database.errorLogDao().clear()
        }
    }

    fun clearCommandLogs() {
        viewModelScope.launch {
            container.database.commandLogDao().clear()
        }
    }

    fun updateFloatingPosition(position: FloatingButtonPosition) {
        container.preferencesRepository.saveFloatingCoordinates(-1, -1)
        container.preferencesRepository.update { it.copy(floatingPosition = position) }
    }

    fun resetFloatingPosition() {
        container.preferencesRepository.saveFloatingCoordinates(-1, -1)
        container.preferencesRepository.update { it.copy(floatingPosition = FloatingButtonPosition.MIDDLE_RIGHT) }
    }

    fun setFloatingEnabled(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(floatingEnabled = enabled) }
    }

    fun setTtsEnabled(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(ttsEnabled = enabled) }
    }

    fun setAllowAndroidTtsFallback(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(allowAndroidTtsFallback = enabled) }
    }

    fun setAllowScreenCaptureOcr(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(allowScreenCaptureOcr = enabled) }
    }

    fun setContinuousVoiceMode(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(continuousVoiceMode = enabled) }
        if (!enabled) {
            container.voiceRecognizerManager.stop()
        }
    }

    fun setRequireConfirmation(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(requireConfirmationForSensitive = enabled) }
    }

    fun setAutonomousMode(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(autonomousMode = enabled) }
    }

    fun setVoiceSilenceTimeoutMs(timeoutMs: Long) {
        container.preferencesRepository.update {
            it.copy(voiceSilenceTimeoutMs = timeoutMs.coerceIn(1000L, 6000L))
        }
    }

    fun setMaxNavigationSteps(steps: Int) {
        container.preferencesRepository.update { it.copy(maxNavigationSteps = steps.coerceIn(2, 20)) }
    }

    fun setLanguageTag(tag: String) {
        container.preferencesRepository.update { it.copy(languageTag = tag) }
    }

    // --- Motor de Voz (Neural offline / Masculino nativo / API externa) ---

    fun openVoiceMotor() {
        // Abre imediatamente sem bloquear a thread principal (evita ANR no Itel A50)
        _showVoiceMotorSheet.value = true
        container.voiceModelManager.refreshStatusAsync(VoiceModelCatalog.defaultModel)
        container.voiceModelManager.refreshStatusAsync(VoiceModelCatalog.supertonicModel)
        container.speechOutputManager.loadNativeVoicesAsync()
    }

    fun closeVoiceMotor() {
        _showVoiceMotorSheet.value = false
    }

    fun setVoicePreferredMode(mode: String) {
        container.preferencesRepository.update {
            it.copy(
                voicePreferredMode = mode,
                voiceEngineEnabled = if (mode == "external_api") true else it.voiceEngineEnabled
            )
        }
    }

    fun setVoiceSpeechRate(rate: Float) {
        container.preferencesRepository.update {
            it.copy(voiceSpeechRate = rate.coerceIn(0.6f, 1.6f))
        }
    }

    fun setVoicePitch(pitch: Float) {
        container.preferencesRepository.update {
            it.copy(voicePitch = pitch.coerceIn(0.6f, 1.4f))
        }
    }

    fun setVoiceSelectedNativeName(name: String) {
        container.preferencesRepository.update {
            it.copy(voiceSelectedNativeName = name)
        }
    }

    fun testVoiceMotorPhrase(phrase: String) {
        container.speechOutputManager.speakTestPhrase(phrase)
    }

    fun stopVoicePlayback() {
        container.speechOutputManager.stop()
    }

    fun restoreDefaultVoiceMotor() {
        container.speechOutputManager.restoreDefaultVoiceSettings()
    }

    fun startVoiceModelDownload() {
        container.voiceModelManager.startDownload()
    }

    fun verifyVoiceModel() {
        container.voiceModelManager.verifyModelAsync()
    }

    fun repairVoiceModel() {
        container.voiceModelManager.repairModelAsync()
    }

    fun cancelVoiceModelDownload() {
        container.voiceModelManager.cancelDownload()
    }

    fun deleteVoiceModel() {
        viewModelScope.launch {
            container.voiceModelManager.deleteModel(VoiceModelCatalog.defaultModel)
        }
    }

    fun setVoiceNeuralModelId(modelId: String) {
        val valid = VoiceModelCatalog.findById(modelId)?.id ?: VoiceModelCatalog.TUGAO_MODEL_ID
        container.preferencesRepository.update {
            it.copy(
                voicePreferredMode = "neural_offline",
                voiceNeuralModelId = valid
            )
        }
    }

    fun setVoiceSupertonicSpeakerId(speakerId: Int) {
        container.preferencesRepository.update {
            it.copy(voiceSupertonicSpeakerId = speakerId.coerceIn(5, 9))
        }
    }

    fun previewNeuralVoice(modelId: String, speakerId: Int) {
        container.speechOutputManager.previewVoiceStyle(
            modelId = modelId,
            supertonicSpeakerId = speakerId.coerceIn(5, 9)
        )
    }

    fun startSupertonicDownload() {
        container.voiceModelManager.startDownload(VoiceModelCatalog.supertonicModel)
    }

    fun verifySupertonicModel() {
        container.voiceModelManager.verifyModelAsync(VoiceModelCatalog.supertonicModel)
    }

    fun repairSupertonicModel() {
        container.voiceModelManager.repairModelAsync(VoiceModelCatalog.supertonicModel)
    }

    fun deleteSupertonicModel() {
        viewModelScope.launch {
            container.voiceModelManager.deleteModel(VoiceModelCatalog.supertonicModel)
        }
    }

    fun clearNavigationMemory() {
        viewModelScope.launch {
            container.navigationMemoryManager.clearAll()
        }
    }

    // --- Microfones externos / Entrada de áudio ---

    fun refreshAudioInputs() {
        container.audioInputManager.refreshDevices(settings.value.preferredAudioInputId)
    }

    fun selectAudioInput(deviceId: Int) {
        container.preferencesRepository.update { it.copy(preferredAudioInputId = deviceId) }
        container.audioInputManager.setPreferredDevice(deviceId)
    }

    // --- Preferência de música & Memória de falhas ---

    fun setPreferredMusicSource(source: String) {
        container.preferencesRepository.update { it.copy(preferredMusicSource = source) }
    }

    fun clearFailureMemory() {
        viewModelScope.launch {
            container.failureMemoryManager.clearAll()
        }
    }

    fun isAccessibilityEnabled(): Boolean = container.diagnosticsManager.isAccessibilityEnabled()
    fun isOverlayGranted(): Boolean = container.diagnosticsManager.isOverlayGranted()
    fun isMicrophoneGranted(): Boolean = container.diagnosticsManager.isMicrophoneGranted()
    fun isNotificationGranted(): Boolean = container.diagnosticsManager.isNotificationPermissionGranted()
    fun isAudioReadGranted(): Boolean = container.musicControlManager.hasAudioReadPermission()
    fun requiredAudioReadPermission(): String = container.musicControlManager.requiredAudioPermission()

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(container) as T
        }
    }
}
