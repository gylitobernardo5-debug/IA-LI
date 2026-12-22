package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineType
import com.example.iaii.storage.UserSettings

@Composable
fun EnginesScreen(
    engines: List<EngineConfig>,
    settings: UserSettings,
    testingEngineId: String?,
    feedback: String?,
    onAutoSelectChanged: (Boolean) -> Unit,
    onAutoFallbackChanged: (Boolean) -> Unit,
    onSelectManualEngine: (String) -> Unit,
    onToggleEnabled: (EngineConfig, Boolean) -> Unit,
    onSaveApiKey: (EngineConfig, String) -> Unit,
    onUpdateModel: (EngineConfig, String) -> Unit,
    onTestEngine: (String) -> Unit,
    onAddCustomEngine: (String, String, String, String) -> Unit,
    onDeleteCustomEngine: (String) -> Unit,
    onDismissFeedback: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showAddForm by remember { mutableStateOf(false) }
    var customName by remember { mutableStateOf("") }
    var customUrl by remember { mutableStateOf("https://") }
    var customModel by remember { mutableStateOf("") }
    var customKey by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Motores de IA",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "Chaves guardadas localmente com encriptação AES-256 (Android Keystore). Sem garantias de planos gratuitos.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (!feedback.isNullOrBlank()) {
            item {
                InlineNoticeBanner(
                    text = feedback,
                    modifier = Modifier.testTag("engine_feedback_banner")
                )
            }
        }

        item {
            SectionCard {
                SectionHeader(title = "Seleção e recuperação")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Seleção automática", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Escolhe o motor operacional com maior prioridade.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.autoSelectEngine,
                        onCheckedChange = onAutoSelectChanged,
                        modifier = Modifier.testTag("auto_engine_switch")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Alternância automática (fallback)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Se um motor falhar ou atingir quota, tenta o próximo configurado.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.autoFallbackEnabled,
                        onCheckedChange = onAutoFallbackChanged,
                        modifier = Modifier.testTag("auto_fallback_switch")
                    )
                }
            }
        }

        items(engines, key = { it.id }) { engine ->
            EngineCard(
                engine = engine,
                isManualSelected = !settings.autoSelectEngine && settings.manualEngineId == engine.id,
                isTesting = testingEngineId == engine.id,
                onSelectManual = { onSelectManualEngine(engine.id) },
                onToggleEnabled = { onToggleEnabled(engine, it) },
                onSaveApiKey = { onSaveApiKey(engine, it) },
                onUpdateModel = { onUpdateModel(engine, it) },
                onTestConnection = { onTestEngine(engine.id) },
                onDeleteCustom = if (engine.id.startsWith("custom_")) {
                    { onDeleteCustomEngine(engine.id) }
                } else {
                    null
                }
            )
        }

        item {
            OutlinedButton(
                onClick = { showAddForm = !showAddForm },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("toggle_add_custom_engine_button"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (showAddForm) "Fechar formulário" else "Adicionar fornecedor compatível")
            }
        }

        if (showAddForm) {
            item {
                SectionCard {
                    SectionHeader(
                        title = "Novo motor compatível (OpenAI API)",
                        subtitle = "Introduza um endpoint HTTPS /v1 compatível."
                    )
                    OutlinedTextField(
                        value = customName,
                        onValueChange = { customName = it },
                        label = { Text("Nome do fornecedor") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("custom_engine_name_input")
                    )
                    OutlinedTextField(
                        value = customUrl,
                        onValueChange = { customUrl = it },
                        label = { Text("URL base HTTPS (ex: https://api.exemplo.com/v1)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("custom_engine_url_input")
                    )
                    OutlinedTextField(
                        value = customModel,
                        onValueChange = { customModel = it },
                        label = { Text("ID do modelo") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("custom_engine_model_input")
                    )
                    OutlinedTextField(
                        value = customKey,
                        onValueChange = { customKey = it },
                        label = { Text("API Key (opcional agora)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth().testTag("custom_engine_key_input")
                    )
                    Button(
                        onClick = {
                            onDismissFeedback()
                            onAddCustomEngine(customName, customUrl, customModel, customKey)
                            customName = ""
                            customUrl = "https://"
                            customModel = ""
                            customKey = ""
                            showAddForm = false
                        },
                        enabled = customName.isNotBlank() && customUrl.startsWith("https://"),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("save_custom_engine_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Guardar motor")
                    }
                }
            }
        }
    }
}

@Composable
private fun EngineCard(
    engine: EngineConfig,
    isManualSelected: Boolean,
    isTesting: Boolean,
    onSelectManual: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onUpdateModel: (String) -> Unit,
    onTestConnection: () -> Unit,
    onDeleteCustom: (() -> Unit)?
) {
    var apiKeyInput by remember(engine.id) { mutableStateOf("") }
    var modelInput by remember(engine.id, engine.selectedModel) { mutableStateOf(engine.selectedModel) }
    var showKey by remember { mutableStateOf(false) }

    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = engine.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val latencyLabel = if (engine.lastLatencyMs > 0) " · ${engine.lastLatencyMs}ms" else ""
                Text(
                    text = "${engine.lastStatus}$latencyLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        engine.lastStatus == "Operacional" -> MaterialTheme.colorScheme.primary
                        engine.lastStatus.startsWith("Erro") || engine.lastStatus.startsWith("Falha") -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            if (onDeleteCustom != null) {
                IconButton(onClick = onDeleteCustom) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Remover motor personalizado",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
            Switch(
                checked = engine.enabled,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier.testTag("engine_enable_${engine.id}")
            )
        }

        run {
            if (engine.hasApiKey) {
                Text(
                    text = "Chave guardada: ${engine.maskedKey}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text(if (engine.hasApiKey) "Substituir API Key" else "API Key") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                imageVector = if (showKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = stringResource(R.string.cd_toggle_visibility)
                            )
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("engine_key_input_${engine.id}")
                )
                OutlinedButton(
                    onClick = {
                        onSaveApiKey(apiKeyInput)
                        apiKeyInput = ""
                    },
                    modifier = Modifier
                        .height(52.dp)
                        .testTag("engine_save_key_${engine.id}"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (apiKeyInput.isBlank() && engine.hasApiKey) "Limpar" else "Guardar")
                }
            }

            OutlinedTextField(
                value = modelInput,
                onValueChange = { modelInput = it },
                label = { Text("Modelo") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("engine_model_input_${engine.id}")
            )

            if (engine.availableModels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    engine.availableModels.take(3).forEach { candidate ->
                        FilterChip(
                            selected = modelInput == candidate,
                            onClick = {
                                modelInput = candidate
                                onUpdateModel(candidate)
                            },
                            label = {
                                Text(
                                    text = candidate.substringAfterLast("/").take(18),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        onUpdateModel(modelInput)
                        onTestConnection()
                    },
                    enabled = !isTesting && engine.hasApiKey,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("engine_test_${engine.id}"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (isTesting) "A testar..." else "Testar ligação")
                }
                OutlinedButton(
                    onClick = onSelectManual,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("engine_select_${engine.id}"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (isManualSelected) "Selecionado" else "Usar manual")
                }
            }
        }
    }
}
