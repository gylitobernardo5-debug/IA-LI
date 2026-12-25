package com.example.iaii.voice

import android.content.Context
import android.os.Build
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

sealed class PiperRuntimeStatus {
    data object Ready : PiperRuntimeStatus()
    data class Unavailable(val reason: String, val missingNativeLib: Boolean) : PiperRuntimeStatus()
}

data class PiperModelAssets(
    val onnxFile: File?,
    val tokensFile: File?,
    val espeakDataDir: File?,
    val configJsonFile: File?,
    val hasPortugueseDict: Boolean,
    val missingItems: List<String>
) {
    val allReady: Boolean
        get() = missingItems.isEmpty() && onnxFile != null && tokensFile != null && espeakDataDir != null
}

sealed class PiperInitResult {
    data class Initialized(val sampleRateHz: Int, val numSpeakers: Int, val version: String) : PiperInitResult()
    data class Failed(val reason: String) : PiperInitResult()
}

/**
 * Motor neural offline REAL baseado em k2-fsa/sherpa-onnx v2.0.4 (`libsherpa-onnx-jni.so`,
 * ONNX Runtime ligado estaticamente) + modelo Piper VITS Tugão (pt-PT masculino).
 *
 * Regras rigorosas:
 * - Nunca finge síntese neuronal nem usa gravações pré-feitas.
 * - Só reporta pronto/activo quando a biblioteca nativa está carregada E `OfflineTts` foi
 *   realmente inicializado com `sampleRate() > 0`.
 * - Apanha `Throwable` (incluindo `UnsatisfiedLinkError`) para reportar o erro exacto sem crashar a app.
 */
class PiperSherpaEngine(context: Context) {
    private val appContext = context.applicationContext
    private val engineLock = Any()

    @Volatile
    private var nativeLibLoaded: Boolean? = null

    @Volatile
    private var loadError: String? = null

    @Volatile
    private var activeTts: OfflineTts? = null

    @Volatile
    private var activeAssetKey: String? = null

    @Volatile
    private var initializedSampleRate: Int = 0

    @Volatile
    private var initializedSpeakers: Int = 0

    @Volatile
    private var lastInitError: String? = null

    fun isInitialized(): Boolean = activeTts != null && initializedSampleRate > 0

    fun getLastInitError(): String? = lastInitError

    fun checkNativeLibrary(): PiperRuntimeStatus {
        val loaded = nativeLibLoaded ?: tryLoadNative().also { nativeLibLoaded = it }
        if (!loaded) {
            val abis = Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty().ifBlank { "desconhecido" }
            val detail = loadError?.let { " ($it)" }.orEmpty()
            return PiperRuntimeStatus.Unavailable(
                reason = "Falha ao carregar libsherpa-onnx-jni.so (sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION}) para ABI [$abis]$detail.",
                missingNativeLib = true
            )
        }
        return PiperRuntimeStatus.Ready
    }

    fun checkReadiness(modelPath: File?): PiperRuntimeStatus {
        val nativeStatus = checkNativeLibrary()
        if (nativeStatus is PiperRuntimeStatus.Unavailable) return nativeStatus

        val dir = when {
            modelPath == null -> return PiperRuntimeStatus.Unavailable(
                reason = "Modelo Tugão ainda não está extraído no dispositivo.",
                missingNativeLib = false
            )
            modelPath.isDirectory -> modelPath
            else -> modelPath.parentFile ?: return PiperRuntimeStatus.Unavailable(
                reason = "Pasta do modelo Tugão inválida.",
                missingNativeLib = false
            )
        }

        val assets = findModelAssets(dir)
        if (!assets.allReady) {
            val missing = assets.missingItems.joinToString(", ")
            return PiperRuntimeStatus.Unavailable(
                reason = "Ficheiros do modelo Tugão incompletos ou ainda não extraídos: $missing.",
                missingNativeLib = false
            )
        }
        return PiperRuntimeStatus.Ready
    }

    /**
     * Cria realmente o motor `OfflineTts` com os ficheiros extraídos do Tugão e valida
     * `sampleRate()` e `numSpeakers()`. Só devolve `Initialized` se o motor real nascer sem erros.
     */
    fun initializeAndVerify(modelDir: File): PiperInitResult {
        val readiness = checkReadiness(modelDir)
        if (readiness is PiperRuntimeStatus.Unavailable) {
            lastInitError = readiness.reason
            return PiperInitResult.Failed(readiness.reason)
        }

        val assets = findModelAssets(modelDir)
        val onnx = assets.onnxFile ?: return failInit("Ficheiro ONNX do modelo Tugão não encontrado.")
        val tokens = assets.tokensFile ?: return failInit("Ficheiro tokens.txt não encontrado.")
        val espeakDir = assets.espeakDataDir ?: return failInit("Pasta espeak-ng-data não encontrada.")

        val key = "${onnx.absolutePath}|${onnx.length()}|${tokens.absolutePath}|${espeakDir.absolutePath}"
        synchronized(engineLock) {
            val existing = activeTts
            if (existing != null && activeAssetKey == key && initializedSampleRate > 0) {
                return PiperInitResult.Initialized(
                    sampleRateHz = initializedSampleRate,
                    numSpeakers = initializedSpeakers,
                    version = VoiceModelCatalog.SHERPA_ONNX_VERSION
                )
            }

            releaseLocked()

            return try {
                // Calibração exacta de pt_PT-tugao-medium.onnx.json
                val vitsConfig = OfflineTtsVitsModelConfig(
                    model = onnx.absolutePath,
                    lexicon = "",
                    tokens = tokens.absolutePath,
                    dataDir = espeakDir.absolutePath,
                    dictDir = "",
                    noiseScale = DEFAULT_NOISE_SCALE,
                    noiseScaleW = DEFAULT_NOISE_SCALE_W,
                    lengthScale = DEFAULT_LENGTH_SCALE
                )
                val modelConfig = OfflineTtsModelConfig(
                    vits = vitsConfig,
                    numThreads = recommendedThreads(),
                    debug = false,
                    provider = "cpu"
                )
                val ttsConfig = OfflineTtsConfig(
                    model = modelConfig,
                    maxNumSentences = 1,
                    silenceScale = 0.2f
                )
                val instance = OfflineTts(assetManager = null, config = ttsConfig)
                val sr = instance.sampleRate()
                val speakers = instance.numSpeakers().coerceAtLeast(1)
                if (sr <= 0) {
                    runCatching { instance.release() }
                    failInit("OfflineTts inicializou com taxa de amostragem inválida ($sr Hz).")
                } else {
                    activeTts = instance
                    activeAssetKey = key
                    initializedSampleRate = sr
                    initializedSpeakers = speakers
                    lastInitError = null
                    PiperInitResult.Initialized(
                        sampleRateHz = sr,
                        numSpeakers = speakers,
                        version = VoiceModelCatalog.SHERPA_ONNX_VERSION
                    )
                }
            } catch (t: Throwable) {
                releaseLocked()
                val msg = buildDetailedError("Falha ao inicializar OfflineTts (sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION})", t)
                lastInitError = msg
                PiperInitResult.Failed(msg)
            }
        }
    }

    /**
     * Gera áudio WAV NOVO em tempo real com o modelo neural Tugão (sem gravações estáticas).
     * Deve ser chamado fora da thread principal.
     */
    fun synthesizeToWavOrFail(
        text: String,
        modelDir: File,
        speechRate: Float,
        outputFile: File
    ): Result<File> {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return Result.failure(IllegalArgumentException("Texto vazio para síntese neural."))
        }

        val initResult = initializeAndVerify(modelDir)
        if (initResult is PiperInitResult.Failed) {
            return Result.failure(IllegalStateException(initResult.reason))
        }

        val safeSpeed = speechRate.coerceIn(0.6f, 1.6f)
        return synchronized(engineLock) {
            val tts = activeTts
                ?: return@synchronized Result.failure(IllegalStateException("Instância OfflineTts indisponível após inicialização."))
            try {
                outputFile.parentFile?.mkdirs()
                if (outputFile.exists()) outputFile.delete()

                val audio = tts.generate(
                    text = cleanText,
                    sid = 0,
                    speed = safeSpeed
                )
                if (audio.samples.isEmpty() || audio.sampleRate <= 0) {
                    return@synchronized Result.failure(
                        IllegalStateException("Motor neural devolveu áudio vazio (samples=${audio.samples.size}, sr=${audio.sampleRate}).")
                    )
                }
                val saved = audio.save(outputFile.absolutePath)
                if (!saved || !outputFile.exists() || outputFile.length() <= 44L) {
                    outputFile.delete()
                    return@synchronized Result.failure(
                        IllegalStateException("Não foi possível gravar o ficheiro WAV gerado em ${outputFile.name}.")
                    )
                }
                Result.success(outputFile)
            } catch (t: Throwable) {
                runCatching { outputFile.delete() }
                val msg = buildDetailedError("Falha na síntese neural offline", t)
                lastInitError = msg
                Result.failure(IllegalStateException(msg, t))
            }
        }
    }

    fun release() {
        synchronized(engineLock) {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        val old = activeTts
        activeTts = null
        activeAssetKey = null
        initializedSampleRate = 0
        initializedSpeakers = 0
        if (old != null) {
            runCatching { old.release() }
        }
    }

    private fun failInit(reason: String): PiperInitResult.Failed {
        lastInitError = reason
        return PiperInitResult.Failed(reason)
    }

    private fun tryLoadNative(): Boolean {
        return try {
            System.loadLibrary("sherpa-onnx-jni")
            loadError = null
            true
        } catch (t: Throwable) {
            loadError = "${t::class.java.simpleName}: ${t.message ?: "erro desconhecido"}"
            false
        }
    }

    private fun buildDetailedError(prefix: String, t: Throwable): String {
        val type = t::class.java.simpleName
        val detail = t.message?.takeIf { it.isNotBlank() } ?: "sem detalhes adicionais"
        return "$prefix — $type: $detail"
    }

    companion object {
        const val DEFAULT_NOISE_SCALE = 0.667f
        const val DEFAULT_NOISE_SCALE_W = 0.8f
        const val DEFAULT_LENGTH_SCALE = 1.0f

        fun recommendedThreads(): Int {
            // Mantém 1–2 threads para evitar aquecimento/pressão de RAM no Itel A50 (ARMv7)
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            return if (cores >= 4) 2 else 1
        }

        fun findOnnxFile(modelDir: File): File? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            val preferred = File(modelDir, VoiceModelCatalog.defaultModel.onnxFileName)
            if (preferred.isFile && preferred.length() > 1_000_000L) return preferred
            return modelDir.walkTopDown()
                .maxDepth(3)
                .firstOrNull { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 1_000_000L }
        }

        fun findModelAssets(modelDir: File): PiperModelAssets {
            if (!modelDir.exists() || !modelDir.isDirectory) {
                return PiperModelAssets(
                    onnxFile = null,
                    tokensFile = null,
                    espeakDataDir = null,
                    configJsonFile = null,
                    hasPortugueseDict = false,
                    missingItems = listOf("pt_PT-tugao-medium.onnx", "tokens.txt", "espeak-ng-data")
                )
            }
            val onnx = findOnnxFile(modelDir)
            val searchRoot = onnx?.parentFile ?: modelDir
            val tokens = File(searchRoot, VoiceModelCatalog.defaultModel.tokensFileName)
                .takeIf { it.isFile && it.length() > 0L }
                ?: modelDir.walkTopDown().maxDepth(3)
                    .firstOrNull { it.isFile && it.name == VoiceModelCatalog.defaultModel.tokensFileName && it.length() > 0L }

            val configJson = File(searchRoot, VoiceModelCatalog.defaultModel.configJsonFileName)
                .takeIf { it.isFile && it.length() > 0L }
                ?: modelDir.walkTopDown().maxDepth(3)
                    .firstOrNull { it.isFile && it.name.endsWith(".onnx.json", ignoreCase = true) && it.length() > 0L }

            val espeakDir = File(searchRoot, VoiceModelCatalog.defaultModel.espeakDataDirName)
                .takeIf { it.isDirectory }
                ?: modelDir.walkTopDown().maxDepth(3)
                    .firstOrNull { it.isDirectory && it.name == VoiceModelCatalog.defaultModel.espeakDataDirName }

            val hasCoreEspeak = espeakDir != null &&
                File(espeakDir, "phontab").isFile &&
                File(espeakDir, "phondata").isFile &&
                File(espeakDir, "phonindex").isFile

            val hasPtDict = espeakDir != null &&
                (File(espeakDir, "pt_dict").isFile || File(espeakDir, "lang/roa/pt").isFile)

            val missing = buildList {
                if (onnx == null) add("pt_PT-tugao-medium.onnx")
                if (tokens == null) add("tokens.txt")
                if (espeakDir == null) {
                    add("espeak-ng-data")
                } else {
                    if (!hasCoreEspeak) add("espeak-ng-data (phontab/phondata/phonindex)")
                    if (!hasPtDict) add("espeak-ng-data/pt_dict")
                }
            }
            return PiperModelAssets(
                onnxFile = onnx,
                tokensFile = tokens,
                espeakDataDir = espeakDir,
                configJsonFile = configJson,
                hasPortugueseDict = hasPtDict,
                missingItems = missing
            )
        }
    }
}
