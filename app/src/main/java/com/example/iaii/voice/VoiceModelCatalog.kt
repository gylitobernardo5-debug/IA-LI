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
enum class VoiceModelArchitecture {
    VITS_PIPER,
    SUPERTONIC_3
}

data class SupertonicVoicePreset(
    val speakerId: Int,
    val code: String,
    val labelPt: String,
    val styleHint: String
)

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
    val notes: String,
    val architectureType: VoiceModelArchitecture = VoiceModelArchitecture.VITS_PIPER,
    val requiredFiles: List<String> = emptyList()
)

object VoiceModelCatalog {
    const val TUGAO_MODEL_ID = "vits-piper-pt_PT-tugao-medium"
    const val SUPERTONIC_MODEL_ID = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
    const val SHERPA_ONNX_VERSION = "1.13.8"
    const val SHERPA_ONNX_AAR_FILE = "sherpa-onnx-static-link-onnxruntime-1.13.8.aar"
    const val SHERPA_ONNX_AAR_SHA256 = "b22c3fc1b6a45666d28892bb2f7694beeb77a8362d7ebd77c1a5431ec9435471"
    const val TUGAO_ARCHIVE_SHA256 = "6b4f0a7bfc957bef26d6ac0703a8fa1ba659c8ab2df8b294f20206551859070c"
    const val TUGAO_ARCHIVE_EXACT_BYTES = 67_195_014L
    const val SUPERTONIC_ARCHIVE_EXACT_BYTES = 128_774_318L

    /**
     * Vozes masculinas oficiais incluídas em `voice.bin` do Supertonic 3
     * (ordem alfabética: F1..F5 nos IDs 0..4, M1..M5 nos IDs 5..9).
     */
    val supertonicMaleVoices: List<SupertonicVoicePreset> = listOf(
        SupertonicVoicePreset(5, "M1", "Masculina 1 (Equilibrada)", "Natural e clara para conversa diária"),
        SupertonicVoicePreset(6, "M2", "Masculina 2 (Grave)", "Tom mais calmo e profissional"),
        SupertonicVoicePreset(7, "M3", "Masculina 3 (Dinâmica)", "Mais expressiva para respostas rápidas"),
        SupertonicVoicePreset(8, "M4", "Masculina 4 (Suave)", "Dicção leve para leitura contínua"),
        SupertonicVoicePreset(9, "M5", "Masculina 5 (Firme)", "Boa presença para comandos e alertas")
    )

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
        notes = "Voz masculina natural em português europeu (compatível com pt-MZ/pt-PT). Não suporta tags de respiração. Usa sherpa-onnx $SHERPA_ONNX_VERSION com espeak-ng embutido e ONNX Runtime ligado estaticamente para armeabi-v7a.",
        architectureType = VoiceModelArchitecture.VITS_PIPER,
        requiredFiles = listOf("pt_PT-tugao-medium.onnx", "tokens.txt", "espeak-ng-data")
    )

    val supertonicModel = VoiceModelSpec(
        id = SUPERTONIC_MODEL_ID,
        displayName = "Supertonic 3 INT8 (Multilíngue pt)",
        languageTag = "pt",
        gender = "Masculino (M1–M5)",
        architecture = "Supertonic 3 INT8 (sherpa-onnx $SHERPA_ONNX_VERSION)",
        quality = "INT8 (44.1 kHz, 5 vozes masculinas)",
        sampleRateHz = 44100,
        approximateSizeBytes = SUPERTONIC_ARCHIVE_EXACT_BYTES,
        expectedArchiveSha256 = "", // Calculado e registado no dispositivo após transferência
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
        archiveFileName = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
        localFolderName = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11",
        onnxFileName = "vector_estimator.int8.onnx",
        tokensFileName = "unicode_indexer.bin",
        configJsonFileName = "tts.json",
        espeakDataDirName = "",
        license = "Pesos: OpenRAIL-M (Supertone) • Runtime sherpa-onnx: Apache 2.0",
        sourcePage = "https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models",
        supportsBreathTags = false,
        sherpaOnnxVersion = SHERPA_ONNX_VERSION,
        notes = "Suporta 31 idiomas incluindo português (pt) e 5 vozes masculinas (M1–M5) no ficheiro voice.bin. Transferência ~122.8 MB. Mantém Tugão como alternativa até validar velocidade e qualidade no Itel A50 (armeabi-v7a).",
        architectureType = VoiceModelArchitecture.SUPERTONIC_3,
        requiredFiles = listOf(
            "duration_predictor.int8.onnx",
            "text_encoder.int8.onnx",
            "vector_estimator.int8.onnx",
            "vocoder.int8.onnx",
            "tts.json",
            "unicode_indexer.bin",
            "voice.bin"
        )
    )

    val allModels: List<VoiceModelSpec> = listOf(defaultModel, supertonicModel)

    fun findById(id: String): VoiceModelSpec? = allModels.firstOrNull { it.id == id }
}
