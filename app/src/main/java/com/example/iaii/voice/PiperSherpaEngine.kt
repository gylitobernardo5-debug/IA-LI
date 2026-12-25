package com.example.iaii.voice

import android.content.Context
import android.os.Build
import java.io.File

sealed class PiperRuntimeStatus {
    data object Ready : PiperRuntimeStatus()
    data class Unavailable(val reason: String, val missingNativeLib: Boolean) : PiperRuntimeStatus()
}

/**
 * Verificador real do runtime nativo sherpa-onnx (`libsherpa-onnx-jni.so`).
 * Não finge nem simula síntese neuronal: só devolve Ready quando a biblioteca nativa
 * está realmente carregada e o ficheiro ONNX existe no armazenamento privado.
 */
class PiperSherpaEngine(context: Context) {
    private val appContext = context.applicationContext

    @Volatile
    private var nativeLibLoaded: Boolean? = null

    @Volatile
    private var loadError: String? = null

    fun checkNativeLibrary(): PiperRuntimeStatus {
        val loaded = nativeLibLoaded ?: tryLoadNative().also { nativeLibLoaded = it }
        if (!loaded) {
            val abis = Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty().ifBlank { "desconhecido" }
            val detail = loadError?.let { " ($it)" }.orEmpty()
            return PiperRuntimeStatus.Unavailable(
                reason = "Biblioteca nativa libsherpa-onnx-jni.so não empacotada neste APK para ABI [$abis]$detail. A usar voz masculina nativa do Android como alternativa.",
                missingNativeLib = true
            )
        }
        return PiperRuntimeStatus.Ready
    }

    fun checkReadiness(modelFile: File?): PiperRuntimeStatus {
        val nativeStatus = checkNativeLibrary()
        if (nativeStatus is PiperRuntimeStatus.Unavailable) return nativeStatus
        if (modelFile == null || !modelFile.exists() || modelFile.length() == 0L) {
            return PiperRuntimeStatus.Unavailable(
                reason = "Modelo Tugão ainda não está instalado no dispositivo.",
                missingNativeLib = false
            )
        }
        val hasClasses = runCatching {
            Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
        }.isSuccess
        if (!hasClasses) {
            return PiperRuntimeStatus.Unavailable(
                reason = "Classes Kotlin/JNI do sherpa-onnx não estão integradas neste build. A usar voz nativa masculina do Android.",
                missingNativeLib = true
            )
        }
        return PiperRuntimeStatus.Ready
    }

    /**
     * Quando o utilizador/CI empacotar libsherpa-onnx-jni.so + classes Kotlin oficiais do sherpa-onnx,
     * a síntese directa deve ser ligada aqui. Até lá, devolve falha transparente para activar o fallback honesto.
     */
    fun synthesizeToWavOrFail(
        text: String,
        modelDir: File,
        speechRate: Float,
        outputFile: File
    ): Result<File> {
        val onnx = findOnnxFile(modelDir)
        return when (val status = checkReadiness(onnx)) {
            is PiperRuntimeStatus.Unavailable -> Result.failure(IllegalStateException(status.reason))
            PiperRuntimeStatus.Ready -> Result.failure(
                IllegalStateException(
                    "Runtime nativo detectado, mas ligação OfflineTts ainda não configurada para ${text.take(24)} -> ${outputFile.name} (${speechRate}x)."
                )
            )
        }
    }

    private fun tryLoadNative(): Boolean {
        return runCatching {
            System.loadLibrary("sherpa-onnx-jni")
            true
        }.onFailure { error ->
            loadError = error.message
        }.getOrDefault(false)
    }

    companion object {
        fun findOnnxFile(modelDir: File): File? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            return modelDir.walkTopDown()
                .maxDepth(3)
                .firstOrNull { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 1_000_000L }
        }
    }
}
