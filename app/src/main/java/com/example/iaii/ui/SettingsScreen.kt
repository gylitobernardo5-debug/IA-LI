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
import com.example.iaii.storage.UserSettings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: UserSettings,
    accessibilityEnabled: Boolean,
    overlayGranted: Boolean,
    micGranted: Boolean,
    notificationGranted: Boolean,
    overlayRunning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onToggleOverlayService: (Boolean) -> Unit,
    onUpdateFloatingPosition: (FloatingButtonPosition) -> Unit,
    onSetTtsEnabled: (Boolean) -> Unit,
    onSetRequireConfirmation: (Boolean) -> Unit,
    onSetMaxNavSteps: (Int) -> Unit,
    onSetLanguageTag: (String) -> Unit,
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

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SectionHeader(
                    title = "2. Sobreposição sobre outras apps",
                    subtitle = if (overlayGranted) "Autorizada para o botão flutuante estático." else "Necessária apenas se quiser o botão fixo sobre outras apps."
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
                    subtitle = "Evita que o sistema feche o botão flutuante ao sair da app."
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
                    title = "Botão flutuante estático",
                    subtitle = "Fixo e não arrastável, sem alças, sem animações e sem botão de reinício."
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
                    text = "Posição fixa no ecrã",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FloatingButtonPosition.entries.forEach { position ->
                        FilterChip(
                            selected = settings.floatingPosition == position,
                            onClick = { onUpdateFloatingPosition(position) },
                            label = { Text(position.labelPt, style = MaterialTheme.typography.bodySmall) },
                            modifier = Modifier.testTag("float_pos_${position.name.lowercase()}")
                        )
                    }
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(title = "Idioma de voz e segurança")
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
                        Text("Confirmar ações sensíveis", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Pagamentos, compras, eliminação, publicação e envio de mensagens.",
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
    }
}
