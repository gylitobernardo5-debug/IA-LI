package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import com.example.iaii.storage.UserSettings
import com.example.iaii.voice.VoiceProviderPreset

/**
 * Secção independente e opcional de MOTORES DE VOZ.
 * Permite configurar chave encriptada, modelo, fornecedor e testar ligação HTTPS
 * sem afetar o funcionamento nativo gratuito da aplicação.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceEngineSection(
    settings: UserSettings,
    maskedKey: String,
    isTesting: Boolean,
    feedback: String?,
    onSaveConfig: (providerId: String, baseUrl: String, model: String, enabled: Boolean, newApiKey: String?) -> Unit,
    onTestConnection: (providerId: String, baseUrl: String, model: String, typedApiKey: String) -> Unit
) {
    var selectedProviderId by remember(settings.voiceEngineProvider) {
        mutableStateOf(settings.voiceEngineProvider)
    }
    val preset = VoiceProviderPreset.fromId(selectedProviderId)
    var baseUrlInput by remember(selectedProviderId, settings.voiceEngineBaseUrl) {
        mutableStateOf(
            if (settings.voiceEngineProvider == selectedProviderId && settings.voiceEngineBaseUrl.isNotBlank()) {
                settings.voiceEngineBaseUrl
            } else {
                preset.defaultBaseUrl
            }
        )
    }
    var modelInput by remember(selectedProviderId, settings.voiceEngineModel) {
        mutableStateOf(
            if (settings.voiceEngineProvider == selectedProviderId && settings.voiceEngineModel.isNotBlank()) {
                settings.voiceEngineModel
            } else {
                preset.defaultModel
            }
        )
    }
    var apiKeyInput by remember(selectedProviderId) { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }

    SectionCard {
        SectionHeader(
            title = "MOTORES DE VOZ (Opcional)",
            subtitle = "Independente dos motores de IA. A app continua a funcionar com voz nativa Android sem chave."
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (settings.voiceEngineEnabled) "Motor externo ativo" else "Usar voz nativa Android",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = if (maskedKey.isNotBlank()) "Chave guardada: $maskedKey" else "Nenhuma chave externa guardada",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (maskedKey.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.voiceEngineEnabled,
                onCheckedChange = { enabled ->
                    onSaveConfig(selectedProviderId, baseUrlInput, modelInput, enabled, null)
                },
                modifier = Modifier.testTag("voice_engine_enabled_switch")
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VoiceProviderPreset.entries.forEach { option ->
                FilterChip(
                    selected = selectedProviderId == option.id,
                    onClick = {
                        selectedProviderId = option.id
                        baseUrlInput = option.defaultBaseUrl
                        modelInput = option.defaultModel
                    },
                    label = { Text(option.displayName, style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.testTag("voice_provider_${option.id}")
                )
            }
        }

        if (preset.requiresApiKey) {
            OutlinedTextField(
                value = baseUrlInput,
                onValueChange = { baseUrlInput = it },
                label = { Text("URL base HTTPS") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("voice_engine_url_input")
            )
            OutlinedTextField(
                value = apiKeyInput,
                onValueChange = { apiKeyInput = it },
                label = { Text(if (maskedKey.isNotBlank()) "Substituir API Key de voz" else "API Key de voz (encriptada)") },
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
                    .fillMaxWidth()
                    .testTag("voice_engine_key_input")
            )
        }

        OutlinedTextField(
            value = modelInput,
            onValueChange = { modelInput = it },
            label = { Text(if (preset.requiresApiKey) "Modelo de voz" else "Idioma/perfil local") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("voice_engine_model_input")
        )

        if (!feedback.isNullOrBlank()) {
            InlineNoticeBanner(
                text = feedback,
                modifier = Modifier.testTag("voice_engine_feedback")
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    onTestConnection(selectedProviderId, baseUrlInput, modelInput, apiKeyInput)
                },
                enabled = !isTesting,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("voice_engine_test_button"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (isTesting) "A testar..." else "Testar ligação")
            }
            Button(
                onClick = {
                    onSaveConfig(
                        selectedProviderId,
                        baseUrlInput,
                        modelInput,
                        settings.voiceEngineEnabled,
                        if (apiKeyInput.isNotBlank()) apiKeyInput else null
                    )
                    apiKeyInput = ""
                },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("voice_engine_save_button"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Guardar")
            }
        }
    }
}
