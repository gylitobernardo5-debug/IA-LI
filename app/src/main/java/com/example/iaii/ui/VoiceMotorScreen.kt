package com.example.iaii.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.iaii.storage.UserSettings
import com.example.iaii.voice.NativeVoiceOption
import com.example.iaii.voice.SpeechOutputManager
import com.example.iaii.voice.VoiceDiagnostics
import com.example.iaii.voice.VoiceModelCatalog
import com.example.iaii.voice.VoiceModelManager
import com.example.iaii.voice.VoiceModelState
import com.example.iaii.voice.VoiceModelStatus
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceMotorDialog(
    settings: UserSettings,
    activeEngineLabel: String,
    fallbackNotice: String?,
    isSpeaking: Boolean,
    nativeVoices: List<NativeVoiceOption>,
    modelStatus: VoiceModelStatus,
    diagnostics: VoiceDiagnostics = VoiceDiagnostics(),
    onDismiss: () -> Unit,
    onSelectMode: (String) -> Unit,
    onSelectNativeVoice: (String) -> Unit,
    onSpeechRateChange: (Float) -> Unit,
    onPitchChange: (Float) -> Unit,
    onTestPhrase: (String) -> Unit,
    onStopPlayback: () -> Unit,
    onRestoreDefaults: () -> Unit,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onVerifyModel: () -> Unit = {},
    onRepairModel: () -> Unit = {},
    onDeleteModel: () -> Unit
) {
    var phraseText by remember { mutableStateOf(SpeechOutputManager.DEFAULT_TEST_PHRASE) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Apagar modelo Tugão?") },
            text = {
                Text(
                    "Esta acção remove o arquivo ${modelStatus.spec.archiveFileName} e todos os ficheiros extraídos do dispositivo. Terás de descarregar novamente (~${VoiceModelManager.formatMb(modelStatus.spec.approximateSizeBytes)}) para voltar a usar a voz neural offline."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteModel()
                    },
                    modifier = Modifier.testTag("voice_model_delete_confirm_button")
                ) {
                    Text("Apagar")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteConfirm = false },
                    modifier = Modifier.testTag("voice_model_delete_cancel_button")
                ) {
                    Text("Cancelar")
                }
            }
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Motor de Voz",
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "Voz masculina em português • IA GG",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("voice_motor_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Fechar Motor de Voz",
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                }

                // Estado do motor activo
                SectionCard {
                    SectionHeader(
                        title = "Motor activo",
                        subtitle = activeEngineLabel
                    )
                    if (!fallbackNotice.isNullOrBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                        ) {
                            Text(
                                text = fallbackNotice,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            "neural_offline" to "Neural Offline (Tugão)",
                            "android_native" to "Android Masculino",
                            "external_api" to "API Externa"
                        ).forEach { (modeId, label) ->
                            FilterChip(
                                selected = settings.voicePreferredMode == modeId,
                                onClick = { onSelectMode(modeId) },
                                label = { Text(label) },
                                modifier = Modifier.testTag("voice_mode_$modeId")
                            )
                        }
                    }
                }

                // Teste de voz com frase editável pré-preenchida
                SectionCard {
                    SectionHeader(
                        title = "Testar voz",
                        subtitle = "Edita a frase se quiseres ouvir um texto personalizado."
                    )
                    OutlinedTextField(
                        value = phraseText,
                        onValueChange = { phraseText = it },
                        label = { Text("Frase de teste") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("voice_motor_test_phrase_input")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onTestPhrase(phraseText) },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("voice_motor_test_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Testar voz")
                        }
                        OutlinedButton(
                            onClick = onStopPlayback,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("voice_motor_stop_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Filled.Stop, contentDescription = "Parar reprodução")
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (isSpeaking) "Parar" else "Silenciar")
                        }
                    }
                }

                // Velocidade e tonalidade
                SectionCard {
                    SectionHeader(
                        title = "Afinação da voz",
                        subtitle = "Calibrado por defeito para timbre masculino natural."
                    )
                    val rateText = String.format(Locale.US, "%.2fx", settings.voiceSpeechRate)
                    Text("Velocidade: $rateText", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = settings.voiceSpeechRate,
                        onValueChange = onSpeechRateChange,
                        valueRange = 0.6f..1.6f,
                        modifier = Modifier.testTag("voice_motor_rate_slider")
                    )
                    val pitchText = String.format(Locale.US, "%.2f", settings.voicePitch)
                    Text(
                        text = "Tonalidade (Pitch — apenas no Android TTS): $pitchText",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Slider(
                        value = settings.voicePitch,
                        onValueChange = onPitchChange,
                        valueRange = 0.6f..1.4f,
                        modifier = Modifier.testTag("voice_motor_pitch_slider")
                    )
                    OutlinedButton(
                        onClick = {
                            phraseText = SpeechOutputManager.DEFAULT_TEST_PHRASE
                            onRestoreDefaults()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("voice_motor_restore_button"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Filled.RestartAlt, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Restaurar definições")
                    }
                }

                // Modelo offline verificado: vits-piper-pt_PT-tugao-medium
                SectionCard {
                    SectionHeader(
                        title = "Modelo offline: ${modelStatus.spec.displayName}",
                        subtitle = "${modelStatus.spec.architecture} • ${modelStatus.spec.quality} • ~${VoiceModelManager.formatMb(modelStatus.spec.approximateSizeBytes)}"
                    )
                    Text(
                        text = "Estado: ${modelStatus.state.label}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("voice_model_state_text")
                    )
                    Text(
                        text = "Licença: ${modelStatus.spec.license}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (modelStatus.availableSpaceBytes > 0L) {
                        Text(
                            text = "Espaço livre disponível: ${VoiceModelManager.formatMb(modelStatus.availableSpaceBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (modelStatus.state == VoiceModelState.DOWNLOADING ||
                        modelStatus.state == VoiceModelState.VERIFYING ||
                        modelStatus.state == VoiceModelState.EXTRACTING ||
                        modelStatus.state == VoiceModelState.PREPARING_ENGINE
                    ) {
                        if (modelStatus.state == VoiceModelState.PREPARING_ENGINE) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = { modelStatus.progressPercent / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                            )
                        }
                        val progressLabel = when (modelStatus.state) {
                            VoiceModelState.EXTRACTING -> "${modelStatus.progressPercent}% (A extrair ficheiros do modelo…)"
                            VoiceModelState.VERIFYING -> "${modelStatus.progressPercent}% (A verificar integridade…)"
                            VoiceModelState.PREPARING_ENGINE -> "A preparar motor neural OfflineTts…"
                            else -> "${modelStatus.progressPercent}% (${VoiceModelManager.formatMb(modelStatus.downloadedBytes)} / ${VoiceModelManager.formatMb(modelStatus.totalBytes)})"
                        }
                        Text(
                            text = progressLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!modelStatus.sha256.isNullOrBlank()) {
                        Text(
                            text = "SHA-256: ${modelStatus.sha256.take(24)}…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (modelStatus.extractedReady) {
                        Text(
                            text = "Ficheiros verificados: ONNX, tokens.txt e espeak-ng-data (pt).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else if (modelStatus.missingAssets.isNotEmpty() && modelStatus.state == VoiceModelState.ARCHIVE_ONLY) {
                        Text(
                            text = "Arquivo preservado. Falta extrair: ${modelStatus.missingAssets.joinToString(", ")}.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!modelStatus.errorMessage.isNullOrBlank()) {
                        Text(
                            text = modelStatus.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Text(
                        text = modelStatus.nativeRuntimeNote.ifBlank { modelStatus.spec.notes },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val isBusy = modelStatus.state == VoiceModelState.DOWNLOADING ||
                        modelStatus.state == VoiceModelState.VERIFYING ||
                        modelStatus.state == VoiceModelState.EXTRACTING ||
                        modelStatus.state == VoiceModelState.PREPARING_ENGINE

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when (modelStatus.state) {
                            VoiceModelState.DOWNLOADING,
                            VoiceModelState.VERIFYING,
                            VoiceModelState.EXTRACTING,
                            VoiceModelState.PREPARING_ENGINE -> {
                                OutlinedButton(
                                    onClick = onCancelDownload,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("voice_model_cancel_button"),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Filled.Stop, contentDescription = null)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (modelStatus.state == VoiceModelState.DOWNLOADING) "Cancelar transferência" else "Cancelar")
                                }
                            }
                            VoiceModelState.ARCHIVE_ONLY -> {
                                Button(
                                    onClick = onStartDownload,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("voice_model_extract_button"),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Extrair modelo existente")
                                }
                                OutlinedButton(
                                    onClick = { showDeleteConfirm = true },
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("voice_model_delete_button"),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = "Apagar modelo")
                                }
                            }
                            VoiceModelState.READY, VoiceModelState.PLAYING -> {
                                OutlinedButton(
                                    onClick = { showDeleteConfirm = true },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("voice_model_delete_button"),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = null)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Apagar modelo")
                                }
                            }
                            VoiceModelState.NOT_INSTALLED, VoiceModelState.ERROR -> {
                                Button(
                                    onClick = onStartDownload,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("voice_model_download_button"),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Filled.Download, contentDescription = null)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (modelStatus.state == VoiceModelState.ERROR) "Tentar novamente" else "Instalar modelo Tugão")
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onVerifyModel,
                            enabled = !isBusy,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("voice_model_verify_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Filled.Verified, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Verificar modelo")
                        }
                        OutlinedButton(
                            onClick = onRepairModel,
                            enabled = !isBusy,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("voice_model_repair_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Filled.Build, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Reparar modelo")
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    OutlinedButton(
                        onClick = { showDiagnostics = !showDiagnostics },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("voice_motor_diagnostics_toggle"),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            imageVector = if (showDiagnostics) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (showDiagnostics) "Ocultar detalhes técnicos" else "Ver detalhes técnicos")
                    }

                    if (showDiagnostics) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                                .testTag("voice_motor_diagnostics_panel")
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text("ABI do dispositivo: ${diagnostics.deviceAbi}", style = MaterialTheme.typography.bodySmall)
                                Text("Runtime: ${diagnostics.runtimeVersion}", style = MaterialTheme.typography.bodySmall)
                                Text("Ficheiros: ${diagnostics.assetsStatus}", style = MaterialTheme.typography.bodySmall)
                                Text("Inicialização: ${diagnostics.initResult}", style = MaterialTheme.typography.bodySmall)
                                val peakText = String.format(Locale.US, "%.4f", diagnostics.lastPeakAmplitude)
                                Text(
                                    "Última síntese: samples=${diagnostics.lastSamplesCount}, sr=${diagnostics.lastSampleRateHz} Hz, pico=$peakText",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Text(
                                    "Tempos: prep=${diagnostics.lastPrepTimeMs} ms, geração=${diagnostics.lastGenTimeMs} ms",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                if (!diagnostics.lastPlaybackError.isNullOrBlank()) {
                                    Text(
                                        "Erro de reprodução: ${diagnostics.lastPlaybackError}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                                if (!diagnostics.lastTechnicalError.isNullOrBlank()) {
                                    Text(
                                        "Causa exacta: ${diagnostics.lastTechnicalError}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }

                // Vozes nativas Android disponíveis
                SectionCard {
                    SectionHeader(
                        title = "Vozes nativas instaladas no Android",
                        subtitle = if (nativeVoices.isEmpty()) "Nenhuma voz listada ainda (carrega ao abrir ou testar)." else "Prioridade automática para vozes masculinas em português."
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = settings.voiceSelectedNativeName.isBlank(),
                            onClick = { onSelectNativeVoice("") },
                            label = { Text("Automática (Masculina PT)") },
                            modifier = Modifier.testTag("voice_native_auto")
                        )
                        nativeVoices.forEach { voice ->
                            FilterChip(
                                selected = settings.voiceSelectedNativeName == voice.name,
                                onClick = { onSelectNativeVoice(voice.name) },
                                label = { Text(voice.label) },
                                modifier = Modifier.testTag("voice_native_${voice.name.take(18)}")
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = "Nota honesta: o modelo Piper Tugão medium (pt-PT masculino) não suporta tags de respiração. A geração de áudio usa sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION} (espeak-ng embutido em libsherpa-onnx-jni.so) offline; só mostra \"Neural Offline activo\" após inicialização, validação das amostras e reprodução real. O ajuste de tonalidade (Pitch) aplica-se apenas ao Android TTS. Em caso de falha no dispositivo, a causa exacta aparece nos detalhes técnicos e a IA GG usa o Android TTS Masculino como alternativa.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}
