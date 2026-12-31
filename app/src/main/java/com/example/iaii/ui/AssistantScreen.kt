package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.iaii.execution.AssistantSnapshotUi
import com.example.iaii.execution.AssistantState
import com.example.iaii.execution.ChoiceOption
import com.example.iaii.execution.MissionPriority
import com.example.iaii.execution.MissionState
import com.example.iaii.storage.CommandLogEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AssistantScreen(
    uiState: AssistantSnapshotUi,
    accessibilityConnected: Boolean,
    hasRealEngineConfigured: Boolean,
    autonomousMode: Boolean,
    commandLogs: List<CommandLogEntity>,
    onStartOrCancelVoice: () -> Unit,
    onFinishVoiceManually: () -> Unit,
    onRepeatLastCommand: () -> Unit,
    onAutonomousModeChanged: (Boolean) -> Unit,
    onSubmitTextCommand: (String) -> Unit,
    onEmergencyStop: () -> Unit,
    onReadScreenNow: () -> String,
    onClearHistory: () -> Unit,
    onOpenEngines: () -> Unit,
    onOpenSettings: () -> Unit,
    onInterruptSpeech: () -> Unit = {},
    onSelectChoiceOption: (ChoiceOption) -> Unit = {},
    onOpenPrompt: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    onPauseTask: () -> Unit = {},
    onResumeTask: () -> Unit = {},
    onOpenVoiceMotor: () -> Unit = {},
    onCancelMission: (String) -> Unit = {},
    activeEngineBadge: String = "",
    cloudflareStatus: String = "Desligado",
    modifier: Modifier = Modifier
) {
    var typedCommand by remember { mutableStateOf("") }
    var screenPreview by remember { mutableStateOf<String?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    val isListening = uiState.state == AssistantState.LISTENING
    val isBusy = uiState.state in setOf(
        AssistantState.LISTENING,
        AssistantState.UNDERSTANDING,
        AssistantState.RESPONDING,
        AssistantState.PLANNING,
        AssistantState.EXECUTING,
        AssistantState.VERIFYING,
        AssistantState.RECOVERING,
        AssistantState.PAUSED
    )

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "IA GG",
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Controlo inteligente por voz · pt-MZ",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(
                    state = uiState.state,
                    modifier = Modifier.testTag("assistant_state_pill")
                )
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.testTag("assistant_more_menu_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = "Mais opções da IA GG",
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Motor de Voz") },
                            onClick = {
                                menuExpanded = false
                                onOpenVoiceMotor()
                            },
                            modifier = Modifier.testTag("menu_open_voice_motor")
                        )
                        DropdownMenuItem(
                            text = { Text("Ler ecrã agora") },
                            onClick = {
                                menuExpanded = false
                                screenPreview = onReadScreenNow()
                            },
                            modifier = Modifier.testTag("menu_read_screen")
                        )
                        if (uiState.state == AssistantState.PAUSED) {
                            DropdownMenuItem(
                                text = { Text("Retomar tarefa") },
                                onClick = {
                                    menuExpanded = false
                                    onResumeTask()
                                },
                                modifier = Modifier.testTag("menu_resume_task")
                            )
                        } else if (isBusy) {
                            DropdownMenuItem(
                                text = { Text("Pausar tarefa") },
                                onClick = {
                                    menuExpanded = false
                                    onPauseTask()
                                },
                                modifier = Modifier.testTag("menu_pause_task")
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Prompt personalizado") },
                            onClick = {
                                menuExpanded = false
                                onOpenPrompt()
                            },
                            modifier = Modifier.testTag("menu_open_prompt")
                        )
                        DropdownMenuItem(
                            text = { Text("Motores de IA e voz") },
                            onClick = {
                                menuExpanded = false
                                onOpenEngines()
                            },
                            modifier = Modifier.testTag("menu_open_engines")
                        )
                        DropdownMenuItem(
                            text = { Text("Diagnóstico") },
                            onClick = {
                                menuExpanded = false
                                onOpenDiagnostics()
                            },
                            modifier = Modifier.testTag("menu_open_diagnostics")
                        )
                        DropdownMenuItem(
                            text = { Text("Definições") },
                            onClick = {
                                menuExpanded = false
                                onOpenSettings()
                            },
                            modifier = Modifier.testTag("menu_open_settings")
                        )
                        DropdownMenuItem(
                            text = { Text("Limpar histórico") },
                            onClick = {
                                menuExpanded = false
                                onClearHistory()
                            },
                            modifier = Modifier.testTag("menu_clear_history")
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Paragem de emergência",
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onEmergencyStop()
                            },
                            modifier = Modifier.testTag("menu_emergency_stop")
                        )
                    }
                }
            }
        }

        if (uiState.isContinuousLoopActive) {
            item {
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Loop de vídeos ativo",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Diz \"PARAR\" ou carrega no botão ao lado para interromper já.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = onEmergencyStop,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("stop_loop_banner_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("PARAR")
                        }
                    }
                }
            }
        }

        if (!hasRealEngineConfigured || uiState.activeNotice != null) {
            item {
                InlineNoticeBanner(
                    text = uiState.activeNotice ?: stringResource(R.string.firebase_gemini_notice)
                )
            }
        }

        item {
            SectionCard {
                Text(
                    text = uiState.statusMessage,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("assistant_status_message")
                )
                if (uiState.activeTaskSummary.isNotBlank()) {
                    Text(
                        text = "Etapa: ${uiState.activeTaskSummary}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("active_task_summary")
                    )
                }
                if (uiState.lastTranscript.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "COMANDO",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = uiState.lastTranscript,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
                if (uiState.activeEngineLabel.isNotBlank() || uiState.queuedCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        if (uiState.activeEngineLabel.isNotBlank()) {
                            Text(
                                text = "Motor: ${uiState.activeEngineLabel}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (uiState.queuedCount > 0) {
                            Text(
                                text = "Fila: ${uiState.queuedCount}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onStartOrCancelVoice,
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp)
                            .testTag("voice_action_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isBusy) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                        ),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            imageVector = if (isBusy) Icons.Filled.Close else Icons.Filled.Mic,
                            contentDescription = stringResource(R.string.cd_voice_button),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isBusy) "Cancelar" else "Falar agora",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }

                    OutlinedButton(
                        onClick = onEmergencyStop,
                        modifier = Modifier
                            .height(52.dp)
                            .testTag("emergency_stop_button"),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = stringResource(R.string.cd_emergency_stop),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Parar",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }

                if (uiState.isSpeaking) {
                    OutlinedButton(
                        onClick = onInterruptSpeech,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("interrupt_speech_button"),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.secondary
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.VolumeOff,
                            contentDescription = "Interromper fala da IA",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Interromper fala")
                    }
                }

                if (isListening) {
                    Button(
                        onClick = onFinishVoiceManually,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("finish_voice_manually_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = "Concluir fala e enviar",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Concluir fala agora")
                    }
                } else if (uiState.state == AssistantState.ERROR && uiState.lastTranscript.isNotBlank()) {
                    OutlinedButton(
                        onClick = onRepeatLastCommand,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("repeat_last_command_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Replay,
                            contentDescription = "Repetir último comando",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Repetir último comando")
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Execução autónoma",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (autonomousMode) {
                                "Ativo: ações normais executam direto (pagamentos e eliminações pedem confirmação)."
                            } else {
                                "Desativado: pede confirmação antes de enviar mensagens ou publicar."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autonomousMode,
                        onCheckedChange = onAutonomousModeChanged,
                        modifier = Modifier.testTag("assistant_autonomous_switch")
                    )
                }
            }
        }

        item {
            Surface(
                onClick = onOpenEngines,
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("assistant_engine_cloudflare_strip")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val engineText = activeEngineBadge.ifBlank {
                        uiState.activeEngineLabel.ifBlank { "Auto" }
                    }
                    Text(
                        text = "IA ativa: $engineText",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    val cfColor = when (cloudflareStatus) {
                        "Ligado" -> MaterialTheme.colorScheme.primary
                        "Erro de autenticação", "Limite atingido", "Serviço indisponível" ->
                            MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = "Cloudflare: $cloudflareStatus",
                        style = MaterialTheme.typography.labelSmall,
                        color = cfColor,
                        maxLines = 1
                    )
                }
            }
        }

        uiState.pendingChoice?.let { choice ->
            item {
                SectionCard {
                    SectionHeader(
                        title = "Escolhe uma opção",
                        subtitle = choice.contextLabel
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        choice.options.forEach { opt ->
                            OutlinedButton(
                                onClick = { onSelectChoiceOption(opt) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("choice_option_${opt.index}"),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = "${opt.index}. ${opt.label}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        if (uiState.missions.isNotEmpty()) {
            val activeAndQueued = uiState.missions.filter { !it.state.isTerminal }
            val recentMissions = (activeAndQueued + uiState.missions.filter { it.state.isTerminal }.takeLast(3)).distinctBy { it.id }
            if (recentMissions.isNotEmpty()) {
                item {
                    SectionCard(modifier = Modifier.testTag("mission_queue_card")) {
                        SectionHeader(
                            title = "Fila de Missões",
                            subtitle = "${activeAndQueued.size} ativa(s)/em espera"
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            recentMissions.forEach { mission ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("mission_item_${mission.id}")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = mission.state.labelPt,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = when (mission.state) {
                                                        MissionState.COMPLETED -> MaterialTheme.colorScheme.primary
                                                        MissionState.FAILED, MissionState.CANCELLED -> MaterialTheme.colorScheme.error
                                                        MissionState.WAITING_SYSTEM_CONFIRMATION, MissionState.RECOVERING -> MaterialTheme.colorScheme.tertiary
                                                        else -> MaterialTheme.colorScheme.secondary
                                                    }
                                                )
                                                if (mission.priority == MissionPriority.URGENT) {
                                                    Text(
                                                        text = "URGENTE",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.error
                                                    )
                                                }
                                            }
                                            Text(
                                                text = mission.summary.ifBlank { mission.commandText },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (mission.currentStep.isNotBlank() && mission.currentStep != mission.state.labelPt) {
                                                Text(
                                                    text = mission.currentStep,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        if (!mission.state.isTerminal) {
                                            OutlinedButton(
                                                onClick = { onCancelMission(mission.id) },
                                                modifier = Modifier
                                                    .height(48.dp)
                                                    .padding(start = 6.dp)
                                                    .testTag("cancel_mission_${mission.id}"),
                                                shape = RoundedCornerShape(8.dp),
                                                colors = ButtonDefaults.outlinedButtonColors(
                                                    contentColor = MaterialTheme.colorScheme.error
                                                )
                                            ) {
                                                Text("Cancelar")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Comando escrito",
                    subtitle = "Ex.: \"Instala o WhatsApp na Play Store\", \"Dá gosto nos posts do Facebook\", \"Passa os vídeos\""
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = typedCommand,
                        onValueChange = { typedCommand = it },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("command_input_field"),
                        placeholder = { Text("Escreve o teu pedido...") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp)
                    )
                    Button(
                        onClick = {
                            if (typedCommand.isNotBlank()) {
                                onSubmitTextCommand(typedCommand)
                                typedCommand = ""
                            }
                        },
                        enabled = typedCommand.isNotBlank(),
                        modifier = Modifier
                            .height(56.dp)
                            .testTag("send_command_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = stringResource(R.string.cd_send_command),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Leitura acessível (sem fotografias)",
                    subtitle = if (accessibilityConnected) {
                        "AccessibilityService ativo · canTakeScreenshot=false"
                    } else {
                        "Ative o serviço de acessibilidade para ler ecrãs de outras apps"
                    },
                    trailing = {
                        Icon(
                            imageVector = Icons.Outlined.AccessibilityNew,
                            contentDescription = "Acessibilidade",
                            tint = if (accessibilityConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { screenPreview = onReadScreenNow() },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("read_screen_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Ler estrutura atual")
                    }
                    if (!accessibilityConnected) {
                        OutlinedButton(
                            onClick = onOpenSettings,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("open_permissions_shortcut"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Configurar")
                        }
                    } else if (!hasRealEngineConfigured) {
                        OutlinedButton(
                            onClick = onOpenEngines,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("open_engines_shortcut"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Motores")
                        }
                    }
                }
                if (screenPreview != null) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = screenPreview.orEmpty().take(900),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }

        item {
            SectionHeader(
                title = "Histórico recente",
                subtitle = "${commandLogs.size} operações registadas localmente",
                trailing = {
                    if (commandLogs.isNotEmpty()) {
                        IconButton(
                            onClick = onClearHistory,
                            modifier = Modifier.testTag("clear_history_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Limpar histórico"
                            )
                        }
                    }
                }
            )
        }

        if (commandLogs.isEmpty()) {
            item {
                SectionCard {
                    Text(
                        text = "Ainda não existem comandos executados. Use o botão \"Falar agora\" ou escreva um pedido acima.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(commandLogs, key = { it.id }) { entry ->
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = entry.status,
                            style = MaterialTheme.typography.labelMedium,
                            color = when (entry.status) {
                                "CONCLUIDO" -> MaterialTheme.colorScheme.primary
                                "CANCELADO" -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.error
                            }
                        )
                        Text(
                            text = timeFormat.format(Date(entry.timestampMs)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = entry.commandText,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = entry.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (entry.engineUsed.isNotBlank()) {
                        Text(
                            text = "${entry.engineUsed} · ${entry.actionsCount} ação(ões)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
