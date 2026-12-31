package com.example.iaii.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.iaii.AppDestination
import com.example.iaii.MainViewModel
import com.example.iaii.engines.CloudflareWorkerEngine
import com.example.iaii.engines.EngineType

private data class NavTab(
    val destination: AppDestination,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

private val navTabs = listOf(
    NavTab(AppDestination.ASSISTANT, R.string.nav_assistant, Icons.Filled.GraphicEq, Icons.Outlined.GraphicEq),
    NavTab(AppDestination.PROMPT, R.string.nav_prompt, Icons.Filled.EditNote, Icons.Outlined.EditNote),
    NavTab(AppDestination.ENGINES, R.string.nav_engines, Icons.Filled.Hub, Icons.Outlined.Hub),
    NavTab(AppDestination.APPS, R.string.nav_apps, Icons.Filled.Apps, Icons.Outlined.Apps),
    NavTab(AppDestination.DIAGNOSTICS, R.string.nav_diagnostics, Icons.Filled.MonitorHeart, Icons.Outlined.MonitorHeart),
    NavTab(AppDestination.SETTINGS, R.string.nav_settings, Icons.Filled.Tune, Icons.Outlined.Tune)
)

@Composable
fun IaIiApp(
    viewModel: MainViewModel,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestAudioPermission: () -> Unit = {},
    onOpenBatterySettings: () -> Unit,
    onToggleOverlayService: (Boolean) -> Unit
) {
    val destination by viewModel.currentDestination.collectAsStateWithLifecycle()
    val assistantUi by viewModel.assistantUi.collectAsStateWithLifecycle()
    val engines by viewModel.engines.collectAsStateWithLifecycle()
    val modelCatalog by viewModel.modelCatalog.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val apps by viewModel.installedApps.collectAsStateWithLifecycle()
    val commandLogs by viewModel.commandLogs.collectAsStateWithLifecycle()
    val errorLogs by viewModel.errorLogs.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnostics.collectAsStateWithLifecycle()
    val overlayRunning by viewModel.overlayRunning.collectAsStateWithLifecycle()
    val accessibilityConnected by viewModel.accessibilityConnected.collectAsStateWithLifecycle()
    val engineFeedback by viewModel.engineFeedback.collectAsStateWithLifecycle()
    val testingEngineId by viewModel.testingEngineId.collectAsStateWithLifecycle()
    val testingSingleModelKey by viewModel.testingSingleModelKey.collectAsStateWithLifecycle()
    val batchTestProgress by viewModel.batchTestProgress.collectAsStateWithLifecycle()
    val voiceKeyMasked by viewModel.voiceKeyMasked.collectAsStateWithLifecycle()
    val availableVoices by viewModel.availableVoices.collectAsStateWithLifecycle()
    val discoveredVoiceModels by viewModel.discoveredVoiceModels.collectAsStateWithLifecycle()
    val voiceTestProgress by viewModel.voiceTestProgress.collectAsStateWithLifecycle()
    val testingVoiceEngine by viewModel.testingVoiceEngine.collectAsStateWithLifecycle()
    val voiceEngineFeedback by viewModel.voiceEngineFeedback.collectAsStateWithLifecycle()
    val appSearchQuery by viewModel.appSearchQuery.collectAsStateWithLifecycle()
    val appResolutionNote by viewModel.appResolutionNote.collectAsStateWithLifecycle()
    val customPromptFeedback by viewModel.customPromptFeedback.collectAsStateWithLifecycle()
    val failureMemories by viewModel.failureMemories.collectAsStateWithLifecycle()
    val audioInputSnapshot by viewModel.audioInputSnapshot.collectAsStateWithLifecycle()
    val voiceModelStatus by viewModel.voiceModelStatus.collectAsStateWithLifecycle()
    val supertonicModelStatus by viewModel.supertonicModelStatus.collectAsStateWithLifecycle()
    val aiAttemptHistory by viewModel.aiAttemptHistory.collectAsStateWithLifecycle()
    val voiceDiagnostics by viewModel.voiceDiagnostics.collectAsStateWithLifecycle()
    val activeVoiceEngineLabel by viewModel.activeVoiceEngineLabel.collectAsStateWithLifecycle()
    val nativeVoices by viewModel.nativeVoices.collectAsStateWithLifecycle()
    val voiceFallbackNotice by viewModel.voiceFallbackNotice.collectAsStateWithLifecycle()
    val isVoiceSpeaking by viewModel.isVoiceSpeaking.collectAsStateWithLifecycle()
    val showVoiceMotorSheet by viewModel.showVoiceMotorSheet.collectAsStateWithLifecycle()

    var correctionRefreshTick by remember { mutableIntStateOf(0) }
    val commandCorrectionCount = remember(correctionRefreshTick, destination) {
        viewModel.getCommandCorrectionCount()
    }
    val hasRealEngineConfigured = engines.any { eng ->
        eng.enabled && (
            eng.hasApiKey ||
                (eng.type == EngineType.CLOUDFLARE_WORKERS_AI &&
                    CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(eng.baseUrl) != null)
            )
    }
    val activeEngineBadge = assistantUi.activeEngineLabel.ifBlank {
        val chosen = if (!settings.autoSelectEngine && settings.manualEngineId.isNotBlank()) {
            engines.firstOrNull { it.id == settings.manualEngineId && it.enabled }
        } else {
            engines.firstOrNull {
                it.enabled && (
                    it.hasApiKey ||
                        (it.type == EngineType.CLOUDFLARE_WORKERS_AI &&
                            CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(it.baseUrl) != null)
                    )
            }
        }
        chosen?.displayName ?: "Nenhum configurado"
    }
    val cloudflareStatusLabel = engines
        .firstOrNull { it.type == EngineType.CLOUDFLARE_WORKERS_AI }
        ?.lastStatus
        ?.takeIf { it.isNotBlank() }
        ?: settings.cloudflareConnectionStatus

    if (destination != AppDestination.ASSISTANT) {
        BackHandler {
            viewModel.navigateTo(AppDestination.ASSISTANT)
        }
    }

    if (showVoiceMotorSheet) {
        VoiceMotorDialog(
            settings = settings,
            activeEngineLabel = activeVoiceEngineLabel,
            fallbackNotice = voiceFallbackNotice,
            isSpeaking = isVoiceSpeaking,
            nativeVoices = nativeVoices,
            modelStatus = voiceModelStatus,
            diagnostics = voiceDiagnostics,
            onDismiss = viewModel::closeVoiceMotor,
            onSelectMode = viewModel::setVoicePreferredMode,
            onSelectNativeVoice = viewModel::setVoiceSelectedNativeName,
            onSpeechRateChange = viewModel::setVoiceSpeechRate,
            onPitchChange = viewModel::setVoicePitch,
            onTestPhrase = viewModel::testVoiceMotorPhrase,
            onStopPlayback = viewModel::stopVoicePlayback,
            onRestoreDefaults = viewModel::restoreDefaultVoiceMotor,
            onStartDownload = viewModel::startVoiceModelDownload,
            onCancelDownload = viewModel::cancelVoiceModelDownload,
            onVerifyModel = viewModel::verifyVoiceModel,
            onRepairModel = viewModel::repairVoiceModel,
            onDeleteModel = viewModel::deleteVoiceModel,
            supertonicModelStatus = supertonicModelStatus,
            onSelectNeuralModel = viewModel::setVoiceNeuralModelId,
            onSelectSupertonicSpeaker = viewModel::setVoiceSupertonicSpeakerId,
            onPreviewNeuralVoice = viewModel::previewNeuralVoice,
            onStartSupertonicDownload = viewModel::startSupertonicDownload,
            onVerifySupertonicModel = viewModel::verifySupertonicModel,
            onRepairSupertonicModel = viewModel::repairSupertonicModel,
            onDeleteSupertonicModel = viewModel::deleteSupertonicModel
        )
    }

    assistantUi.pendingConfirmation?.let { pending ->
        SafetyConfirmationDialog(
            pending = pending,
            onConfirm = viewModel::confirmPendingAction,
            onDeny = viewModel::denyPendingAction
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp
                    ) {
                        navTabs.forEach { tab ->
                            val selected = destination == tab.destination
                            val label = stringResource(tab.labelRes)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.navigateTo(tab.destination) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.testTag("nav_${tab.destination.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        navTabs.forEach { tab ->
                            val selected = destination == tab.destination
                            val label = stringResource(tab.labelRes)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.navigateTo(tab.destination) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.testTag("rail_${tab.destination.route}")
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    val contentModifier = Modifier.widthIn(max = 720.dp)
                    when (destination) {
                        AppDestination.ASSISTANT -> AssistantScreen(
                            uiState = assistantUi,
                            accessibilityConnected = accessibilityConnected || viewModel.isAccessibilityEnabled(),
                            hasRealEngineConfigured = hasRealEngineConfigured,
                            autonomousMode = settings.autonomousMode,
                            commandLogs = commandLogs,
                            onStartOrCancelVoice = {
                                if (!viewModel.isMicrophoneGranted()) {
                                    onRequestMicPermission()
                                } else {
                                    viewModel.startOrCancelVoice()
                                }
                            },
                            onFinishVoiceManually = viewModel::finishVoiceManually,
                            onRepeatLastCommand = viewModel::repeatLastVoiceCommand,
                            onAutonomousModeChanged = viewModel::setAutonomousMode,
                            onSubmitTextCommand = viewModel::submitTextCommand,
                            onEmergencyStop = viewModel::emergencyStop,
                            onReadScreenNow = viewModel::readAccessibleScreenNow,
                            onClearHistory = viewModel::clearCommandLogs,
                            onOpenEngines = { viewModel.navigateTo(AppDestination.ENGINES) },
                            onOpenSettings = { viewModel.navigateTo(AppDestination.SETTINGS) },
                            onInterruptSpeech = viewModel::interruptSpeaking,
                            onSelectChoiceOption = viewModel::selectPendingChoice,
                            onOpenPrompt = { viewModel.navigateTo(AppDestination.PROMPT) },
                            onOpenDiagnostics = { viewModel.navigateTo(AppDestination.DIAGNOSTICS) },
                            onPauseTask = viewModel::pauseCurrentTask,
                            onResumeTask = viewModel::resumeCurrentTask,
                            onOpenVoiceMotor = viewModel::openVoiceMotor,
                            onCancelMission = viewModel::cancelMission,
                            activeEngineBadge = activeEngineBadge,
                            cloudflareStatus = cloudflareStatusLabel,
                            modifier = contentModifier
                        )
                        AppDestination.PROMPT -> CustomPromptScreen(
                            settings = settings,
                            feedback = customPromptFeedback,
                            onSaveAndApply = viewModel::saveCustomPrompt,
                            onRestoreDefault = viewModel::restoreDefaultCustomPrompt,
                            onClearPrompt = viewModel::clearCustomPrompt,
                            onToggleEnabled = viewModel::setCustomPromptEnabled,
                            modifier = contentModifier
                        )
                        AppDestination.ENGINES -> EnginesScreen(
                            engines = engines,
                            modelCatalog = modelCatalog,
                            settings = settings,
                            testingEngineId = testingEngineId,
                            testingSingleModelKey = testingSingleModelKey,
                            batchTestProgress = batchTestProgress,
                            feedback = engineFeedback,
                            onAutoSelectChanged = viewModel::setAutoSelectEngine,
                            onAutoFallbackChanged = viewModel::setAutoFallback,
                            onSelectManualEngine = viewModel::selectManualEngine,
                            onToggleEnabled = viewModel::toggleEngineEnabled,
                            onSaveApiKey = viewModel::saveEngineApiKey,
                            onUpdateModel = viewModel::updateEngineModel,
                            onRefreshCatalog = viewModel::refreshEngineCatalog,
                            onTestAllModels = viewModel::testAllModels,
                            onCancelBatchTest = viewModel::cancelBatchModelTest,
                            onTestSingleModel = viewModel::testSingleModel,
                            onSelectModel = viewModel::selectEngineModel,
                            onAddCustomEngine = viewModel::addCustomEngine,
                            onDeleteCustomEngine = viewModel::deleteCustomEngine,
                            onDismissFeedback = viewModel::clearEngineFeedback,
                            onSaveBaseUrl = viewModel::saveEngineBaseUrl,
                            onTestCloudflare = viewModel::testCloudflareConnection,
                            attemptHistory = aiAttemptHistory,
                            modifier = contentModifier
                        )
                        AppDestination.APPS -> ApplicationsScreen(
                            apps = apps,
                            searchQuery = appSearchQuery,
                            resolutionNote = appResolutionNote,
                            onSearchChanged = viewModel::updateAppSearch,
                            onRefreshIndex = viewModel::refreshAppsIndex,
                            onLaunchApp = viewModel::launchApp,
                            modifier = contentModifier
                        )
                        AppDestination.DIAGNOSTICS -> DiagnosticsScreen(
                            checks = diagnostics,
                            deviceInfo = viewModel.deviceInfo,
                            errorLogs = errorLogs,
                            onRefresh = viewModel::refreshDiagnostics,
                            onClearErrors = viewModel::clearErrorLogs,
                            modifier = contentModifier
                        )
                        AppDestination.SETTINGS -> SettingsScreen(
                            settings = settings,
                            accessibilityEnabled = accessibilityConnected || viewModel.isAccessibilityEnabled(),
                            overlayGranted = viewModel.isOverlayGranted(),
                            micGranted = viewModel.isMicrophoneGranted(),
                            notificationGranted = viewModel.isNotificationGranted(),
                            overlayRunning = overlayRunning,
                            voiceKeyMasked = voiceKeyMasked,
                            availableVoices = availableVoices,
                            testingVoiceEngine = testingVoiceEngine,
                            voiceEngineFeedback = voiceEngineFeedback,
                            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                            onOpenOverlaySettings = onOpenOverlaySettings,
                            onRequestMicPermission = onRequestMicPermission,
                            onRequestNotificationPermission = onRequestNotificationPermission,
                            onOpenBatterySettings = onOpenBatterySettings,
                            onToggleOverlayService = onToggleOverlayService,
                            onUpdateFloatingPosition = viewModel::updateFloatingPosition,
                            onResetFloatingPosition = viewModel::resetFloatingPosition,
                            onSetTtsEnabled = viewModel::setTtsEnabled,
                            onSetContinuousVoiceMode = viewModel::setContinuousVoiceMode,
                            onSetRequireConfirmation = viewModel::setRequireConfirmation,
                            onSetAutonomousMode = viewModel::setAutonomousMode,
                            onSetVoiceSilenceTimeoutMs = viewModel::setVoiceSilenceTimeoutMs,
                            onSetMaxNavSteps = viewModel::setMaxNavigationSteps,
                            onSetLanguageTag = viewModel::setLanguageTag,
                            onSaveVoiceEngineConfig = viewModel::saveVoiceEngineConfig,
                            onTestVoiceEngine = viewModel::testVoiceApiConnection,
                            onPreviewVoiceEngine = viewModel::previewVoiceEngine,
                            discoveredVoiceModels = discoveredVoiceModels,
                            voiceTestProgress = voiceTestProgress,
                            onTestAllVoiceModels = viewModel::testAllVoiceModels,
                            onSetAllowScreenCaptureOcr = viewModel::setAllowScreenCaptureOcr,
                            onSetAllowAndroidTtsFallback = viewModel::setAllowAndroidTtsFallback,
                            audioInputSnapshot = audioInputSnapshot,
                            onRefreshAudioInputs = viewModel::refreshAudioInputs,
                            onSelectAudioInput = viewModel::selectAudioInput,
                            audioReadGranted = viewModel.isAudioReadGranted(),
                            onRequestAudioPermission = onRequestAudioPermission,
                            onSetPreferredMusicSource = viewModel::setPreferredMusicSource,
                            failureMemories = failureMemories,
                            onClearFailureMemory = viewModel::clearFailureMemory,
                            commandCorrectionCount = commandCorrectionCount,
                            onClearCommandCorrections = {
                                viewModel.clearCommandCorrections()
                                correctionRefreshTick++
                            },
                            onOpenVoiceMotor = viewModel::openVoiceMotor,
                            modifier = contentModifier
                        )
                    }
                }
            }
        }
    }
}
