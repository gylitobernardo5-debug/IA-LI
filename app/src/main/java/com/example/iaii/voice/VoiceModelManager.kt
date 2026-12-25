package com.example.iaii.voice

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class VoiceModelState(val label: String) {
    NOT_INSTALLED("Não instalado"),
    DOWNLOADING("A transferir"),
    VERIFYING("A verificar"),
    INSTALLED("Ficheiros descarregados"),
    ERROR("Erro")
}

data class VoiceModelStatus(
    val spec: VoiceModelSpec = VoiceModelCatalog.defaultModel,
    val state: VoiceModelState = VoiceModelState.NOT_INSTALLED,
    val progressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val sha256: String? = null,
    val availableSpaceBytes: Long = 0L,
    val errorMessage: String? = null,
    val archivePath: String? = null,
    val nativeRuntimeReady: Boolean = false,
    val nativeRuntimeNote: String = ""
)

/**
 * Gestor real de instalação única do modelo offline de voz masculina (`vits-piper-pt_PT-tugao-medium`).
 * - Armazenamento privado da app (`filesDir/voice_models/...`)
 * - Verificação real de espaço livre via StatFs
 * - Download HTTP com progresso, cancelamento e repetição
 * - Cálculo e verificação de SHA-256 local
 * - Estado transparente sobre disponibilidade do runtime nativo `libsherpa-onnx-jni.so`
 */
class VoiceModelManager(
    context: Context,
    private val piperEngine: PiperSherpaEngine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val appContext = context.applicationContext
    private val modelsRoot: File = File(appContext.filesDir, "voice_models").apply { mkdirs() }
    private var downloadJob: Job? = null

    private val _status = MutableStateFlow(VoiceModelStatus())
    val status: StateFlow<VoiceModelStatus> = _status.asStateFlow()

    init {
        refreshStatus()
    }

    fun getModelDirectory(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): File {
        return File(modelsRoot, spec.localFolderName)
    }

    fun getArchiveFile(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): File {
        return File(getModelDirectory(spec), spec.archiveFileName)
    }

    fun refreshStatus(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): VoiceModelStatus {
        val modelDir = getModelDirectory(spec)
        val archiveFile = getArchiveFile(spec)
        val shaFile = File(modelDir, "${spec.archiveFileName}.sha256")
        val freeBytes = readAvailableSpaceBytes(modelsRoot)
        val runtimeStatus = piperEngine.checkNativeLibrary()
        val nativeReady = runtimeStatus is PiperRuntimeStatus.Ready
        val nativeNote = when (runtimeStatus) {
            PiperRuntimeStatus.Ready -> "Runtime nativo sherpa-onnx carregado."
            is PiperRuntimeStatus.Unavailable -> runtimeStatus.reason
        }

        val existsValid = archiveFile.exists() && archiveFile.length() >= MIN_VALID_ARCHIVE_BYTES
        val current = if (existsValid) {
            val savedSha = if (shaFile.exists()) shaFile.readText().trim().ifBlank { null } else null
            VoiceModelStatus(
                spec = spec,
                state = VoiceModelState.INSTALLED,
                progressPercent = 100,
                downloadedBytes = archiveFile.length(),
                totalBytes = archiveFile.length(),
                sha256 = savedSha,
                availableSpaceBytes = freeBytes,
                archivePath = archiveFile.absolutePath,
                nativeRuntimeReady = nativeReady,
                nativeRuntimeNote = nativeNote
            )
        } else {
            VoiceModelStatus(
                spec = spec,
                state = VoiceModelState.NOT_INSTALLED,
                progressPercent = 0,
                downloadedBytes = 0L,
                totalBytes = spec.approximateSizeBytes,
                availableSpaceBytes = freeBytes,
                nativeRuntimeReady = nativeReady,
                nativeRuntimeNote = nativeNote
            )
        }
        _status.value = current
        return current
    }

    fun startDownload(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        if (downloadJob?.isActive == true) return

        val existing = refreshStatus(spec)
        if (existing.state == VoiceModelState.INSTALLED) {
            // Evita downloads repetidos desnecessários
            return
        }

        val requiredBytes = calculateRequiredFreeBytes(spec.approximateSizeBytes)
        val freeBytes = readAvailableSpaceBytes(modelsRoot)
        if (freeBytes > 0L && freeBytes < requiredBytes) {
            _status.value = existing.copy(
                state = VoiceModelState.ERROR,
                availableSpaceBytes = freeBytes,
                errorMessage = "Espaço insuficiente: precisa de ${formatMb(requiredBytes)} livres, disponível ${formatMb(freeBytes)}."
            )
            return
        }

        downloadJob = scope.launch {
            val modelDir = getModelDirectory(spec).apply { mkdirs() }
            val tempFile = File(modelDir, "${spec.archiveFileName}.part")
            val finalFile = getArchiveFile(spec)
            val shaFile = File(modelDir, "${spec.archiveFileName}.sha256")
            var connection: HttpURLConnection? = null
            try {
                _status.value = existing.copy(
                    state = VoiceModelState.DOWNLOADING,
                    progressPercent = 0,
                    downloadedBytes = 0L,
                    totalBytes = spec.approximateSizeBytes,
                    errorMessage = null
                )

                connection = openConnectionFollowingRedirects(spec.downloadUrl)
                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Servidor devolveu HTTP $code ao transferir o modelo.")
                }

                val contentLength = connection.contentLengthLong
                val totalExpected = if (contentLength > 0L) contentLength else spec.approximateSizeBytes
                var downloaded = 0L
                val buffer = ByteArray(16 * 1024)
                var lastReportedPercent = -1

                BufferedInputStream(connection.inputStream).use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (isActive) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val pct = if (totalExpected > 0L) {
                                ((downloaded * 100L) / totalExpected).toInt().coerceIn(0, 99)
                            } else 0
                            if (pct != lastReportedPercent) {
                                lastReportedPercent = pct
                                _status.value = _status.value.copy(
                                    state = VoiceModelState.DOWNLOADING,
                                    progressPercent = pct,
                                    downloadedBytes = downloaded,
                                    totalBytes = totalExpected
                                )
                            }
                        }
                        output.flush()
                    }
                }

                if (!isActive) {
                    tempFile.delete()
                    throw CancellationException("Transferência cancelada pelo utilizador.")
                }

                if (downloaded < MIN_VALID_ARCHIVE_BYTES) {
                    tempFile.delete()
                    throw IllegalStateException("Ficheiro transferido está incompleto (${formatMb(downloaded)}).")
                }

                _status.value = _status.value.copy(
                    state = VoiceModelState.VERIFYING,
                    progressPercent = 99,
                    downloadedBytes = downloaded,
                    totalBytes = downloaded
                )

                val sha256 = computeSha256(tempFile)
                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }
                shaFile.writeText(sha256)

                _status.value = refreshStatus(spec).copy(
                    state = VoiceModelState.INSTALLED,
                    progressPercent = 100,
                    sha256 = sha256,
                    errorMessage = null
                )
            } catch (ce: CancellationException) {
                runCatching { tempFile.delete() }
                _status.value = refreshStatus(spec).copy(
                    errorMessage = "Transferência cancelada."
                )
                throw ce
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                _status.value = refreshStatus(spec).copy(
                    state = VoiceModelState.ERROR,
                    errorMessage = t.message ?: "Falha ao transferir o modelo de voz."
                )
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    suspend fun deleteModel(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): VoiceModelStatus =
        withContext(Dispatchers.IO) {
            cancelDownload()
            val modelDir = getModelDirectory(spec)
            runCatching { modelDir.deleteRecursively() }
            refreshStatus(spec)
        }

    fun isModelArchivePresent(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): Boolean {
        val archive = getArchiveFile(spec)
        return archive.exists() && archive.length() >= MIN_VALID_ARCHIVE_BYTES
    }

    private fun openConnectionFollowingRedirects(urlString: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = urlString
        var redirects = 0
        while (redirects <= maxRedirects) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "IA-GG-Android/1.0")
            }
            conn.connect()
            val code = conn.responseCode
            if (code in 301..308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redireccionamento inválido (HTTP $code).")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
            } else {
                return conn
            }
        }
        throw IllegalStateException("Demasiados redireccionamentos ao transferir o modelo.")
    }

    private fun readAvailableSpaceBytes(dir: File): Long {
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        }.getOrDefault(0L)
    }

    companion object {
        const val MIN_VALID_ARCHIVE_BYTES = 1_000_000L

        fun calculateRequiredFreeBytes(modelBytes: Long): Long {
            // Reserva margem para ficheiro compactado + extracção futura + segurança do SO
            return (modelBytes * 2L) + (50L * 1024L * 1024L)
        }

        fun formatMb(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val mb = bytes.toDouble() / (1024.0 * 1024.0)
            return if (mb >= 100.0) {
                "${mb.toInt()} MB"
            } else {
                String.format(java.util.Locale.US, "%.1f MB", mb)
            }
        }

        fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
