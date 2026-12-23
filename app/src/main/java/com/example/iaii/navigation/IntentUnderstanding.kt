package com.example.iaii.navigation

import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.execution.ActionPlan
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.PlannedAction

sealed interface ResolvedIntent {
    data object EmergencyStop : ResolvedIntent
    data object StopListening : ResolvedIntent
    data class PlayStoreInstall(val appName: String) : ResolvedIntent
    data class SearchInApp(val appName: String, val query: String) : ResolvedIntent
    data object FacebookLikeVisible : ResolvedIntent
    data class ContinuousVideo(val mode: String, val intervalMs: Long) : ResolvedIntent
    data object DelegateToAi : ResolvedIntent
}

/**
 * Compreensão natural determinística para Português de Moçambique, europeu e brasileiro.
 * Reconhece a intenção multi-passo completa (mesmo com variações informais) para nunca
 * parar apenas depois de abrir a aplicação ou depender de uma única formulação exata.
 */
object IntentUnderstanding {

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
        "definicoes" to "Definições",
        "configuracoes" to "Definições",
        "settings" to "Definições"
    )

    private val stopListeningTriggers = setOf(
        "desliga o microfone", "desligar microfone", "desliga a escuta", "desligar escuta",
        "para de ouvir", "parar de ouvir", "stop listening", "fecha o microfone",
        "desativa a voz", "desativar voz", "modo descanso", "pausa o microfone"
    )

    private val installVerbs = listOf("baixa", "baixar", "descarrega", "descarregar", "instala", "instalar", "download", "obtem", "obter")
    private val searchVerbs = listOf("pesquisa", "pesquisar", "procura", "procurar", "busca", "buscar", "encontra", "encontrar", "mete", "coloca", "poe", "toca", "mostra")

    fun understand(rawCommand: String): ResolvedIntent {
        val trimmed = rawCommand.trim()
        if (trimmed.isEmpty()) return ResolvedIntent.DelegateToAi

        val norm = ScreenElement.normalizeToken(trimmed)

        // 1. Prioridade máxima: paragem imediata
        if (SmartWorkflows.isEmergencyStopPhrase(trimmed)) {
            return ResolvedIntent.EmergencyStop
        }

        // 2. Desligar escuta contínua explicitamente
        if (stopListeningTriggers.any { norm == it || norm.contains(it) }) {
            return ResolvedIntent.StopListening
        }

        // 3. Play Store: instalar/baixar app ("Vai à Play Store, procura Mini Militia, baixa e instala")
        extractPlayStoreInstallTarget(trimmed, norm)?.let { appName ->
            if (appName.isNotBlank()) {
                return ResolvedIntent.PlayStoreInstall(appName)
            }
        }

        // 4. Facebook gostos automáticos
        if ((norm.contains("facebook") || norm.contains("feed") || norm.contains("publicac")) &&
            (norm.contains("gosto") || norm.contains("gostar") || norm.contains("like") || norm.contains("curtir"))
        ) {
            return ResolvedIntent.FacebookLikeVisible
        }

        // 5. Vídeos contínuos
        if (norm.contains("video") && (norm.contains("continua") || norm.contains("passa") || norm.contains("proximo") || norm.contains("seguinte"))) {
            return if (norm.contains("acabar") || norm.contains("terminar") || norm.contains("fim")) {
                ResolvedIntent.ContinuousVideo("wait_end", 4000L)
            } else {
                ResolvedIntent.ContinuousVideo("next", 4500L)
            }
        }

        // 6. Pesquisar dentro de uma aplicação ("Vai ao YouTube e pesquisa Leviano", "Procura Leviano no YouTube")
        extractAppSearch(trimmed, norm)?.let { (appName, query) ->
            if (appName.isNotBlank() && query.isNotBlank()) {
                return ResolvedIntent.SearchInApp(appName, query)
            }
        }

        return ResolvedIntent.DelegateToAi
    }

    fun toActionPlan(intent: ResolvedIntent): ActionPlan? = when (intent) {
        is ResolvedIntent.PlayStoreInstall -> ActionPlan(
            reply = "Vou abrir a Play Store, procurar \"${intent.appName}\", iniciar a instalação e verificar o estado.",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.PLAYSTORE_INSTALL, target = intent.appName)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-playstore"
        )
        is ResolvedIntent.SearchInApp -> ActionPlan(
            reply = "Vou abrir ${intent.appName} e pesquisar \"${intent.query}\".",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.SEARCH_IN_APP, target = intent.appName, text = intent.query)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-search"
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

    private fun extractPlayStoreInstallTarget(original: String, norm: String): String? {
        val mentionsPlayStore = norm.contains("play store") || norm.contains("playstore") || norm.contains("google play")
        val hasInstallVerb = installVerbs.any { containsWord(norm, it) }
        if (!hasInstallVerb) return null
        // Evita disparar se estiver claramente a falar de outra app sem mencionar instalar/baixar app
        if (!mentionsPlayStore && (norm.contains("foto") || norm.contains("video") || norm.contains("musica") || norm.contains("pdf"))) {
            return null
        }

        val patterns = listOf(
            // "Vai à Play Store, procura Mini Militia, baixa e instala"
            Regex("""(?:procura|procurar|pesquisa|pesquisar|busca|buscar)\s+(?:o|a|por|pelo|pela|app|aplicacao)?\s*([^,.;]+?)(?:\s*,|\s+e\s+(?:baixa|baixar|instala|instalar|descarrega|descarregar)|$)""", RegexOption.IGNORE_CASE),
            // "Baixa e instala Mini Militia na Play Store" / "Descarrega Mini Militia na Google Play"
            Regex("""(?:baixa|baixar|descarrega|descarregar|instala|instalar|download|obtem|obter)(?:\s+e\s+(?:baixa|baixar|descarrega|descarregar|instala|instalar))?\s+(?:o|a|app|aplicacao|jogo)?\s*([^,.;]+?)(?:\s+(?:na|no|da|do|pela)\s+(?:google\s+play(?:\s*store)?|play\s*store)|$)""", RegexOption.IGNORE_CASE)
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

    private fun extractAppSearch(original: String, norm: String): Pair<String, String>? {
        val matchedAlias = knownAppAliases.firstOrNull { (alias, _) ->
            alias != "play store" && alias != "playstore" && alias != "google play" &&
                norm.contains(alias)
        } ?: return null

        val (aliasNorm, appDisplay) = matchedAlias
        val hasSearchVerb = searchVerbs.any { containsWord(norm, it) }
        if (!hasSearchVerb) return null

        val verbGroup = searchVerbs.joinToString("|")
        val patterns = listOf(
            // "Vai ao YouTube e pesquisa Leviano"
            Regex("""$aliasNorm.*?\b(?:$verbGroup)\b(?:\s+(?:por|sobre|a|o|uma|um|musica|musicas|video|videos|conversa|contacto|do|da|de|pelo|pela|no|na))*\s+([^,.;]+)""", RegexOption.IGNORE_CASE),
            // "Pesquisa Leviano no YouTube" / "Procura música Leviano no YouTube"
            Regex("""\b(?:$verbGroup)\b(?:\s+(?:por|sobre|a|o|uma|um|musica|musicas|video|videos|conversa|contacto|do|da|de|pelo|pela))*\s+([^,.;]+?)\s+(?:no|na|em|pelo|pela)\s+(?:o|a)?\s*$aliasNorm""", RegexOption.IGNORE_CASE)
        )

        for (regex in patterns) {
            val match = regex.find(norm)
            if (match != null) {
                val query = cleanExtractedQuery(match.groupValues[1], aliasNorm)
                if (query.isNotBlank()) {
                    return appDisplay to toDisplayCasing(original, query)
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
        s = s.replace(Regex("""\b(por favor|pra mim|para mim|no|na|em|pelo|pela|e mostra os resultados|e abre|e reproduz|e toca)\b"""), "")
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
