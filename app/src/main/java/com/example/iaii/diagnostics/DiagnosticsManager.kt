package com.example.iaii.diagnostics

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineType
import com.example.iaii.execution.CommandQueue
import com.example.iaii.settings.FloatingOverlayService

enum class CheckHealth {
    OK,
    WARNING,
    ERROR
}

data class DiagnosticItem(
    val id: String,
    val title: String,
    val value: String,
    val detail: String,
    val health: CheckHealth
)

data class DeviceCompatibilityInfo(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val abis: String,
    val supportedSummary: String
)

/**
 * Executa verificações reais do estado dos serviços nativos, permissões,
 * conectividade, motores configurados, fila e compatibilidade do dispositivo.
 */
class DiagnosticsManager(private val context: Context) {

    fun collectChecks(
        engines: List<EngineConfig>,
        commandQueue: CommandQueue,
        indexedAppsCount: Int
    ): List<DiagnosticItem> {
        val accessibilityActive = isAccessibilityEnabled()
        val overlayGranted = Settings.canDrawOverlays(context)
        val micGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val speechAvailable = SpeechRecognizer.isRecognitionAvailable(context)
        val online = isInternetAvailable()
        val realConfigured = engines.count {
            it.enabled && it.hasApiKey
        }
        val totalModels = engines.sumOf { it.availableModels.size }
        val overlayRunning = FloatingOverlayService.isRunning.value

        return listOf(
            DiagnosticItem(
                id = "accessibility",
                title = "AccessibilityService (leitura do ecrã)",
                value = if (accessibilityActive) "Ativo" else "Inativo",
                detail = if (accessibilityActive) {
                    "Ligado em modo árvore acessível com captura visual opcional (OCR/IA) sob consentimento nas Definições."
                } else {
                    "Ative em Definições > Acessibilidade > IA GG."
                },
                health = if (accessibilityActive) CheckHealth.OK else CheckHealth.WARNING
            ),
            DiagnosticItem(
                id = "overlay",
                title = "Permissão de sobreposição (balão arrastável)",
                value = if (overlayGranted) {
                    if (overlayRunning) "Autorizado · Ativo" else "Autorizado · Parado"
                } else {
                    "Não autorizado"
                },
                detail = "Balão livremente arrastável sobre outras apps com posição guardada.",
                health = if (overlayGranted) CheckHealth.OK else CheckHealth.WARNING
            ),
            DiagnosticItem(
                id = "microphone",
                title = "Microfone e reconhecimento de voz",
                value = when {
                    !micGranted -> "Permissão em falta"
                    !speechAvailable -> "Sem serviço de voz"
                    else -> "Pronto (pt-MZ)"
                },
                detail = if (micGranted && speechAvailable) {
                    "SpeechRecognizer nativo disponível neste dispositivo."
                } else {
                    "Autorize o microfone e confirme o serviço de voz Android."
                },
                health = if (micGranted && speechAvailable) CheckHealth.OK else CheckHealth.WARNING
            ),
            DiagnosticItem(
                id = "notifications",
                title = "Notificações do serviço",
                value = if (notifGranted) "Permitidas" else "Desativadas",
                detail = "Usadas para manter o botão flutuante e a paragem imediata.",
                health = if (notifGranted) CheckHealth.OK else CheckHealth.WARNING
            ),
            DiagnosticItem(
                id = "internet",
                title = "Ligação à internet",
                value = if (online) "Ligado" else "Offline",
                detail = "Necessária para motores de IA externos e reconhecimento online.",
                health = if (online) CheckHealth.OK else CheckHealth.ERROR
            ),
            DiagnosticItem(
                id = "engines",
                title = "Motores de IA configurados",
                value = "$realConfigured motor(es) com chave",
                detail = if (realConfigured > 0) {
                    "$totalModels modelo(s) conhecidos nos catálogos locais."
                } else {
                    "Configure uma API key em Motores (Google Gemini, Groq, Cerebras, OpenRouter ou Hugging Face)."
                },
                health = if (realConfigured > 0) CheckHealth.OK else CheckHealth.WARNING
            ),
            DiagnosticItem(
                id = "apps_index",
                title = "Índice local de aplicações",
                value = "$indexedAppsCount aplicações",
                detail = "Atualizado localmente ao instalar ou remover pacotes.",
                health = if (indexedAppsCount > 0) CheckHealth.OK else CheckHealth.WARNING
            ),
            DiagnosticItem(
                id = "queue",
                title = "Estado da fila FIFO",
                value = "${commandQueue.state.value.labelPt} (${commandQueue.size()} pendentes)",
                detail = commandQueue.activeCommand.value?.let { "Em execução: ${it.text}" }
                    ?: "Nenhum comando bloqueado.",
                health = if (commandQueue.state.value.name == "ERROR") CheckHealth.ERROR else CheckHealth.OK
            )
        )
    }

    fun collectDeviceInfo(): DeviceCompatibilityInfo {
        val abis = Build.SUPPORTED_ABIS.joinToString(", ")
        val supported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            "Compatível (Android 7.0+ suportado; sem root nem Shizuku)."
        } else {
            "Versão antiga: algumas funções de gestos podem não existir."
        }
        return DeviceCompatibilityInfo(
            manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
            model = Build.MODEL,
            androidVersion = Build.VERSION.RELEASE ?: "Desconhecida",
            sdkInt = Build.VERSION.SDK_INT,
            abis = abis,
            supportedSummary = supported
        )
    }

    fun isAccessibilityEnabled(): Boolean {
        if (IaIiAccessibilityService.isConnected.value) return true
        val expectedComponent = "${context.packageName}/${IaIiAccessibilityService::class.java.name}"
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabledServices.split(":").any {
            it.equals(expectedComponent, ignoreCase = true)
        }
    }

    fun isOverlayGranted(): Boolean = Settings.canDrawOverlays(context)

    fun isMicrophoneGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isNotificationPermissionGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun isInternetAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
