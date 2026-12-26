package com.example.iaii

import android.app.Application
import android.content.Context
import com.example.iaii.accessibility.CaptureScreenshotOutcome
import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.accessibility.ScreenVisionReader
import com.example.iaii.accessibility.VisionReadResult
import com.example.iaii.ai.AiOrchestrator
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.diagnostics.DiagnosticsManager
import com.example.iaii.engines.EngineRegistry
import com.example.iaii.engines.EngineType
import com.example.iaii.execution.CommandQueue
import com.example.iaii.execution.ExecutionCoordinator
import com.example.iaii.execution.FailureMemoryManager
import com.example.iaii.media.MusicControlManager
import com.example.iaii.navigation.NavigationMemoryManager
import com.example.iaii.storage.IaIiDatabase
import com.example.iaii.storage.PreferencesRepository
import com.example.iaii.storage.SecureKeyRepository
import com.example.iaii.voice.AudioInputManager
import com.example.iaii.voice.PiperSherpaEngine
import com.example.iaii.voice.SpeechOutputManager
import com.example.iaii.voice.VoiceEvent
import com.example.iaii.voice.VoiceModelManager
import com.example.iaii.voice.VoiceRecognizerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val database: IaIiDatabase = IaIiDatabase.getInstance(appContext)
    val secureKeyRepository = SecureKeyRepository(appContext)
    val preferencesRepository = PreferencesRepository(appContext)
    val engineRegistry = EngineRegistry(
        dao = database.engineConfigDao(),
        keyRepository = secureKeyRepository,
        modelCatalogDao = database.modelCatalogDao()
    )
    val appDiscoveryManager = AppDiscoveryManager(appContext, database.appIndexDao())
    val diagnosticsManager = DiagnosticsManager(appContext)
    val commandQueue = CommandQueue()
    val failureMemoryManager = FailureMemoryManager(database.failureMemoryDao())
    val navigationMemoryManager = NavigationMemoryManager(database.navigationMemoryDao())
    val musicControlManager = MusicControlManager(appContext)
    val audioInputManager = AudioInputManager(appContext)
    val piperSherpaEngine = PiperSherpaEngine(appContext)
    val voiceModelManager = VoiceModelManager(appContext, piperSherpaEngine)
    val speechOutputManager = SpeechOutputManager(
        context = appContext,
        preferencesRepository = preferencesRepository,
        secureKeyRepository = secureKeyRepository,
        piperEngine = piperSherpaEngine,
        voiceModelManager = voiceModelManager
    )

    val aiOrchestrator = AiOrchestrator(
        engineRegistry = engineRegistry,
        preferencesRepository = preferencesRepository,
        errorLogDao = database.errorLogDao()
    )

    val voiceRecognizerManager: VoiceRecognizerManager = VoiceRecognizerManager(appContext) { transcript ->
        executionCoordinator.submitCommand(transcript)
    }

    val executionCoordinator: ExecutionCoordinator = ExecutionCoordinator(
        aiRepository = aiOrchestrator,
        appDiscoveryManager = appDiscoveryManager,
        preferencesRepository = preferencesRepository,
        commandQueue = commandQueue,
        commandLogDao = database.commandLogDao(),
        errorLogDao = database.errorLogDao(),
        speechOutputManager = speechOutputManager,
        onCommandLifecycleStarted = {
            voiceRecognizerManager.notifyCommandStarted()
        },
        onCommandLifecycleFinished = {
            voiceRecognizerManager.notifyCommandFinished()
        },
        onStopListeningRequested = {
            voiceRecognizerManager.stop()
        },
        visionFallbackReader = {
            if (!preferencesRepository.settings.value.allowScreenCaptureOcr) {
                null
            } else {
                val service = IaIiAccessibilityService.instance
                if (service == null) {
                    null
                } else {
                    when (val shot = service.captureAuthorizedScreenshotJpegBase64()) {
                        is CaptureScreenshotOutcome.Error -> shot.reason
                        is CaptureScreenshotOutcome.Success -> {
                            val candidates = engineRegistry.getAllConfigs()
                                .filter { it.enabled && it.hasApiKey }
                                .sortedWith(
                                    compareByDescending<com.example.iaii.engines.EngineConfig> { it.type == EngineType.GOOGLE_GEMINI }
                                        .thenBy { it.priority }
                                )
                            val chosen = candidates.firstOrNull()
                            val apiKey = chosen?.let { secureKeyRepository.getApiKey(it.id) }.orEmpty()
                            when (val vr = ScreenVisionReader.readScreenshotWithEngine(shot.jpegBase64, chosen, apiKey)) {
                                is VisionReadResult.Success -> vr.textSummary
                                is VisionReadResult.Unavailable -> vr.reason
                                is VisionReadResult.Error -> vr.reason
                            }
                        }
                    }
                }
            }
        },
        failureMemoryManager = failureMemoryManager,
        musicControlManager = musicControlManager,
        navigationMemoryManager = navigationMemoryManager
    )

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        audioInputManager.startMonitoring()
        val savedAudioId = preferencesRepository.settings.value.preferredAudioInputId
        if (savedAudioId != -1) {
            audioInputManager.setPreferredDevice(savedAudioId)
        }

        // Evita eco do próprio assistente: pausa a escuta contínua durante a fala TTS,
        // regista o texto falado para filtrar auto-reconhecimento e retoma ao concluir.
        speechOutputManager.onSpeakingChanged = { speaking, utteranceText ->
            executionCoordinator.setSpeakingState(speaking)
            if (speaking) {
                if (utteranceText.isNotBlank()) {
                    voiceRecognizerManager.recordSpokenReply(utteranceText)
                }
                voiceRecognizerManager.pauseForSpeaking()
            } else {
                voiceRecognizerManager.resumeAfterSpeaking(delayMs = 550L)
            }
        }
        // Sem fallback silencioso: erros de voz natural externa aparecem claramente na UI.
        speechOutputManager.onSpeechError = { err ->
            executionCoordinator.setVoiceNotice(err)
        }

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            engineRegistry.ensureDefaultsSeeded()
            appDiscoveryManager.refreshIndex()
        }

        appScope.launch {
            voiceRecognizerManager.state.collect { event ->
                when (event) {
                    is VoiceEvent.Listening ->
                        executionCoordinator.setListeningState(true)
                    is VoiceEvent.Partial ->
                        executionCoordinator.setListeningState(true, event.text)
                    is VoiceEvent.Error ->
                        executionCoordinator.setVoiceError(event.message)
                    VoiceEvent.Idle,
                    is VoiceEvent.Final -> Unit
                }
            }
        }
    }
}

class IaIiApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }

    override fun onTerminate() {
        container.audioInputManager.stopMonitoring()
        container.musicControlManager.shutdown()
        container.voiceModelManager.cancelDownload()
        container.speechOutputManager.shutdown()
        container.voiceRecognizerManager.stop()
        super.onTerminate()
    }
}
