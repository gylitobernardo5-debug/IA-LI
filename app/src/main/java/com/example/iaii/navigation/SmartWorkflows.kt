package com.example.iaii.navigation

import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.applications.AppFuzzyMatcher
import com.example.iaii.applications.AppMatchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

data class WorkflowOutcome(
    val success: Boolean,
    val message: String,
    val details: String = ""
)

/**
 * Fluxos nativos de navegação inteligente com verificação real da árvore de acessibilidade:
 * 1) Play Store (abrir, esperar ecrã, pesquisar, abrir app correta, clicar Instalar, verificar progresso)
 * 2) Pesquisa em qualquer app (YouTube, WhatsApp, Chrome, Spotify, etc.)
 * 3) Facebook auto-gostos (nunca remove gostos já ativos)
 * 4) Vídeos contínuos (loop honesto com paragem prioritária)
 */
class SmartWorkflows(
    private val appDiscoveryManager: AppDiscoveryManager,
    private val serviceProvider: () -> IaIiAccessibilityService? = { IaIiAccessibilityService.instance }
) {

    // -------------------------------------------------------------------------
    // 1. PLAY STORE: ABRIR, PESQUISAR, ABRIR PÁGINA, INSTALAR E VERIFICAR
    // -------------------------------------------------------------------------
    suspend fun runPlayStoreInstall(
        appName: String,
        onStatus: (String) -> Unit
    ): WorkflowOutcome {
        val cleanName = appName.trim()
        if (cleanName.isEmpty()) {
            return WorkflowOutcome(false, "Indica o nome da aplicação que queres procurar na Play Store.")
        }

        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "Ativa o Serviço de Acessibilidade para procurar e instalar na Play Store.")

        onStatus("A abrir a Google Play Store...")
        val launched = appDiscoveryManager.launchApp(PLAY_STORE_PACKAGE)
        if (!launched) {
            return WorkflowOutcome(false, "Não foi possível abrir a Google Play Store neste dispositivo.")
        }
        waitForPackage(service, PLAY_STORE_PACKAGE, timeoutMs = 6500L)
        delay(650L)

        // Passo 2: abrir o campo de pesquisa (tenta lupa, separador Pesquisa ou barra de pesquisa).
        onStatus("A procurar onde pesquisar na Play Store...")
        var editableReady = service.captureCurrentSnapshot()?.elements?.any { it.isEditable } == true
        var attempt = 0
        while (!editableReady && attempt < 4 && currentCoroutineContext().isActive) {
            attempt++
            val clickedSearch = service.findAndClickSearch() ||
                service.findAndClickWithFallback("Pesquisa") ||
                service.findAndClickWithFallback("Pesquisar") ||
                service.findAndClickWithFallback("Search") ||
                service.findAndClickWithFallback("Pesquisar apps e jogos") ||
                service.findAndClickWithFallback("Search apps & games") ||
                service.findAndClickWithFallback("Search apps")
            delay(if (clickedSearch) 750L else 550L)
            editableReady = service.captureCurrentSnapshot()?.elements?.any { it.isEditable } == true
        }
        if (!editableReady) {
            return WorkflowOutcome(
                false,
                "Abri a Play Store, mas não encontrei o campo de pesquisa acessível. Confirma se a Play Store está desbloqueada e sem diálogos abertos."
            )
        }

        // Passo 3: escrever o nome da aplicação e submeter pesquisa.
        onStatus("A pesquisar \"$cleanName\"...")
        val typed = service.typeText("", cleanName)
        if (!typed) {
            return WorkflowOutcome(false, "Não foi possível escrever \"$cleanName\" no campo de pesquisa.")
        }
        delay(450L)

        val submitted = service.performImeSearch()
        if (!submitted) {
            // Tenta carregar numa sugestão de autocompletar correspondente
            service.findAndClickWithFallback(cleanName)
        }
        delay(1700L)

        // Passo 4: analisar resultados reais da pesquisa e abrir a aplicação certa.
        onStatus("A analisar os resultados da Play Store...")
        var resultSnap = service.captureCurrentSnapshot()
        if (resultSnap == null || resultSnap.elements.isEmpty()) {
            delay(1100L)
            resultSnap = service.captureCurrentSnapshot()
        }
        if (resultSnap == null || resultSnap.elements.isEmpty()) {
            return WorkflowOutcome(false, "Os resultados da Play Store não ficaram disponíveis.")
        }

        // Verifica primeiro se já abriu diretamente a página da app com botão Instalar.
        var pageSnap = resultSnap
        val alreadyOnDetail = isSameAppScreen(resultSnap, cleanName) &&
            (service.findInstallButton() != null || detectPlayStoreInstallStatus(resultSnap) != InstallStatus.UNKNOWN)

        if (!alreadyOnDetail) {
            val bestResult = findBestPlayStoreMatch(resultSnap, cleanName)
            if (bestResult == null) {
                // Tenta uma rolagem caso os anúncios estejam no topo
                service.scroll("down")
                delay(700L)
                val scrolledSnap = service.captureCurrentSnapshot()
                val afterScrollMatch = scrolledSnap?.let { findBestPlayStoreMatch(it, cleanName) }
                if (afterScrollMatch == null) {
                    return WorkflowOutcome(
                        false,
                        "Não encontrei um resultado correspondente a \"$cleanName\" na Play Store."
                    )
                }
                onStatus("A abrir a página de \"${afterScrollMatch.displayLabel.take(40)}\"...")
                if (!service.findAndClickWithFallback(afterScrollMatch.displayLabel)) {
                    service.clickElementBounds(afterScrollMatch.bounds)
                }
            } else {
                onStatus("A abrir a página de \"${bestResult.displayLabel.take(40)}\"...")
                if (!service.findAndClickWithFallback(bestResult.displayLabel)) {
                    service.clickElementBounds(bestResult.bounds)
                }
            }
            delay(1500L)
            pageSnap = service.captureCurrentSnapshot()
        }

        // Passo 5: verificar se já está instalada ou em progresso.
        val initialStatus = detectPlayStoreInstallStatus(pageSnap)
        if (initialStatus == InstallStatus.INSTALLED) {
            return WorkflowOutcome(true, "\"$cleanName\" já está instalada neste dispositivo.")
        }
        if (initialStatus == InstallStatus.IN_PROGRESS) {
            return WorkflowOutcome(true, "A transferência/instalação de \"$cleanName\" já está em curso.")
        }

        // Passo 6: localizar e clicar no botão Instalar.
        var installBtn = service.findInstallButton()
        var scrollTries = 0
        while (installBtn == null && scrollTries < 2 && currentCoroutineContext().isActive) {
            scrollTries++
            service.scroll("down")
            delay(600L)
            installBtn = service.findInstallButton()
        }
        if (installBtn == null) {
            return WorkflowOutcome(
                false,
                "Abri a página de \"$cleanName\", mas o botão Instalar não está disponível (pode exigir iniciar sessão na Play Store ou não ser compatível)."
            )
        }

        onStatus("A iniciar a instalação de \"$cleanName\"...")
        val installLabel = installBtn.text.ifBlank { installBtn.contentDescription.ifBlank { "Instalar" } }
        val clickedInstall = service.findAndClickWithFallback(installLabel) ||
            service.clickElementBounds(installBtn.bounds)
        if (!clickedInstall) {
            return WorkflowOutcome(false, "Não foi possível carregar no botão Instalar de \"$cleanName\".")
        }

        // Passo 7: acompanhar o progresso real até concluir, pedir intervenção ou atingir limite seguro.
        onStatus("A verificar início da transferência...")
        var verifiedStatus = InstallStatus.UNKNOWN
        var sawInProgress = false
        var lastPercent = ""
        val monitorStartMs = System.currentTimeMillis()
        val maxMonitorMs = 90_000L
        val maxUnknownWaitMs = 9_000L

        while (currentCoroutineContext().isActive) {
            delay(1500L)
            val snap = service.captureCurrentSnapshot()
            verifiedStatus = detectPlayStoreInstallStatus(snap)
            val elapsedMs = System.currentTimeMillis() - monitorStartMs

            if (verifiedStatus == InstallStatus.INSTALLED) {
                break
            }

            if (hasPlayStoreUserInterventionDialog(snap)) {
                return WorkflowOutcome(
                    true,
                    "Carreguei em Instalar para \"$cleanName\", mas a Play Store pediu confirmação ou autenticação no ecrã."
                )
            }

            if (verifiedStatus == InstallStatus.IN_PROGRESS) {
                sawInProgress = true
                val pct = extractDownloadProgress(snap)
                if (pct.isNotBlank() && pct != lastPercent) {
                    lastPercent = pct
                    onStatus("A transferir/instalar \"$cleanName\" ($pct)...")
                } else if (pct.isBlank()) {
                    onStatus("A transferir/instalar \"$cleanName\"...")
                }
                if (elapsedMs >= maxMonitorMs) break
            } else if (!sawInProgress && elapsedMs >= maxUnknownWaitMs) {
                break
            } else if (sawInProgress && elapsedMs >= maxMonitorMs) {
                break
            }
        }

        return when (verifiedStatus) {
            InstallStatus.INSTALLED -> WorkflowOutcome(
                true,
                "\"$cleanName\" foi instalada e está pronta a abrir. Estou pronto para o próximo comando."
            )
            InstallStatus.IN_PROGRESS -> WorkflowOutcome(
                true,
                if (lastPercent.isNotBlank()) {
                    "\"$cleanName\" continua a transferir ($lastPercent). Estou pronto para o próximo comando."
                } else {
                    "Instalação de \"$cleanName\" em curso na Play Store. Estou pronto para o próximo comando."
                }
            )
            InstallStatus.UNKNOWN -> WorkflowOutcome(
                true,
                "Carreguei em Instalar para \"$cleanName\". Se a Play Store pedir confirmação ou escolha de rede, conclui no ecrã."
            )
        }
    }

    // -------------------------------------------------------------------------
    // 2. PESQUISAR EM QUALQUER APLICAÇÃO (ex.: YouTube -> "Leviano")
    // -------------------------------------------------------------------------
    suspend fun runSearchInApp(
        appTarget: String,
        query: String,
        onStatus: (String) -> Unit
    ): WorkflowOutcome {
        val cleanApp = appTarget.trim()
        val cleanQuery = query.trim()
        if (cleanApp.isEmpty() || cleanQuery.isEmpty()) {
            return WorkflowOutcome(false, "Indica a aplicação e o que queres pesquisar.")
        }

        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "Ativa o Serviço de Acessibilidade para pesquisar em $cleanApp.")

        val allApps = appDiscoveryManager.getAllApps()
        val resolvedPkg = resolvePackageName(cleanApp, allApps)
        if (resolvedPkg == null) {
            return WorkflowOutcome(false, "Não encontrei a aplicação \"$cleanApp\" instalada neste dispositivo.")
        }

        onStatus("A abrir $cleanApp...")
        val launched = appDiscoveryManager.launchApp(resolvedPkg)
        if (!launched) {
            return WorkflowOutcome(false, "Não foi possível abrir $cleanApp.")
        }
        waitForPackage(service, resolvedPkg, timeoutMs = 6500L)
        delay(700L)

        // Tenta localizar e abrir o ícone ou barra de pesquisa (suporta lupa sem texto).
        onStatus("A localizar a pesquisa em $cleanApp...")
        var editableReady = service.captureCurrentSnapshot()?.elements?.any { it.isEditable } == true
        var searchTries = 0
        while (!editableReady && searchTries < 4 && currentCoroutineContext().isActive) {
            searchTries++
            val clicked = service.findAndClickSearch() ||
                service.findAndClickWithFallback("Pesquisar") ||
                service.findAndClickWithFallback("Pesquisa") ||
                service.findAndClickWithFallback("Search") ||
                service.findAndClickWithFallback("Procurar")
            delay(if (clicked) 750L else 550L)
            editableReady = service.captureCurrentSnapshot()?.elements?.any { it.isEditable } == true
        }

        if (!editableReady) {
            return WorkflowOutcome(
                false,
                "Abri $cleanApp, mas não consegui abrir o campo de pesquisa acessível."
            )
        }

        val beforeFingerprint = service.captureCurrentSnapshot()?.fingerprint.orEmpty()
        onStatus("A pesquisar \"$cleanQuery\" em $cleanApp...")
        val typed = service.typeText("", cleanQuery)
        if (!typed) {
            return WorkflowOutcome(false, "Não foi possível escrever \"$cleanQuery\" na pesquisa de $cleanApp.")
        }
        delay(450L)

        val submitted = service.performImeSearch()
        if (!submitted) {
            service.findAndClickWithFallback(cleanQuery)
        }
        delay(1400L)

        val afterSnap = service.captureCurrentSnapshot()
        val resultsVisible = afterSnap != null && (
            afterSnap.fingerprint != beforeFingerprint ||
                afterSnap.elements.any {
                    it.displayLabel.contains(cleanQuery, ignoreCase = true) && !it.isEditable
                }
            )

        return if (resultsVisible) {
            WorkflowOutcome(
                true,
                "Pesquisa por \"$cleanQuery\" apresentada em $cleanApp. Estou pronto para o próximo comando."
            )
        } else {
            WorkflowOutcome(
                true,
                "Escrevi \"$cleanQuery\" na pesquisa de $cleanApp e enviei o pedido. Confirma os resultados no ecrã."
            )
        }
    }

    // -------------------------------------------------------------------------
    // 3. FACEBOOK: DAR GOSTO / LIKE EM PUBLICAÇÕES VISÍVEIS (SEM DESFAZER GOSTO)
    // -------------------------------------------------------------------------
    suspend fun runFacebookLikeVisible(
        maxLikes: Int = 5,
        onStatus: (String) -> Unit
    ): WorkflowOutcome {
        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "Ativa o Serviço de Acessibilidade para interagir com o Facebook.")

        val currentPkg = service.captureCurrentSnapshot()?.packageName.orEmpty()
        if (!currentPkg.contains("facebook", ignoreCase = true)) {
            onStatus("A abrir o Facebook...")
            val opened = appDiscoveryManager.launchApp(FACEBOOK_PACKAGE) ||
                appDiscoveryManager.launchApp(FACEBOOK_LITE_PACKAGE)
            if (!opened) {
                return WorkflowOutcome(false, "Facebook não está instalado ou não pôde ser aberto.")
            }
            waitForPackage(service, "facebook", timeoutMs = 4500L)
            delay(800L)
        }

        var likedCount = 0
        var skippedAlreadyLiked = 0
        var attempts = 0
        val maxAttempts = 6
        val visitedBoundsSignatures = mutableSetOf<String>()

        while (likedCount < maxLikes && attempts < maxAttempts && currentCoroutineContext().isActive) {
            attempts++
            val likeButtons = service.findLikeButtons()
            val candidate = likeButtons.firstOrNull { btn ->
                val sig = "${btn.bounds.left},${btn.bounds.top},${btn.bounds.right},${btn.bounds.bottom}"
                sig !in visitedBoundsSignatures
            }

            if (candidate == null) {
                onStatus("A procurar mais publicações visíveis...")
                val moved = service.scroll("down") || service.performSwipe("down")
                if (!moved) break
                delay(850L)
                continue
            }

            val sig = "${candidate.bounds.left},${candidate.bounds.top},${candidate.bounds.right},${candidate.bounds.bottom}"
            visitedBoundsSignatures.add(sig)

            if (candidate.isAlreadyLiked) {
                skippedAlreadyLiked++
                continue
            }

            onStatus("A dar gosto (${likedCount + 1}/$maxLikes)...")
            val label = candidate.text.ifBlank { candidate.contentDescription }
            val clicked = if (label.isNotBlank()) {
                service.findAndClick(label) || service.clickElementBounds(candidate.bounds)
            } else {
                service.clickElementBounds(candidate.bounds)
            }
            delay(450L)

            if (clicked) {
                likedCount++
            }
        }

        val message = when {
            likedCount > 0 -> {
                val skipNote = if (skippedAlreadyLiked > 0) {
                    " ($skippedAlreadyLiked já tinham gosto e foram ignoradas)"
                } else {
                    ""
                }
                "Gosto registado em $likedCount publicação(ões)$skipNote."
            }
            skippedAlreadyLiked > 0 ->
                "Todas as $skippedAlreadyLiked publicações visíveis já tinham gosto ativo."
            else ->
                "Não encontrei botões de gosto acessíveis no ecrã atual do Facebook."
        }
        return WorkflowOutcome(success = likedCount > 0 || skippedAlreadyLiked > 0, message = message)
    }

    // -------------------------------------------------------------------------
    // 4. VÍDEOS CONTÍNUOS (LOOP COM PARAGEM PRIORITÁRIA E METADADOS HONESTOS)
    // -------------------------------------------------------------------------
    suspend fun runContinuousVideoLoop(
        mode: String,
        intervalMs: Long,
        onStatus: (String) -> Unit
    ): WorkflowOutcome {
        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "Ativa o Serviço de Acessibilidade para navegar entre vídeos.")

        val waitForEnd = mode.equals("wait_end", ignoreCase = true)
        val safeInterval = intervalMs.coerceIn(MIN_VIDEO_INTERVAL_MS, MAX_VIDEO_INTERVAL_MS)
        var advancedCount = 0
        var stuckCount = 0
        var lastFingerprint = service.captureCurrentSnapshot()?.fingerprint.orEmpty()

        try {
            while (currentCoroutineContext().isActive) {
                val currentSnap = service.captureCurrentSnapshot()
                if (waitForEnd) {
                    val timing = extractPlaybackTiming(currentSnap)
                    if (timing == null) {
                        return WorkflowOutcome(
                            false,
                            "Esta aplicação não expõe o tempo de reprodução por acessibilidade. " +
                                "Usa \"passa os vídeos continuamente até eu mandar parar\" se quiseres avanço por intervalo."
                        )
                    }
                    onStatus("A acompanhar vídeo (${timing.elapsedSec}s / ${timing.totalSec}s)...")
                    val remainingSec = (timing.totalSec - timing.elapsedSec).coerceAtLeast(0)
                    if (remainingSec > 1) {
                        delay(1000L)
                        continue
                    }
                } else {
                    onStatus("Vídeo #${advancedCount + 1} — diz PARAR para interromper.")
                    delay(safeInterval)
                }

                if (!currentCoroutineContext().isActive) break

                onStatus("A passar para o próximo vídeo...")
                val moved = service.findNextVideo()
                delay(700L)
                val nextSnap = service.captureCurrentSnapshot()
                val nextFingerprint = nextSnap?.fingerprint.orEmpty()

                if (!moved || (nextFingerprint.isNotBlank() && nextFingerprint == lastFingerprint)) {
                    stuckCount++
                    if (stuckCount >= MAX_STUCK_ATTEMPTS) {
                        return WorkflowOutcome(
                            advancedCount > 0,
                            "Navegação contínua parada após $MAX_STUCK_ATTEMPTS tentativas sem mudança de vídeo (total: $advancedCount)."
                        )
                    }
                } else {
                    stuckCount = 0
                    advancedCount++
                    lastFingerprint = nextFingerprint
                }
            }
        } catch (_: CancellationException) {
            return WorkflowOutcome(
                true,
                "Navegação contínua de vídeos interrompida pelo utilizador ($advancedCount vídeo(s) avançados)."
            )
        }

        return WorkflowOutcome(
            true,
            "Navegação contínua terminada ($advancedCount vídeo(s) avançados)."
        )
    }

    private suspend fun waitForPackage(
        service: IaIiAccessibilityService,
        expectedPackagePart: String,
        timeoutMs: Long
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            val pkg = service.captureCurrentSnapshot()?.packageName.orEmpty()
            if (pkg.contains(expectedPackagePart, ignoreCase = true)) {
                return
            }
            delay(300L)
        }
    }

    private fun resolvePackageName(
        appTarget: String,
        installed: List<com.example.iaii.applications.InstalledApp>
    ): String? {
        val norm = ScreenElement.normalizeToken(appTarget)
        val knownPkg = when {
            norm.contains("youtube") -> YOUTUBE_PACKAGE
            norm.contains("play store") || norm.contains("playstore") || norm.contains("google play") -> PLAY_STORE_PACKAGE
            norm.contains("facebook lite") -> FACEBOOK_LITE_PACKAGE
            norm.contains("facebook") -> FACEBOOK_PACKAGE
            else -> null
        }
        if (knownPkg != null && (installed.isEmpty() || installed.any { it.packageName == knownPkg })) {
            return knownPkg
        }
        return when (val match = AppFuzzyMatcher.resolve(appTarget, installed)) {
            is AppMatchResult.Exact -> match.app.packageName
            is AppMatchResult.Ambiguous -> match.candidates.firstOrNull()?.packageName
            AppMatchResult.NotFound -> appTarget.takeIf { it.contains('.') } ?: knownPkg
        }
    }

    enum class InstallStatus { INSTALLED, IN_PROGRESS, UNKNOWN }
    data class PlaybackTiming(val elapsedSec: Int, val totalSec: Int)

    companion object {
        const val PLAY_STORE_PACKAGE = "com.android.vending"
        const val YOUTUBE_PACKAGE = "com.google.android.youtube"
        const val FACEBOOK_PACKAGE = "com.facebook.katana"
        const val FACEBOOK_LITE_PACKAGE = "com.facebook.lite"
        private const val MIN_VIDEO_INTERVAL_MS = 2000L
        private const val MAX_VIDEO_INTERVAL_MS = 30_000L
        private const val MAX_STUCK_ATTEMPTS = 3

        private val timePairRegex = Regex("""(\d{1,2}):(\d{2})\s*/\s*(\d{1,2}):(\d{2})""")
        private val singleTimeRegex = Regex("""\b(\d{1,2}):(\d{2})\b""")

        /**
         * Verifica se a frase do utilizador é um comando prioritário de paragem imediata.
         */
        fun isEmergencyStopPhrase(raw: String): Boolean {
            val norm = ScreenElement.normalizeToken(raw)
            val exactTriggers = setOf(
                "para", "parar", "stop", "chega", "basta", "cancela", "cancelar",
                "interrompe", "interromper", "para tudo", "parar tudo", "para os videos",
                "parar videos", "para o loop", "parar agora"
            )
            return norm in exactTriggers || norm.startsWith("para de passar") || norm.startsWith("parar de passar")
        }

        /**
         * Escolhe o primeiro resultado que corresponde de facto ao nome solicitado.
         * Exige correspondência real dos tokens para nunca instalar uma aplicação diferente.
         */
        fun findBestPlayStoreMatch(snapshot: ScreenSnapshot, requestedName: String): ScreenElement? {
            val queryNorm = ScreenElement.normalizeToken(requestedName)
            if (queryNorm.isEmpty()) return null
            val queryTokens = queryNorm.split(Regex("\\s+")).filter { it.length >= 2 }

            return snapshot.elements
                .filter { el ->
                    val label = el.displayLabel
                    val labelNorm = ScreenElement.normalizeToken(label)
                    el.isClickable &&
                        !el.isEditable &&
                        !el.isSearchControl &&
                        !el.isInstallButton &&
                        !labelNorm.startsWith("patrocinado") &&
                        !labelNorm.startsWith("sponsored") &&
                        label.length >= 2 &&
                        label.length <= 100
                }
                .mapNotNull { el ->
                    val labelNorm = ScreenElement.normalizeToken(el.displayLabel)
                    val score = when {
                        labelNorm == queryNorm -> 100
                        labelNorm.startsWith(queryNorm) -> 90
                        labelNorm.contains(queryNorm) -> 80
                        queryTokens.size >= 2 && queryTokens.all { labelNorm.contains(it) } -> 75
                        queryTokens.size == 1 && labelNorm.split(Regex("\\s+")).contains(queryTokens[0]) -> 70
                        else -> 0
                    }
                    if (score >= 70) el to score else null
                }
                .sortedWith(compareByDescending<Pair<ScreenElement, Int>> { it.second }.thenBy { it.first.bounds.top })
                .firstOrNull()
                ?.first
        }

        private val percentRegex = Regex("""\b(\d{1,3})\s*%""")

        fun extractDownloadProgress(snapshot: ScreenSnapshot?): String {
            if (snapshot == null) return ""
            for (el in snapshot.elements) {
                val combined = "${el.text} ${el.contentDescription} ${el.stateDescription}"
                val m = percentRegex.find(combined)
                if (m != null) {
                    val value = m.groupValues[1].toIntOrNull()
                    if (value != null && value in 0..100) return "$value%"
                }
            }
            return ""
        }

        fun hasPlayStoreUserInterventionDialog(snapshot: ScreenSnapshot?): Boolean {
            if (snapshot == null || !snapshot.isDialog) return false
            val bag = snapshot.elements.joinToString(" ") {
                ScreenElement.normalizeToken("${it.text} ${it.contentDescription}")
            }
            return bag.contains("iniciar sessao") ||
                bag.contains("sign in") ||
                bag.contains("palavra passe") ||
                bag.contains("password") ||
                bag.contains("espaco insuficiente") ||
                bag.contains("not enough space") ||
                bag.contains("metodo de pagamento") ||
                bag.contains("payment method") ||
                bag.contains("dados moveis") ||
                bag.contains("mobile data") ||
                bag.contains("wifi") ||
                bag.contains("wi fi")
        }

        private fun isSameAppScreen(snapshot: ScreenSnapshot?, appName: String): Boolean {
            if (snapshot == null) return false
            val q = ScreenElement.normalizeToken(appName)
            return snapshot.elements.any { el ->
                ScreenElement.normalizeToken(el.text).contains(q) && el.role == "Texto"
            }
        }

        fun detectPlayStoreInstallStatus(snapshot: ScreenSnapshot?): InstallStatus {
            if (snapshot == null) return InstallStatus.UNKNOWN
            val labels = snapshot.elements.map { ScreenElement.normalizeToken("${it.text} ${it.contentDescription}") }
            if (labels.any {
                    it.contains("pendente") ||
                        it.contains("pending") ||
                        it.contains("a transferir") ||
                        it.contains("downloading") ||
                        it.contains("a instalar") ||
                        it.contains("installing") ||
                        it == "cancelar" ||
                        it == "cancel"
                }
            ) {
                return InstallStatus.IN_PROGRESS
            }
            if (labels.any { it == "desinstalar" || it == "uninstall" } &&
                labels.any { it == "abrir" || it == "open" || it == "jogar" || it == "play" }
            ) {
                return InstallStatus.INSTALLED
            }
            return InstallStatus.UNKNOWN
        }

        fun extractPlaybackTiming(snapshot: ScreenSnapshot?): PlaybackTiming? {
            if (snapshot == null) return null
            for (el in snapshot.elements) {
                val combined = "${el.text} ${el.contentDescription} ${el.stateDescription}"
                val pair = timePairRegex.find(combined)
                if (pair != null) {
                    val elapsed = pair.groupValues[1].toInt() * 60 + pair.groupValues[2].toInt()
                    val total = pair.groupValues[3].toInt() * 60 + pair.groupValues[4].toInt()
                    if (total > 0) return PlaybackTiming(elapsed, total)
                }
            }
            val times = snapshot.elements
                .flatMap { singleTimeRegex.findAll("${it.text} ${it.contentDescription}").toList() }
                .map { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }
                .filter { it >= 0 }
                .distinct()
                .sorted()
            if (times.size >= 2 && times.last() > 0) {
                return PlaybackTiming(times.first(), times.last())
            }
            return null
        }
    }
}
