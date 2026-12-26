package com.example.iaii.voice

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.abs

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
    val missingItems: List<String>,
    val onnxSizeBytes: Long = 0L
) {
    val allReady: Boolean
        get() = missingItems.isEmpty() && onnxFile != null && tokensFile != null && espeakDataDir != null

    val isFullSizeOnnx: Boolean
        get() = onnxSizeBytes >= 40_000_000L

    fun summary(): String {
        if (!allReady) {
            return "Incompleto (falta: ${missingItems.joinToString(", ")})"
        }
        val onnxMb = String.format(java.util.Locale.US, "%.1f MB", onnxSizeBytes.toDouble() / (1024.0 * 1024.0))
        val dictNote = if (hasPortugueseDict) "pt_dict/roa/pt OK" else "sem pt_dict"
        return "ONNX $onnxMb, tokens.txt OK, espeak-ng-data OK ($dictNote)"
    }
}

data class SupertonicModelAssets(
    val durationPredictor: File?,
    val textEncoder: File?,
    val vectorEstimator: File?,
    val vocoder: File?,
    val ttsJson: File?,
    val unicodeIndexer: File?,
    val voiceStyle: File?,
    val missingItems: List<String>,
    val totalSizeBytes: Long = 0L
) {
    val allReady: Boolean
        get() = missingItems.isEmpty() &&
            durationPredictor != null &&
            textEncoder != null &&
            vectorEstimator != null &&
            vocoder != null &&
            ttsJson != null &&
            unicodeIndexer != null &&
            voiceStyle != null

    fun summary(): String {
        if (!allReady) {
            return "Supertonic incompleto (falta: ${missingItems.joinToString(", ")})"
        }
        val mb = String.format(java.util.Locale.US, "%.1f MB", totalSizeBytes.toDouble() / (1024.0 * 1024.0))
        return "Supertonic 3 INT8 OK ($mb, 7/7 ficheiros prontos)"
    }
}

sealed class PiperInitResult {
    data class Initialized(
        val sampleRateHz: Int,
        val numSpeakers: Int,
        val version: String,
        val prepTimeMs: Long
    ) : PiperInitResult()

    data class Failed(val reason: String) : PiperInitResult()
}

data class VoiceDiagnostics(
    val deviceAbi: String = "a verificar",
    val runtimeVersion: String = "sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION}",
    val assetsStatus: String = "Não verificado",
    val initResult: String = "Não inicializado",
    val lastSamplesCount: Int = 0,
    val lastSampleRateHz: Int = 0,
    val lastPeakAmplitude: Float = 0f,
    val lastPrepTimeMs: Long = 0L,
    val lastGenTimeMs: Long = 0L,
    val lastPlaybackError: String? = null,
    val lastTechnicalError: String? = null
)

/**
 * Motor neural offline REAL baseado em k2-fsa/sherpa-onnx **v1.13.8** (com `PiperPhonemizeLexicon`
 * e `espeak-ng` embutidos na `libsherpa-onnx-jni.so`, ONNX Runtime ligado estaticamente).
 *
 * NOTA: A série v2.0.x removeu o frontend espeak-ng e devolvia `(samples=0, sr=0)`.
 * A série v1.13.8 inclui `espeak-ng-data`, `phontab` e `pt_dict` directamente na biblioteca nativa ARMv7.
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

    @Volatile
    private var hasVerifiedAudioPlayback: Boolean = false

    private val _diagnostics = MutableStateFlow(
        VoiceDiagnostics(
            deviceAbi = readSupportedAbis(),
            runtimeVersion = "sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION} (espeak-ng embutido)"
        )
    )
    val diagnostics: StateFlow<VoiceDiagnostics> = _diagnostics.asStateFlow()

    fun isInitialized(): Boolean = activeTts != null && initializedSampleRate > 0

    fun isOperationalWithAudio(): Boolean = isInitialized() && hasVerifiedAudioPlayback

    fun getLastInitError(): String? = lastInitError

    fun recordPlaybackError(error: String?) {
        _diagnostics.value = _diagnostics.value.copy(
            lastPlaybackError = error,
            lastTechnicalError = error ?: _diagnostics.value.lastTechnicalError
        )
        if (!error.isNullOrBlank()) {
            Log.w(TAG, "playback_error=$error")
        }
    }

    fun markAudioPlaybackVerified() {
        hasVerifiedAudioPlayback = true
    }

    fun checkNativeLibrary(): PiperRuntimeStatus {
        val loaded = nativeLibLoaded ?: tryLoadNative().also { nativeLibLoaded = it }
        if (!loaded) {
            val abis = readSupportedAbis()
            val detail = loadError?.let { " ($it)" }.orEmpty()
            val reason = "Falha ao carregar libsherpa-onnx-jni.so (sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION}) para ABI [$abis]$detail."
            _diagnostics.value = _diagnostics.value.copy(
                deviceAbi = abis,
                initResult = "Falha no carregamento nativo",
                lastTechnicalError = reason
            )
            return PiperRuntimeStatus.Unavailable(reason = reason, missingNativeLib = true)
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
        _diagnostics.value = _diagnostics.value.copy(assetsStatus = assets.summary())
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
     * Deve ser chamado APENAS em thread de fundo (Dispatchers.IO).
     * Valida rigorosamente TODOS os ficheiros `espeak-ng-data` antes de criar `OfflineTts`
     * (evita `SHERPA_ONNX_EXIT(-1)` no `std::call_once` interno de `InitEspeak`).
     */
    fun initializeAndVerify(modelDir: File): PiperInitResult {
        val readiness = checkReadiness(modelDir)
        if (readiness is PiperRuntimeStatus.Unavailable) {
            lastInitError = readiness.reason
            _diagnostics.value = _diagnostics.value.copy(
                initResult = "Falha na preparação",
                lastTechnicalError = readiness.reason
            )
            return PiperInitResult.Failed(readiness.reason)
        }

        val assets = findModelAssets(modelDir)
        val onnx = assets.onnxFile ?: return failInit("Ficheiro ONNX do modelo Tugão não encontrado.")
        val tokens = assets.tokensFile ?: return failInit("Ficheiro tokens.txt não encontrado.")
        val espeakDir = assets.espeakDataDir ?: return failInit("Pasta espeak-ng-data não encontrada.")

        val key = "${onnx.absolutePath}|${onnx.length()}|${tokens.absolutePath}|${tokens.length()}|${espeakDir.absolutePath}"
        synchronized(engineLock) {
            val existing = activeTts
            if (existing != null && activeAssetKey == key && initializedSampleRate > 0) {
                return PiperInitResult.Initialized(
                    sampleRateHz = initializedSampleRate,
                    numSpeakers = initializedSpeakers,
                    version = VoiceModelCatalog.SHERPA_ONNX_VERSION,
                    prepTimeMs = _diagnostics.value.lastPrepTimeMs
                )
            }

            releaseLocked()
            val startMs = SystemClock.elapsedRealtime()
            return try {
                // Caminhos absolutos obrigatórios para espeak-ng no Android
                val vitsConfig = OfflineTtsVitsModelConfig(
                    model = onnx.absolutePath,
                    lexicon = "",
                    tokens = tokens.absolutePath,
                    dataDir = espeakDir.absolutePath.trimEnd('/'),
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
                    silenceScale = DEFAULT_SILENCE_SCALE
                )

                val instance = OfflineTts(assetManager = null, config = ttsConfig)
                val sr = instance.sampleRate()
                val speakers = instance.numSpeakers().coerceAtLeast(1)
                val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)

                if (sr <= 0) {
                    runCatching { instance.release() }
                    failInit("OfflineTts inicializou com taxa de amostragem inválida ($sr Hz).")
                } else {
                    activeTts = instance
                    activeAssetKey = key
                    initializedSampleRate = sr
                    initializedSpeakers = speakers
                    lastInitError = null
                    val initMsg = "OK ($sr Hz, $speakers voz, ${elapsedMs}ms)"
                    _diagnostics.value = _diagnostics.value.copy(
                        assetsStatus = assets.summary(),
                        initResult = initMsg,
                        lastPrepTimeMs = elapsedMs,
                        lastTechnicalError = null
                    )
                    Log.i(TAG, "init_ok abi=${readSupportedAbis()} rt=${VoiceModelCatalog.SHERPA_ONNX_VERSION} sr=$sr speakers=$speakers threads=${modelConfig.numThreads} prepMs=$elapsedMs")
                    PiperInitResult.Initialized(
                        sampleRateHz = sr,
                        numSpeakers = speakers,
                        version = VoiceModelCatalog.SHERPA_ONNX_VERSION,
                        prepTimeMs = elapsedMs
                    )
                }
            } catch (t: Throwable) {
                releaseLocked()
                val msg = buildDetailedError("Falha ao inicializar OfflineTts (sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION})", t)
                Log.w(TAG, "init_fail $msg")
                failInit(msg)
            }
        }
    }

    /**
     * Gera áudio WAV NOVO em tempo real com o modelo neural Tugão (sem gravações estáticas).
     * Deve ser chamado APENAS em thread de fundo (Dispatchers.IO).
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
            val startMs = SystemClock.elapsedRealtime()
            try {
                outputFile.parentFile?.mkdirs()
                if (outputFile.exists()) outputFile.delete()

                val audio = tts.generate(
                    text = cleanText,
                    sid = 0,
                    speed = safeSpeed
                )
                val genMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val samples = audio.samples
                val sr = audio.sampleRate

                val validationErr = validateGeneratedSamples(samples, sr)
                if (validationErr != null) {
                    val diagMsg = "$validationErr (runtime=sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION}, genMs=$genMs, chars=${cleanText.length})"
                    lastInitError = diagMsg
                    _diagnostics.value = _diagnostics.value.copy(
                        lastSamplesCount = samples.size,
                        lastSampleRateHz = sr,
                        lastPeakAmplitude = 0f,
                        lastGenTimeMs = genMs,
                        lastTechnicalError = diagMsg
                    )
                    Log.w(TAG, "synth_empty $diagMsg")
                    return@synchronized Result.failure(IllegalStateException(diagMsg))
                }

                val peak = computePeakAmplitude(samples)
                val saved = audio.save(outputFile.absolutePath)
                if (!saved || !outputFile.exists() || outputFile.length() <= 44L) {
                    outputFile.delete()
                    val msg = "Não foi possível gravar o ficheiro WAV gerado (${outputFile.name})."
                    lastInitError = msg
                    _diagnostics.value = _diagnostics.value.copy(
                        lastSamplesCount = samples.size,
                        lastSampleRateHz = sr,
                        lastPeakAmplitude = peak,
                        lastGenTimeMs = genMs,
                        lastTechnicalError = msg
                    )
                    return@synchronized Result.failure(IllegalStateException(msg))
                }

                lastInitError = null
                _diagnostics.value = _diagnostics.value.copy(
                    lastSamplesCount = samples.size,
                    lastSampleRateHz = sr,
                    lastPeakAmplitude = peak,
                    lastGenTimeMs = genMs,
                    lastPlaybackError = null,
                    lastTechnicalError = null
                )
                Log.i(TAG, "synth_ok samples=${samples.size} sr=$sr peak=${String.format(java.util.Locale.US, "%.3f", peak)} speed=$safeSpeed genMs=$genMs wavBytes=${outputFile.length()}")
                Result.success(outputFile)
            } catch (t: Throwable) {
                runCatching { outputFile.delete() }
                val genMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val msg = buildDetailedError("Falha na síntese neural offline (genMs=$genMs)", t)
                lastInitError = msg
                _diagnostics.value = _diagnostics.value.copy(
                    lastGenTimeMs = genMs,
                    lastTechnicalError = msg
                )
                Log.w(TAG, "synth_err $msg")
                Result.failure(IllegalStateException(msg, t))
            }
        }
    }

    /**
     * Inicializa o modelo Supertonic 3 INT8 (sherpa-onnx v1.13.8) libertando previamente o Tugão
     * para evitar manter dois motores ONNX pesados em RAM ao mesmo tempo no Itel A50.
     */
    fun initializeAndVerifySupertonic(modelDir: File): PiperInitResult {
        val nativeStatus = checkNativeLibrary()
        if (nativeStatus is PiperRuntimeStatus.Unavailable) {
            return failInit(nativeStatus.reason)
        }
        val assets = findSupertonicAssets(modelDir)
        _diagnostics.value = _diagnostics.value.copy(assetsStatus = assets.summary())
        if (!assets.allReady) {
            return failInit("Ficheiros do Supertonic 3 incompletos: ${assets.missingItems.joinToString(", ")}.")
        }

        val key = "supertonic|${assets.vectorEstimator!!.absolutePath}|${assets.totalSizeBytes}"
        synchronized(engineLock) {
            val existing = activeTts
            if (existing != null && activeAssetKey == key && initializedSampleRate > 0) {
                return PiperInitResult.Initialized(
                    sampleRateHz = initializedSampleRate,
                    numSpeakers = initializedSpeakers,
                    version = VoiceModelCatalog.SHERPA_ONNX_VERSION,
                    prepTimeMs = _diagnostics.value.lastPrepTimeMs
                )
            }

            releaseLocked()
            val startMs = SystemClock.elapsedRealtime()
            return try {
                val supertonicCfg = OfflineTtsSupertonicModelConfig(
                    durationPredictor = assets.durationPredictor!!.absolutePath,
                    textEncoder = assets.textEncoder!!.absolutePath,
                    vectorEstimator = assets.vectorEstimator.absolutePath,
                    vocoder = assets.vocoder!!.absolutePath,
                    ttsJson = assets.ttsJson!!.absolutePath,
                    unicodeIndexer = assets.unicodeIndexer!!.absolutePath,
                    voiceStyle = assets.voiceStyle!!.absolutePath
                )
                val modelConfig = OfflineTtsModelConfig(
                    supertonic = supertonicCfg,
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
                val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                if (sr <= 0) {
                    runCatching { instance.release() }
                    failInit("Supertonic 3 inicializou com taxa de amostragem inválida ($sr Hz).")
                } else {
                    activeTts = instance
                    activeAssetKey = key
                    initializedSampleRate = sr
                    initializedSpeakers = speakers
                    lastInitError = null
                    _diagnostics.value = _diagnostics.value.copy(
                        assetsStatus = assets.summary(),
                        initResult = "Supertonic OK ($sr Hz, $speakers vozes, ${elapsedMs}ms)",
                        lastPrepTimeMs = elapsedMs,
                        lastTechnicalError = null
                    )
                    PiperInitResult.Initialized(sr, speakers, VoiceModelCatalog.SHERPA_ONNX_VERSION, elapsedMs)
                }
            } catch (t: Throwable) {
                releaseLocked()
                val msg = buildDetailedError("Falha ao inicializar Supertonic 3 INT8", t)
                Log.w(TAG, "supertonic_init_fail $msg")
                failInit(msg)
            }
        }
    }

    /**
     * Gera áudio WAV com Supertonic 3 INT8 (voz masculina M1..M5 via sid 5..9, idioma "pt").
     * Deve ser chamado APENAS em Dispatchers.IO.
     */
    fun synthesizeSupertonicToWavOrFail(
        text: String,
        modelDir: File,
        speakerId: Int,
        speechRate: Float,
        outputFile: File,
        numSteps: Int = 5,
        langCode: String = "pt"
    ): Result<File> {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return Result.failure(IllegalArgumentException("Texto vazio para síntese Supertonic 3."))
        }
        val initResult = initializeAndVerifySupertonic(modelDir)
        if (initResult is PiperInitResult.Failed) {
            return Result.failure(IllegalStateException(initResult.reason))
        }
        val safeSpeed = speechRate.coerceIn(0.6f, 1.6f)
        val safeSid = speakerId.coerceIn(0, (initializedSpeakers - 1).coerceAtLeast(0))
        val safeSteps = numSteps.coerceIn(2, 10)

        return synchronized(engineLock) {
            val tts = activeTts
                ?: return@synchronized Result.failure(IllegalStateException("Instância Supertonic 3 indisponível."))
            val startMs = SystemClock.elapsedRealtime()
            try {
                outputFile.parentFile?.mkdirs()
                if (outputFile.exists()) outputFile.delete()

                val genCfg = GenerationConfig(
                    silenceScale = 0.2f,
                    speed = safeSpeed,
                    sid = safeSid,
                    numSteps = safeSteps,
                    extra = mapOf("lang" to langCode)
                )
                val audio = tts.generateWithConfig(cleanText, genCfg)
                val genMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val samples = audio.samples
                val sr = audio.sampleRate

                val validationErr = validateGeneratedSamples(samples, sr)
                if (validationErr != null) {
                    val diagMsg = "$validationErr (modelo=Supertonic3, sid=$safeSid, genMs=$genMs)"
                    lastInitError = diagMsg
                    _diagnostics.value = _diagnostics.value.copy(
                        lastSamplesCount = samples.size,
                        lastSampleRateHz = sr,
                        lastPeakAmplitude = 0f,
                        lastGenTimeMs = genMs,
                        lastTechnicalError = diagMsg
                    )
                    return@synchronized Result.failure(IllegalStateException(diagMsg))
                }

                normalizeQuietSamplesInPlace(samples)
                val peak = computePeakAmplitude(samples)
                val saved = audio.save(outputFile.absolutePath)
                if (!saved || !outputFile.exists() || outputFile.length() <= 44L) {
                    outputFile.delete()
                    val msg = "Não foi possível gravar WAV Supertonic (${outputFile.name})."
                    return@synchronized Result.failure(IllegalStateException(msg))
                }

                lastInitError = null
                _diagnostics.value = _diagnostics.value.copy(
                    lastSamplesCount = samples.size,
                    lastSampleRateHz = sr,
                    lastPeakAmplitude = peak,
                    lastGenTimeMs = genMs,
                    lastPlaybackError = null,
                    lastTechnicalError = null
                )
                Log.i(TAG, "supertonic_ok sid=$safeSid samples=${samples.size} sr=$sr peak=${String.format(java.util.Locale.US, "%.3f", peak)} genMs=$genMs")
                Result.success(outputFile)
            } catch (t: Throwable) {
                runCatching { outputFile.delete() }
                val genMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val msg = buildDetailedError("Falha na síntese Supertonic 3 (genMs=$genMs)", t)
                lastInitError = msg
                _diagnostics.value = _diagnostics.value.copy(lastGenTimeMs = genMs, lastTechnicalError = msg)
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
        hasVerifiedAudioPlayback = false
        if (old != null) {
            runCatching { old.release() }
        }
    }

    private fun failInit(reason: String): PiperInitResult.Failed {
        lastInitError = reason
        _diagnostics.value = _diagnostics.value.copy(
            initResult = "Falha na inicialização",
            lastTechnicalError = reason
        )
        return PiperInitResult.Failed(reason)
    }

    private fun tryLoadNative(): Boolean {
        return try {
            System.loadLibrary("sherpa-onnx-jni")
            loadError = null
            Log.i(TAG, "native_loaded lib=libsherpa-onnx-jni.so rt=${VoiceModelCatalog.SHERPA_ONNX_VERSION} abi=${readSupportedAbis()}")
            true
        } catch (t: Throwable) {
            loadError = "${t::class.java.simpleName}: ${t.message ?: "erro desconhecido"}"
            Log.w(TAG, "native_load_fail $loadError")
            false
        }
    }

    private fun buildDetailedError(prefix: String, t: Throwable): String {
        val type = t::class.java.simpleName
        val detail = t.message?.takeIf { it.isNotBlank() } ?: "sem detalhes adicionais"
        return "$prefix — $type: $detail"
    }

    private fun readSupportedAbis(): String {
        return Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty().ifBlank { "desconhecido" }
    }

    companion object {
        private const val TAG = "IaGgVoice"
        const val DEFAULT_NOISE_SCALE = 0.667f
        const val DEFAULT_NOISE_SCALE_W = 0.8f
        const val DEFAULT_LENGTH_SCALE = 1.0f
        const val DEFAULT_SILENCE_SCALE = 0.25f

        fun recommendedThreads(): Int {
            // Mantém 1–2 threads para evitar aquecimento/pressão de RAM no Itel A50 (ARMv7)
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            return if (cores >= 4) 2 else 1
        }

        fun computePeakAmplitude(samples: FloatArray): Float {
            var peak = 0f
            for (s in samples) {
                if (s.isFinite()) {
                    val a = abs(s)
                    if (a > peak) peak = a
                }
            }
            return peak
        }

        /**
         * Normaliza ligeiramente áudio muito baixo para evitar fala inaudível no altifalante do Itel A50.
         */
        fun normalizeQuietSamplesInPlace(samples: FloatArray, minPeak: Float = 0.25f, targetPeak: Float = 0.80f): Float {
            val peak = computePeakAmplitude(samples)
            if (peak in 0.0001f..minPeak) {
                val gain = (targetPeak / peak).coerceAtMost(6.0f)
                for (i in samples.indices) {
                    val v = samples[i] * gain
                    samples[i] = v.coerceIn(-0.98f, 0.98f)
                }
                return computePeakAmplitude(samples)
            }
            return peak
        }

        /**
         * Valida se o áudio gerado é realmente utilizável (não vazio, sr válido, duração > 0, sem NaN/silêncio absoluto).
         * Devolve null quando válido ou uma mensagem técnica clara quando inválido.
         */
        fun validateGeneratedSamples(samples: FloatArray, sampleRate: Int): String? {
            if (samples.isEmpty() || sampleRate <= 0) {
                return "Motor neural devolveu áudio vazio (samples=${samples.size}, sr=$sampleRate)."
            }
            var hasFinite = false
            var peak = 0f
            for (s in samples) {
                if (s.isNaN() || s.isInfinite()) {
                    return "Motor neural devolveu amostras inválidas (NaN/Inf, samples=${samples.size}, sr=$sampleRate)."
                }
                hasFinite = true
                val a = abs(s)
                if (a > peak) peak = a
            }
            if (!hasFinite || peak < 0.0001f) {
                return "Motor neural devolveu apenas silêncio (samples=${samples.size}, sr=$sampleRate, peak=$peak)."
            }
            if (samples.size.toDouble() / sampleRate.toDouble() <= 0.0) {
                return "Motor neural devolveu áudio com duração nula (samples=${samples.size}, sr=$sampleRate)."
            }
            return null
        }

        fun findSupertonicAssets(modelDir: File): SupertonicModelAssets {
            val required = VoiceModelCatalog.supertonicModel.requiredFiles
            if (!modelDir.exists() || !modelDir.isDirectory) {
                return SupertonicModelAssets(
                    durationPredictor = null,
                    textEncoder = null,
                    vectorEstimator = null,
                    vocoder = null,
                    ttsJson = null,
                    unicodeIndexer = null,
                    voiceStyle = null,
                    missingItems = required
                )
            }

            fun locate(name: String): File? {
                val direct = File(modelDir, name)
                if (direct.isFile && direct.length() > 0L && direct.canRead()) return direct
                return modelDir.walkTopDown().maxDepth(3).firstOrNull {
                    it.isFile &&
                        !it.absolutePath.contains(".extract_staging") &&
                        it.name.equals(name, ignoreCase = true) &&
                        it.length() > 0L &&
                        it.canRead()
                }
            }

            val dp = locate("duration_predictor.int8.onnx")
            val te = locate("text_encoder.int8.onnx")
            val ve = locate("vector_estimator.int8.onnx")
            val voc = locate("vocoder.int8.onnx")
            val json = locate("tts.json")
            val idx = locate("unicode_indexer.bin")
            val vs = locate("voice.bin")

            val missing = buildList {
                if (dp == null) add("duration_predictor.int8.onnx")
                if (te == null) add("text_encoder.int8.onnx")
                if (ve == null) add("vector_estimator.int8.onnx")
                if (voc == null) add("vocoder.int8.onnx")
                if (json == null) add("tts.json")
                if (idx == null) add("unicode_indexer.bin")
                if (vs == null) add("voice.bin")
            }
            val totalBytes = listOfNotNull(dp, te, ve, voc, json, idx, vs).sumOf { it.length() }
            return SupertonicModelAssets(
                durationPredictor = dp,
                textEncoder = te,
                vectorEstimator = ve,
                vocoder = voc,
                ttsJson = json,
                unicodeIndexer = idx,
                voiceStyle = vs,
                missingItems = missing,
                totalSizeBytes = totalBytes
            )
        }

        fun findOnnxFile(modelDir: File): File? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            val preferred = File(modelDir, VoiceModelCatalog.defaultModel.onnxFileName)
            if (preferred.isFile && preferred.length() > 1_000_000L && preferred.canRead()) return preferred
            return modelDir.walkTopDown()
                .maxDepth(3)
                .firstOrNull {
                    it.isFile &&
                        !it.absolutePath.contains(".extract_staging") &&
                        it.name.endsWith(".onnx", ignoreCase = true) &&
                        it.length() > 1_000_000L &&
                        it.canRead()
                }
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
                .takeIf { it.isFile && it.length() > 0L && it.canRead() }
                ?: modelDir.walkTopDown().maxDepth(3)
                    .firstOrNull {
                        it.isFile &&
                            !it.absolutePath.contains(".extract_staging") &&
                            it.name == VoiceModelCatalog.defaultModel.tokensFileName &&
                            it.length() > 0L &&
                            it.canRead()
                    }

            val configJson = File(searchRoot, VoiceModelCatalog.defaultModel.configJsonFileName)
                .takeIf { it.isFile && it.length() > 0L && it.canRead() }
                ?: modelDir.walkTopDown().maxDepth(3)
                    .firstOrNull {
                        it.isFile &&
                            !it.absolutePath.contains(".extract_staging") &&
                            it.name.endsWith(".onnx.json", ignoreCase = true) &&
                            it.length() > 0L &&
                            it.canRead()
                    }

            val espeakDir = File(searchRoot, VoiceModelCatalog.defaultModel.espeakDataDirName)
                .takeIf { it.isDirectory && it.canRead() }
                ?: modelDir.walkTopDown().maxDepth(3)
                    .firstOrNull {
                        it.isDirectory &&
                            !it.absolutePath.contains(".extract_staging") &&
                            it.name == VoiceModelCatalog.defaultModel.espeakDataDirName &&
                            it.canRead()
                    }

            fun checkFile(dir: File, rel: String): Boolean {
                val f = File(dir, rel)
                return f.isFile && f.length() > 0L && f.canRead()
            }

            val hasCoreEspeak = espeakDir != null &&
                checkFile(espeakDir, "phontab") &&
                checkFile(espeakDir, "phondata") &&
                checkFile(espeakDir, "phonindex") &&
                checkFile(espeakDir, "intonations")

            val hasPtDict = espeakDir != null &&
                checkFile(espeakDir, "pt_dict") &&
                checkFile(espeakDir, "lang/roa/pt")

            val missing = buildList {
                if (onnx == null) add("pt_PT-tugao-medium.onnx")
                if (tokens == null) add("tokens.txt")
                if (espeakDir == null) {
                    add("espeak-ng-data")
                } else {
                    if (!hasCoreEspeak) add("espeak-ng-data (phontab/phondata/phonindex/intonations)")
                    if (!hasPtDict) add("espeak-ng-data (pt_dict/lang/roa/pt)")
                }
            }
            return PiperModelAssets(
                onnxFile = onnx,
                tokensFile = tokens,
                espeakDataDir = espeakDir,
                configJsonFile = configJson,
                hasPortugueseDict = hasPtDict,
                missingItems = missing,
                onnxSizeBytes = onnx?.length() ?: 0L
            )
        }
    }
}
