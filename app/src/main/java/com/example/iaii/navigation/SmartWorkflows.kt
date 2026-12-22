package com.example.iaii.navigation

import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.applications.AppDiscoveryManager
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
 * 1) Play Store (abrir, pesquisar, selecionar melhor resultado, clicar Instalar, confirmar estado)
 * 2) Facebook auto-gostos (nunca remove gostos já ativos)
 * 3) Vídeos contínuos (loop honesto com paragem prioritária)
 */
class SmartWorkflows(
    private val appDiscoveryManager: AppDiscoveryManager,
    private val serviceProvider: () -> IaIiAccessibilityService? = { IaIiAccessibilityService.instance }
) {

    // -------------------------------------------------------------------------
    // 1. PLAY STORE: PESQUISAR E INSTALAR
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
        delay(1200L)

        // Tenta abrir o campo de pesquisa (ícone de lupa ou separador Pesquisa).
        onStatus("A procurar a lupa de pesquisa...")
        var searchOpened = service.findAndClickSearch()
        if (!searchOpened) {
            service.findAndClickWithFallback("Pesquisa") ||
                service.findAndClickWithFallback("Search") ||
                service.findAndClickWithFallback("Pesquisar apps")
            delay(500L)
            searchOpened = service.findAndClickSearch()
        }
        delay(650L)

        // Garante que existe um campo editável para escrever o nome da aplicação.
        var snapshot = service.captureCurrentSnapshot()
        var hasEditable = snapshot?.elements?.any { it.isEditable } == true
        if (!hasEditable) {
            service.findAndClickWithFallback("Pesquisar apps e jogos") ||
                service.findAndClickWithFallback("Search apps")
            delay(600L)
            snapshot = service.captureCurrentSnapshot()
            hasEditable = snapshot?.elements?.any { it.isEditable } == true
        }
        if (!hasEditable) {
            return WorkflowOutcome(
                false,
                "Abri a Play Store, mas não encontrei o campo de pesquisa acessível.",
                "searchOpened=$searchOpened"
            )
        }

        onStatus("A pesquisar \"$cleanName\"...")
        val typed = service.typeText("", cleanName)
        if (!typed) {
            return WorkflowOutcome(false, "Não foi possível escrever \"$cleanName\" no campo de pesquisa.")
        }
        delay(350L)

        val submitted = service.performImeSearch()
        if (!submitted) {
            // Se não encontrou IME ENTER, tenta clicar na primeira sugestão exata.
            service.findAndClickWithFallback(cleanName)
        }
        delay(1400L)

        // Avalia resultados da pesquisa por correspondência real de texto.
        onStatus("A analisar os resultados da Play Store...")
        val resultSnap = service.captureCurrentSnapshot()
        if (resultSnap == null || resultSnap.elements.isEmpty()) {
            return WorkflowOutcome(false, "Os resultados da Play Store não ficaram disponíveis.")
        }

        val bestResult = findBestPlayStoreMatch(resultSnap, cleanName)
        if (bestResult == null) {
            return WorkflowOutcome(
                false,
                "Não encontrei um resultado correspondente a \"$cleanName\" nos elementos visíveis."
            )
        }

        // Verifica se já existe botão Instalar diretamente nos resultados; caso contrário abre a página.
        val directInstall = service.findInstallButton()
        if (directInstall == null || !isSameAppScreen(resultSnap, cleanName)) {
            onStatus("A abrir a página de \"${bestResult.displayLabel.take(40)}\"...")
            val openedAppPage = service.findAndClickWithFallback(bestResult.displayLabel)
            if (!openedAppPage) {
                service.clickElementBounds(bestResult.bounds)
            }
            delay(1300L)
        }

        // Confirma botão Instalar / estado já instalado.
        val pageSnap = service.captureCurrentSnapshot()
        val alreadyStatus = detectPlayStoreInstallStatus(pageSnap)
        if (alreadyStatus == InstallStatus.INSTALLED) {
            return WorkflowOutcome(true, "\"$cleanName\" já está instalada neste dispositivo.")
        }
        if (alreadyStatus == InstallStatus.IN_PROGRESS) {
            return WorkflowOutcome(true, "A transferência de \"$cleanName\" já está em curso.")
        }

        var installBtn = service.findInstallButton()
        if (installBtn == null) {
            // Tenta uma rolagem ligeira caso o botão esteja parcialmente fora da área visível.
            service.scroll("down")
            delay(500L)
            installBtn = service.findInstallButton()
        }
        if (installBtn == null) {
            return WorkflowOutcome(
                false,
                "Abri a página da app, mas não encontrei o botão Instalar disponível."
            )
        }

        onStatus("A iniciar a instalação de \"$cleanName\"...")
        val clickedInstall = service.findAndClickWithFallback(
            installBtn.text.ifBlank { installBtn.contentDescription.ifBlank { "Instalar" } }
        ) || service.clickElementBounds(installBtn.bounds)
        if (!clickedInstall) {
            return WorkflowOutcome(false, "Não foi possível carregar no botão Instalar.")
        }

        delay(1200L)
        val afterSnap = service.captureCurrentSnapshot()
        val finalStatus = detectPlayStoreInstallStatus(afterSnap)
        return when (finalStatus) {
            InstallStatus.IN_PROGRESS -> WorkflowOutcome(
                true,
                "Instalação de \"$cleanName\" iniciada (a transferir/pendente)."
            )
            InstallStatus.INSTALLED -> WorkflowOutcome(
                true,
                "\"$cleanName\" encontra-se instalada."
            )
            InstallStatus.UNKNOWN -> WorkflowOutcome(
                true,
                "Carreguei em Instalar para \"$cleanName\". Confirma o progresso na Play Store."
            )
        }
    }

    // -------------------------------------------------------------------------
    // 2. FACEBOOK: DAR GOSTO / LIKE EM PUBLICAÇÕES VISÍVEIS (SEM DESFAZER GOSTO)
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
            delay(1300L)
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
                // Faz um scroll suave para procurar mais publicações visíveis.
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
    // 3. VÍDEOS CONTÍNUOS (LOOP COM PARAGEM PRIORITÁRIA E METADADOS HONESTOS)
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

    enum class InstallStatus { INSTALLED, IN_PROGRESS, UNKNOWN }
    data class PlaybackTiming(val elapsedSec: Int, val totalSec: Int)

    companion object {
        const val PLAY_STORE_PACKAGE = "com.android.vending"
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
            return norm in exactTriggers || norm.startsWith("para de ") || norm.startsWith("parar de ")
        }

        /**
         * Escolhe o melhor resultado na Play Store com base na correspondência de texto.
         */
        fun findBestPlayStoreMatch(snapshot: ScreenSnapshot, requestedName: String): ScreenElement? {
            val queryNorm = ScreenElement.normalizeToken(requestedName)
            if (queryNorm.isEmpty()) return null
            val queryTokens = queryNorm.split(Regex("\\s+")).filter { it.length >= 2 }

            return snapshot.elements
                .filter { el ->
                    val label = el.displayLabel
                    el.isClickable &&
                        !el.isEditable &&
                        !el.isSearchControl &&
                        !el.isInstallButton &&
                        label.length >= 2 &&
                        label.length <= 80
                }
                .mapNotNull { el ->
                    val labelNorm = ScreenElement.normalizeToken(el.displayLabel)
                    val score = when {
                        labelNorm == queryNorm -> 100
                        labelNorm.startsWith(queryNorm) -> 85
                        labelNorm.contains(queryNorm) -> 70
                        queryTokens.isNotEmpty() -> {
                            val hits = queryTokens.count { labelNorm.contains(it) }
                            if (hits == 0) 0 else (hits * 50) / queryTokens.size
                        }
                        else -> 0
                    }
                    if (score > 0) el to score else null
                }
                .maxByOrNull { it.second }
                ?.first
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
            if (labels.any { it.contains("pendente") || it.contains("pending") || it.contains("a transferir") || it.contains("downloading") || it.contains("a instalar") || it.contains("installing") }) {
                return InstallStatus.IN_PROGRESS
            }
            if (labels.any { it == "desinstalar" || it == "uninstall" } &&
                labels.any { it == "abrir" || it == "open" }
            ) {
                return InstallStatus.INSTALLED
            }
            return InstallStatus.UNKNOWN
        }

        /**
         * Extrai metadados reais de tempo/duração se a app os expuser em texto ou contentDescription.
         * Nunca inventa progresso nem assume que um vídeo terminou sem evidência real.
         */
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
