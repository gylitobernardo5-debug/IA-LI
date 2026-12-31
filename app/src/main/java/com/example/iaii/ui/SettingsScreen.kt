package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.iaii.settings.FloatingButtonPosition
import com.example.iaii.storage.FailureMemoryEntity
import com.example.iaii.storage.UserSettings
import com.example.iaii.voice.AudioInputSnapshot
import com.example.iaii.voice.VoiceModelInfo
import com.example.iaii.voice.VoiceOption
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: UserSettings,
    accessibilityEnabled: Boolean,
    overlayGranted: Boolean,
    micGranted: Boolean,
    notificationGranted: Boolean,
    overlayRunning: Boolean,
    voiceKeyMasked: String,
    availableVoices: List<VoiceOption> = emptyList(),
    testingVoiceEngine: Boolean,
    voiceEngineFeedback: String?,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onToggleOverlayService: (Boolean) -> Unit,
    onUpdateFloatingPosition: (FloatingButtonPosition) -> Unit,
    onResetFloatingPosition: () -> Unit,
    onSetTtsEnabled: (Boolean) -> Unit,
    onSetContinuousVoiceMode: (Boolean) -> Unit = {},
    onSetRequireConfirmation: (Boolean) -> Unit,
    onSetAutonomousMode: (Boolean) -> Unit,
    onSetVoiceSilenceTimeoutMs: (Long) -> Unit,
    onSetMaxNavSteps: (Int) -> Unit,
    onSetLanguageTag: (String) -> Unit,
    onSaveVoiceEngineConfig: (String, String, String, String, Boolean, String?) -> Unit,
    onTestVoiceEngine: (String, String, String, String) -> Unit,
    onPreviewVoiceEngine: (String, String, String, String, String) -> Unit = { _, _, _, _, _ -> },
    discoveredVoiceModels: List<VoiceModelInfo> = emptyList(),
    voiceTestProgress: String? = null,
    onTestAllVoiceModels: (String, String, String) -> Unit = { _, _, _ -> },
    onSetAllowScreenCaptureOcr: (Boolean) -> Unit = {},
    onSetAllowAndroidTtsFallback: (Boolean) -> Unit = {},
    audioInputSnapshot: AudioInputSnapshot = AudioInputSnapshot(),
    onRefreshAudioInputs: () -> Unit = {},
    onSelectAudioInput: (Int) -> Unit = {},
    audioReadGranted: Boolean = false,
    onRequestAudioPermission: () -> Unit = {},
    onSetPreferredMusicSource: (String) -> Unit = {},
    failureMemories: List<FailureMemoryEntity> = emptyList(),
    onClearFailureMemory: () -> Unit = {},
    commandCorrectionCount: Int = 0,
    onClearCommandCorrections: () -> Unit = {},
    onOpenVoiceMotor: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Definições e Permissões",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "Nenhuma permissão é ativada automaticamente sem a sua autorização.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "1. Serviço de Acessibilidade",
                    subtitle = if (accessibilityEnabled) "Ativo — leitura estrutural sem capturas de ecrã." else "Necessário para ler botões, textos, separadores e executar gestos."
                )
                OutlinedButton(
                    onClick = onOpenAccessibilitySettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("open_accessibility_settings_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (accessibilityEnabled) "Rever nas Definições" else "Ativar Acessibilidade")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Leitura visual opcional (OCR/IA)",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "Usa captura pontual em memória APENAS quando o ecrã não expõe elementos acessíveis. Nada é gravado em disco.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.allowScreenCaptureOcr,
                        onCheckedChange = onSetAllowScreenCaptureOcr,
                        modifier = Modifier.testTag("allow_screen_capture_ocr_switch")
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SectionHeader(
                    title = "2. Sobreposição sobre outras apps",
                    subtitle = if (overlayGranted) "Autorizada para o balão flutuante arrastável." else "Necessária apenas se quiser o balão sobre outras apps."
                )
                OutlinedButton(
                    onClick = onOpenOverlaySettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("open_overlay_settings_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (overlayGranted) "Gerir sobreposição" else "Autorizar sobreposição")
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SectionHeader(
                    title = "3. Microfone",
                    subtitle = if (micGranted) "Autorizado para reconhecimento de voz nativo." else "Necessário para ditar comandos."
                )
                OutlinedButton(
                    onClick = onRequestMicPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("request_mic_permission_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (micGranted) "Microfone autorizado" else "Permitir microfone")
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SectionHeader(
                    title = "4. Notificações",
                    subtitle = if (notificationGranted) "Autorizadas para controlo e paragem do serviço." else "Recomendadas no Android 13+ para mostrar estado e botão Parar."
                )
                OutlinedButton(
                    onClick = onRequestNotificationPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("request_notif_permission_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (notificationGranted) "Notificações autorizadas" else "Permitir notificações")
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SectionHeader(
                    title = "5. Bateria em segundo plano",
                    subtitle = "Evita que o sistema feche o balão flutuante ao sair da app."
                )
                OutlinedButton(
                    onClick = onOpenBatterySettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("open_battery_settings_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Abrir otimização de bateria")
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Balão flutuante arrastável",
                    subtitle = "Arraste livremente com o dedo; a última posição fica guardada automaticamente. Sem alças, sem animações e sem botão de reinício."
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (overlayRunning) "Serviço em execução" else "Mostrar sobre outras apps",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = overlayRunning,
                        onCheckedChange = onToggleOverlayService,
                        modifier = Modifier.testTag("floating_overlay_toggle")
                    )
                }
                Text(
                    text = if (settings.floatingX >= 0 && settings.floatingY >= 0) {
                        "Posição personalizada guardada (${settings.floatingX}, ${settings.floatingY})."
                    } else {
                        "Atalho de posição inicial"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FloatingButtonPosition.entries.forEach { position ->
                        FilterChip(
                            selected = settings.floatingPosition == position && settings.floatingX < 0,
                            onClick = { onUpdateFloatingPosition(position) },
                            label = { Text(position.labelPt, style = MaterialTheme.typography.bodySmall) },
                            modifier = Modifier.testTag("float_pos_${position.name.lowercase()}")
                        )
                    }
                }
                OutlinedButton(
                    onClick = onResetFloatingPosition,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("reset_floating_position_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Repor posição do balão")
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(title = "Idioma de voz, espera e autonomia")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "pt-MZ" to "Português (MZ)",
                        "pt-PT" to "Português (PT)",
                        "pt-BR" to "Português (BR)"
                    ).forEach { (tag, label) ->
                        FilterChip(
                            selected = settings.languageTag == tag,
                            onClick = { onSetLanguageTag(tag) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("lang_${tag.lowercase()}")
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Escuta contínua (sem carregar novamente)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Mantém o microfone pronto para vários comandos seguidos, mesmo após responder ou ficar em silêncio.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.continuousVoiceMode,
                        onCheckedChange = onSetContinuousVoiceMode,
                        modifier = Modifier.testTag("continuous_voice_switch")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column {
                    val secondsLabel = String.format(Locale.US, "%.1fs", settings.voiceSilenceTimeoutMs / 1000f)
                    Text(
                        text = "Tempo de silêncio antes de executar: $secondsLabel",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Permite pausas naturais enquanto falas sem enviar o comando cedo demais.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Slider(
                        value = settings.voiceSilenceTimeoutMs.toFloat(),
                        onValueChange = { onSetVoiceSilenceTimeoutMs(it.toLong()) },
                        valueRange = 1000f..6000f,
                        steps = 9,
                        modifier = Modifier.testTag("voice_silence_slider")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Modo de execução autónoma", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Executa comandos normais diretamente. Pagamentos, compras, eliminações e operações irreversíveis continuam sempre protegidos.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.autonomousMode,
                        onCheckedChange = onSetAutonomousMode,
                        modifier = Modifier.testTag("autonomous_mode_switch")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Confirmar ações sensíveis", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Pagamentos, compras, eliminação e operações críticas.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.requireConfirmationForSensitive,
                        onCheckedChange = onSetRequireConfirmation,
                        modifier = Modifier.testTag("confirm_sensitive_switch")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Resposta falada (TTS)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Lê em voz alta a resposta curta do assistente.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.ttsEnabled,
                        onCheckedChange = onSetTtsEnabled,
                        modifier = Modifier.testTag("tts_enabled_switch")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column {
                    Text(
                        text = "Limite de passos de navegação: ${settings.maxNavigationSteps}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Evita ciclos infinitos ao procurar opções noutras páginas ou separadores.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Slider(
                        value = settings.maxNavigationSteps.toFloat(),
                        onValueChange = { onSetMaxNavSteps(it.toInt()) },
                        valueRange = 2f..20f,
                        steps = 17,
                        modifier = Modifier.testTag("max_nav_steps_slider")
                    )
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Entrada de Áudio (Microfones)",
                    subtitle = "Dispositivo activo: ${audioInputSnapshot.activeDeviceLabel}"
                )
                Text(
                    text = audioInputSnapshot.statusNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = settings.preferredAudioInputId == -1,
                        onClick = { onSelectAudioInput(-1) },
                        label = { Text("Microfone interno") },
                        modifier = Modifier.testTag("audio_input_internal")
                    )
                    audioInputSnapshot.devices.filter { !it.isBuiltIn }.forEach { dev ->
                        FilterChip(
                            selected = settings.preferredAudioInputId == dev.id,
                            onClick = { onSelectAudioInput(dev.id) },
                            label = { Text("${dev.name} (${dev.kind.label})") },
                            modifier = Modifier.testTag("audio_input_${dev.id}")
                        )
                    }
                }
                OutlinedButton(
                    onClick = onRefreshAudioInputs,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("refresh_audio_inputs_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Actualizar microfones ligados")
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Música e ficheiros locais",
                    subtitle = if (audioReadGranted) "Permissão de áudio autorizada." else "Autoriza acesso a áudio para procurar músicas guardadas no telemóvel."
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "auto" to "Automático",
                        "local" to "Ficheiros locais",
                        "youtube" to "YouTube"
                    ).forEach { (id, label) ->
                        FilterChip(
                            selected = settings.preferredMusicSource == id,
                            onClick = { onSetPreferredMusicSource(id) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("music_source_$id")
                        )
                    }
                }
                OutlinedButton(
                    onClick = onRequestAudioPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("request_audio_permission_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (audioReadGranted) "Acesso a músicas autorizado" else "Permitir ler músicas locais")
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Memória de falhas e estratégias",
                    subtitle = "${failureMemories.size} registo(s) guardados localmente (sem senhas nem dados sensíveis)."
                )
                failureMemories.take(4).forEach { mem ->
                    Text(
                        text = "• ${mem.appLabel.ifBlank { mem.appPackage }} [${mem.stage}] — falhas: ${mem.failureCount}, sucessos: ${mem.successCount}${if (mem.successfulStrategy.isNotBlank()) " (melhor: ${mem.successfulStrategy})" else ""}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = onClearFailureMemory,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("clear_failure_memory_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Apagar memória de falhas")
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    text = "Memória de correções de comandos: $commandCorrectionCount registo(s) guardados localmente (sem segredos).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onClearCommandCorrections,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("clear_command_corrections_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Apagar memória de correções")
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Motor de Voz Masculina",
                    subtitle = "Abre o painel completo para testar a voz, afinar velocidade/tonalidade e instalar o modelo Tugão."
                )
                OutlinedButton(
                    onClick = onOpenVoiceMotor,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("settings_open_voice_motor_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Abrir Motor de Voz")
                }
            }
        }

        item {
            VoiceEngineSection(
                settings = settings,
                maskedKey = voiceKeyMasked,
                availableVoices = availableVoices,
                isTesting = testingVoiceEngine,
                feedback = voiceEngineFeedback,
                onSaveConfig = onSaveVoiceEngineConfig,
                onTestConnection = onTestVoiceEngine,
                onPreviewVoice = onPreviewVoiceEngine,
                discoveredModels = discoveredVoiceModels,
                testProgress = voiceTestProgress,
                onTestAllModels = onTestAllVoiceModels,
                onSetAllowAndroidTtsFallback = onSetAllowAndroidTtsFallback
            )
        }
    }
}
