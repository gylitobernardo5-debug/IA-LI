package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.ButtonDefaults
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
import com.example.iaii.BatchModelTestProgress
import com.example.iaii.ai.AiAttemptRecord
import com.example.iaii.engines.CloudflareWorkerEngine
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineType
import com.example.iaii.engines.ModelCatalogItem
import com.example.iaii.engines.ModelHealthStatus
import com.example.iaii.storage.UserSettings

@Composable
fun EnginesScreen(
    engines: List<EngineConfig>,
    modelCatalog: Map<String, List<ModelCatalogItem>>,
    settings: UserSettings,
    testingEngineId: String?,
    testingSingleModelKey: String?,
    batchTestProgress: BatchModelTestProgress?,
    feedback: String?,
    onAutoSelectChanged: (Boolean) -> Unit,
    onAutoFallbackChanged: (Boolean) -> Unit,
    onSelectManualEngine: (String) -> Unit,
    onToggleEnabled: (EngineConfig, Boolean) -> Unit,
    onSaveApiKey: (EngineConfig, String) -> Unit,
    onUpdateModel: (EngineConfig, String) -> Unit,
    onRefreshCatalog: (String) -> Unit,
    onTestAllModels: (String) -> Unit,
    onCancelBatchTest: () -> Unit,
    onTestSingleModel: (String, String) -> Unit,
    onSelectModel: (String, String) -> Unit,
    onAddCustomEngine: (String, String, String, String) -> Unit,
    onDeleteCustomEngine: (String) -> Unit,
    onDismissFeedback: () -> Unit,
    onSaveBaseUrl: (EngineConfig, String) -> Unit = { _, _ -> },
    onTestCloudflare: (String) -> Unit = {},
    attemptHistory: List<AiAttemptRecord> = emptyList(),
    modifier: Modifier = Modifier
) {
    var showAddForm by remember { mutableStateOf(false) }
    var customName by remember { mutableStateOf("") }
    var customUrl by remember { mutableStateOf("https://") }
    var customModel by remember { mutableStateOf("") }
    var customKey by remember { mutableStateOf("") }

    val totalFunctional = remember(modelCatalog) {
        modelCatalog.values.flatten().count { it.status == ModelHealthStatus.FUNCTIONAL }
    }
    val totalDiscovered = remember(modelCatalog) {
        modelCatalog.values.sumOf { it.size }
    }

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
                text = "Descoberta automática completa dos catálogos · $totalDiscovered modelos descobertos ($totalFunctional funcionais). Chaves encriptadas em AES-256.",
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
                SectionHeader(title = "Seleção inteligente e fallback")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Seleção automática de modelos funcionais", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Prioriza automaticamente os modelos testados como FUNCIONAIS com menor latência.",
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
                            "Evita modelos indisponíveis, incompatíveis ou com quota esgotada.",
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
            val engineCatalog = modelCatalog[engine.id].orEmpty()
            val progressForThis = batchTestProgress?.takeIf { it.engineId == engine.id }
            EngineCard(
                engine = engine,
                catalog = engineCatalog,
                isManualSelected = !settings.autoSelectEngine && settings.manualEngineId == engine.id,
                isRefreshing = testingEngineId == engine.id,
                batchProgress = progressForThis,
                anyBatchRunning = batchTestProgress != null,
                testingSingleModelKey = testingSingleModelKey,
                onSelectManual = { onSelectManualEngine(engine.id) },
                onToggleEnabled = { onToggleEnabled(engine, it) },
                onSaveApiKey = { onSaveApiKey(engine, it) },
                onUpdateModel = { onUpdateModel(engine, it) },
                onRefreshCatalog = { onRefreshCatalog(engine.id) },
                onTestAllModels = { onTestAllModels(engine.id) },
                onCancelBatchTest = onCancelBatchTest,
                onTestSingleModel = { modelId -> onTestSingleModel(engine.id, modelId) },
                onSelectModel = { modelId -> onSelectModel(engine.id, modelId) },
                onSaveBaseUrl = { url -> onSaveBaseUrl(engine, url) },
                onTestCloudflare = { onTestCloudflare(engine.id) },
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
                        label = { Text("ID do modelo inicial (opcional)") },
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

        if (attemptHistory.isNotEmpty()) {
            item {
                SectionCard(modifier = Modifier.testTag("ai_attempt_history_card")) {
                    SectionHeader(
                        title = "Histórico técnico de modelos",
                        subtitle = "${attemptHistory.size} tentativa(s) recente(s) · sem chaves"
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        attemptHistory.take(10).forEach { rec ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${rec.engineName} · ${rec.modelId.substringAfterLast('/')}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    val fb = if (rec.fallbackUsed) " · fallback" else ""
                                    val err = if (rec.errorSummary.isNotBlank()) " · ${rec.errorSummary.take(60)}" else ""
                                    Text(
                                        text = "${rec.status} (${rec.latencyMs}ms)$fb$err",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (rec.status.equals("OK", ignoreCase = true) || rec.status.contains("Sucesso", ignoreCase = true)) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        }
                                    )
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EngineCard(
    engine: EngineConfig,
    catalog: List<ModelCatalogItem>,
    isManualSelected: Boolean,
    isRefreshing: Boolean,
    batchProgress: BatchModelTestProgress?,
    anyBatchRunning: Boolean,
    testingSingleModelKey: String?,
    onSelectManual: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onUpdateModel: (String) -> Unit,
    onRefreshCatalog: () -> Unit,
    onTestAllModels: () -> Unit,
    onCancelBatchTest: () -> Unit,
    onTestSingleModel: (String) -> Unit,
    onSelectModel: (String) -> Unit,
    onSaveBaseUrl: (String) -> Unit = {},
    onTestCloudflare: () -> Unit = {},
    onDeleteCustom: (() -> Unit)?
) {
    val isCloudflare = engine.type == EngineType.CLOUDFLARE_WORKERS_AI
    var apiKeyInput by remember(engine.id) { mutableStateOf("") }
    var baseUrlInput by remember(engine.id, engine.baseUrl) { mutableStateOf(engine.baseUrl) }
    var modelInput by remember(engine.id, engine.selectedModel) { mutableStateOf(engine.selectedModel) }
    var showKey by remember { mutableStateOf(false) }
    var catalogExpanded by remember(engine.id) { mutableStateOf(false) }
    val hasValidCloudflareUrl = isCloudflare &&
        CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(engine.baseUrl) != null
    val canQueryEngine = if (isCloudflare) hasValidCloudflareUrl else engine.hasApiKey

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
                        engine.lastStatus == "Ligado" ||
                            engine.lastStatus == "Operacional" ||
                            engine.lastStatus.contains("funcional") ->
                            MaterialTheme.colorScheme.primary
                        engine.lastStatus.startsWith("Erro") ||
                            engine.lastStatus.startsWith("Falha") ||
                            engine.lastStatus == "Limite atingido" ||
                            engine.lastStatus == "Serviço indisponível" ->
                            MaterialTheme.colorScheme.error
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

        if (isCloudflare) {
            Text(
                text = "O API Token da Cloudflare fica guardado apenas como segredo no Cloudflare Worker (nunca no APK). Usa apenas o URL HTTPS do teu Worker abaixo.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = baseUrlInput,
                    onValueChange = { baseUrlInput = it },
                    label = { Text("URL do Cloudflare Worker (HTTPS)") },
                    placeholder = { Text("https://ia-gg-worker.exemplo.workers.dev") },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("cloudflare_worker_url_input")
                )
                OutlinedButton(
                    onClick = { onSaveBaseUrl(baseUrlInput) },
                    modifier = Modifier
                        .height(52.dp)
                        .testTag("cloudflare_save_url_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Guardar URL")
                }
            }
            OutlinedButton(
                onClick = onTestCloudflare,
                enabled = !isRefreshing && hasValidCloudflareUrl,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("cloudflare_test_connection_button"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (isRefreshing) "A testar ligação..." else "Testar ligação Cloudflare")
            }
        }

        if (engine.hasApiKey) {
            Text(
                text = if (isCloudflare) {
                    "Token de cliente do Worker guardado: ${engine.maskedKey}"
                } else {
                    "Chave guardada: ${engine.maskedKey}"
                },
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
                label = {
                    Text(
                        when {
                            isCloudflare && engine.hasApiKey -> "Substituir token cliente (opcional)"
                            isCloudflare -> "Token cliente do Worker (opcional)"
                            engine.hasApiKey -> "Substituir API Key"
                            else -> "API Key"
                        }
                    )
                },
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
                    catalogExpanded = true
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
            label = { Text("Modelo ativo") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("engine_model_input_${engine.id}")
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    onRefreshCatalog()
                    catalogExpanded = true
                },
                enabled = !isRefreshing && canQueryEngine,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("engine_test_${engine.id}"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (isRefreshing) "A atualizar..." else if (isCloudflare) "Atualizar modelos" else "Atualizar catálogo")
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

        if (batchProgress != null) {
            Text(
                text = "A testar ${batchProgress.tested}/${batchProgress.total}: ${batchProgress.currentModel.take(40)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
            OutlinedButton(
                onClick = onCancelBatchTest,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("stop_batch_test_${engine.id}"),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Parar teste")
            }
        } else {
            Button(
                onClick = {
                    if (modelInput.isNotBlank() && modelInput != engine.selectedModel) {
                        onUpdateModel(modelInput)
                    }
                    catalogExpanded = true
                    onTestAllModels()
                },
                enabled = canQueryEngine && !anyBatchRunning && !isRefreshing,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("test_all_models_${engine.id}"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("TESTAR TODOS OS MODELOS")
            }
        }

        if (catalog.isNotEmpty()) {
            OutlinedButton(
                onClick = { catalogExpanded = !catalogExpanded },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("toggle_catalog_${engine.id}"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    if (catalogExpanded) {
                        "Ocultar catálogo (${catalog.size})"
                    } else {
                        "Ver todos os modelos (${catalog.size})"
                    }
                )
            }
            if (catalogExpanded) {
                EngineCatalogPanel(
                    engineId = engine.id,
                    selectedModel = engine.selectedModel,
                    catalog = catalog,
                    testingSingleModelKey = testingSingleModelKey,
                    onTestSingleModel = onTestSingleModel,
                    onSelectModel = { modelId ->
                        modelInput = modelId
                        onSelectModel(modelId)
                    }
                )
            }
        }
    }
}
