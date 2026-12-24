package com.example.iaii.navigation

import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot

enum class ScreenPhase(val labelPt: String) {
    APP_OPENING("Aplicação ainda a abrir"),
    APP_OPEN("Aplicação aberta"),
    LOADING("A carregar conteúdo"),
    SEARCH_READY("Campo de pesquisa pronto"),
    RESULTS_READY("Resultados prontos"),
    ACTION_COMPLETED("Ação concluída"),
    BLOCKED_OR_ERROR("Bloqueio ou erro detetado")
}

data class GameControlAssessment(
    val isOpaqueCanvasLikely: Boolean,
    val reason: String
)

/**
 * Analisador determinístico de estados de ecrã baseado exclusivamente na árvore
 * de acessibilidade (sem capturas de ecrã).
 * Alimenta o ciclo Observar -> Compreender -> Planear -> Agir -> Verificar -> Continuar.
 */
object ScreenStateAnalyzer {

    private val loadingKeywords = listOf(
        "a carregar", "carregando", "loading", "aguarde", "pendente", "pending",
        "a transferir", "transferindo", "downloading", "a instalar", "installing",
        "a pesquisar", "searching"
    )

    private val blockedKeywords = listOf(
        "iniciar sessao", "sign in", "fazer login", "log in", "palavra passe", "password",
        "espaco insuficiente", "not enough space", "metodo de pagamento", "payment method",
        "sem ligacao", "sem internet", "no internet", "offline", "tente novamente", "try again",
        "parou de funcionar", "keeps stopping", "nao responde", "not responding",
        "dados moveis", "mobile data", "erro de rede", "limite atingido", "quota"
    )

    private val adKeywords = listOf(
        "patrocinado", "sponsored", "anuncio", "anúncio", "promoted", "publicidade"
    )

    private val navOrFilterNoise = setOf(
        "inicio", "home", "shorts", "subscricoes", "subscriptions", "biblioteca", "library",
        "voce", "you", "tudo", "all", "videos", "canais", "channels", "playlists",
        "em direto", "live", "filtros", "filters", "mais", "more", "pesquisar", "search",
        "pesquisa", "cancelar", "cancel", "voltar", "back", "limpar", "clear",
        "enviar", "send", "criar", "create", "notificacoes", "notifications"
    )

    private val knownOpaqueGamePackages = listOf(
        "kiloo", "sybo", "subwaysurf", "subway", "unity", "roblox", "minecraft",
        "freefire", "garena", "pubg", "brawlstars", "clashroyale", "clashofclans",
        "candycrush", "callofduty", "efootball", "fifa", "dls", "bussimulator"
    )

    private val durationRegex = Regex("""\b\d{1,2}:\d{2}(:\d{2})?\b""")

    fun analyze(
        snapshot: ScreenSnapshot?,
        expectedPackagePart: String = "",
        lastQuery: String = ""
    ): ScreenPhase {
        if (snapshot == null || snapshot.packageName.isBlank()) {
            return ScreenPhase.APP_OPENING
        }
        if (expectedPackagePart.isNotBlank() &&
            !snapshot.packageName.contains(expectedPackagePart, ignoreCase = true)
        ) {
            return ScreenPhase.APP_OPENING
        }
        if (snapshot.elements.isEmpty()) {
            return ScreenPhase.LOADING
        }

        val normalizedBag = snapshot.elements.joinToString(" ") {
            ScreenElement.normalizeToken("${it.text} ${it.contentDescription} ${it.stateDescription}")
        }

        if (snapshot.isDialog && blockedKeywords.any { normalizedBag.contains(it) }) {
            return ScreenPhase.BLOCKED_OR_ERROR
        }

        val hasInstalledButtons = snapshot.elements.any {
            val l = ScreenElement.normalizeToken("${it.text} ${it.contentDescription}")
            l == "desinstalar" || l == "uninstall"
        } && snapshot.elements.any {
            val l = ScreenElement.normalizeToken("${it.text} ${it.contentDescription}")
            l == "abrir" || l == "open" || l == "jogar" || l == "play"
        }
        if (hasInstalledButtons) {
            return ScreenPhase.ACTION_COMPLETED
        }

        val hasQueryResults = if (lastQuery.isNotBlank()) {
            findFirstMediaResult(snapshot, lastQuery, preferShort = false) != null ||
                SmartWorkflows.findBestPlayStoreMatch(snapshot, lastQuery) != null
        } else {
            false
        }
        if (hasQueryResults) {
            return ScreenPhase.RESULTS_READY
        }

        val hasProgressRole = snapshot.elements.any {
            val r = it.role.lowercase()
            r.contains("progress") || r.contains("progresso")
        }
        val hasLoadingText = loadingKeywords.any { normalizedBag.contains(it) }
        if (hasProgressRole || hasLoadingText) {
            return ScreenPhase.LOADING
        }

        if (blockedKeywords.any { normalizedBag.contains(it) }) {
            return ScreenPhase.BLOCKED_OR_ERROR
        }

        if (snapshot.elements.any { it.isEditable }) {
            return ScreenPhase.SEARCH_READY
        }

        return ScreenPhase.APP_OPEN
    }

    /**
     * Avalia honestamente se uma aplicação/jogo desenha a jogabilidade num canvas opaco
     * (ex.: Subway Surfers / Unity / OpenGL) sem controlos expostos à Acessibilidade.
     */
    fun assessGameOrCustomAppControl(snapshot: ScreenSnapshot?): GameControlAssessment {
        if (snapshot == null) {
            return GameControlAssessment(false, "Sem leitura do ecrã atual.")
        }
        val pkgLower = snapshot.packageName.lowercase()
        val hasGamePackage = knownOpaqueGamePackages.any { pkgLower.contains(it) }
        val hasCanvasRole = snapshot.elements.any {
            val r = it.role.lowercase()
            val v = it.viewId.lowercase()
            r.contains("surfaceview") || r.contains("glsurface") ||
                v.contains("unity") || v.contains("surface") || v.contains("gameview")
        }
        val labeledClickables = snapshot.elements.count {
            it.isClickable && it.displayLabel.trim().length >= 2 && !it.isSearchControl
        }
        val labeledTexts = snapshot.elements.count {
            it.text.trim().length >= 2 || it.contentDescription.trim().length >= 2
        }

        if (hasGamePackage && labeledClickables <= 3) {
            return GameControlAssessment(
                isOpaqueCanvasLikely = true,
                reason = "Este jogo (${snapshot.packageName}) desenha o ecra num canvas gráfico nativo sem botões de jogabilidade acessíveis. " +
                    "Posso abrir o jogo, mas não consigo jogar automaticamente com precisão sem controlo visual (capturas de ecrã estão desativadas por privacidade)."
            )
        }
        if (hasCanvasRole && labeledTexts <= 2 && labeledClickables <= 2) {
            return GameControlAssessment(
                isOpaqueCanvasLikely = true,
                reason = "A aplicação atual usa uma superfície gráfica sem elementos clicáveis acessíveis suficientes para automação fiável."
            )
        }
        return GameControlAssessment(false, "Controlos acessíveis disponíveis ($labeledClickables clicáveis).")
    }

    /**
     * Encontra o primeiro resultado real de vídeo ou Short (ex.: YouTube) após uma pesquisa,
     * ignorando barra de pesquisa, chips de filtro, anúncios e botões de navegação.
     */
    fun findMediaResults(
        snapshot: ScreenSnapshot,
        query: String,
        preferShort: Boolean = false,
        maxCount: Int = 5
    ): List<ScreenElement> {
        val queryNorm = ScreenElement.normalizeToken(query)
        val queryTokens = queryNorm.split(Regex("\\s+")).filter { it.length >= 2 }
        val maxBottom = snapshot.elements.maxOfOrNull { it.bounds.bottom } ?: 0
        val bottomNavCutoff = if (maxBottom > 600) (maxBottom * 0.88).toInt() else Int.MAX_VALUE

        val candidates = snapshot.elements.filter { el ->
            if (!el.isClickable || el.isEditable || el.isSearchControl || el.isInstallButton) return@filter false
            if (el.bounds.top >= bottomNavCutoff && el.bounds.height < 180) return@filter false
            val rawLabel = el.displayLabel.trim()
            if (rawLabel.length < 4) return@filter false
            val labelNorm = ScreenElement.normalizeToken(rawLabel)
            if (labelNorm in navOrFilterNoise) return@filter false
            if (labelNorm == queryNorm) return@filter false // Ignora sugestão/texto idêntico da barra
            if (adKeywords.any { labelNorm.contains(it) }) return@filter false
            if (el.isSelected && el.bounds.height in 1..110) return@filter false // Chip de filtro
            true
        }

        val scored = candidates.mapNotNull { el ->
            val raw = "${el.text} ${el.contentDescription}"
            val norm = ScreenElement.normalizeToken(raw)
            val isShort = norm.contains("shorts") || norm.contains("short")
            val hasMediaCue = el.isVideoIndicator ||
                durationRegex.containsMatchIn(raw) ||
                norm.contains("visualizac") ||
                norm.contains("views") ||
                norm.contains("minutos") ||
                norm.contains("segundos") ||
                norm.contains("subscrit") ||
                isShort
            val tokenMatches = queryTokens.count { norm.contains(it) }
            val queryMatch = queryNorm.isNotEmpty() && (norm.contains(queryNorm) || (queryTokens.isNotEmpty() && tokenMatches == queryTokens.size))

            var score = 0
            if (queryMatch) score += 60
            else if (tokenMatches > 0) score += tokenMatches * 18
            if (hasMediaCue) score += 30
            if (el.isListItem || el.bounds.height >= 120) score += 15
            if (preferShort && isShort) score += 25
            if (preferShort && !isShort) score -= 10
            if (raw.trim().length >= 18) score += 10

            if (score >= 45) el to score else null
        }

        val strong = scored
            .filter { it.second >= 55 }
            .sortedWith(compareBy<Pair<ScreenElement, Int>> { it.first.bounds.top }.thenByDescending { it.second })
        val ordered = if (strong.isNotEmpty()) strong else {
            scored.sortedWith(compareByDescending<Pair<ScreenElement, Int>> { it.second }.thenBy { it.first.bounds.top })
        }
        return ordered
            .distinctBy { ScreenElement.normalizeToken(it.first.displayLabel) }
            .take(maxCount)
            .map { it.first }
    }

    fun findFirstMediaResult(
        snapshot: ScreenSnapshot,
        query: String,
        preferShort: Boolean = false
    ): ScreenElement? = findMediaResults(snapshot, query, preferShort, maxCount = 1).firstOrNull()

    /**
     * Localiza o botão Enviar numa aplicação de chat/IA (ex.: Gemini, ChatGPT, WhatsApp).
     */
    fun findChatSendButton(snapshot: ScreenSnapshot): ScreenElement? {
        val sendKeywords = listOf("enviar", "send", "submeter", "submit", "mensagem", "ask", "perguntar")
        return snapshot.elements.firstOrNull { el ->
            if (!el.isClickable || !el.isEnabled || el.isEditable) return@firstOrNull false
            val bag = ScreenElement.normalizeToken("${el.text} ${el.contentDescription} ${el.viewId}")
            sendKeywords.any { bag.contains(it) } && !bag.contains("audio") && !bag.contains("microfone") && !bag.contains("voice")
        }
    }

    /**
     * Extrai a resposta mais recente visível numa conversa com outra IA (Gemini / ChatGPT),
     * ignorando a própria mensagem enviada e ruídos de interface.
     */
    fun extractLatestAssistantReply(
        snapshot: ScreenSnapshot,
        lastUserMessage: String
    ): String? {
        val userNorm = ScreenElement.normalizeToken(lastUserMessage)
        val uiNoise = listOf(
            "gostar desta resposta", "nao gostar", "copiar", "partilhar", "ouvir",
            "enviar mensagem", "perguntar ao gemini", "ask gemini", "message chatgpt",
            "nova conversa", "new chat", "disclaimer", "pode cometer erros", "mistakes",
            "good response", "bad response", "copy", "share", "listen", "regenerate"
        )
        return snapshot.elements
            .filter { el ->
                !el.isEditable &&
                    el.text.trim().length >= 12 &&
                    !el.isSearchControl &&
                    el.role != "Botão"
            }
            .map { it to it.text.trim() }
            .filter { (_, txt) ->
                val norm = ScreenElement.normalizeToken(txt)
                norm != userNorm &&
                    !userNorm.contains(norm) &&
                    uiNoise.none { norm.contains(it) } &&
                    !loadingKeywords.any { norm == it || norm == "$it..." }
            }
            .maxByOrNull { (el, _) -> el.bounds.bottom }
            ?.second
    }
}
