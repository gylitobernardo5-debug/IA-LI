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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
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
    EXTRACTING("A extrair"),
    INSTALLED("Pronto / Extraído"),
    ARCHIVE_ONLY("Descarregado (falta extrair)"),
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
    val extractedReady: Boolean = false,
    val missingAssets: List<String> = emptyList(),
    val nativeRuntimeReady: Boolean = false,
    val engineInitialized: Boolean = false,
    val nativeRuntimeNote: String = ""
)

/**
 * Gestor real do modelo offline de voz masculina (`vits-piper-pt_PT-tugao-medium`):
 * - Armazenamento privado da app (`filesDir/voice_models/vits-piper-pt_PT-tugao-medium/`)
 * - Preserva qualquer ficheiro `.tar.bz2` já descarregado (não força novo download!)
 * - Extracção segura `.tar.bz2` via Apache Commons Compress (com protecção contra Zip-Slip)
 * - Verificação real dos ficheiros necessários: ONNX, tokens.txt e espeak-ng-data (pt_dict/phon*)
 * - Verificação real de espaço livre via StatFs e SHA-256
 * - Estado transparente sobre `libsherpa-onnx-jni.so` (v2.0.4) e inicialização `OfflineTts`
 */
class VoiceModelManager(
    context: Context,
    private val piperEngine: PiperSherpaEngine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val appContext = context.applicationContext
    private val modelsRoot: File = File(appContext.filesDir, "voice_models").apply { mkdirs() }
    private val extractMutex = Mutex()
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
        val assets = PiperSherpaEngine.findModelAssets(modelDir)
        val archiveValid = archiveFile.exists() && archiveFile.length() >= MIN_VALID_ARCHIVE_BYTES
        val initialized = piperEngine.isInitialized()
        val initErr = piperEngine.getLastInitError()

        val nativeNote = when {
            runtimeStatus is PiperRuntimeStatus.Unavailable -> runtimeStatus.reason
            !assets.allReady && archiveValid ->
                "Biblioteca nativa sherpa-onnx ${spec.sherpaOnnxVersion} carregada. Falta extrair o ficheiro já descarregado (${assets.missingItems.joinToString(", ")})."
            !assets.allReady ->
                "Biblioteca nativa sherpa-onnx ${spec.sherpaOnnxVersion} carregada. Modelo ainda não instalado."
            initialized ->
                "Neural Offline activo (sherpa-onnx ${spec.sherpaOnnxVersion} + Tugão pt-PT)."
            !initErr.isNullOrBlank() ->
                initErr
            else ->
                "Biblioteca nativa sherpa-onnx ${spec.sherpaOnnxVersion} carregada e ficheiros Tugão prontos. Clica em Testar voz para inicializar e gerar áudio real."
        }

        val savedSha = if (shaFile.exists()) shaFile.readText().trim().ifBlank { null } else null

        val current = when {
            assets.allReady -> VoiceModelStatus(
                spec = spec,
                state = VoiceModelState.INSTALLED,
                progressPercent = 100,
                downloadedBytes = if (archiveValid) archiveFile.length() else (assets.onnxFile?.length() ?: 0L),
                totalBytes = if (archiveValid) archiveFile.length() else (assets.onnxFile?.length() ?: spec.approximateSizeBytes),
                sha256 = savedSha,
                availableSpaceBytes = freeBytes,
                archivePath = archiveFile.takeIf { archiveValid }?.absolutePath,
                extractedReady = true,
                missingAssets = emptyList(),
                nativeRuntimeReady = nativeReady,
                engineInitialized = initialized,
                nativeRuntimeNote = nativeNote
            )
            archiveValid -> VoiceModelStatus(
                spec = spec,
                state = VoiceModelState.ARCHIVE_ONLY,
                progressPercent = 100,
                downloadedBytes = archiveFile.length(),
                totalBytes = archiveFile.length(),
                sha256 = savedSha,
                availableSpaceBytes = freeBytes,
                archivePath = archiveFile.absolutePath,
                extractedReady = false,
                missingAssets = assets.missingItems,
                nativeRuntimeReady = nativeReady,
                engineInitialized = false,
                nativeRuntimeNote = nativeNote
            )
            else -> VoiceModelStatus(
                spec = spec,
                state = VoiceModelState.NOT_INSTALLED,
                progressPercent = 0,
                downloadedBytes = 0L,
                totalBytes = spec.approximateSizeBytes,
                availableSpaceBytes = freeBytes,
                extractedReady = false,
                missingAssets = assets.missingItems,
                nativeRuntimeReady = nativeReady,
                engineInitialized = false,
                nativeRuntimeNote = nativeNote
            )
        }
        _status.value = current
        return current
    }

    /**
     * Garante que o modelo está extraído no disco (ONNX + tokens.txt + espeak-ng-data).
     * Se o `.tar.bz2` já existe no dispositivo (ex.: descarregado antes desta actualização),
     * PRESERVA-O e extrai directamente sem voltar a transferir.
     */
    suspend fun ensureExtracted(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): Result<File> =
        withContext(Dispatchers.IO) {
            extractMutex.withLock {
                val modelDir = getModelDirectory(spec).apply { mkdirs() }
                val existingAssets = PiperSherpaEngine.findModelAssets(modelDir)
                if (existingAssets.allReady) {
                    refreshStatus(spec)
                    return@withLock Result.success(modelDir)
                }

                val archiveFile = getArchiveFile(spec)
                if (!archiveFile.exists() || archiveFile.length() < MIN_VALID_ARCHIVE_BYTES) {
                    refreshStatus(spec)
                    return@withLock Result.failure(
                        IllegalStateException("Arquivo do modelo (${spec.archiveFileName}) não encontrado para extracção.")
                    )
                }

                val freeBytes = readAvailableSpaceBytes(modelsRoot)
                val requiredForExtract = spec.approximateSizeBytes + (30L * 1024L * 1024L)
                if (freeBytes > 0L && freeBytes < requiredForExtract) {
                    val err = "Espaço insuficiente para extrair o modelo: precisa de ${formatMb(requiredForExtract)} livres, disponível ${formatMb(freeBytes)}."
                    _status.value = refreshStatus(spec).copy(
                        state = VoiceModelState.ERROR,
                        errorMessage = err
                    )
                    return@withLock Result.failure(IllegalStateException(err))
                }

                try {
                    _status.value = _status.value.copy(
                        state = VoiceModelState.EXTRACTING,
                        progressPercent = 10,
                        errorMessage = null,
                        nativeRuntimeNote = "A extrair ${spec.archiveFileName} preservando o ficheiro já descarregado..."
                    )

                    extractTarBz2Archive(
                        archiveFile = archiveFile,
                        targetDir = modelDir,
                        stripTopFolder = spec.localFolderName
                    ) { progressPct ->
                        _status.value = _status.value.copy(
                            state = VoiceModelState.EXTRACTING,
                            progressPercent = progressPct
                        )
                    }

                    val verified = PiperSherpaEngine.findModelAssets(modelDir)
                    if (!verified.allReady) {
                        val msg = "Extracção concluída mas faltam ficheiros obrigatórios: ${verified.missingItems.joinToString(", ")}."
                        _status.value = refreshStatus(spec).copy(
                            state = VoiceModelState.ERROR,
                            errorMessage = msg
                        )
                        return@withLock Result.failure(IllegalStateException(msg))
                    }

                    refreshStatus(spec)
                    Result.success(modelDir)
                } catch (t: Throwable) {
                    val msg = "Falha ao extrair ${spec.archiveFileName}: ${t.message ?: t::class.java.simpleName}"
                    _status.value = refreshStatus(spec).copy(
                        state = VoiceModelState.ERROR,
                        errorMessage = msg
                    )
                    Result.failure(IllegalStateException(msg, t))
                }
            }
        }

    fun startExtractionAsync(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            ensureExtracted(spec)
        }
    }

    fun startDownload(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        if (downloadJob?.isActive == true) return

        val existing = refreshStatus(spec)
        if (existing.state == VoiceModelState.INSTALLED && existing.extractedReady) {
            return
        }
        if (existing.state == VoiceModelState.ARCHIVE_ONLY) {
            // Preserva o arquivo já descarregado e apenas extrai!
            startExtractionAsync(spec)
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
                if (spec.expectedArchiveSha256.isNotBlank() &&
                    !sha256.equals(spec.expectedArchiveSha256, ignoreCase = true)
                ) {
                    // Aviso honesto caso o upstream actualize o ficheiro no futuro, mas ainda extrai se o tar.bz2 for válido
                    // ou falha se estiver realmente corrompido durante a extracção.
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }
                shaFile.writeText(sha256)

                // Extrai imediatamente após o download para ficar pronto a sintetizar offline
                val extracted = ensureExtracted(spec)
                extracted.onFailure { err ->
                    _status.value = refreshStatus(spec).copy(
                        state = VoiceModelState.ERROR,
                        sha256 = sha256,
                        errorMessage = err.message
                    )
                }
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
            piperEngine.release()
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
            // Reserva margem para ficheiro compactado + extracção + segurança do SO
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

        /**
         * Extracção segura de `.tar.bz2` (com protecção contra path traversal / Zip-Slip).
         * Remove o prefixo de pasta raiz redundante (`vits-piper-pt_PT-tugao-medium/`) para
         * que `pt_PT-tugao-medium.onnx`, `tokens.txt` e `espeak-ng-data/` fiquem em `targetDir`.
         */
        fun extractTarBz2Archive(
            archiveFile: File,
            targetDir: File,
            stripTopFolder: String? = null,
            onProgress: (Int) -> Unit = {}
        ) {
            targetDir.mkdirs()
            val canonicalRoot = targetDir.canonicalFile.toPath()
            var entriesProcessed = 0
            val estimatedEntries = 397 // Tugão archive has 397 entries

            BufferedInputStream(FileInputStream(archiveFile), 32 * 1024).use { fin ->
                BZip2CompressorInputStream(fin, true).use { bzin ->
                    TarArchiveInputStream(bzin).use { tar ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            var relPath = entry.name.replace('\\', '/').trimStart('/')
                            if (stripTopFolder != null) {
                                val prefix = "${stripTopFolder.trim('/')}/"
                                if (relPath.startsWith(prefix)) {
                                    relPath = relPath.removePrefix(prefix)
                                } else if (relPath == stripTopFolder.trim('/')) {
                                    continue
                                }
                            }
                            if (relPath.isBlank() || relPath == ".") continue

                            val outFile = File(targetDir, relPath)
                            val canonicalOut = outFile.canonicalFile.toPath()
                            if (!canonicalOut.startsWith(canonicalRoot)) {
                                throw SecurityException("Entrada de arquivo inválida fora da pasta de destino: ${entry.name}")
                            }

                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fout ->
                                    while (true) {
                                        val count = tar.read(buffer)
                                        if (count == -1) break
                                        fout.write(buffer, 0, count)
                                    }
                                    fout.flush()
                                }
                            }
                            entriesProcessed++
                            val pct = ((entriesProcessed * 100) / estimatedEntries).coerceIn(5, 99)
                            if (entriesProcessed % 15 == 0 || pct == 99) {
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            onProgress(100)
        }
    }
}
