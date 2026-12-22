package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.iaii.diagnostics.CheckHealth
import com.example.iaii.diagnostics.DeviceCompatibilityInfo
import com.example.iaii.diagnostics.DiagnosticItem
import com.example.iaii.storage.ErrorLogEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DiagnosticsScreen(
    checks: List<DiagnosticItem>,
    deviceInfo: DeviceCompatibilityInfo,
    errorLogs: List<ErrorLogEntity>,
    onRefresh: () -> Unit,
    onClearErrors: () -> Unit,
    modifier: Modifier = Modifier
) {
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Diagnóstico",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Verificações reais do dispositivo, serviços nativos e motores de IA.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("refresh_diagnostics_button")
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Atualizar diagnóstico")
                }
            }
        }

        items(checks, key = { it.id }) { item ->
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = item.value,
                        style = MaterialTheme.typography.labelMedium,
                        color = when (item.health) {
                            CheckHealth.OK -> MaterialTheme.colorScheme.primary
                            CheckHealth.WARNING -> MaterialTheme.colorScheme.tertiary
                            CheckHealth.ERROR -> MaterialTheme.colorScheme.error
                        }
                    )
                }
                Text(
                    text = item.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            SectionCard {
                SectionHeader(title = "Compatibilidade do dispositivo")
                Text(
                    text = "${deviceInfo.manufacturer} ${deviceInfo.model}",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "Android ${deviceInfo.androidVersion} (API ${deviceInfo.sdkInt})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "ABIs: ${deviceInfo.abis}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = deviceInfo.supportedSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        item {
            SectionHeader(
                title = "Registo de erros",
                subtitle = "${errorLogs.size} evento(s)",
                trailing = {
                    if (errorLogs.isNotEmpty()) {
                        IconButton(
                            onClick = onClearErrors,
                            modifier = Modifier.testTag("clear_errors_button")
                        ) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Limpar erros")
                        }
                    }
                }
            )
        }

        if (errorLogs.isEmpty()) {
            item {
                SectionCard {
                    Text(
                        text = "Sem erros registados.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(errorLogs, key = { it.id }) { log ->
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${log.module} · ${log.code}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                        Text(
                            text = timeFormat.format(Date(log.timestampMs)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = log.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}
