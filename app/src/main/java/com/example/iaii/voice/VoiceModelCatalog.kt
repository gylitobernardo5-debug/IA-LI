package com.example.iaii.voice

/**
 * Catálogo verificado de modelos neuronais offline de voz masculina em português.
 * Modelo principal: vits-piper-pt_PT-tugao-medium (Piper / sherpa-onnx VITS, pt_PT, masculino).
 * Fontes verificadas:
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
    val downloadUrl: String,
    val archiveFileName: String,
    val localFolderName: String,
    val onnxFileName: String,
    val license: String,
    val sourcePage: String,
    val supportsBreathTags: Boolean,
    val notes: String
)

object VoiceModelCatalog {
    const val TUGAO_MODEL_ID = "vits-piper-pt_PT-tugao-medium"

    val defaultModel = VoiceModelSpec(
        id = TUGAO_MODEL_ID,
        displayName = "Tugão (pt-PT Masculino Neural)",
        languageTag = "pt-PT",
        gender = "Masculino",
        architecture = "VITS / Piper (sherpa-onnx)",
        quality = "Medium (22.05 kHz)",
        sampleRateHz = 22050,
        approximateSizeBytes = 66_400_000L, // ~63.3 MB ONNX + tokens/espeak-ng-data
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pt_PT-tugao-medium.tar.bz2",
        archiveFileName = "vits-piper-pt_PT-tugao-medium.tar.bz2",
        // Evita acentos (ã) no caminho local para evitar falhas de carregamento no Linux/Android
        localFolderName = "vits-piper-pt_PT-tugao-medium",
        onnxFileName = "pt_PT-tugao-medium.onnx",
        license = "Dataset CC0 • Runtime sherpa-onnx Apache 2.0",
        sourcePage = "https://huggingface.co/csukuangfj/vits-piper-pt_PT-tugao-medium",
        supportsBreathTags = false,
        notes = "Voz masculina natural em português europeu (compatível com pt-MZ/pt-PT). Não suporta tags de respiração. A síntese offline requer a biblioteca nativa libsherpa-onnx-jni.so compatível com o ABI do aparelho (ex.: armeabi-v7a)."
    )

    val allModels: List<VoiceModelSpec> = listOf(defaultModel)

    fun findById(id: String): VoiceModelSpec? = allModels.firstOrNull { it.id == id }
}
