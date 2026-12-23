package com.example.iaii.navigation

import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.execution.ActionPlan
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ChoiceOption
import com.example.iaii.execution.PlannedAction

sealed interface ResolvedIntent {
    data object EmergencyStop : ResolvedIntent
    data object StopListening : ResolvedIntent
    data object InterruptSpeech : ResolvedIntent
    data class SmallTalkOrQuestion(val rawText: String, val quickLocalReply: String) : ResolvedIntent
    data class OpenApp(val appName: String) : ResolvedIntent
    data class AmbiguousApp(val spokenName: String, val suggestion: String) : ResolvedIntent
    data class PlayStoreInstall(val appName: String) : ResolvedIntent
    data class SearchInApp(
        val appName: String,
        val query: String,
        val openFirstResult: Boolean = false,
        val preferShort: Boolean = false
    ) : ResolvedIntent

    data class ConverseWithAiApp(
        val appName: String,
        val initialGreeting: String = "Olá! Tudo bem contigo? Podemos conversar um pouco?"
    ) : ResolvedIntent

    data object FacebookLikeVisible : ResolvedIntent
    data class ContinuousVideo(val mode: String, val intervalMs: Long) : ResolvedIntent
    data object DelegateToAi : ResolvedIntent
}

/**
 * Compreensão natural determinística para Português de Moçambique, informal,
 * europeu e brasileiro, incluindo variações fonéticas e sotaques comuns.
 * Distingue claramente conversa normal de comandos de execução e resolve escolhas
 * numeradas por voz (ex.: "O clássico, número um").
 */
object IntentUnderstanding {

    private val phoneticReplacements = listOf(
        Regex("""\b(plasytory|playstory|pleystore|pleystori|plei\s*store|plaistore|play\s*stori|play\s*story)\b""", RegexOption.IGNORE_CASE) to "play store",
        Regex("""\b(youtobe|iutubi|utube|yutube|you\s*tub)\b""", RegexOption.IGNORE_CASE) to "youtube",
        Regex("""\b(gemenai|gemeni|geminai|jemini|jiminai)\b""", RegexOption.IGNORE_CASE) to "gemini",
        Regex("""\b(whatsap|watsap|watzap|uatsap|zap\s*zap)\b""", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("""\b(feice|facebok|feicebuk|fecebook)\b""", RegexOption.IGNORE_CASE) to "facebook",
        Regex("""\b(tik\s*toki|tictoc|tiktoke)\b""", RegexOption.IGNORE_CASE) to "tiktok",
        Regex("""\b(instagran|instagrao|insta)\b""", RegexOption.IGNORE_CASE) to "instagram",
        Regex("""\b(chat\s*g\s*p\s*t|xat\s*gpt|chatgepete)\b""", RegexOption.IGNORE_CASE) to "chatgpt"
    )

    private val knownAppAliases = listOf(
        "youtube" to "YouTube",
        "play store" to "Play Store",
        "playstore" to "Play Store",
        "google play" to "Play Store",
        "whatsapp" to "WhatsApp",
        "facebook lite" to "Facebook Lite",
        "facebook" to "Facebook",
        "instagram" to "Instagram",
        "tiktok" to "TikTok",
        "spotify" to "Spotify",
        "chrome" to "Chrome",
        "navegador" to "Chrome",
        "telegram" to "Telegram",
        "gemini" to "Gemini",
        "chatgpt" to "ChatGPT",
        "chat gpt" to "ChatGPT",
        "definicoes" to "Definições",
        "configuracoes" to "Definições",
        "settings" to "Definições"
    )

    private val stopListeningTriggers = setOf(
        "desliga o microfone", "desligar microfone", "desliga a escuta", "desligar escuta",
        "para de ouvir", "parar de ouvir", "stop listening", "fecha o microfone",
        "desativa a voz", "desativar voz", "modo descanso", "pausa o microfone",
        "encerra a conversa", "encerrar conversa", "fecha a conversa"
    )

    private val interruptSpeechTriggers = setOf(
        "silencio", "cala te", "calate", "cala a boca", "para de falar", "parar de falar",
        "interrompe a fala", "interromper fala", "chega de falar"
    )

    private val installVerbs = listOf("baixa", "baixar", "descarrega", "descarregar", "instala", "instalar", "download", "obtem", "obter")
    private val openVerbs = listOf("abre", "abrir", "entra", "entrar", "vai", "ir", "lanca", "lancar", "inicia", "iniciar")
    private val searchVerbs = listOf("pesquisa", "pesquisar", "procura", "procurar", "busca", "buscar", "encontra", "encontrar", "mete", "coloca", "poe", "toca", "mostra")
    private val openFirstRegex = Regex(
        """\b(?:e\s+)?(?:clica|clicar|abre|abrir|toca|tocar|reproduz|reproduzir|entra|entrar)\s+(?:no|na|em)?\s*(?:o|a)?\s*(?:primeiro|1\.?º|1o)\s*(?:resultado|video|short|shorts|opcao|item)?\b""",
        RegexOption.IGNORE_CASE
    )
    private val converseTriggerRegex = Regex(
        """\b(?:conversa|conversar|fala|falar|bate\s*papo|dialoga|dialogar|troca\s+ideias)\s+(?:com\s+(?:ele|ela|o\s+gemini|gemini|o\s+chatgpt|chatgpt|a\s+ia)|na\s+app|la)\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Normaliza texto e corrige variações fonéticas comuns em português informal/sotaques.
     */
    fun normalizeWithPhonetics(raw: String): String {
        var norm = ScreenElement.normalizeToken(raw)
        phoneticReplacements.forEach { (regex, replacement) ->
            norm = regex.replace(norm, replacement)
        }
        return norm.replace(Regex("\\s+"), " ").trim()
    }

    fun understand(rawCommand: String): ResolvedIntent {
        val trimmed = rawCommand.trim()
        if (trimmed.isEmpty()) return ResolvedIntent.DelegateToAi

        val norm = normalizeWithPhonetics(trimmed)

        // 1. Prioridade máxima: paragem imediata
        if (SmartWorkflows.isEmergencyStopPhrase(trimmed)) {
            return ResolvedIntent.EmergencyStop
        }

        // 2. Interromper apenas a fala atual da IA (sessão continua ativa)
        if (interruptSpeechTriggers.any { norm == it || norm.startsWith("$it ") }) {
            return ResolvedIntent.InterruptSpeech
        }

        // 3. Desligar escuta contínua explicitamente
        if (stopListeningTriggers.any { norm == it || norm.contains(it) }) {
            return ResolvedIntent.StopListening
        }

        // 4. Conversa normal / saudação (nunca abre aplicações!)
        detectSmallTalk(norm)?.let { quickReply ->
            return ResolvedIntent.SmallTalkOrQuestion(trimmed, quickReply)
        }

        // 5. Play Store: instalar/baixar app ("Vai à Play Store, procura Mini Militia, baixa e instala")
        extractPlayStoreInstallTarget(trimmed, norm)?.let { appName ->
            if (appName.isNotBlank()) {
                return ResolvedIntent.PlayStoreInstall(appName)
            }
        }

        // 6. Conversar com outra app de IA ("Abre o Gemini e conversa com ele")
        extractConverseWithAiApp(norm)?.let { appName ->
            return ResolvedIntent.ConverseWithAiApp(appName)
        }

        // 7. Facebook gostos automáticos
        if ((norm.contains("facebook") || norm.contains("feed") || norm.contains("publicac")) &&
            (norm.contains("gosto") || norm.contains("gostar") || norm.contains("like") || norm.contains("curtir"))
        ) {
            return ResolvedIntent.FacebookLikeVisible
        }

        // 8. Vídeos contínuos
        if (norm.contains("video") && (norm.contains("continua") || norm.contains("passa") || norm.contains("proximo") || norm.contains("seguinte"))) {
            return if (norm.contains("acabar") || norm.contains("terminar") || norm.contains("fim")) {
                ResolvedIntent.ContinuousVideo("wait_end", 4000L)
            } else {
                ResolvedIntent.ContinuousVideo("next", 4500L)
            }
        }

        // 9. Pesquisar dentro de uma aplicação ("Vai no YouTube e pesquisa Leviano")
        extractAppSearch(trimmed, norm)?.let { (appName, query, openFirst, preferShort) ->
            if (appName.isNotBlank() && query.isNotBlank()) {
                return ResolvedIntent.SearchInApp(appName, query, openFirstResult = openFirst, preferShort = preferShort)
            }
        }

        // 10. Abrir diretamente uma aplicação conhecida ("Entra no Gemini", "Abre a Play Store", "Vai à Plasytory")
        extractSimpleOpenApp(norm)?.let { appDisplay ->
            return ResolvedIntent.OpenApp(appDisplay)
        }

        // 11. Detetar possível pronúncia ambígua de aplicação (ex.: "abre a play...")
        extractAmbiguousAppSuggestion(norm)?.let { (spoken, suggestion) ->
            return ResolvedIntent.AmbiguousApp(spoken, suggestion)
        }

        return ResolvedIntent.DelegateToAi
    }

    /**
     * Resolve uma escolha falada pelo utilizador perante uma lista real de resultados numerados.
     * Ex.: "O clássico, número um", "primeiro", "número 2", "o segundo", "doodle".
     */
    fun resolveChoiceSelection(rawCommand: String, options: List<ChoiceOption>): ChoiceOption? {
        if (options.isEmpty()) return null
        val norm = normalizeWithPhonetics(rawCommand)
        if (norm.isBlank()) return null

        val indexPatterns: List<Pair<Int, Regex>> = listOf(
            1 to Regex("""\b(1|um|uma|primeiro|primeira|1o|1º|numero\s*1|numero\s*um|opcao\s*1)\b"""),
            2 to Regex("""\b(2|dois|duas|segundo|segunda|2o|2º|numero\s*2|numero\s*dois|opcao\s*2)\b"""),
            3 to Regex("""\b(3|tres|terceiro|terceira|3o|3º|numero\s*3|numero\s*tres|opcao\s*3)\b"""),
            4 to Regex("""\b(4|quatro|quarto|quarta|4o|4º|numero\s*4|numero\s*quatro|opcao\s*4)\b"""),
            5 to Regex("""\b(5|cinco|quinto|quinta|5o|5º|numero\s*5|numero\s*cinco|opcao\s*5)\b""")
        )
        for ((idx, regex) in indexPatterns) {
            if (regex.containsMatchIn(norm)) {
                options.firstOrNull { it.index == idx }?.let { return it }
            }
        }

        // Correspondência textual parcial com o rótulo real da opção (ex.: "classico" -> "Mini Militia Classic")
        val ptToEnHints = mapOf(
            "classico" to "classic",
            "fogo" to "fire",
            "guerra" to "war",
            "desenho" to "doodle",
            "original" to "classic"
        )
        val expandedTokens = norm.split(' ')
            .filter { it.length >= 3 && it !in setOf("quero", "escolho", "numero", "opcao", "esse", "essa", "aquele", "aquela") }
            .flatMap { tok -> listOfNotNull(tok, ptToEnHints[tok]) }

        if (expandedTokens.isEmpty()) return null

        return options
            .map { opt ->
                val labelNorm = ScreenElement.normalizeToken(opt.label)
                val score = expandedTokens.count { tok -> labelNorm.contains(tok) }
                opt to score
            }
            .filter { it.second > 0 }
            .maxByOrNull { it.second }
            ?.first
    }

    fun toActionPlan(intent: ResolvedIntent): ActionPlan? = when (intent) {
        is ResolvedIntent.OpenApp -> ActionPlan(
            reply = "Está bem, vou abrir ${intent.appName}.",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.OPEN_APP, target = intent.appName)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-open"
        )
        is ResolvedIntent.PlayStoreInstall -> ActionPlan(
            reply = "Está bem, vou abrir a Play Store para procurar \"${intent.appName}\".",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.PLAYSTORE_INSTALL, target = intent.appName)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-playstore"
        )
        is ResolvedIntent.SearchInApp -> ActionPlan(
            reply = if (intent.openFirstResult) {
                "Está bem, vou abrir ${intent.appName}, pesquisar \"${intent.query}\" e abrir o primeiro resultado."
            } else {
                "Está bem, vou abrir ${intent.appName} e pesquisar \"${intent.query}\"."
            },
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(
                PlannedAction(
                    action = ActionType.SEARCH_IN_APP,
                    target = intent.appName,
                    text = intent.query,
                    direction = when {
                        intent.openFirstResult && intent.preferShort -> "open_first_short"
                        intent.openFirstResult -> "open_first"
                        else -> ""
                    }
                )
            ),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-search"
        )
        is ResolvedIntent.ConverseWithAiApp -> ActionPlan(
            reply = "Está bem, vou abrir ${intent.appName} e iniciar uma conversa. Diz \"PARAR\" quando quiseres terminar.",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(
                PlannedAction(
                    action = ActionType.CONVERSE_WITH_APP,
                    target = intent.appName,
                    text = intent.initialGreeting
                )
            ),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-converse"
        )
        ResolvedIntent.FacebookLikeVisible -> ActionPlan(
            reply = "Vou abrir o Facebook e dar gosto apenas nas publicações que ainda não têm gosto.",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.LIKE_VISIBLE_POSTS, target = "facebook")),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-likes"
        )
        is ResolvedIntent.ContinuousVideo -> ActionPlan(
            reply = if (intent.mode == "wait_end") {
                "Vou acompanhar o vídeo e passar para o próximo quando terminar (se a app expuser o tempo)."
            } else {
                "Vou passar os vídeos continuamente. Diz \"PARAR\" quando quiseres interromper."
            },
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(
                PlannedAction(
                    ActionType.CONTINUOUS_VIDEO_NEXT,
                    direction = intent.mode,
                    timeoutMs = intent.intervalMs
                )
            ),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-video"
        )
        else -> null
    }

    private fun detectSmallTalk(norm: String): String? {
        val actionKeywords = installVerbs + searchVerbs + openVerbs + listOf("play store", "youtube", "whatsapp", "facebook", "gemini", "chatgpt", "definicoes")
        if (actionKeywords.any { containsWord(norm, it) }) return null

        return when {
            norm in setOf("ola", "oi", "bom dia", "boa tarde", "boa noite", "e ai", "hey", "hello") ||
                norm.startsWith("ola como") || norm.startsWith("oi tudo") || norm.contains("como estas") || norm.contains("tudo bem") ->
                "Olá! Estou ótimo e pronto para conversar ou ajudar-te com o telemóvel. Como estás hoje?"
            norm.contains("quem es") || norm.contains("qual e o teu nome") || norm.contains("como te chamas") ->
                "Sou a IA Ii, o teu assistente pessoal por voz no Android. Podemos conversar normalmente ou pedir-me tarefas nas tuas aplicações."
            norm in setOf("obrigado", "obrigada", "valeu", "muito obrigado", "muito obrigada") ->
                "De nada! Precisas de mais alguma coisa ou queres continuar a conversar?"
            norm.contains("que horas") || norm.contains("que podes fazer") || norm.contains("o que sabes fazer") ->
                "Posso conversar contigo, abrir aplicações, pesquisar vídeos, ler resultados reais no ecrã e ajudar a instalar apps na Play Store."
            else -> null
        }
    }

    private fun extractSimpleOpenApp(norm: String): String? {
        val hasOpenVerb = openVerbs.any { containsWord(norm, it) }
        if (!hasOpenVerb) return null
        if (installVerbs.any { containsWord(norm, it) } || searchVerbs.any { containsWord(norm, it) }) return null
        val matched = knownAppAliases.firstOrNull { (alias, _) -> norm.contains(alias) } ?: return null
        return matched.second
    }

    private fun extractAmbiguousAppSuggestion(norm: String): Pair<String, String>? {
        val hasOpenVerb = openVerbs.any { containsWord(norm, it) }
        if (!hasOpenVerb) return null
        val words = norm.split(' ').filter { it.length >= 4 }
        for (word in words) {
            if (word in openVerbs || word in listOf("para", "esta", "isso", "aqui", "onde", "aplicacao")) continue
            val nearMatch = knownAppAliases.firstOrNull { (alias, _) ->
                !alias.contains(' ') && alias.length >= 5 && levenshtein(word, alias) in 1..2
            }
            if (nearMatch != null) {
                return word to nearMatch.second
            }
        }
        return null
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return dp[b.length]
    }

    private fun extractConverseWithAiApp(norm: String): String? {
        val targetApp = when {
            norm.contains("gemini") -> "Gemini"
            norm.contains("chatgpt") || norm.contains("chat gpt") -> "ChatGPT"
            else -> return null
        }
        return if (converseTriggerRegex.containsMatchIn(norm) ||
            norm.contains("conversa") ||
            norm.contains("fala com") ||
            norm.contains("falar com")
        ) {
            targetApp
        } else {
            null
        }
    }

    private fun extractPlayStoreInstallTarget(original: String, norm: String): String? {
        val mentionsPlayStore = norm.contains("play store") || norm.contains("playstore") || norm.contains("google play")
        val hasInstallVerb = installVerbs.any { containsWord(norm, it) }
        if (!hasInstallVerb) return null
        if (!mentionsPlayStore && (norm.contains("foto") || norm.contains("video") || norm.contains("musica") || norm.contains("pdf"))) {
            return null
        }

        val patterns = listOf(
            Regex("""(?:procura|procurar|pesquisa|pesquisar|busca|buscar)\s+(?:o|a|por|pelo|pela|app|aplicacao)?\s*([^,.;!?]+?)(?:\s*[,.;!?]|\s+e\s+(?:baixa|baixar|instala|instalar|descarrega|descarregar)|$)""", RegexOption.IGNORE_CASE),
            Regex("""(?:baixa|baixar|descarrega|descarregar|instala|instalar|download|obtem|obter)(?:\s+e\s+(?:baixa|baixar|descarrega|descarregar|instala|instalar))?\s+(?:o|a|app|aplicacao|jogo)?\s*([^,.;!?]+?)(?:\s+(?:na|no|da|do|pela)\s+(?:google\s+play(?:\s*store)?|play\s*store)|\s*[,.;!?]|$)""", RegexOption.IGNORE_CASE)
        )
        for (regex in patterns) {
            val match = regex.find(norm)
            if (match != null) {
                val candidate = cleanExtractedTarget(match.groupValues[1], removePlayStore = true)
                if (candidate.isNotBlank()) return toDisplayCasing(original, candidate)
            }
        }
        return null
    }

    private data class ParsedSearch(
        val appName: String,
        val query: String,
        val openFirst: Boolean,
        val preferShort: Boolean
    )

    private fun extractAppSearch(original: String, norm: String): ParsedSearch? {
        val matchedAlias = knownAppAliases.firstOrNull { (alias, _) ->
            alias != "play store" && alias != "playstore" && alias != "google play" &&
                alias != "gemini" && alias != "chatgpt" && alias != "chat gpt" &&
                norm.contains(alias)
        } ?: return null

        val (aliasNorm, appDisplay) = matchedAlias
        val hasSearchVerb = searchVerbs.any { containsWord(norm, it) }
        if (!hasSearchVerb) return null

        val openFirst = openFirstRegex.containsMatchIn(norm) ||
            norm.contains("primeiro resultado") ||
            norm.contains("primeiro video") ||
            norm.contains("primeiro short") ||
            norm.contains("1o resultado") ||
            norm.contains("1º resultado")
        val preferShort = norm.contains("short")

        val verbGroup = searchVerbs.joinToString("|")
        val patterns = listOf(
            Regex("""$aliasNorm.*?\b(?:$verbGroup)\b(?:\s+(?:por|sobre|a|o|uma|um|musica|musicas|video|videos|conversa|contacto|do|da|de|pelo|pela|no|na))*\s+([^,.;]+)""", RegexOption.IGNORE_CASE),
            Regex("""\b(?:$verbGroup)\b(?:\s+(?:por|sobre|a|o|uma|um|musica|musicas|video|videos|conversa|contacto|do|da|de|pelo|pela))*\s+([^,.;]+?)\s+(?:no|na|em|pelo|pela)\s+(?:o|a)?\s*$aliasNorm""", RegexOption.IGNORE_CASE)
        )

        for (regex in patterns) {
            val match = regex.find(norm)
            if (match != null) {
                val query = cleanExtractedQuery(match.groupValues[1], aliasNorm)
                if (query.isNotBlank()) {
                    return ParsedSearch(appDisplay, toDisplayCasing(original, query), openFirst, preferShort)
                }
            }
        }
        return null
    }

    private fun cleanExtractedTarget(raw: String, removePlayStore: Boolean): String {
        var s = raw.trim()
        if (removePlayStore) {
            s = s.replace(Regex("""\b(na|no|da|do|pela)?\s*(google\s+play(\s*store)?|play\s*store)\b"""), "")
        }
        s = s.replace(Regex("""\b(baixa|baixar|instala|instalar|descarrega|descarregar|por favor|pra mim|para mim|agora)\b"""), "")
        s = s.replace(Regex("""^(o|a|os|as|um|uma|app|aplicacao|aplicativo|jogo)\s+"""), "")
        return s.replace(Regex("""\s+"""), " ").trim().trim(',', '.', ';', '!', '?')
    }

    private fun cleanExtractedQuery(raw: String, aliasNorm: String): String {
        var s = raw.trim()
        s = s.replace(aliasNorm, "")
        s = s.replace(openFirstRegex, "")
        s = s.replace(Regex("""\b(e\s+mostra\s+os\s+resultados|e\s+abre\s+o\s+primeiro.*|e\s+clica\s+no\s+primeiro.*|e\s+reproduz\s+o\s+primeiro.*|e\s+toca\s+o\s+primeiro.*|por favor|pra mim|para mim|no|na|em|pelo|pela|e mostra os resultados|e abre|e reproduz|e toca)\b"""), "")
        s = s.replace(Regex("""^(o|a|os|as|um|uma|musica|musicas|video|videos|conversa|do|da|de)\s+"""), "")
        return s.replace(Regex("""\s+"""), " ").trim().trim(',', '.', ';', '!', '?')
    }

    private fun toDisplayCasing(original: String, normalizedCandidate: String): String {
        val originalNorm = ScreenElement.normalizeToken(original)
        val idx = originalNorm.indexOf(normalizedCandidate)
        if (idx >= 0 && idx + normalizedCandidate.length <= original.length) {
            val slice = original.substring(idx, idx + normalizedCandidate.length).trim()
            if (slice.isNotBlank()) return slice
        }
        return normalizedCandidate.split(" ").joinToString(" ") { word ->
            word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }

    private fun containsWord(text: String, word: String): Boolean {
        return Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(text)
    }
}
