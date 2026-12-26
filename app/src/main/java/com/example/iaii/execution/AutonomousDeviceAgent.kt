package com.example.iaii.execution

import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.applications.AppFuzzyMatcher
import com.example.iaii.applications.AppMatchResult
import com.example.iaii.navigation.ConversationContext
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.NavigationMemoryManager
import com.example.iaii.navigation.ResolvedIntent
import kotlinx.coroutines.flow.StateFlow

data class DeviceStateSnapshot(
    val accessibilityActive: Boolean,
    val foregroundPackage: String,
    val foregroundScreenSummary: String,
    val installedAppsCount: Int,
    val activeMissionState: MissionState?
)

/**
 * GG Autonomous Device Agent — motor central que organiza cada pedido em linguagem natural
 * numa missão formal com ciclo obrigatório:
 * compreender -> verificar estado do dispositivo -> escolher aplicação/caminho ->
 * planear -> executar -> verificar cada etapa -> recuperar -> verificar objetivo final.
 */
class AutonomousDeviceAgent(
    private val appDiscoveryManager: AppDiscoveryManager,
    val missionQueue: MissionQueue = MissionQueue(),
    private val navigationMemoryManager: NavigationMemoryManager? = null
) {
    val missions: StateFlow<List<MissionRecord>> = missionQueue.missions
    val activeMission: StateFlow<MissionRecord?> = missionQueue.activeMission

    fun isUrgentCommand(raw: String): Boolean {
        val norm = IntentUnderstanding.normalizeWithPhonetics(raw)
        return norm.startsWith("urgente ") ||
            norm.contains(" agora mesmo") ||
            norm.contains(" prioridade") ||
            norm.startsWith("primeiro ")
    }

    fun isQueuedFollowUpCommand(raw: String): Boolean {
        val norm = IntentUnderstanding.normalizeWithPhonetics(raw)
        return norm.startsWith("depois ") ||
            norm.startsWith("a seguir ") ||
            norm.startsWith("logo depois ") ||
            norm.startsWith("quando terminares ") ||
            norm.startsWith("em seguida ")
    }

    fun stripQueuePrefix(raw: String): String {
        return raw.trim().replaceFirst(
            Regex("""^(?:urgente|depois|a seguir|logo depois|quando terminares|em seguida)[,:\s]+""", RegexOption.IGNORE_CASE),
            ""
        ).trim().ifBlank { raw.trim() }
    }

    fun understand(rawCommand: String, context: ConversationContext): ResolvedIntent {
        val stripped = stripQueuePrefix(rawCommand)
        return IntentUnderstanding.understand(stripped, context)
    }

    fun inferPriority(rawCommand: String): MissionPriority {
        return if (isUrgentCommand(rawCommand)) MissionPriority.URGENT else MissionPriority.NORMAL
    }

    suspend fun inspectDeviceState(foregroundPackage: String = "", screenSummary: String = ""): DeviceStateSnapshot {
        val apps = appDiscoveryManager.getAllApps()
        val livePkg = foregroundPackage.ifBlank {
            IaIiAccessibilityService.instance?.captureCurrentSnapshot()?.packageName.orEmpty()
        }
        return DeviceStateSnapshot(
            accessibilityActive = IaIiAccessibilityService.instance != null,
            foregroundPackage = livePkg,
            foregroundScreenSummary = screenSummary.take(280),
            installedAppsCount = apps.size,
            activeMissionState = missionQueue.activeMission.value?.state
        )
    }

    /**
     * Verifica se a aplicação pedida para instalar na Play Store já existe instalada localmente.
     * Evita reinstalações desnecessárias e permite oferecer abrir a aplicação.
     */
    suspend fun findAlreadyInstalledForInstallRequest(requestedAppName: String): Pair<String, String>? {
        val apps = appDiscoveryManager.getAllApps()
        if (apps.isEmpty()) return null
        return when (val match = AppFuzzyMatcher.resolve(requestedAppName, apps)) {
            is AppMatchResult.Exact -> {
                if (appDiscoveryManager.isPackageInstalled(match.app.packageName)) {
                    match.app.label to match.app.packageName
                } else {
                    null
                }
            }
            else -> null
        }
    }

    suspend fun getLearnedSelectors(appPackage: String): List<String> {
        return navigationMemoryManager?.getPreferredSelectors(appPackage).orEmpty()
    }

    suspend fun getLearnedContextForPrompt(appPackage: String): String {
        return navigationMemoryManager?.getSummaryForApp(appPackage).orEmpty()
    }

    suspend fun recordNavigationSuccess(
        appPackage: String,
        appLabel: String,
        intentKey: String,
        screenStage: String,
        workingSelector: String,
        strategyUsed: String
    ) {
        navigationMemoryManager?.recordSuccess(
            appPackage = appPackage,
            appLabel = appLabel,
            intentKey = intentKey,
            screenStage = screenStage,
            workingSelector = workingSelector,
            strategyUsed = strategyUsed
        )
    }

    suspend fun recordNavigationRecovery(
        appPackage: String,
        appLabel: String,
        intentKey: String,
        screenStage: String,
        errorNote: String,
        recoveryStrategy: String
    ) {
        navigationMemoryManager?.recordErrorAndRecovery(
            appPackage = appPackage,
            appLabel = appLabel,
            intentKey = intentKey,
            screenStage = screenStage,
            errorNote = errorNote,
            recoveryStrategy = recoveryStrategy
        )
    }
}
