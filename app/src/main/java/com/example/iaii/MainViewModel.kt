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
import com.example.iaii.execution.AssistantSnapshotUi
import com.example.iaii.settings.FloatingButtonPosition
import com.example.iaii.settings.FloatingOverlayService
import com.example.iaii.storage.CommandLogEntity
import com.example.iaii.storage.ErrorLogEntity
import com.example.iaii.storage.UserSettings
import com.example.iaii.voice.VoiceEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AppDestination(val route: String) {
    ASSISTANT("assistant"),
    ENGINES("engines"),
    APPS("apps"),
    DIAGNOSTICS("diagnostics"),
    SETTINGS("settings")
}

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

    val installedApps: StateFlow<List<InstalledApp>> = container.appDiscoveryManager.observeApps()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val commandLogs: StateFlow<List<CommandLogEntity>> = container.database.commandLogDao()
        .observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val errorLogs: StateFlow<List<ErrorLogEntity>> = container.database.errorLogDao()
        .observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _engineFeedback = MutableStateFlow<String?>(null)
    val engineFeedback: StateFlow<String?> = _engineFeedback.asStateFlow()

    private val _testingEngineId = MutableStateFlow<String?>(null)
    val testingEngineId: StateFlow<String?> = _testingEngineId.asStateFlow()

    private val _appSearchQuery = MutableStateFlow("")
    val appSearchQuery: StateFlow<String> = _appSearchQuery.asStateFlow()

    private val _appResolutionNote = MutableStateFlow<String?>(null)
    val appResolutionNote: StateFlow<String?> = _appResolutionNote.asStateFlow()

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

    fun startOrCancelVoice() {
        val current = container.commandQueue.state.value
        val voice = voiceEvent.value
        if (voice is VoiceEvent.Listening || voice is VoiceEvent.Partial) {
            container.voiceRecognizerManager.stop()
            container.executionCoordinator.setListeningState(false)
        } else if (current.name in setOf("PLANNING", "EXECUTING", "VERIFYING", "RECOVERING")) {
            container.executionCoordinator.cancelCurrent()
        } else {
            _engineFeedback.value = null
            container.voiceRecognizerManager.startListening(settings.value.languageTag)
        }
    }

    fun submitTextCommand(command: String) {
        container.executionCoordinator.submitCommand(command)
    }

    fun emergencyStop() {
        container.voiceRecognizerManager.stop()
        container.executionCoordinator.emergencyStop()
    }

    fun confirmPendingAction() {
        container.executionCoordinator.confirmPendingAction()
    }

    fun denyPendingAction() {
        container.executionCoordinator.denyPendingAction()
    }

    fun readAccessibleScreenNow(): String {
        val service = IaIiAccessibilityService.instance
            ?: return "O Serviço de Acessibilidade está desativado. Ative-o em Definições."
        val snapshot = service.captureCurrentSnapshot()
            ?: return "Não foi possível obter a estrutura do ecrã atual."
        return PrivacySanitizer.sanitizeSnapshot(snapshot).toCompactTextSummary()
    }

    // --- Motores de IA ---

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
            _engineFeedback.value = "Modelo atualizado para ${config.displayName}."
        }
    }

    fun saveEngineApiKey(config: EngineConfig, apiKey: String) {
        viewModelScope.launch {
            container.engineRegistry.saveApiKey(config.id, apiKey)
            val status = if (apiKey.isBlank()) "Sem chave" else "Não testado"
            container.engineRegistry.updateConfig(
                config.copy(lastStatus = status, cooldownUntilMs = 0L)
            )
            _engineFeedback.value = if (apiKey.isBlank()) {
                "Chave removida de ${config.displayName}."
            } else {
                "Chave guardada de forma encriptada para ${config.displayName}."
            }
            refreshDiagnostics()
        }
    }

    fun testEngine(engineId: String) {
        viewModelScope.launch {
            _testingEngineId.value = engineId
            val result: EngineTestResult = container.aiOrchestrator.testEngine(engineId)
            _engineFeedback.value = result.message
            _testingEngineId.value = null
            refreshDiagnostics()
        }
    }

    fun addCustomEngine(name: String, baseUrl: String, model: String, apiKey: String) {
        viewModelScope.launch {
            if (!baseUrl.trim().startsWith("https://")) {
                _engineFeedback.value = "O URL base do motor personalizado deve começar com https://."
                return@launch
            }
            container.engineRegistry.addCustomEngine(name, baseUrl, model, apiKey)
            _engineFeedback.value = "Motor personalizado adicionado."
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
        container.preferencesRepository.update { it.copy(floatingPosition = position) }
    }

    fun setFloatingEnabled(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(floatingEnabled = enabled) }
    }

    fun setTtsEnabled(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(ttsEnabled = enabled) }
    }

    fun setRequireConfirmation(enabled: Boolean) {
        container.preferencesRepository.update { it.copy(requireConfirmationForSensitive = enabled) }
    }

    fun setMaxNavigationSteps(steps: Int) {
        container.preferencesRepository.update { it.copy(maxNavigationSteps = steps.coerceIn(2, 20)) }
    }

    fun setLanguageTag(tag: String) {
        container.preferencesRepository.update { it.copy(languageTag = tag) }
    }

    fun isAccessibilityEnabled(): Boolean = container.diagnosticsManager.isAccessibilityEnabled()
    fun isOverlayGranted(): Boolean = container.diagnosticsManager.isOverlayGranted()
    fun isMicrophoneGranted(): Boolean = container.diagnosticsManager.isMicrophoneGranted()
    fun isNotificationGranted(): Boolean = container.diagnosticsManager.isNotificationPermissionGranted()

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(container) as T
        }
    }
}
