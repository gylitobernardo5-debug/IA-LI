package com.example.iaii.voice

import android.content.Context
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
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
import kotlin.coroutines.coroutineContext

enum class VoiceModelState(val label: String) {
    NOT_INSTALLED("Não instalado"),
    DOWNLOADING("A descarregar"),
    EXTRACTING("A extrair"),
    VERIFYING("A verificar"),
    PREPARING_ENGINE("A preparar motor"),
    READY("Pronto"),
    PLAYING("A reproduzir"),
    ARCHIVE_ONLY("Descarregado (falta extrair)"),
    ERROR("Falha")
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
 * Gestor assíncrono (zero I/O na thread principal!) do modelo offline `vits-piper-pt_PT-tugao-medium`:
 * - Nunca bloqueia `Application.onCreate()` nem a abertura do menu Motor de Voz (evita ANR no Itel A50).
 * - Preserva qualquer arquivo `.tar.bz2` já descarregado e reutiliza ficheiros extraídos válidos.
 * - Extracção streaming por blocos de 64 KB (< 2 MB de RAM) numa pasta temporária `.extract_staging`
 *   com protecção contra path traversal (Zip-Slip), cancelamento imediato e limpeza de temporários.
 * - Impede extracções/descargas simultâneas através de Mutex.
 * - Fornece verificação completa, reparação inteligente e eliminação segura.
 */
class VoiceModelManager(
    context: Context,
    private val piperEngine: PiperSherpaEngine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val appContext = context.applicationContext
    private val modelsRoot: File = File(appContext.filesDir, "voice_models")
    private val operationMutex = Mutex()
    private var activeJob: Job? = null

    private val _status = MutableStateFlow(VoiceModelStatus())
    val status: StateFlow<VoiceModelStatus> = _status.asStateFlow()

    private val _supertonicStatus = MutableStateFlow(
        VoiceModelStatus(spec = VoiceModelCatalog.supertonicModel)
    )
    val supertonicStatus: StateFlow<VoiceModelStatus> = _supertonicStatus.asStateFlow()

    val diagnostics: StateFlow<VoiceDiagnostics> = piperEngine.diagnostics

    private fun statusFlowFor(spec: VoiceModelSpec): MutableStateFlow<VoiceModelStatus> =
        if (spec.id == VoiceModelCatalog.SUPERTONIC_MODEL_ID) _supertonicStatus else _status

    private fun assetsReadyAndMissing(dir: File, spec: VoiceModelSpec): Triple<Boolean, List<String>, Long> {
        return if (spec.architectureType == VoiceModelArchitecture.SUPERTONIC_3) {
            val a = PiperSherpaEngine.findSupertonicAssets(dir)
            Triple(a.allReady, a.missingItems, a.totalSizeBytes)
        } else {
            val a = PiperSherpaEngine.findModelAssets(dir)
            Triple(a.allReady, a.missingItems, a.onnxSizeBytes)
        }
    }

    init {
        // IMPORTANTE: Nunca fazer System.loadLibrary, StatFs ou walkTopDown na thread principal!
        refreshStatusAsync(VoiceModelCatalog.defaultModel)
        refreshStatusAsync(VoiceModelCatalog.supertonicModel)
    }

    fun getModelDirectory(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): File {
        return File(modelsRoot, spec.localFolderName)
    }

    fun getArchiveFile(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): File {
        return File(getModelDirectory(spec), spec.archiveFileName)
    }

    fun refreshStatusAsync(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        scope.launch {
            refreshStatus(spec)
        }
    }

    fun setStatePreparingEngine() {
        val current = _status.value
        if (current.state != VoiceModelState.DOWNLOADING && current.state != VoiceModelState.EXTRACTING) {
            _status.value = current.copy(
                state = VoiceModelState.PREPARING_ENGINE,
                errorMessage = null
            )
        }
    }

    fun setStatePlaying(playing: Boolean) {
        val current = _status.value
        if (playing) {
            if (current.extractedReady && current.nativeRuntimeReady) {
                _status.value = current.copy(state = VoiceModelState.PLAYING)
            }
        } else if (current.state == VoiceModelState.PLAYING || current.state == VoiceModelState.PREPARING_ENGINE) {
            refreshStatusAsync(current.spec)
        }
    }

    fun setStateFailure(errorMessage: String) {
        _status.value = _status.value.copy(
            state = VoiceModelState.ERROR,
            errorMessage = errorMessage
        )
    }

    /**
     * Deve ser chamado em thread de fundo (`Dispatchers.IO`).
     */
    fun refreshStatus(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): VoiceModelStatus {
        modelsRoot.mkdirs()
        val targetFlow = statusFlowFor(spec)
        val modelDir = getModelDirectory(spec)
        val archiveFile = getArchiveFile(spec)
        val shaFile = File(modelDir, "${spec.archiveFileName}.sha256")
        val freeBytes = readAvailableSpaceBytes(modelsRoot)
        val runtimeStatus = piperEngine.checkNativeLibrary()
        val nativeReady = runtimeStatus is PiperRuntimeStatus.Ready
        val (assetsAllReady, missingAssetsList, mainSizeBytes) = assetsReadyAndMissing(modelDir, spec)
        val archiveValid = archiveFile.exists() && archiveFile.length() >= MIN_VALID_ARCHIVE_BYTES
        val initialized = piperEngine.isInitialized()
        val initErr = piperEngine.getLastInitError()
        val shortName = if (spec.architectureType == VoiceModelArchitecture.SUPERTONIC_3) "Supertonic 3" else "Tugão"

        val nativeNote = when {
            runtimeStatus is PiperRuntimeStatus.Unavailable -> runtimeStatus.reason
            !assetsAllReady && archiveValid ->
                "sherpa-onnx ${spec.sherpaOnnxVersion} pronto. Arquivo $shortName preservado; falta extrair (${missingAssetsList.joinToString(", ")})."
            !assetsAllReady ->
                "sherpa-onnx ${spec.sherpaOnnxVersion} carregado. Modelo $shortName ainda não instalado."
            initialized && !initErr.isNullOrBlank() ->
                initErr
            initialized ->
                "Neural Offline pronto (sherpa-onnx ${spec.sherpaOnnxVersion} + $shortName)."
            !initErr.isNullOrBlank() ->
                initErr
            else ->
                "sherpa-onnx ${spec.sherpaOnnxVersion} carregado e ficheiros $shortName validados. Clica em Testar voz para validar áudio real."
        }

        val savedSha = runCatching {
            if (shaFile.exists()) shaFile.readText().trim().ifBlank { null } else null
        }.getOrNull()

        val current = when {
            assetsAllReady && nativeReady -> VoiceModelStatus(
                spec = spec,
                state = if (!initErr.isNullOrBlank() && !initialized && spec.id == VoiceModelCatalog.TUGAO_MODEL_ID) {
                    VoiceModelState.ERROR
                } else {
                    VoiceModelState.READY
                },
                progressPercent = 100,
                downloadedBytes = if (archiveValid) archiveFile.length() else mainSizeBytes,
                totalBytes = if (archiveValid) archiveFile.length() else mainSizeBytes,
                sha256 = savedSha,
                availableSpaceBytes = freeBytes,
                errorMessage = if (!initialized && spec.id == VoiceModelCatalog.TUGAO_MODEL_ID) initErr else null,
                archivePath = archiveFile.takeIf { archiveValid }?.absolutePath,
                extractedReady = true,
                missingAssets = emptyList(),
                nativeRuntimeReady = true,
                engineInitialized = initialized,
                nativeRuntimeNote = nativeNote
            )
            assetsAllReady -> VoiceModelStatus(
                spec = spec,
                state = VoiceModelState.ERROR,
                progressPercent = 100,
                downloadedBytes = mainSizeBytes,
                totalBytes = mainSizeBytes,
                sha256 = savedSha,
                availableSpaceBytes = freeBytes,
                errorMessage = nativeNote,
                archivePath = archiveFile.takeIf { archiveValid }?.absolutePath,
                extractedReady = true,
                missingAssets = emptyList(),
                nativeRuntimeReady = false,
                engineInitialized = false,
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
                missingAssets = missingAssetsList,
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
                missingAssets = missingAssetsList,
                nativeRuntimeReady = nativeReady,
                engineInitialized = false,
                nativeRuntimeNote = nativeNote
            )
        }
        targetFlow.value = current
        return current
    }

    /**
     * Garante que o modelo está extraído de forma atómica e íntegra.
     * Reutiliza ficheiros válidos já extraídos e preserva qualquer `.tar.bz2` existente.
     */
    suspend fun ensureExtracted(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): Result<File> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                modelsRoot.mkdirs()
                val targetFlow = statusFlowFor(spec)
                val modelDir = getModelDirectory(spec).apply { mkdirs() }
                val (existingReady, _, _) = assetsReadyAndMissing(modelDir, spec)
                if (existingReady) {
                    cleanupTempArtifacts(modelDir)
                    refreshStatus(spec)
                    return@withLock Result.success(modelDir)
                }

                val archiveFile = getArchiveFile(spec)
                if (!archiveFile.exists() || archiveFile.length() < MIN_VALID_ARCHIVE_BYTES) {
                    refreshStatus(spec)
                    return@withLock Result.failure(
                        IllegalStateException("Arquivo do modelo (${spec.archiveFileName}) não encontrado ou incompleto.")
                    )
                }

                val freeBytes = readAvailableSpaceBytes(modelsRoot)
                val requiredForExtract = spec.approximateSizeBytes + (30L * 1024L * 1024L)
                if (freeBytes > 0L && freeBytes < requiredForExtract) {
                    val err = "Espaço insuficiente para extrair o modelo: precisa de ${formatMb(requiredForExtract)} livres, disponível ${formatMb(freeBytes)}."
                    targetFlow.value = targetFlow.value.copy(
                        state = VoiceModelState.ERROR,
                        availableSpaceBytes = freeBytes,
                        errorMessage = err
                    )
                    return@withLock Result.failure(IllegalStateException(err))
                }

                val stagingDir = File(modelDir, STAGING_DIR_NAME)
                try {
                    if (stagingDir.exists()) stagingDir.deleteRecursively()
                    stagingDir.mkdirs()

                    targetFlow.value = targetFlow.value.copy(
                        state = VoiceModelState.EXTRACTING,
                        progressPercent = 2,
                        errorMessage = null,
                        nativeRuntimeNote = "A extrair ${spec.archiveFileName} por blocos (sem bloquear a interface)..."
                    )

                    extractTarBz2Archive(
                        archiveFile = archiveFile,
                        targetDir = stagingDir,
                        stripTopFolder = spec.localFolderName,
                        onProgress = { progressPct ->
                            targetFlow.value = targetFlow.value.copy(
                                state = VoiceModelState.EXTRACTING,
                                progressPercent = progressPct
                            )
                        },
                        checkCancelled = { coroutineContext.ensureActive() }
                    )

                    targetFlow.value = targetFlow.value.copy(
                        state = VoiceModelState.VERIFYING,
                        progressPercent = 98,
                        nativeRuntimeNote = "A validar integridade dos ficheiros extraídos..."
                    )

                    val (stagedReady, stagedMissing, _) = assetsReadyAndMissing(stagingDir, spec)
                    if (!stagedReady) {
                        val msg = "Extracção concluída mas faltam ficheiros obrigatórios: ${stagedMissing.joinToString(", ")}."
                        targetFlow.value = refreshStatus(spec).copy(
                            state = VoiceModelState.ERROR,
                            errorMessage = msg
                        )
                        return@withLock Result.failure(IllegalStateException(msg))
                    }

                    // Promove ficheiros validados da staging para modelDir preservando o arquivo .tar.bz2
                    promoteStagingToTarget(stagingDir, modelDir, preserveArchiveName = spec.archiveFileName)
                    val (finalReady, finalMissing, _) = assetsReadyAndMissing(modelDir, spec)
                    if (!finalReady) {
                        val msg = "Falha ao activar ficheiros extraídos: ${finalMissing.joinToString(", ")}."
                        targetFlow.value = refreshStatus(spec).copy(
                            state = VoiceModelState.ERROR,
                            errorMessage = msg
                        )
                        return@withLock Result.failure(IllegalStateException(msg))
                    }

                    Log.i(TAG, "extract_ok dir=${modelDir.name}")
                    refreshStatus(spec)
                    Result.success(modelDir)
                } catch (ce: CancellationException) {
                    targetFlow.value = refreshStatus(spec).copy(
                        errorMessage = "Extracção cancelada."
                    )
                    throw ce
                } catch (t: Throwable) {
                    val msg = "Falha ao extrair ${spec.archiveFileName}: ${t.message ?: t::class.java.simpleName}"
                    Log.w(TAG, "extract_fail $msg")
                    targetFlow.value = refreshStatus(spec).copy(
                        state = VoiceModelState.ERROR,
                        errorMessage = msg
                    )
                    Result.failure(IllegalStateException(msg, t))
                } finally {
                    cleanupTempArtifacts(modelDir)
                }
            }
        }

    fun startExtractionAsync(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            ensureExtracted(spec)
        }
    }

    /**
     * Verifica recursos, permissões, integridade e tenta inicializar o motor `OfflineTts` fora da UI thread.
     */
    fun verifyModelAsync(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        if (activeJob?.isActive == true) return
        val targetFlow = statusFlowFor(spec)
        activeJob = scope.launch {
            operationMutex.withLock {
                targetFlow.value = targetFlow.value.copy(
                    state = VoiceModelState.VERIFYING,
                    progressPercent = 40,
                    errorMessage = null,
                    nativeRuntimeNote = "A verificar biblioteca nativa e integridade do modelo..."
                )
                val updated = refreshStatus(spec)
                if (!updated.nativeRuntimeReady || updated.state == VoiceModelState.ARCHIVE_ONLY || !updated.extractedReady) {
                    return@withLock
                }
                targetFlow.value = updated.copy(
                    state = VoiceModelState.PREPARING_ENGINE,
                    progressPercent = 80,
                    nativeRuntimeNote = "A inicializar motor OfflineTts (sherpa-onnx ${spec.sherpaOnnxVersion})..."
                )
                val init = if (spec.architectureType == VoiceModelArchitecture.SUPERTONIC_3) {
                    piperEngine.initializeAndVerifySupertonic(getModelDirectory(spec))
                } else {
                    piperEngine.initializeAndVerify(getModelDirectory(spec))
                }
                when (init) {
                    is PiperInitResult.Initialized -> {
                        targetFlow.value = refreshStatus(spec).copy(
                            state = VoiceModelState.READY,
                            progressPercent = 100,
                            errorMessage = null,
                            nativeRuntimeNote = "Motor inicializado (${init.sampleRateHz} Hz, ${init.prepTimeMs}ms). Clica em Testar voz para validar áudio real."
                        )
                    }
                    is PiperInitResult.Failed -> {
                        targetFlow.value = refreshStatus(spec).copy(
                            state = VoiceModelState.ERROR,
                            errorMessage = init.reason,
                            nativeRuntimeNote = init.reason
                        )
                    }
                }
            }
        }
    }

    /**
     * Reparação inteligente: preserva o `.tar.bz2` se for válido e re-extrai de raiz;
     * se o arquivo estiver corrompido ou em falta, transfere novamente.
     */
    fun repairModelAsync(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            piperEngine.release()
            val modelDir = getModelDirectory(spec).apply { mkdirs() }
            cleanupTempArtifacts(modelDir)
            // Remove ficheiros extraídos antigos preservando .tar.bz2 e .sha256
            modelDir.listFiles()?.forEach { child ->
                if (child.name != spec.archiveFileName && child.name != "${spec.archiveFileName}.sha256") {
                    child.deleteRecursively()
                }
            }
            val archive = getArchiveFile(spec)
            if (archive.exists() && archive.length() >= MIN_VALID_ARCHIVE_BYTES) {
                val res = ensureExtracted(spec)
                if (res.isFailure) {
                    // Arquivo provavelmente corrompido — apaga e descarrega novamente
                    runCatching { archive.delete() }
                    runCatching { File(modelDir, "${spec.archiveFileName}.sha256").delete() }
                    startDownloadInternal(spec)
                }
            } else {
                startDownloadInternal(spec)
            }
        }
    }

    fun startDownload(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            val existing = refreshStatus(spec)
            if (existing.extractedReady) {
                return@launch
            }
            if (existing.state == VoiceModelState.ARCHIVE_ONLY) {
                ensureExtracted(spec)
                return@launch
            }
            startDownloadInternal(spec)
        }
    }

    private suspend fun startDownloadInternal(spec: VoiceModelSpec) {
        withContext(Dispatchers.IO) {
            modelsRoot.mkdirs()
            val targetFlow = statusFlowFor(spec)
            val requiredBytes = calculateRequiredFreeBytes(spec.approximateSizeBytes)
            val freeBytes = readAvailableSpaceBytes(modelsRoot)
            if (freeBytes > 0L && freeBytes < requiredBytes) {
                targetFlow.value = targetFlow.value.copy(
                    state = VoiceModelState.ERROR,
                    availableSpaceBytes = freeBytes,
                    errorMessage = "Espaço insuficiente: precisa de ${formatMb(requiredBytes)} livres, disponível ${formatMb(freeBytes)}."
                )
                return@withContext
            }

            val modelDir = getModelDirectory(spec).apply { mkdirs() }
            val tempFile = File(modelDir, "${spec.archiveFileName}.part")
            val finalFile = getArchiveFile(spec)
            val shaFile = File(modelDir, "${spec.archiveFileName}.sha256")
            var connection: HttpURLConnection? = null
            try {
                if (tempFile.exists()) tempFile.delete()
                targetFlow.value = targetFlow.value.copy(
                    state = VoiceModelState.DOWNLOADING,
                    progressPercent = 0,
                    downloadedBytes = 0L,
                    totalBytes = spec.approximateSizeBytes,
                    errorMessage = null,
                    nativeRuntimeNote = "A descarregar ${spec.archiveFileName}..."
                )

                connection = openConnectionFollowingRedirects(spec.downloadUrl)
                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Servidor devolveu HTTP $code ao transferir o modelo.")
                }

                val contentLength = connection.contentLengthLong
                val totalExpected = if (contentLength > 0L) contentLength else spec.approximateSizeBytes
                var downloaded = 0L
                val buffer = ByteArray(32 * 1024)
                var lastReportedPercent = -1

                BufferedInputStream(connection.inputStream, 32 * 1024).use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (coroutineContext.isActive) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val pct = if (totalExpected > 0L) {
                                ((downloaded * 100L) / totalExpected).toInt().coerceIn(0, 99)
                            } else 0
                            if (pct != lastReportedPercent) {
                                lastReportedPercent = pct
                                targetFlow.value = targetFlow.value.copy(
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

                coroutineContext.ensureActive()

                if (downloaded < MIN_VALID_ARCHIVE_BYTES) {
                    throw IllegalStateException("Ficheiro transferido está incompleto (${formatMb(downloaded)}).")
                }

                targetFlow.value = targetFlow.value.copy(
                    state = VoiceModelState.VERIFYING,
                    progressPercent = 99,
                    downloadedBytes = downloaded,
                    totalBytes = downloaded,
                    nativeRuntimeNote = "A calcular SHA-256 do ficheiro transferido..."
                )

                val sha256 = computeSha256(tempFile)
                if (spec.expectedArchiveSha256.isNotBlank() &&
                    !sha256.equals(spec.expectedArchiveSha256, ignoreCase = true)
                ) {
                    Log.w(TAG, "sha_mismatch expected=${spec.expectedArchiveSha256} actual=$sha256")
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }
                shaFile.writeText(sha256)

                // Extrai imediatamente por blocos numa thread de fundo
                ensureExtracted(spec)
            } catch (ce: CancellationException) {
                runCatching { tempFile.delete() }
                targetFlow.value = refreshStatus(spec).copy(
                    errorMessage = "Transferência cancelada."
                )
                throw ce
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                targetFlow.value = refreshStatus(spec).copy(
                    state = VoiceModelState.ERROR,
                    errorMessage = t.message ?: "Falha ao transferir o modelo de voz."
                )
            } finally {
                runCatching { connection?.disconnect() }
                runCatching { tempFile.delete() }
            }
        }
    }

    fun cancelDownload() {
        activeJob?.cancel()
        activeJob = null
    }

    suspend fun deleteModel(spec: VoiceModelSpec = VoiceModelCatalog.defaultModel): VoiceModelStatus =
        withContext(Dispatchers.IO) {
            cancelDownload()
            operationMutex.withLock {
                piperEngine.release()
                val modelDir = getModelDirectory(spec)
                runCatching { modelDir.deleteRecursively() }
                refreshStatus(spec)
            }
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
            dir.mkdirs()
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        }.getOrDefault(0L)
    }

    companion object {
        private const val TAG = "IaGgVoice"
        const val MIN_VALID_ARCHIVE_BYTES = 1_000_000L
        const val STAGING_DIR_NAME = ".extract_staging"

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
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun cleanupTempArtifacts(modelDir: File) {
            runCatching { File(modelDir, STAGING_DIR_NAME).deleteRecursively() }
            runCatching {
                modelDir.listFiles()?.forEach { f ->
                    if (f.isFile && (f.name.endsWith(".part") || f.name.endsWith(".tmp"))) {
                        f.delete()
                    }
                }
            }
        }

        private fun promoteStagingToTarget(stagingDir: File, targetDir: File, preserveArchiveName: String) {
            stagingDir.listFiles()?.forEach { entry ->
                if (entry.name == preserveArchiveName) return@forEach
                val dest = File(targetDir, entry.name)
                if (dest.exists()) dest.deleteRecursively()
                if (!entry.renameTo(dest)) {
                    entry.copyRecursively(dest, overwrite = true)
                    entry.deleteRecursively()
                }
            }
        }

        /**
         * Extracção streaming segura de `.tar.bz2` por blocos de 64 KB (< 2 MB RAM).
         * Impede path traversal (Zip-Slip) e suporta cancelamento cooperativo.
         */
        fun extractTarBz2Archive(
            archiveFile: File,
            targetDir: File,
            stripTopFolder: String? = null,
            onProgress: (Int) -> Unit = {},
            checkCancelled: () -> Unit = {}
        ) {
            targetDir.mkdirs()
            val canonicalRoot = targetDir.canonicalFile.toPath()
            var entriesProcessed = 0
            val estimatedEntries = 397 // Tugão archive tem 397 entradas

            BufferedInputStream(FileInputStream(archiveFile), 64 * 1024).use { fin ->
                BZip2CompressorInputStream(fin, true).use { bzin ->
                    TarArchiveInputStream(bzin).use { tar ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            checkCancelled()
                            val entry = tar.nextEntry ?: break
                            if (entry.isSymbolicLink || entry.isLink) {
                                // Ignora ligações simbólicas por segurança no Android
                                continue
                            }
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
                                        checkCancelled()
                                        val count = tar.read(buffer)
                                        if (count == -1) break
                                        fout.write(buffer, 0, count)
                                    }
                                    fout.flush()
                                }
                            }
                            entriesProcessed++
                            val pct = ((entriesProcessed * 100) / estimatedEntries).coerceIn(5, 97)
                            if (entriesProcessed % 12 == 0 || pct == 97) {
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
