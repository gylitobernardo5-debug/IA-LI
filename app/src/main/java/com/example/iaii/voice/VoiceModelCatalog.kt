package com.example.iaii.voice

/**
 * Catálogo verificado de modelos neuronais offline de voz masculina em português.
 * Modelo principal: vits-piper-pt_PT-tugao-medium (Piper / sherpa-onnx VITS, pt_PT, masculino).
 *
 * NOTA CRÍTICA DE COMPATIBILIDADE:
 * - Usa k2-fsa/sherpa-onnx **v1.13.8** (última série v1.x com frontend `PiperPhonemizeLexicon` / `espeak-ng` embutido).
 * - A série v2.0.x removeu o frontend espeak-ng e devolve áudio vazio (samples=0, sr=0) para modelos Piper
 *   que não fornecem `phoneme_codepoints` externos.
 *
 * Fontes verificadas:
 *  - https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-static-link-onnxruntime-1.13.8.aar
 *  - https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pt_PT-tugao-medium.tar.bz2
 *  - https://huggingface.co/csukuangfj/vits-piper-pt_PT-tugao-medium
 *  - Dataset original (OHF-Voice/voice-datasets): CC0
 *  - Motor sherpa-onnx: Apache 2.0
 */
data class VoiceModelSpec(
    val id: String,
    val displayName: String,
    val languageTag: String,
    val gender: String,
    val architecture: String,
    val quality: String,
    val sampleRateHz: Int,
    val approximateSizeBytes: Long,
    val expectedArchiveSha256: String,
    val downloadUrl: String,
    val archiveFileName: String,
    val localFolderName: String,
    val onnxFileName: String,
    val tokensFileName: String,
    val configJsonFileName: String,
    val espeakDataDirName: String,
    val license: String,
    val sourcePage: String,
    val supportsBreathTags: Boolean,
    val sherpaOnnxVersion: String,
    val notes: String
)

object VoiceModelCatalog {
    const val TUGAO_MODEL_ID = "vits-piper-pt_PT-tugao-medium"
    const val SHERPA_ONNX_VERSION = "1.13.8"
    const val SHERPA_ONNX_AAR_FILE = "sherpa-onnx-static-link-onnxruntime-1.13.8.aar"
    const val SHERPA_ONNX_AAR_SHA256 = "b22c3fc1b6a45666d28892bb2f7694beeb77a8362d7ebd77c1a5431ec9435471"
    const val TUGAO_ARCHIVE_SHA256 = "6b4f0a7bfc957bef26d6ac0703a8fa1ba659c8ab2df8b294f20206551859070c"
    const val TUGAO_ARCHIVE_EXACT_BYTES = 67_195_014L

    val defaultModel = VoiceModelSpec(
        id = TUGAO_MODEL_ID,
        displayName = "Tugão (pt-PT Masculino Neural)",
        languageTag = "pt-PT",
        gender = "Masculino",
        architecture = "VITS / Piper (sherpa-onnx $SHERPA_ONNX_VERSION + espeak-ng)",
        quality = "Medium (22.05 kHz)",
        sampleRateHz = 22050,
        approximateSizeBytes = TUGAO_ARCHIVE_EXACT_BYTES,
        expectedArchiveSha256 = TUGAO_ARCHIVE_SHA256,
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pt_PT-tugao-medium.tar.bz2",
        archiveFileName = "vits-piper-pt_PT-tugao-medium.tar.bz2",
        // Evita acentos (ã) no caminho local para evitar falhas de carregamento no Linux/Android
        localFolderName = "vits-piper-pt_PT-tugao-medium",
        onnxFileName = "pt_PT-tugao-medium.onnx",
        tokensFileName = "tokens.txt",
        configJsonFileName = "pt_PT-tugao-medium.onnx.json",
        espeakDataDirName = "espeak-ng-data",
        license = "Dataset CC0 • Runtime sherpa-onnx Apache 2.0",
        sourcePage = "https://huggingface.co/csukuangfj/vits-piper-pt_PT-tugao-medium",
        supportsBreathTags = false,
        sherpaOnnxVersion = SHERPA_ONNX_VERSION,
        notes = "Voz masculina natural em português europeu (compatível com pt-MZ/pt-PT). Não suporta tags de respiração. Usa sherpa-onnx $SHERPA_ONNX_VERSION com espeak-ng embutido e ONNX Runtime ligado estaticamente para armeabi-v7a."
    )

    val allModels: List<VoiceModelSpec> = listOf(defaultModel)

    fun findById(id: String): VoiceModelSpec? = allModels.firstOrNull { it.id == id }
}
