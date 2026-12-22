package com.example.iaii

import android.app.Application
import android.content.Context
import com.example.iaii.ai.AiOrchestrator
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.diagnostics.DiagnosticsManager
import com.example.iaii.engines.EngineRegistry
import com.example.iaii.execution.CommandQueue
import com.example.iaii.execution.ExecutionCoordinator
import com.example.iaii.storage.IaIiDatabase
import com.example.iaii.storage.PreferencesRepository
import com.example.iaii.storage.SecureKeyRepository
import com.example.iaii.voice.SpeechOutputManager
import com.example.iaii.voice.VoiceEvent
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
    val speechOutputManager = SpeechOutputManager(appContext)

    val aiOrchestrator = AiOrchestrator(
        engineRegistry = engineRegistry,
        preferencesRepository = preferencesRepository,
        errorLogDao = database.errorLogDao()
    )

    val executionCoordinator = ExecutionCoordinator(
        aiRepository = aiOrchestrator,
        appDiscoveryManager = appDiscoveryManager,
        preferencesRepository = preferencesRepository,
        commandQueue = commandQueue,
        commandLogDao = database.commandLogDao(),
        errorLogDao = database.errorLogDao(),
        speechOutputManager = speechOutputManager
    )

    val voiceRecognizerManager = VoiceRecognizerManager(appContext) { transcript ->
        executionCoordinator.submitCommand(transcript)
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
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
        container.speechOutputManager.shutdown()
        container.voiceRecognizerManager.stop()
        super.onTerminate()
    }
}
