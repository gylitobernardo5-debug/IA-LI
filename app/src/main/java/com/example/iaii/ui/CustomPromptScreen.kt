package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.iaii.ai.PromptBuilder
import com.example.iaii.storage.UserSettings

/**
 * Aba dedicada «Prompt personalizado»:
 * Permite escrever, editar, guardar permanentemente, restaurar padrão ou apagar
 * instruções longas aplicadas automaticamente a todas as conversas e tarefas seguintes.
 * Design estático verde-néon e preto profundo (zero animações).
 */
@Composable
fun CustomPromptScreen(
    settings: UserSettings,
    feedback: String?,
    onSaveAndApply: (prompt: String, enabled: Boolean) -> Unit,
    onRestoreDefault: () -> Unit,
    onClearPrompt: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var draftText by remember(settings.customPrompt) { mutableStateOf(settings.customPrompt) }
    val isActive = settings.customPromptEnabled && settings.customPrompt.isNotBlank()

    LaunchedEffect(settings.customPrompt) {
        draftText = settings.customPrompt
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Prompt personalizado",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "Instruções permanentes aplicadas automaticamente a todas as conversas e tarefas seguintes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        item {
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isActive) "Prompt personalizado ativo" else "Usando comportamento padrão",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.testTag("custom_prompt_status_text")
                        )
                        Text(
                            text = if (isActive) {
                                "As tuas instruções estão aplicadas neste dispositivo (${settings.customPrompt.length} caracteres)."
                            } else {
                                "Escreve as tuas instruções abaixo e toca em «Guardar e aplicar»."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.customPromptEnabled,
                        onCheckedChange = onToggleEnabled,
                        modifier = Modifier.testTag("custom_prompt_enabled_switch")
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                OutlinedTextField(
                    value = draftText,
                    onValueChange = { draftText = it },
                    label = { Text("Instruções personalizadas para a IA Ii") },
                    placeholder = { Text(PromptBuilder.DEFAULT_CUSTOM_PROMPT) },
                    minLines = 8,
                    maxLines = 20,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_prompt_input"),
                    shape = RoundedCornerShape(10.dp)
                )

                Text(
                    text = "${draftText.length} caracteres · Sem limite rígido curto (guardado localmente no dispositivo).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (!feedback.isNullOrBlank()) {
                    InlineNoticeBanner(
                        text = feedback,
                        modifier = Modifier.testTag("custom_prompt_feedback")
                    )
                }

                Button(
                    onClick = {
                        val toSave = draftText.trim()
                        onSaveAndApply(toSave, toSave.isNotEmpty())
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("custom_prompt_save_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Guardar e aplicar")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            draftText = PromptBuilder.DEFAULT_CUSTOM_PROMPT
                            onRestoreDefault()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("custom_prompt_reset_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Restaurar padrão")
                    }
                    OutlinedButton(
                        onClick = {
                            draftText = ""
                            onClearPrompt()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("custom_prompt_clear_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Apagar")
                    }
                }
            }
        }

        item {
            SectionCard {
                SectionHeader(
                    title = "Exemplo recomendado",
                    subtitle = "Podes personalizar o tom, idioma, nível de detalhe e estilo de narração durante tarefas."
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = PromptBuilder.DEFAULT_CUSTOM_PROMPT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(12.dp)
                    )
                }
                Text(
                    text = "Nota de segurança: as permissões do Android, privacidade sem capturas de ecrã e confirmações para ações críticas (pagamentos, compras e eliminações) continuam sempre protegidas.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
