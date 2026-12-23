package com.example.iaii.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.iaii.engines.ModelCapabilityCategory
import com.example.iaii.engines.ModelCatalogItem
import com.example.iaii.engines.ModelHealthStatus

/**
 * Painel pesquisável e paginado com TODOS os modelos descobertos para um fornecedor,
 * separados claramente por categoria (Inteligência, Voz→Texto/STT, Texto→Voz/TTS, Outros).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EngineCatalogPanel(
    engineId: String,
    selectedModel: String,
    catalog: List<ModelCatalogItem>,
    testingSingleModelKey: String?,
    onTestSingleModel: (String) -> Unit,
    onSelectModel: (String) -> Unit
) {
    var searchQuery by remember(engineId) { mutableStateOf("") }
    var showOnlyFunctional by remember(engineId) { mutableStateOf(false) }
    var selectedCategory by remember(engineId) { mutableStateOf<ModelCapabilityCategory?>(null) }

    val countsByCategory = remember(catalog) {
        catalog.groupingBy { it.category }.eachCount()
    }
    val functionalCount = remember(catalog) { catalog.count { it.status == ModelHealthStatus.FUNCTIONAL } }
    val intelligenceCount = countsByCategory[ModelCapabilityCategory.INTELLIGENCE] ?: 0
    val sttCount = countsByCategory[ModelCapabilityCategory.SPEECH_TO_TEXT] ?: 0
    val ttsCount = countsByCategory[ModelCapabilityCategory.TEXT_TO_SPEECH] ?: 0

    val filtered = remember(catalog, searchQuery, showOnlyFunctional, selectedCategory) {
        val q = searchQuery.trim().lowercase()
        catalog.filter { item ->
            val matchQuery = q.isEmpty() || item.modelId.lowercase().contains(q)
            val matchStatus = !showOnlyFunctional || item.status == ModelHealthStatus.FUNCTIONAL
            val matchCategory = selectedCategory == null || item.category == selectedCategory
            matchQuery && matchStatus && matchCategory
        }.sortedWith(
            compareBy<ModelCatalogItem> {
                when (it.status) {
                    ModelHealthStatus.FUNCTIONAL -> 0
                    ModelHealthStatus.TESTING -> 1
                    ModelHealthStatus.UNKNOWN -> 2
                    ModelHealthStatus.QUOTA_EXHAUSTED -> 3
                    ModelHealthStatus.UNAVAILABLE -> 4
                    ModelHealthStatus.API_KEY_ERROR -> 5
                    ModelHealthStatus.INCOMPATIBLE -> 6
                }
            }.thenBy { if (it.latencyMs > 0) it.latencyMs else Long.MAX_VALUE }
                .thenBy { it.modelId.lowercase() }
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Catálogo: ${catalog.size} (${intelligenceCount} IA · $sttCount STT · $ttsCount TTS · $functionalCount funcionais)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (functionalCount > 0) {
                OutlinedButton(
                    onClick = { showOnlyFunctional = !showOnlyFunctional },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("filter_functional_$engineId"),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = if (showOnlyFunctional) "Mostrar todos" else "Só funcionais",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }

        // Separação clara por categoria: Inteligência / STT / TTS / Outros
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = selectedCategory == null,
                onClick = { selectedCategory = null },
                label = { Text("Todos (${catalog.size})", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.testTag("cat_all_$engineId")
            )
            ModelCapabilityCategory.entries.forEach { cat ->
                val count = countsByCategory[cat] ?: 0
                if (count > 0 || selectedCategory == cat) {
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                        label = { Text("${cat.labelPt} ($count)", style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.testTag("cat_${cat.name.lowercase()}_$engineId")
                    )
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            placeholder = { Text("Pesquisar modelo pelo nome...") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("catalog_search_$engineId")
        )

        if (filtered.isEmpty()) {
            Text(
                text = "Nenhum modelo corresponde ao filtro atual.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            // Paginação explícita para fluidez no Itel A50 (ARMv7) mesmo com 300+ modelos.
            var visibleLimit by remember(engineId, searchQuery, showOnlyFunctional, selectedCategory) {
                mutableIntStateOf(20)
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                filtered.take(visibleLimit).forEach { item ->
                    val isSelected = item.modelId == selectedModel
                    val isTestingThis = testingSingleModelKey == "$engineId::${item.modelId}"
                    val isIntelligence = item.category == ModelCapabilityCategory.INTELLIGENCE
                    val statusColor = when (item.status) {
                        ModelHealthStatus.FUNCTIONAL -> MaterialTheme.colorScheme.primary
                        ModelHealthStatus.TESTING -> MaterialTheme.colorScheme.secondary
                        ModelHealthStatus.QUOTA_EXHAUSTED -> MaterialTheme.colorScheme.tertiary
                        ModelHealthStatus.API_KEY_ERROR,
                        ModelHealthStatus.UNAVAILABLE -> MaterialTheme.colorScheme.error
                        ModelHealthStatus.INCOMPATIBLE,
                        ModelHealthStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(
                            1.dp,
                            if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = item.modelId,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.padding(4.dp))
                                Text(
                                    text = if (isTestingThis) "A TESTAR" else item.status.labelPt,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor
                                )
                            }
                            Text(
                                text = buildString {
                                    append(item.category.labelPt)
                                    if (item.latencyMs > 0L) append(" · ${item.latencyMs}ms")
                                    if (item.errorMessage.isNotBlank()) append(" · ${item.errorMessage.take(80)}")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { onTestSingleModel(item.modelId) },
                                    enabled = !isTestingThis && isIntelligence,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("probe_model_${engineId}_${item.modelId.take(20)}"),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        when {
                                            isTestingThis -> "A testar..."
                                            !isIntelligence -> item.category.labelPt
                                            else -> "Testar"
                                        }
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onSelectModel(item.modelId) },
                                    enabled = !isSelected && isIntelligence,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("select_model_${engineId}_${item.modelId.take(20)}"),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(if (isSelected) "Ativo" else "Selecionar")
                                }
                            }
                        }
                    }
                }
                if (filtered.size > visibleLimit) {
                    OutlinedButton(
                        onClick = { visibleLimit += 30 },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("load_more_models_$engineId"),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Mostrar mais (${filtered.size - visibleLimit} restantes)")
                    }
                }
            }
        }
    }
}
