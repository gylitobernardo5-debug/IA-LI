package com.example.iaii.navigation

import com.example.iaii.accessibility.IaIiAccessibilityService
import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.applications.AppFuzzyMatcher
import com.example.iaii.applications.AppMatchResult
import com.example.iaii.execution.ChoiceOption
import com.example.iaii.execution.FailureMemoryManager
import com.example.iaii.execution.TaskState
import com.example.iaii.execution.TaskStateMachine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

data class WorkflowOutcome(
    val success: Boolean,
    val message: String,
    val details: String = "",
    val awaitingChoice: List<ChoiceOption> = emptyList()
)

/**
 * Fluxos nativos de navegação inteligente orientados por estado real do ecrã:
 * Ciclo obrigatório: Observar -> Compreender -> Planear -> Agir -> Verificar -> Continuar.
 * 1) Play Store (espera estado real, ignora anúncios, aceita variações claras ex.: Mini Militia Classic, instala e verifica)
 * 2) Pesquisa em qualquer app com opção de abrir o primeiro resultado de vídeo/Short (ex.: YouTube -> "Leviano")
 * 3) Conversar com outra app de IA (ex.: Gemini / ChatGPT) num ciclo controlado até "PARAR" ou limite
 * 4) Facebook auto-gostos (nunca remove gostos já ativos)
 * 5) Vídeos contínuos (loop honesto com paragem prioritária)
 */
class SmartWorkflows(
    private val appDiscoveryManager: AppDiscoveryManager,
    private val serviceProvider: () -> IaIiAccessibilityService? = { IaIiAccessibilityService.instance },
    private val failureMemoryManager: FailureMemoryManager? = null,
    private val navigationMemoryManager: NavigationMemoryManager? = null
) {

    // -------------------------------------------------------------------------
    // 1. PLAY STORE: ABRIR, ESPERAR ECRÃ, PESQUISAR, ABRIR APP CERTA, INSTALAR
    // -------------------------------------------------------------------------
    suspend fun runPlayStoreInstall(
        appName: String,
        onStatus: (String) -> Unit,
        onNarrate: (String) -> Unit = {},
        autoSelectFirst: Boolean = false,
        stateMachine: TaskStateMachine? = null,
        isPausedProvider: () -> Boolean = { false },
        visionFallback: (suspend () -> String?)? = null
    ): WorkflowOutcome {
        val cleanName = appName.trim()
        if (cleanName.isEmpty()) {
            return WorkflowOutcome(false, "Indica o nome da aplicação que queres procurar na Play Store.")
        }

        // Verifica antes de abrir a Play Store se a app já está instalada localmente.
        val installedApps = appDiscoveryManager.getAllApps()
        when (val existing = AppFuzzyMatcher.resolve(cleanName, installedApps)) {
            is AppMatchResult.Exact -> {
                if (appDiscoveryManager.isPackageInstalled(existing.app.packageName)) {
                    val alreadyMsg = "A aplicação \"${existing.app.label}\" já está instalada neste dispositivo. Queres que eu a abra em vez de reinstalar?"
                    onStatus(alreadyMsg)
                    return WorkflowOutcome(success = true, message = alreadyMsg, details = existing.app.packageName)
                }
            }
            else -> Unit
        }

        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "Ativa o Serviço de Acessibilidade para procurar e instalar na Play Store.")

        awaitIfPaused(isPausedProvider, onStatus)

        val currentSnap = service.captureCurrentSnapshot()
        val initialPkg = currentSnap?.packageName.orEmpty()
        val alreadyOpen = initialPkg.equals(PLAY_STORE_PACKAGE, ignoreCase = true) ||
            stateMachine?.context?.shouldSkipOpenApp(initialPkg) == true

        if (!alreadyOpen) {
            stateMachine?.transition(TaskState.OPENING_APP, "A abrir a Google Play Store")
            val openMsg = "Está bem, vou abrir a Play Store."
            onStatus(openMsg)
            onNarrate(openMsg)
            val launched = appDiscoveryManager.launchApp(PLAY_STORE_PACKAGE)
            if (!launched) {
                return WorkflowOutcome(false, "Não foi possível abrir a Google Play Store neste dispositivo.")
            }
            stateMachine?.transition(TaskState.WAITING_APP, "A aguardar Play Store em primeiro plano")
        } else {
            onStatus("A Play Store já está aberta.")
        }

        awaitIfPaused(isPausedProvider, onStatus)

        val openedSnap = waitForPhase(
            service = service,
            expectedPackagePart = PLAY_STORE_PACKAGE,
            accepted = setOf(ScreenPhase.APP_OPEN, ScreenPhase.SEARCH_READY, ScreenPhase.RESULTS_READY, ScreenPhase.BLOCKED_OR_ERROR),
            timeoutMs = 10_000L
        )
        if (openedSnap == null || !openedSnap.packageName.contains(PLAY_STORE_PACKAGE, ignoreCase = true)) {
            return WorkflowOutcome(
                false,
                "Tentei abrir a Play Store, mas não consegui confirmar que abriu. Verifica se o ecrã está desbloqueado."
            )
        }
        // Confirma formalmente que a Play Store está aberta: a partir daqui o motor nunca volta a procurar "Play Store".
        stateMachine?.confirmAppOpen("Play Store", openedSnap.packageName)

        if (ScreenStateAnalyzer.analyze(openedSnap, PLAY_STORE_PACKAGE) == ScreenPhase.BLOCKED_OR_ERROR) {
            return WorkflowOutcome(
                false,
                "A Play Store abriu com um aviso, início de sessão ou erro no ecrã. Resolve primeiro e tenta novamente."
            )
        }

        val enteredMsg = "Já entrei. Vou pesquisar $cleanName."
        onStatus(enteredMsg)
        onNarrate(enteredMsg)

        awaitIfPaused(isPausedProvider, onStatus)

        // Passo 2: abrir o campo de pesquisa (tenta lupa, separador Pesquisa ou barra de pesquisa).
        stateMachine?.transition(TaskState.SEARCHING, "A localizar campo de pesquisa para $cleanName")
        var editableReady = service.captureCurrentSnapshot()?.elements?.any { it.isEditable } == true
        var attempt = 0
        var unchangedClicks = 0
        var prevFp = service.captureCurrentSnapshot()?.fingerprint.orEmpty()
        while (!editableReady && attempt < 4 && currentCoroutineContext().isActive) {
            awaitIfPaused(isPausedProvider, onStatus)
            attempt++
            val clickedSearch = service.findAndClickSearch() ||
                service.findAndClickWithFallback("Pesquisa") ||
                service.findAndClickWithFallback("Pesquisar") ||
                service.findAndClickWithFallback("Search") ||
                service.findAndClickWithFallback("Pesquisar apps e jogos") ||
                service.findAndClickWithFallback("Search apps & games") ||
                service.findAndClickWithFallback("Search apps")
            val snap = waitForChangeOrEditable(service, prevFp, timeoutMs = if (clickedSearch) 1600L else 700L)
            editableReady = snap?.elements?.any { it.isEditable } == true
            val newFp = snap?.fingerprint.orEmpty()
            if (!editableReady && newFp == prevFp && clickedSearch) {
                unchangedClicks++
                if (unchangedClicks >= 2) break
            } else {
                unchangedClicks = 0
                prevFp = newFp
            }
        }
        if (!editableReady) {
            return WorkflowOutcome(
                false,
                "A Play Store está aberta, mas não encontrei o campo de pesquisa acessível. Confirma se não há diálogos abertos."
            )
        }

        awaitIfPaused(isPausedProvider, onStatus)

        // Passo 3: escrever o nome da aplicação e submeter pesquisa.
        onStatus("A pesquisar \"$cleanName\"...")
        val typed = service.typeText("", cleanName)
        if (!typed) {
            return WorkflowOutcome(false, "Não foi possível escrever \"$cleanName\" no campo de pesquisa.")
        }
        delay(300L)

        val submitted = service.performImeSearch()
        if (!submitted) {
            service.findAndClickWithFallback(cleanName)
        }
        stateMachine?.confirmSearchSubmitted(cleanName)

        // Esperar ativamente pelos resultados reais (sem rolar prematuramente enquanto carrega).
        onStatus("Estou à espera dos resultados da Play Store...")
        val resultSnap = waitForPhase(
            service = service,
            expectedPackagePart = PLAY_STORE_PACKAGE,
            accepted = setOf(ScreenPhase.RESULTS_READY, ScreenPhase.ACTION_COMPLETED, ScreenPhase.BLOCKED_OR_ERROR),
            lastQuery = cleanName,
            timeoutMs = 12_000L
        )
        if (resultSnap == null || resultSnap.elements.isEmpty()) {
            failureMemoryManager?.recordFailure(
                taskType = "playstore_install",
                appPackage = PLAY_STORE_PACKAGE,
                appLabel = "Play Store",
                stage = "read_results",
                failureKind = "empty_accessibility_tree",
                attemptedStrategy = "accessibility_tree"
            )
            val ocrNote = visionFallback?.invoke()
            return WorkflowOutcome(false, formatUnreadableScreenMessage("Play Store", ocrNote))
        }

        // Verifica primeiro se já abriu diretamente a página da app com botão Instalar.
        var pageSnap = resultSnap
        val alreadyOnDetail = isSameAppScreen(resultSnap, cleanName) &&
            (service.findInstallButton() != null || detectPlayStoreInstallStatus(resultSnap) != InstallStatus.UNKNOWN)

        if (!alreadyOnDetail) {
            stateMachine?.transition(TaskState.READING_RESULTS, "A ler resultados reais")
            var matches = findTopPlayStoreMatches(resultSnap, cleanName, maxCount = 4)
            if (matches.isEmpty() && ScreenStateAnalyzer.analyze(resultSnap, PLAY_STORE_PACKAGE, cleanName) == ScreenPhase.LOADING) {
                delay(1200L)
                val reloadedSnap = service.captureCurrentSnapshot()
                matches = reloadedSnap?.let { findTopPlayStoreMatches(it, cleanName, maxCount = 4) }.orEmpty()
            }
            if (matches.isEmpty()) {
                service.scroll("down")
                delay(650L)
                val scrolledSnap = service.captureCurrentSnapshot()
                matches = scrolledSnap?.let { findTopPlayStoreMatches(it, cleanName, maxCount = 4) }.orEmpty()
            }
            if (matches.isEmpty()) {
                return WorkflowOutcome(
                    false,
                    "Já estou na Play Store e pesquisei \"$cleanName\", mas não encontrei um resultado correspondente no ecrã."
                )
            }

            stateMachine?.confirmResultsFound(matches.map { it.displayLabel.take(64) })

            // Se houver múltiplas versões reais e o utilizador NÃO pediu "o primeiro", lê os nomes reais numerados e aguarda escolha.
            if (matches.size >= 2 && !autoSelectFirst) {
                val options = matches.mapIndexed { idx, el ->
                    ChoiceOption(
                        index = idx + 1,
                        label = el.displayLabel.take(64),
                        boundsLeft = el.bounds.left,
                        boundsTop = el.bounds.top,
                        boundsRight = el.bounds.right,
                        boundsBottom = el.bounds.bottom
                    )
                }
                stateMachine?.transition(TaskState.WAITING_USER_CHOICE, "A aguardar escolha do utilizador")
                val readOut = buildString {
                    append("Encontrei ${options.size} resultados. ")
                    options.forEach { opt ->
                        append("Número ${opt.index}: ${opt.label}. ")
                    }
                    append("Qual queres instalar?")
                }
                return WorkflowOutcome(
                    success = true,
                    message = readOut,
                    awaitingChoice = options
                )
            }

            val bestResult = matches.first()
            stateMachine?.confirmUserChoice(bestResult.displayLabel.take(64))
            onStatus("A abrir a página de \"${bestResult.displayLabel.take(40)}\"...")
            val beforeClickFp = service.captureCurrentSnapshot()?.fingerprint.orEmpty()
            if (!service.findAndClickWithFallback(bestResult.displayLabel)) {
                service.clickElementBounds(bestResult.bounds)
            }
            pageSnap = waitForChangeOrEditable(service, beforeClickFp, timeoutMs = 5500L)
            if (pageSnap == null || pageSnap.fingerprint == beforeClickFp) {
                service.clickElementBounds(bestResult.bounds)
                pageSnap = waitForChangeOrEditable(service, beforeClickFp, timeoutMs = 3500L)
            }
        }

        return installFromCurrentPlayStoreDetail(
            service = service,
            cleanName = cleanName,
            pageSnap = pageSnap,
            onStatus = onStatus,
            onNarrate = onNarrate,
            stateMachine = stateMachine,
            isPausedProvider = isPausedProvider
        )
    }

    suspend fun selectAndInstallPlayStoreOption(
        option: ChoiceOption,
        appQuery: String,
        onStatus: (String) -> Unit,
        onNarrate: (String) -> Unit = {},
        stateMachine: TaskStateMachine? = null,
        isPausedProvider: () -> Boolean = { false }
    ): WorkflowOutcome {
        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "O Serviço de Acessibilidade não está ativo para selecionar a opção.")

        stateMachine?.confirmUserChoice(option.label)
        val selectMsg = "Está bem, vou selecionar o número ${option.index}: ${option.label}."
        onStatus(selectMsg)
        onNarrate(selectMsg)

        val beforeFp = service.captureCurrentSnapshot()?.fingerprint.orEmpty()
        val bounds = ScreenBounds(option.boundsLeft, option.boundsTop, option.boundsRight, option.boundsBottom)
        val clicked = service.findAndClickWithFallback(option.label) || service.clickElementBounds(bounds)
        if (!clicked) {
            return WorkflowOutcome(false, "Não consegui clicar na opção \"${option.label}\" no ecrã atual.")
        }
        val pageSnap = waitForChangeOrEditable(service, beforeFp, timeoutMs = 5500L)
        return installFromCurrentPlayStoreDetail(
            service = service,
            cleanName = option.label.ifBlank { appQuery },
            pageSnap = pageSnap,
            onStatus = onStatus,
            onNarrate = onNarrate,
            stateMachine = stateMachine,
            isPausedProvider = isPausedProvider
        )
    }

    /**
     * Tenta cancelar uma transferência/instalação ativa na Play Store quando o sistema apresenta o botão Cancelar.
     */
    fun hasActivePlayStoreCancelButton(): Boolean {
        val service = serviceProvider() ?: return false
        val snap = service.captureCurrentSnapshot() ?: return false
        if (!snap.packageName.contains(PLAY_STORE_PACKAGE, ignoreCase = true)) return false
        return snap.elements.any { el ->
            val label = ScreenElement.normalizeToken("${el.text} ${el.contentDescription}")
            el.isClickable && (label == "cancelar" || label == "cancel" || label.startsWith("cancelar "))
        }
    }

    suspend fun cancelActivePlayStoreInstall(): Boolean {
        val service = serviceProvider() ?: return false
        val snap = service.captureCurrentSnapshot() ?: return false
        if (!snap.packageName.contains(PLAY_STORE_PACKAGE, ignoreCase = true)) return false
        val cancelEl = snap.elements.firstOrNull { el ->
            val label = ScreenElement.normalizeToken("${el.text} ${el.contentDescription}")
            el.isClickable && (label == "cancelar" || label == "cancel" || label.startsWith("cancelar "))
        } ?: return false
        return service.clickElementBounds(cancelEl.bounds)
    }

    private suspend fun awaitIfPaused(isPausedProvider: () -> Boolean, onStatus: (String) -> Unit) {
        var announced = false
        while (isPausedProvider() && currentCoroutineContext().isActive) {
            if (!announced) {
                onStatus("Tarefa em pausa. Diz \"GG, continua\" para retomar.")
                announced = true
            }
            delay(300L)
        }
    }

    private suspend fun installFromCurrentPlayStoreDetail(
        service: IaIiAccessibilityService,
        cleanName: String,
        pageSnap: ScreenSnapshot?,
        onStatus: (String) -> Unit,
        onNarrate: (String) -> Unit,
        stateMachine: TaskStateMachine? = null,
        isPausedProvider: () -> Boolean = { false }
    ): WorkflowOutcome {
        val initialStatus = detectPlayStoreInstallStatus(pageSnap)
        if (initialStatus == InstallStatus.INSTALLED) {
            return WorkflowOutcome(true, "$cleanName já está instalado. Queres abrir o jogo ou continuar a conversar?")
        }
        if (initialStatus == InstallStatus.IN_PROGRESS) {
            stateMachine?.confirmInstallStarted(cleanName)
            return WorkflowOutcome(true, "A transferência/instalação de \"$cleanName\" já está em curso.")
        }

        awaitIfPaused(isPausedProvider, onStatus)
        stateMachine?.transition(TaskState.EXECUTING_ACTION, "A localizar botão Instalar")

        // Observa primeiro sem scroll: aguarda o botão Instalar renderizar na página de detalhes.
        var installBtn = service.findInstallButton()
        var waitTicks = 0
        while (installBtn == null && waitTicks < 6 && currentCoroutineContext().isActive) {
            delay(400L)
            val liveCheck = service.captureCurrentSnapshot()
            val liveStatus = detectPlayStoreInstallStatus(liveCheck)
            if (liveStatus == InstallStatus.INSTALLED) {
                return WorkflowOutcome(true, "$cleanName já está instalado. Queres abrir o jogo ou continuar a conversar?")
            }
            if (liveStatus == InstallStatus.IN_PROGRESS) {
                stateMachine?.confirmInstallStarted(cleanName)
                return WorkflowOutcome(true, "A transferência/instalação de \"$cleanName\" já está em curso.")
            }
            installBtn = service.findInstallButton()
            waitTicks++
        }

        // Só faz scroll se o botão Instalar realmente não estiver visível no ecrã atual.
        var scrollTries = 0
        while (installBtn == null && scrollTries < 2 && currentCoroutineContext().isActive) {
            scrollTries++
            service.scroll("down")
            delay(550L)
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
        var clickedInstall = service.findAndClick(installLabel)
        if (!clickedInstall) {
            // Recuperação de clique: actualiza a árvore, verifica se já mudou de estado ou abriu diálogo,
            // e só então executa gesto permitido sobre os limites actuais do botão.
            delay(250L)
            val refreshedSnap = service.captureCurrentSnapshot()
            val refreshedStatus = detectPlayStoreInstallStatus(refreshedSnap)
            if (refreshedStatus == InstallStatus.IN_PROGRESS) {
                clickedInstall = true
            } else if (refreshedStatus == InstallStatus.INSTALLED) {
                return WorkflowOutcome(true, "$cleanName já está instalado. Queres abrir o jogo ou continuar a conversar?")
            } else if (hasPlayStoreUserInterventionDialog(refreshedSnap)) {
                stateMachine?.transition(TaskState.WAITING_SYSTEM_CONFIRMATION, "Play Store aguarda confirmação")
                return WorkflowOutcome(
                    true,
                    "A Play Store abriu um diálogo de confirmação para \"$cleanName\"."
                )
            } else {
                val freshBtn = service.findInstallButton() ?: installBtn
                clickedInstall = service.clickElementBounds(freshBtn.bounds)
            }
        }
        if (!clickedInstall) {
            return WorkflowOutcome(false, "Não foi possível carregar no botão Instalar de \"$cleanName\".")
        }

        stateMachine?.confirmInstallStarted(cleanName)
        onStatus("A instalação começou. A acompanhar o progresso...")
        onNarrate("A instalação começou.")
        var verifiedStatus = InstallStatus.UNKNOWN
        var sawInProgress = false
        var lastPercent = ""
        var lastProgressChangeMs = System.currentTimeMillis()
        val monitorStartMs = System.currentTimeMillis()
        val maxMonitorMs = 300_000L // até 5 min adaptativos para downloads lentos
        val maxNoProgressStallMs = 45_000L
        val maxUnknownWaitMs = 12_000L

        while (currentCoroutineContext().isActive) {
            awaitIfPaused(isPausedProvider, onStatus)
            delay(1500L)
            val snap = service.captureCurrentSnapshot()
            verifiedStatus = detectPlayStoreInstallStatus(snap)
            val nowMs = System.currentTimeMillis()
            val elapsedMs = nowMs - monitorStartMs

            if (verifiedStatus == InstallStatus.INSTALLED) {
                runCatching { appDiscoveryManager.refreshIndex() }
                navigationMemoryManager?.recordSuccess(
                    appPackage = PLAY_STORE_PACKAGE,
                    appLabel = "Play Store",
                    intentKey = "install:$cleanName",
                    screenStage = "verified_installed",
                    workingSelector = installLabel,
                    strategyUsed = "accessibility_playstore"
                )
                break
            }

            if (hasPlayStoreUserInterventionDialog(snap)) {
                stateMachine?.transition(TaskState.WAITING_SYSTEM_CONFIRMATION, "Play Store aguarda confirmação")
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
                    lastProgressChangeMs = nowMs
                    onStatus("A transferir/instalar \"$cleanName\" ($pct)...")
                } else if (pct.isBlank()) {
                    onStatus("A transferir/instalar \"$cleanName\"...")
                }
                if (elapsedMs >= maxMonitorMs || (nowMs - lastProgressChangeMs) >= maxNoProgressStallMs) break
            } else if (!sawInProgress && elapsedMs >= maxUnknownWaitMs) {
                break
            } else if (sawInProgress && elapsedMs >= maxMonitorMs) {
                break
            }
        }

        return when (verifiedStatus) {
            InstallStatus.INSTALLED -> WorkflowOutcome(
                true,
                "$cleanName já está instalado. Queres abrir o jogo ou continuar a conversar?"
            )
            InstallStatus.IN_PROGRESS -> WorkflowOutcome(
                true,
                if (lastPercent.isNotBlank()) {
                    "\"$cleanName\" continua a transferir ($lastPercent). Podemos continuar a conversar enquanto termina."
                } else {
                    "Instalação de \"$cleanName\" em curso na Play Store. Podemos continuar a conversar enquanto termina."
                }
            )
            InstallStatus.UNKNOWN -> WorkflowOutcome(
                true,
                "Carreguei em Instalar para \"$cleanName\". Se a Play Store pedir confirmação ou escolha de rede, conclui no ecrã."
            )
        }
    }

    // -------------------------------------------------------------------------
    // 2. PESQUISAR EM QUALQUER APP (ex.: YouTube -> "Leviano" -> abrir 1.º resultado)
    // -------------------------------------------------------------------------
    suspend fun runSearchInApp(
        appTarget: String,
        query: String,
        openFirstResult: Boolean = false,
        preferShort: Boolean = false,
        onStatus: (String) -> Unit,
        onNarrate: (String) -> Unit = {},
        visionFallback: (suspend () -> String?)? = null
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

        val openMsg = "A abrir $cleanApp para procurar $cleanQuery."
        onStatus(openMsg)
        onNarrate(openMsg)
        val launched = appDiscoveryManager.launchApp(resolvedPkg)
        if (!launched) {
            failureMemoryManager?.recordFailure(
                taskType = "search_in_app",
                appPackage = resolvedPkg,
                appLabel = cleanApp,
                stage = "open_app",
                failureKind = "launch_failed",
                attemptedStrategy = "package_launch"
            )
            return WorkflowOutcome(false, "Não foi possível abrir $cleanApp.")
        }
        val openedSnap = waitForPhase(
            service = service,
            expectedPackagePart = resolvedPkg.substringBeforeLast('.').ifBlank { resolvedPkg },
            accepted = setOf(ScreenPhase.APP_OPEN, ScreenPhase.SEARCH_READY, ScreenPhase.RESULTS_READY, ScreenPhase.BLOCKED_OR_ERROR),
            timeoutMs = 7000L
        )
        val gameAssessment = ScreenStateAnalyzer.assessGameOrCustomAppControl(openedSnap)
        if (gameAssessment.isOpaqueCanvasLikely) {
            return WorkflowOutcome(false, gameAssessment.reason)
        }

        // Tenta localizar e abrir o ícone ou barra de pesquisa (suporta lupa sem texto).
        onStatus("A localizar a pesquisa em $cleanApp...")
        var editableReady = service.captureCurrentSnapshot()?.elements?.any { it.isEditable } == true
        var searchTries = 0
        var prevFp = service.captureCurrentSnapshot()?.fingerprint.orEmpty()
        var unchangedClicks = 0
        while (!editableReady && searchTries < 4 && currentCoroutineContext().isActive) {
            searchTries++
            val clicked = service.findAndClickSearch() ||
                service.findAndClickWithFallback("Pesquisar") ||
                service.findAndClickWithFallback("Pesquisa") ||
                service.findAndClickWithFallback("Search") ||
                service.findAndClickWithFallback("Procurar")
            val snap = waitForChangeOrEditable(service, prevFp, timeoutMs = if (clicked) 1400L else 600L)
            editableReady = snap?.elements?.any { it.isEditable } == true
            val newFp = snap?.fingerprint.orEmpty()
            if (!editableReady && clicked && newFp == prevFp) {
                unchangedClicks++
                if (unchangedClicks >= 2) break
            } else {
                unchangedClicks = 0
                prevFp = newFp
            }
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
        delay(300L)

        val submitted = service.performImeSearch()
        if (!submitted) {
            service.findAndClickWithFallback(cleanQuery)
        }

        // Aguardar estado real RESULTS_READY antes de decidir clicar!
        onStatus("A aguardar os resultados de \"$cleanQuery\" em $cleanApp...")
        val afterSnap = waitForPhase(
            service = service,
            expectedPackagePart = resolvedPkg.substringBeforeLast('.').ifBlank { resolvedPkg },
            accepted = setOf(ScreenPhase.RESULTS_READY, ScreenPhase.BLOCKED_OR_ERROR),
            lastQuery = cleanQuery,
            timeoutMs = 7000L
        )
        val resultsVisible = afterSnap != null && (
            ScreenStateAnalyzer.analyze(afterSnap, "", cleanQuery) == ScreenPhase.RESULTS_READY ||
                (afterSnap.fingerprint != beforeFingerprint && afterSnap.elements.any {
                    it.displayLabel.contains(cleanQuery, ignoreCase = true) && !it.isEditable
                })
            )

        if (afterSnap == null || afterSnap.elements.isEmpty()) {
            failureMemoryManager?.recordFailure(
                taskType = "search_in_app",
                appPackage = resolvedPkg,
                appLabel = cleanApp,
                stage = "read_results",
                failureKind = "empty_accessibility_tree",
                attemptedStrategy = "accessibility_tree"
            )
            val ocrNote = visionFallback?.invoke()
            return WorkflowOutcome(false, formatUnreadableScreenMessage(cleanApp, ocrNote))
        }
        failureMemoryManager?.recordSuccess(
            taskType = "search_in_app",
            appPackage = resolvedPkg,
            appLabel = cleanApp,
            stage = "read_results",
            strategyUsed = "accessibility_tree"
        )

        if (!openFirstResult) {
            val mediaResults = ScreenStateAnalyzer.findMediaResults(afterSnap, cleanQuery, preferShort, maxCount = 4)
            if (mediaResults.isNotEmpty()) {
                val options = mediaResults.mapIndexed { idx, el ->
                    ChoiceOption(
                        index = idx + 1,
                        label = el.displayLabel.take(64),
                        boundsLeft = el.bounds.left,
                        boundsTop = el.bounds.top,
                        boundsRight = el.bounds.right,
                        boundsBottom = el.bounds.bottom
                    )
                }
                val readOut = buildString {
                    append("Encontrei ${options.size} resultados em $cleanApp. ")
                    options.forEach { opt ->
                        append("Número ${opt.index}: ${opt.label}. ")
                    }
                    append("Qual queres abrir?")
                }
                return WorkflowOutcome(
                    success = true,
                    message = readOut,
                    awaitingChoice = options
                )
            }
            return if (resultsVisible) {
                WorkflowOutcome(
                    true,
                    "Pesquisa por \"$cleanQuery\" apresentada em $cleanApp. Não encontrei títulos clicáveis claros para ler em lista."
                )
            } else {
                WorkflowOutcome(
                    false,
                    "Escrevi \"$cleanQuery\" em $cleanApp, mas não consegui confirmar os resultados no ecrã."
                )
            }
        }

        if (afterSnap == null || !resultsVisible) {
            return WorkflowOutcome(
                false,
                "Pesquisei \"$cleanQuery\" em $cleanApp, mas os resultados ainda não carregaram para clicar com segurança."
            )
        }

        // Procurar o primeiro resultado real (vídeo ou Short), ignorando anúncios e chips de filtro.
        var targetResult = ScreenStateAnalyzer.findFirstMediaResult(afterSnap, cleanQuery, preferShort)
        if (targetResult == null) {
            service.scroll("down")
            delay(500L)
            val scrolled = service.captureCurrentSnapshot()
            targetResult = scrolled?.let { ScreenStateAnalyzer.findFirstMediaResult(it, cleanQuery, preferShort) }
        }
        if (targetResult == null) {
            return WorkflowOutcome(
                false,
                "Os resultados de \"$cleanQuery\" apareceram em $cleanApp, mas não encontrei um vídeo ou resultado clicável seguro."
            )
        }

        val targetTitle = targetResult.displayLabel.take(48)
        onStatus("A abrir o primeiro resultado: \"$targetTitle\"...")
        val preOpenFp = afterSnap.fingerprint
        val clickedFirst = service.findAndClickWithFallback(targetResult.displayLabel) ||
            service.clickElementBounds(targetResult.bounds)
        if (!clickedFirst) {
            return WorkflowOutcome(false, "Não consegui clicar no primeiro resultado de \"$cleanQuery\" em $cleanApp.")
        }

        val openedPlayerSnap = waitForChangeOrEditable(service, preOpenFp, timeoutMs = 4000L)
        if (openedPlayerSnap == null || openedPlayerSnap.fingerprint == preOpenFp) {
            // Recuperação: tenta clique por coordenadas uma única vez
            service.clickElementBounds(targetResult.bounds)
            delay(900L)
        }
        val finalSnap = service.captureCurrentSnapshot()
        val openedConfirmed = finalSnap != null && (finalSnap.hasVideoPlayer || finalSnap.fingerprint != preOpenFp)

        return if (openedConfirmed) {
            WorkflowOutcome(
                true,
                "Abri o primeiro resultado de \"$cleanQuery\" em $cleanApp (\"$targetTitle\")."
            )
        } else {
            WorkflowOutcome(
                false,
                "Toquei no primeiro resultado (\"$targetTitle\"), mas não confirmei a abertura em $cleanApp."
            )
        }
    }

    suspend fun selectAndOpenSearchResult(
        option: ChoiceOption,
        appName: String,
        onStatus: (String) -> Unit,
        onNarrate: (String) -> Unit = {},
        stateMachine: TaskStateMachine? = null
    ): WorkflowOutcome {
        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "O Serviço de Acessibilidade não está ativo para abrir a opção.")

        stateMachine?.confirmUserChoice(option.label)
        val msg = "Está bem, vou abrir o número ${option.index}: ${option.label}."
        onStatus(msg)
        onNarrate(msg)

        val beforeFp = service.captureCurrentSnapshot()?.fingerprint.orEmpty()
        val bounds = ScreenBounds(option.boundsLeft, option.boundsTop, option.boundsRight, option.boundsBottom)
        val clicked = service.findAndClickWithFallback(option.label) || service.clickElementBounds(bounds)
        if (!clicked) {
            return WorkflowOutcome(false, "Não consegui clicar no resultado \"${option.label}\" em $appName.")
        }
        val after = waitForChangeOrEditable(service, beforeFp, timeoutMs = 4500L)
        val confirmed = after != null && (after.hasVideoPlayer || after.fingerprint != beforeFp)
        return if (confirmed) {
            WorkflowOutcome(true, "Abri \"${option.label}\" em $appName.")
        } else {
            WorkflowOutcome(false, "Toquei em \"${option.label}\", mas não consegui confirmar a abertura em $appName.")
        }
    }

    // -------------------------------------------------------------------------
    // 2B. DEFINIÇÕES: ABRIR DETALHES, ACIONAR DESINSTALAÇÃO OFICIAL E VERIFICAR
    // -------------------------------------------------------------------------
    suspend fun runSettingsUninstallApp(
        appName: String,
        onStatus: (String) -> Unit,
        onNarrate: (String) -> Unit = {},
        stateMachine: TaskStateMachine? = null,
        isPausedProvider: () -> Boolean = { false }
    ): WorkflowOutcome {
        val cleanName = appName.trim()
        if (cleanName.isEmpty()) {
            return WorkflowOutcome(false, "Indica o nome da aplicação que queres desinstalar.")
        }
        val allApps = appDiscoveryManager.getAllApps()
        when (val match = AppFuzzyMatcher.resolve(cleanName, allApps)) {
            is AppMatchResult.Ambiguous -> {
                val names = match.candidates.take(4).joinToString(", ") { it.label }
                return WorkflowOutcome(
                    false,
                    "Encontrei várias aplicações parecidas: $names. Diz o nome exato da aplicação que queres desinstalar."
                )
            }
            else -> Unit
        }
        val resolvedPkg = resolvePackageName(cleanName, allApps)
            ?: return WorkflowOutcome(false, "Não encontrei a aplicação \"$cleanName\" instalada neste dispositivo.")

        val displayLabel = allApps.firstOrNull { it.packageName == resolvedPkg }?.label ?: cleanName
        if (appDiscoveryManager.isSystemApp(resolvedPkg)) {
            return WorkflowOutcome(
                false,
                "Por segurança, não posso desinstalar \"$displayLabel\" porque é uma aplicação do sistema ou crítica do Android."
            )
        }
        awaitIfPaused(isPausedProvider, onStatus)
        stateMachine?.transition(TaskState.OPENING_APP, "A abrir Definições de $displayLabel")
        onStatus("A abrir as Definições de \"$displayLabel\"...")
        onNarrate("Vou abrir os detalhes de $displayLabel nas Definições.")

        val opened = appDiscoveryManager.openAppDetails(resolvedPkg)
        if (!opened) {
            return WorkflowOutcome(false, "Não consegui abrir os detalhes de \"$displayLabel\" nas Definições.")
        }

        val service = serviceProvider()
            ?: return WorkflowOutcome(
                true,
                "Abri os detalhes de \"$displayLabel\" nas Definições. Toca em Desinstalar no ecrã (Acessibilidade inativa)."
            )

        val settingsSnap = waitForPhase(
            service = service,
            expectedPackagePart = "settings",
            accepted = setOf(ScreenPhase.APP_OPEN, ScreenPhase.SEARCH_READY, ScreenPhase.RESULTS_READY),
            timeoutMs = 6000L
        )
        if (settingsSnap == null || settingsSnap.elements.isEmpty()) {
            return WorkflowOutcome(
                false,
                formatUnreadableScreenMessage("Definições")
            )
        }

        awaitIfPaused(isPausedProvider, onStatus)
        val uninstallBtn = settingsSnap.elements.firstOrNull { el ->
            val norm = ScreenElement.normalizeToken("${el.text} ${el.contentDescription}")
            el.isClickable && el.isEnabled &&
                (norm == "desinstalar" || norm == "uninstall" || norm.startsWith("desinstalar "))
        }
        if (uninstallBtn == null) {
            return WorkflowOutcome(
                false,
                "Abri as Definições de \"$displayLabel\", mas não encontrei um botão Desinstalar ativo (pode ser uma app do sistema ou desativada)."
            )
        }

        val clicked = service.findAndClickWithFallback(uninstallBtn.displayLabel.ifBlank { "Desinstalar" }) ||
            service.clickElementBounds(uninstallBtn.bounds)
        if (!clicked) {
            return WorkflowOutcome(false, "Não consegui tocar em Desinstalar nas Definições de \"$displayLabel\".")
        }

        stateMachine?.transition(TaskState.WAITING_SYSTEM_CONFIRMATION, "A aguardar confirmação oficial do Android")
        onStatus("Iniciei a desinstalação. Confirma no diálogo oficial do Android.")
        onNarrate("Confirma a desinstalação no ecrã do Android.")

        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            delay(1000L)
            if (!appDiscoveryManager.isPackageInstalled(resolvedPkg)) {
                return WorkflowOutcome(true, "Verificado: \"$displayLabel\" foi desinstalada.")
            }
        }
        return WorkflowOutcome(
            true,
            "Pedido de desinstalação de \"$displayLabel\" aberto no Android. Confirma no diálogo do sistema (a aplicação ainda consta instalada)."
        )
    }

    // -------------------------------------------------------------------------
    // 3. CONVERSAR COM OUTRA APLICAÇÃO DE IA (ex.: Gemini, ChatGPT)
    // -------------------------------------------------------------------------
    suspend fun runConverseWithAiApp(
        appTarget: String,
        initialGreeting: String,
        aiReplyGenerator: suspend (otherAiReply: String, turnNumber: Int) -> String?,
        maxTurns: Int = 4,
        onStatus: (String) -> Unit
    ): WorkflowOutcome {
        val cleanApp = appTarget.trim().ifBlank { "Gemini" }
        val service = serviceProvider()
            ?: return WorkflowOutcome(false, "Ativa o Serviço de Acessibilidade para conversar com $cleanApp.")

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

        val expectedPart = resolvedPkg.substringBeforeLast('.').ifBlank { resolvedPkg }
        val openedSnap = waitForPhase(
            service = service,
            expectedPackagePart = expectedPart,
            accepted = setOf(ScreenPhase.APP_OPEN, ScreenPhase.SEARCH_READY, ScreenPhase.BLOCKED_OR_ERROR),
            timeoutMs = 7000L
        )
        if (ScreenStateAnalyzer.analyze(openedSnap, expectedPart) == ScreenPhase.BLOCKED_OR_ERROR) {
            return WorkflowOutcome(
                false,
                "$cleanApp abriu com um aviso, início de sessão ou erro. Inicia sessão primeiro e tenta novamente."
            )
        }

        var nextMessage = initialGreeting.trim().ifBlank { "Olá! Tudo bem contigo? Podemos conversar um pouco?" }
        var completedTurns = 0
        var lastReplyRead = ""

        try {
            while (completedTurns < maxTurns && currentCoroutineContext().isActive) {
                val turn = completedTurns + 1
                val snap = service.captureCurrentSnapshot()
                if (snap?.elements?.any { it.isEditable } != true) {
                    // Tenta ativar o campo de mensagem
                    service.findAndClickWithFallback("Perguntar") ||
                        service.findAndClickWithFallback("Mensagem") ||
                        service.findAndClickWithFallback("Ask") ||
                        service.findAndClickWithFallback("Message") ||
                        service.findAndClickWithFallback("Escrever")
                    delay(500L)
                }

                onStatus("[$cleanApp · Turno $turn/$maxTurns] A enviar: \"$nextMessage\"")
                val beforeSendFp = service.captureCurrentSnapshot()?.fingerprint.orEmpty()
                if (!service.typeText("", nextMessage)) {
                    return WorkflowOutcome(
                        completedTurns > 0,
                        "Não encontrei um campo de texto acessível em $cleanApp para enviar a mensagem (turnos concluídos: $completedTurns)."
                    )
                }
                delay(300L)

                val sendBtn = service.captureCurrentSnapshot()?.let { ScreenStateAnalyzer.findChatSendButton(it) }
                val sent = if (sendBtn != null) {
                    val label = sendBtn.text.ifBlank { sendBtn.contentDescription }
                    (label.isNotBlank() && service.findAndClickWithFallback(label)) ||
                        service.clickElementBounds(sendBtn.bounds)
                } else {
                    service.performImeSearch()
                }
                if (!sent) {
                    return WorkflowOutcome(
                        completedTurns > 0,
                        "Escrevi a mensagem em $cleanApp, mas não consegui carregar no botão Enviar."
                    )
                }

                onStatus("A aguardar resposta de $cleanApp...")
                val reply = waitForStabilizedReply(service, beforeSendFp, nextMessage, lastReplyRead, timeoutMs = 14_000L)
                if (reply.isNullOrBlank()) {
                    return WorkflowOutcome(
                        completedTurns > 0,
                        "Enviei a mensagem a $cleanApp, mas não consegui ler a resposta acessível dentro do limite de espera."
                    )
                }
                completedTurns++
                lastReplyRead = reply
                onStatus("$cleanApp respondeu: \"${reply.take(80)}\"")

                if (completedTurns >= maxTurns || !currentCoroutineContext().isActive) {
                    break
                }
                val generated = aiReplyGenerator(reply, completedTurns + 1)?.trim()
                nextMessage = generated?.takeIf { it.isNotBlank() }
                    ?: defaultFollowUpMessage(completedTurns)
                delay(900L)
            }
        } catch (_: CancellationException) {
            return WorkflowOutcome(
                true,
                "Conversa com $cleanApp interrompida a pedido do utilizador ($completedTurns turno(s) concluído(s))."
            )
        }

        return WorkflowOutcome(
            true,
            "Conversa concluída com $cleanApp ($completedTurns turno(s)). Última resposta: \"${lastReplyRead.take(120)}\""
        )
    }

    private fun defaultFollowUpMessage(turnCompleted: Int): String = when (turnCompleted) {
        1 -> "Muito interessante! Podes dar-me um exemplo curto e prático?"
        2 -> "Obrigado pela explicação. O que mais recomendas saber sobre isso?"
        else -> "Obrigado pela conversa! Até já."
    }

    // -------------------------------------------------------------------------
    // 4. FACEBOOK: DAR GOSTO / LIKE EM PUBLICAÇÕES VISÍVEIS (SEM DESFAZER GOSTO)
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
            waitForPhase(
                service = service,
                expectedPackagePart = "facebook",
                accepted = setOf(ScreenPhase.APP_OPEN, ScreenPhase.SEARCH_READY, ScreenPhase.RESULTS_READY),
                timeoutMs = 5000L
            )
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
                delay(650L)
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
            delay(350L)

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
    // 5. VÍDEOS CONTÍNUOS (LOOP COM PARAGEM PRIORITÁRIA E METADADOS HONESTOS)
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
                delay(650L)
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

    // -------------------------------------------------------------------------
    // HELPERS ORIENTADOS A EVENTOS / ESTADO REAL (SEM ATRASOS CEGOS)
    // -------------------------------------------------------------------------
    private suspend fun waitForPhase(
        service: IaIiAccessibilityService,
        expectedPackagePart: String,
        accepted: Set<ScreenPhase>,
        lastQuery: String = "",
        timeoutMs: Long = 6500L
    ): ScreenSnapshot? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var latest: ScreenSnapshot? = null
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            latest = service.captureCurrentSnapshot()
            val phase = ScreenStateAnalyzer.analyze(latest, expectedPackagePart, lastQuery)
            if (phase in accepted) {
                return latest
            }
            delay(POLL_INTERVAL_MS)
        }
        return latest
    }

    private suspend fun waitForChangeOrEditable(
        service: IaIiAccessibilityService,
        previousFingerprint: String,
        timeoutMs: Long = 2000L
    ): ScreenSnapshot? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var latest: ScreenSnapshot? = null
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            latest = service.captureCurrentSnapshot()
            if (latest != null && (latest.fingerprint != previousFingerprint || latest.elements.any { it.isEditable })) {
                return latest
            }
            delay(POLL_INTERVAL_MS)
        }
        return latest
    }

    private suspend fun waitForStabilizedReply(
        service: IaIiAccessibilityService,
        beforeSendFingerprint: String,
        sentMessage: String,
        previousReply: String,
        timeoutMs: Long = 14_000L
    ): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var candidate = ""
        var stableTicks = 0
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            delay(650L)
            val snap = service.captureCurrentSnapshot() ?: continue
            if (snap.fingerprint == beforeSendFingerprint) continue
            val extracted = ScreenStateAnalyzer.extractLatestAssistantReply(snap, sentMessage).orEmpty()
            if (extracted.isNotBlank() && extracted != previousReply) {
                if (extracted == candidate) {
                    stableTicks++
                    if (stableTicks >= 2) {
                        return candidate
                    }
                } else {
                    candidate = extracted
                    stableTicks = 0
                }
            }
        }
        return candidate.takeIf { it.isNotBlank() && it != previousReply }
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
            norm.contains("gemini") || norm.contains("bard") -> GEMINI_APP_PACKAGE
            norm.contains("chatgpt") || norm.contains("chat gpt") -> CHATGPT_APP_PACKAGE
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
        const val GEMINI_APP_PACKAGE = "com.google.android.apps.bard"
        const val CHATGPT_APP_PACKAGE = "com.openai.chatgpt"
        private const val POLL_INTERVAL_MS = 250L
        private const val MIN_VIDEO_INTERVAL_MS = 2000L
        private const val MAX_VIDEO_INTERVAL_MS = 30_000L
        private const val MAX_STUCK_ATTEMPTS = 3

        private val timePairRegex = Regex("""(\d{1,2}):(\d{2})\s*/\s*(\d{1,2}):(\d{2})""")
        private val singleTimeRegex = Regex("""\b(\d{1,2}):(\d{2})\b""")
        private val percentRegex = Regex("""\b(\d{1,3})\s*%""")

        fun isEmergencyStopPhrase(raw: String): Boolean {
            val norm = ScreenElement.normalizeToken(raw)
                .replace(Regex("""[.,!?;:()\[\]{}"'«»\-–—]+"""), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val exactTriggers = setOf(
                "para", "parar", "stop", "chega", "basta", "cancela", "cancelar",
                "interrompe", "interromper", "para tudo", "parar tudo", "para os videos",
                "parar videos", "para o loop", "parar agora", "cancela tudo", "cancelar tudo"
            )
            return norm in exactTriggers ||
                norm.startsWith("para de passar") ||
                norm.startsWith("parar de passar") ||
                norm.startsWith("cancela ") ||
                norm.startsWith("cancelar ")
        }

        fun formatUnreadableScreenMessage(appLabel: String, visionNote: String? = null): String {
            val base = "Não consegui ler o ecrã atual de $appLabel através da acessibilidade."
            return if (!visionNote.isNullOrBlank()) {
                "$base Leitura visual: $visionNote"
            } else {
                "$base Não posso afirmar que o resultado não existe; verifica se o ecrã está desbloqueado ou ativa a leitura visual opcional nas Definições."
            }
        }

        /**
         * Escolhe o primeiro resultado correspondente ao nome pedido na Play Store,
         * aceitando variações claras (ex.: "Mini Militia Classic", "Mini Militia - War.io"),
         * ignorando anúncios patrocinados e rejeitando aplicações sem relação.
         */
        fun findTopPlayStoreMatches(
            snapshot: ScreenSnapshot,
            requestedName: String,
            maxCount: Int = 4,
            preferredDeveloperHint: String = ""
        ): List<ScreenElement> {
            val queryNorm = ScreenElement.normalizeToken(requestedName)
            if (queryNorm.isEmpty()) return emptyList()
            val queryTokens = queryNorm.split(Regex("\\s+")).filter { it.length >= 2 }
            val devHintNorm = ScreenElement.normalizeToken(
                preferredDeveloperHint.ifBlank { inferDeveloperHint(queryNorm) }
            )
            val wantsMaxVariant = queryNorm.contains("max")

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
                        !labelNorm.contains("anuncio") &&
                        label.length >= 2 &&
                        label.length <= 120
                }
                .mapNotNull { el ->
                    val labelNorm = ScreenElement.normalizeToken(el.displayLabel)
                    var score = when {
                        labelNorm == queryNorm -> 100
                        labelNorm.startsWith(queryNorm) -> 92
                        labelNorm.contains(queryNorm) -> 85
                        queryTokens.size >= 2 && queryTokens.all { labelNorm.contains(it) } -> 78
                        queryTokens.size == 1 && labelNorm.split(Regex("""[\s\-:]+""")).contains(queryTokens[0]) -> 70
                        else -> 0
                    }
                    // Distingue claramente Free Fire MAX vs Free Fire normal
                    val labelIsMax = labelNorm.split(Regex("""[\s\-:]+""")).contains("max")
                    if (score > 0 && wantsMaxVariant && !labelIsMax) {
                        score -= 22
                    } else if (score > 0 && !wantsMaxVariant && labelIsMax) {
                        score -= 12
                    }
                    // Bónus quando o programador esperado (ex.: Garena) está presente no rótulo/descrição
                    if (score > 0 && devHintNorm.isNotBlank() && labelNorm.contains(devHintNorm)) {
                        score += 10
                    }
                    if (score >= 60) el to score else null
                }
                .sortedWith(compareByDescending<Pair<ScreenElement, Int>> { it.second }.thenBy { it.first.bounds.top })
                .distinctBy { ScreenElement.normalizeToken(it.first.displayLabel) }
                .take(maxCount)
                .map { it.first }
        }

        private fun inferDeveloperHint(normalizedQuery: String): String {
            return when {
                normalizedQuery.contains("free fire") -> "garena"
                normalizedQuery.contains("whatsapp") -> "whatsapp"
                normalizedQuery.contains("mini militia") -> "miniclip"
                else -> ""
            }
        }

        fun findBestPlayStoreMatch(snapshot: ScreenSnapshot, requestedName: String): ScreenElement? {
            return findTopPlayStoreMatches(snapshot, requestedName, maxCount = 1).firstOrNull()
        }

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
