package com.example.iaii.ui

import androidx.compose.foundation.layout.Arrangement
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
import com.example.iaii.voice.VoiceApiTester
import com.example.iaii.voice.VoiceModelInfo
import com.example.iaii.voice.VoiceModelTestStatus
import com.example.iaii.voice.VoiceOption
import com.example.iaii.voice.VoiceProviderPreset

/**
 * Secção independente e opcional de MOTORES DE VOZ:
 * Permite configurar chave encriptada (Gemini / OpenAI / ElevenLabs / Personalizado),
 * descobrir e testar todos os modelos com paginação real ("Testar todos e actualizar modelos"),
 * escolher modelo e voz natural e reproduzir amostra real de áudio (sem fallback silencioso).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceEngineSection(
    settings: UserSettings,
    maskedKey: String,
    availableVoices: List<VoiceOption>,
    isTesting: Boolean,
    feedback: String?,
    onSaveConfig: (providerId: String, baseUrl: String, model: String, voiceId: String, enabled: Boolean, newApiKey: String?) -> Unit,
    onTestConnection: (providerId: String, baseUrl: String, model: String, typedApiKey: String) -> Unit,
    onPreviewVoice: (providerId: String, baseUrl: String, model: String, voiceId: String, typedApiKey: String) -> Unit,
    discoveredModels: List<VoiceModelInfo> = emptyList(),
    testProgress: String? = null,
    onTestAllModels: (providerId: String, baseUrl: String, typedApiKey: String) -> Unit = { _, _, _ -> },
    onSetAllowAndroidTtsFallback: (Boolean) -> Unit = {}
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
    var voiceIdInput by remember(selectedProviderId, settings.voiceEngineVoiceId) {
        mutableStateOf(
            if (settings.voiceEngineProvider == selectedProviderId && settings.voiceEngineVoiceId.isNotBlank()) {
                settings.voiceEngineVoiceId
            } else {
                preset.defaultVoiceId
            }
        )
    }
    var apiKeyInput by remember(selectedProviderId) { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }

    SectionCard {
        SectionHeader(
            title = "MOTORES DE VOZ (Opcional)",
            subtitle = "Voz natural real via Gemini, ElevenLabs, OpenAI ou HTTPS. Se o motor externo falhar, mostra o erro real (sem voz robótica silenciosa). Chaves em AES-256."
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            androidx.compose.foundation.layout.Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (settings.voiceEngineEnabled) "Voz natural externa ativa" else "Usar voz nativa Android",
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
                    onSaveConfig(selectedProviderId, baseUrlInput, modelInput, voiceIdInput, enabled, null)
                },
                modifier = Modifier.testTag("voice_engine_enabled_switch")
            )
        }

        if (settings.voiceEngineEnabled && preset.supportsExternalTts) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.foundation.layout.Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Alternativa Android TTS se a API falhar",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "Desativado por padrão. Se ativo, avisa o erro real e usa a síntese Android.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.allowAndroidTtsFallback,
                    onCheckedChange = onSetAllowAndroidTtsFallback,
                    modifier = Modifier.testTag("allow_android_tts_fallback_switch")
                )
            }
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
                        voiceIdInput = option.defaultVoiceId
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
            OutlinedButton(
                onClick = {
                    onTestAllModels(selectedProviderId, baseUrlInput, apiKeyInput)
                },
                enabled = !isTesting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("voice_engine_test_all_button"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (isTesting) "A testar modelos..." else "Testar e actualizar todos os modelos")
            }
        }

        if (!testProgress.isNullOrBlank()) {
            InlineNoticeBanner(
                text = testProgress,
                modifier = Modifier.testTag("voice_engine_test_progress")
            )
        }

        OutlinedTextField(
            value = modelInput,
            onValueChange = { modelInput = it },
            label = { Text(if (preset.requiresApiKey) "Modelo de voz / áudio" else "Idioma/perfil local") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("voice_engine_model_input")
        )

        if (discoveredModels.isNotEmpty() && preset.requiresApiKey) {
            Text(
                text = "Modelos detetados (${discoveredModels.size}) — toca para selecionar:",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                discoveredModels.take(18).forEach { modelInfo ->
                    val capabilities = buildList {
                        if (modelInfo.supportsText) add("Texto")
                        if (modelInfo.supportsVision) add("Visão")
                        if (modelInfo.supportsAudioTts) add("Voz/TTS")
                        if (modelInfo.supportsRealtime) add("Tempo Real")
                        if (modelInfo.supportsAudioInput && !modelInfo.supportsAudioTts && !modelInfo.supportsRealtime) add("Áudio")
                    }.joinToString("+")
                    val statusTag = when (modelInfo.status) {
                        VoiceModelTestStatus.OK -> " ✓"
                        VoiceModelTestStatus.QUOTA_LIMIT -> " 429"
                        VoiceModelTestStatus.AUTH_ERROR -> " !"
                        VoiceModelTestStatus.UNSUPPORTED -> " N/D"
                        VoiceModelTestStatus.ERROR -> " ✕"
                        VoiceModelTestStatus.UNTESTED -> ""
                    }
                    FilterChip(
                        selected = modelInput.equals(modelInfo.id, ignoreCase = true),
                        onClick = { modelInput = modelInfo.id },
                        label = {
                            Text(
                                text = "${modelInfo.id} [$capabilities]$statusTag",
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        modifier = Modifier.testTag("voice_model_${modelInfo.id}")
                    )
                }
            }
        }

        if (preset.supportsExternalTts) {
            OutlinedTextField(
                value = voiceIdInput,
                onValueChange = { voiceIdInput = it },
                label = { Text("ID da voz selecionada") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("voice_engine_voice_id_input")
            )
            val voicesToShow = when {
                availableVoices.isNotEmpty() -> availableVoices
                preset == VoiceProviderPreset.GEMINI -> VoiceApiTester.geminiStandardVoices
                preset == VoiceProviderPreset.OPENAI -> VoiceApiTester.openAiStandardVoices
                else -> emptyList()
            }
            if (voicesToShow.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    voicesToShow.take(12).forEach { voice ->
                        FilterChip(
                            selected = voiceIdInput == voice.id,
                            onClick = { voiceIdInput = voice.id },
                            label = {
                                Text(
                                    text = if (voice.detail.isNotBlank()) "${voice.name} (${voice.detail})" else voice.name,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.testTag("voice_option_${voice.id}")
                        )
                    }
                }
            }
        }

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
            OutlinedButton(
                onClick = {
                    onPreviewVoice(selectedProviderId, baseUrlInput, modelInput, voiceIdInput, apiKeyInput)
                },
                enabled = !isTesting,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("voice_engine_preview_button"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Testar voz")
            }
        }
        Button(
            onClick = {
                onSaveConfig(
                    selectedProviderId,
                    baseUrlInput,
                    modelInput,
                    voiceIdInput,
                    settings.voiceEngineEnabled,
                    if (apiKeyInput.isNotBlank()) apiKeyInput else null
                )
                apiKeyInput = ""
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("voice_engine_save_button"),
            shape = RoundedCornerShape(10.dp)
        ) {
            Text("Guardar configuração de voz")
        }
    }
}
