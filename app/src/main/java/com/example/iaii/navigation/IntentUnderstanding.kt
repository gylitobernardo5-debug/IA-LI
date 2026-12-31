package com.example.iaii.navigation

import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.execution.ActionPlan
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ChoiceOption
import com.example.iaii.execution.PlannedAction

sealed interface ResolvedIntent {
    data object EmergencyStop : ResolvedIntent
    data object CancelInstallOrTask : ResolvedIntent
    data object PauseTask : ResolvedIntent
    data object ResumeTask : ResolvedIntent
    data object StopListening : ResolvedIntent
    data object InterruptSpeech : ResolvedIntent
    data class SmallTalkOrQuestion(val rawText: String, val quickLocalReply: String) : ResolvedIntent
    data class OpenApp(val appName: String) : ResolvedIntent
    data class AmbiguousApp(val spokenName: String, val suggestion: String) : ResolvedIntent
    data class PlayStoreInstall(val appName: String, val autoSelectFirst: Boolean = false) : ResolvedIntent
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
    data class SettingsUninstallApp(val appName: String) : ResolvedIntent
    data object AskMusicArtist : ResolvedIntent
    data class PlayMusicSmart(
        val query: String,
        val source: String = "auto", // "auto", "local", "youtube"
        val artistHint: String = "",
        val ackPhrase: String = ""
    ) : ResolvedIntent
    data class SystemSettingToggle(val setting: String, val enable: Boolean) : ResolvedIntent
    data class SearchLocalFiles(val queryOrExt: String) : ResolvedIntent
    data class MediaControl(val command: String) : ResolvedIntent // pause, resume, next, previous, stop
    data class VolumeControl(val direction: String) : ResolvedIntent // up, down, mute
    data object RepeatLastAction : ResolvedIntent
    data object GoBackContext : ResolvedIntent
    data object DelegateToAi : ResolvedIntent
}

enum class IntentKind(val labelPt: String) {
    VOICE_COMMAND("Comando de voz"),
    QUESTION("Pergunta"),
    CHAT("Conversa normal"),
    SEARCH("Pedido de pesquisa"),
    ANDROID_ACTION("Ação no Android"),
    NEEDS_CONFIRMATION("Necessita de confirmação")
}

sealed interface ChoiceResolution {
    data class Selected(val option: ChoiceOption) : ChoiceResolution
    data object RejectNone : ChoiceResolution
    data object SearchAnother : ChoiceResolution
    data object Cancel : ChoiceResolution
    data object Unmatched : ChoiceResolution
}

/**
 * Compreensão natural determinística da IA GG para Português de Moçambique, informal,
 * europeu e brasileiro, incluindo variações fonéticas e sotaques comuns.
 * Reconhece o nome GG como referência ao próprio assistente (nunca uma app),
 * separa conversa/perguntas de execução e resolve pausas, retomas, cancelamentos e escolhas.
 */
object IntentUnderstanding {

    private val wakePrefixRegex = Regex(
        """^\s*(?:(?:ola|olá|oi|ei|hey|ok)\s+)?(?:ia\s+gg|gg|gege|gêgê)(?:\s*[,.:!;\-–]+\s*|\s+)""",
        RegexOption.IGNORE_CASE
    )
    private val wakeOnlyRegex = Regex(
        """^\s*(?:(?:ola|olá|oi|ei|hey|ok)\s+)?(?:ia\s+gg|gg|gege|gêgê)\s*[,.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val phoneticReplacements = listOf(
        Regex("""\b(plasytory|playstory|pleystore|pleystori|plei\s*store|plaistore|play\s*stori|play\s*story)\b""", RegexOption.IGNORE_CASE) to "play store",
        Regex("""\b(iutube|youtobe|iutubi|utube|yutube|you\s*tub)\b""", RegexOption.IGNORE_CASE) to "youtube",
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

    private val pauseTriggers = listOf(
        "espera um pouco", "espera ai", "espera um segundo", "aguarda um pouco",
        "pausa", "pausar", "pausa isso", "pausa a tarefa", "fica em espera", "para um pouco"
    )

    private val resumeTriggers = listOf(
        "continua", "continuar", "retoma", "retomar", "podes continuar",
        "pode continuar", "prossegue", "prosseguir", "segue em frente", "retoma a tarefa"
    )

    private val cancelTaskTriggers = listOf(
        "cancela isso", "cancelar isso", "cancela a instalacao", "cancelar a instalacao",
        "cancela instalacao", "cancela a tarefa", "cancelar a tarefa", "nao facas isso",
        "nao faz isso", "desiste disso", "aborta", "abortar", "esquece isso"
    )

    private val installVerbs = listOf("baixa", "baixar", "descarrega", "descarregar", "instala", "instalar", "download", "obtem", "obter")
    private val openVerbs = listOf("abre", "abrir", "entra", "entrar", "vai", "ir", "lanca", "lancar", "inicia", "iniciar", "mete", "coloca", "poe", "bota", "puxa", "larga")
    private val searchVerbs = listOf("pesquisa", "pesquisar", "procura", "procurar", "busca", "buscar", "encontra", "encontrar", "mete", "coloca", "poe", "toca", "mostra")
    private val openFirstRegex = Regex(
        """\b(?:e\s+)?(?:clica|clicar|abre|abrir|toca|tocar|reproduz|reproduzir|entra|entrar|escolhe|escolher|seleciona|selecionar)\s+(?:no|na|em)?\s*(?:o|a)?\s*(?:primeiro|1\.?º|1o)\s*(?:resultado|video|short|shorts|opcao|item)?\b""",
        RegexOption.IGNORE_CASE
    )
    private val converseTriggerRegex = Regex(
        """\b(?:conversa|conversar|fala|falar|bate\s*papo|dialoga|dialogar|troca\s+ideias)\s+(?:com\s+(?:ele|ela|o\s+gemini|gemini|o\s+chatgpt|chatgpt|a\s+ia)|na\s+app|la)\b""",
        RegexOption.IGNORE_CASE
    )
    private val informationalQuestionRegex = Regex(
        """^\s*(?:como\s+funciona|o\s+que\s+e|o\s+que\s+sao|para\s+que\s+serve|explica|explica-me|diz-me\s+como|qual\s+a\s+diferenca|porque|por\s+que|fala-me\s+sobre)\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Indica se o utilizador chamou diretamente o assistente pelo nome GG / IA GG.
     */
    fun isAddressedToGg(raw: String): Boolean {
        return wakeOnlyRegex.matches(raw) || wakePrefixRegex.containsMatchIn(raw)
    }

    /**
     * Remove o vocativo inicial "GG", "IA GG", "Ei GG" para interpretar a intenção real.
     */
    fun stripWakeName(raw: String): String {
        val trimmed = raw.trim()
        if (wakeOnlyRegex.matches(trimmed)) return ""
        return wakePrefixRegex.replaceFirst(trimmed, "").trim()
    }

    /**
     * Normaliza texto e corrige variações fonéticas comuns em português informal/sotaques.
     */
    fun normalizeWithPhonetics(raw: String): String {
        var norm = ScreenElement.normalizeToken(raw)
            .replace(Regex("""[.,!?;:()\[\]{}"'«»\-–—]+"""), " ")
        phoneticReplacements.forEach { (regex, replacement) ->
            norm = regex.replace(norm, replacement)
        }
        return norm.replace(Regex("\\s+"), " ").trim()
    }

    fun classifyIntent(rawCommand: String, context: ConversationContext = ConversationContext()): IntentKind {
        val intent = understand(rawCommand, context)
        val norm = normalizeWithPhonetics(stripWakeName(rawCommand).ifBlank { rawCommand })
        val sensitiveActionRegex = Regex("""\b(apaga|apagar|elimina|eliminar|deleta|deletar|remove|remover|desinstala|desinstalar|paga|pagar|compra|comprar|transfere|transferir|formata|formatar|resetar|repor)\b""")
        val greetingSmallTalkRegex = Regex("""^(ola|oi|bom dia|boa tarde|boa noite|tudo bem|como estas|como vais|beleza|fixe)(\s+(gg|ia gg|tudo bem|como estas|como vais))?$""")
        if (sensitiveActionRegex.containsMatchIn(norm)) {
            return IntentKind.NEEDS_CONFIRMATION
        }
        return when (intent) {
            is ResolvedIntent.SettingsUninstallApp -> IntentKind.NEEDS_CONFIRMATION
            is ResolvedIntent.PlayStoreInstall -> if (intent.autoSelectFirst) IntentKind.ANDROID_ACTION else IntentKind.SEARCH
            is ResolvedIntent.OpenApp,
            is ResolvedIntent.SystemSettingToggle,
            is ResolvedIntent.FacebookLikeVisible,
            is ResolvedIntent.ContinuousVideo,
            is ResolvedIntent.ConverseWithAiApp,
            is ResolvedIntent.MediaControl,
            is ResolvedIntent.VolumeControl,
            ResolvedIntent.RepeatLastAction,
            ResolvedIntent.GoBackContext,
            ResolvedIntent.EmergencyStop,
            ResolvedIntent.CancelInstallOrTask,
            ResolvedIntent.PauseTask,
            ResolvedIntent.ResumeTask,
            ResolvedIntent.InterruptSpeech,
            ResolvedIntent.StopListening -> IntentKind.ANDROID_ACTION
            is ResolvedIntent.SearchInApp,
            is ResolvedIntent.SearchLocalFiles -> IntentKind.SEARCH
            is ResolvedIntent.SmallTalkOrQuestion -> {
                if (greetingSmallTalkRegex.matches(norm.trim())) {
                    IntentKind.CHAT
                } else if (rawCommand.contains("?") || informationalQuestionRegex.containsMatchIn(norm) ||
                    norm.startsWith("como ") || norm.startsWith("qual ") || norm.startsWith("o que ")
                ) {
                    IntentKind.QUESTION
                } else {
                    IntentKind.CHAT
                }
            }
            is ResolvedIntent.PlayMusicSmart -> IntentKind.VOICE_COMMAND
            ResolvedIntent.AskMusicArtist -> IntentKind.CHAT
            is ResolvedIntent.AmbiguousApp -> IntentKind.NEEDS_CONFIRMATION
            ResolvedIntent.DelegateToAi -> when {
                greetingSmallTalkRegex.matches(norm.trim()) -> IntentKind.CHAT
                rawCommand.contains("?") || informationalQuestionRegex.containsMatchIn(norm) ||
                    norm.startsWith("como ") || norm.startsWith("qual ") || norm.startsWith("o que ") ||
                    norm.startsWith("compara ") || norm.startsWith("verifica ") -> IntentKind.QUESTION
                else -> IntentKind.CHAT
            }
        }
    }

    fun understand(rawCommand: String, context: ConversationContext = ConversationContext()): ResolvedIntent {
        val trimmed = rawCommand.trim()
        if (trimmed.isEmpty()) return ResolvedIntent.DelegateToAi

        // Se o utilizador disse apenas "GG", "Olá GG" ou "IA GG"
        if (wakeOnlyRegex.matches(trimmed)) {
            return ResolvedIntent.SmallTalkOrQuestion(
                trimmed,
                "Estou aqui! Em que posso ajudar ou sobre o que queres conversar?"
            )
        }

        // Retira o vocativo "GG," / "IA GG," sem perder o resto do pedido.
        val body = stripWakeName(trimmed).ifBlank { trimmed }
        val norm = normalizeWithPhonetics(body)

        // 1. Prioridade máxima: paragem imediata ou cancelamento de instalação/tarefa
        if (SmartWorkflows.isEmergencyStopPhrase(body) || SmartWorkflows.isEmergencyStopPhrase(trimmed)) {
            return ResolvedIntent.EmergencyStop
        }
        if (cancelTaskTriggers.any { norm == it || norm.startsWith(it) || norm.contains(it) }) {
            return ResolvedIntent.CancelInstallOrTask
        }

        // 2. Interromper apenas a fala atual da IA (sessão continua ativa)
        if (interruptSpeechTriggers.any { norm == it || norm.startsWith("$it ") }) {
            return ResolvedIntent.InterruptSpeech
        }

        // 3. Desligar escuta contínua explicitamente
        if (stopListeningTriggers.any { norm == it || norm.contains(it) }) {
            return ResolvedIntent.StopListening
        }

        // 4. Controlo de música e volume (prioritário antes de pausa/retoma genérica quando diz "música")
        detectVolumeCommand(norm)?.let { dir ->
            return ResolvedIntent.VolumeControl(dir)
        }
        detectMediaControlCommand(norm)?.let { mediaCmd ->
            return ResolvedIntent.MediaControl(mediaCmd)
        }

        // 4b. Contexto rápido: "faz outra vez" / "volta"
        if (norm in setOf("faz outra vez", "fazer outra vez", "repete", "repetir", "faz de novo", "tenta outra vez", "tenta de novo")) {
            return ResolvedIntent.RepeatLastAction
        }
        if (norm in setOf("volta", "voltar", "volta atras", "voltar atras", "recua", "recuar")) {
            return ResolvedIntent.GoBackContext
        }

        // 4c. Pausa e retoma de tarefa em execução
        if (pauseTriggers.any { norm == it || norm.startsWith(it) }) {
            return ResolvedIntent.PauseTask
        }
        if (resumeTriggers.any { norm == it || norm.startsWith(it) }) {
            return ResolvedIntent.ResumeTask
        }

        // 4d. Resposta direta quando a IA GG perguntou "Qual é o cantor que queres ouvir?"
        if (context.awaitingMusicArtist) {
            val looksLikeShortArtistAnswer = norm.split(' ').size in 1..4 &&
                !installVerbs.any { containsWord(norm, it) } &&
                !openVerbs.any { containsWord(norm, it) } &&
                !searchVerbs.any { containsWord(norm, it) } &&
                norm !in setOf("nao", "nada", "esquece", "qualquer", "cancela")
            if (looksLikeShortArtistAnswer) {
                val artist = body.trim().trim('.', ',', '!', '?')
                return ResolvedIntent.PlayMusicSmart(
                    query = artist,
                    source = "auto",
                    artistHint = artist,
                    ackPhrase = "Ok, relaxa. Eu trato disso."
                )
            }
        }

        // 5. Perguntas informativas e conversa normal (NUNCA abrem aplicações!)
        detectInformationalOrSmallTalk(norm, body)?.let { quickReply ->
            return ResolvedIntent.SmallTalkOrQuestion(trimmed, quickReply)
        }

        // 5a. Definições do sistema (ex.: "Abre as definições e liga o Bluetooth", Wi-Fi, modo avião)
        extractSystemSettingToggle(norm)?.let { return it }

        // 5a2. Procurar ficheiros locais (ex.: "Procura os meus ficheiros PDF")
        extractLocalFileSearch(norm)?.let { return it }

        // 5b. Definições: desinstalar aplicação (SEMPRE exige confirmação antes de executar)
        extractUninstallTarget(body, norm)?.let { appName ->
            if (appName.isNotBlank() && !isAssistantSelfName(appName)) {
                return ResolvedIntent.SettingsUninstallApp(appName)
            }
        }

        // 5c. Ficheiros/música local com contexto ("vai aos meus ficheiros procurar essa música")
        extractLocalMusicIntent(body, norm, context)?.let { musicIntent ->
            return musicIntent
        }

        // 5d. Referência contextual para instalar/baixar app ("baixa/instala essa aplicação")
        if ((norm.contains("essa aplicacao") || norm.contains("esse app") || norm.contains("essa app") || norm.contains("esse jogo")) &&
            installVerbs.any { containsWord(norm, it) }
        ) {
            val remembered = context.resolveAppReference()
            if (!remembered.isNullOrBlank()) {
                return ResolvedIntent.PlayStoreInstall(remembered, autoSelectFirst = false)
            }
        }

        // 6. Play Store: instalar/baixar app ("Vai na Play Store e instala Mini Militia")
        extractPlayStoreInstallTarget(body, norm)?.let { (appName, autoFirst) ->
            if (appName.isNotBlank() && !isAssistantSelfName(appName)) {
                return ResolvedIntent.PlayStoreInstall(appName, autoSelectFirst = autoFirst)
            }
        }

        // 6b. "Procura na Play Store" com contexto
        if (norm.contains("play store") && searchVerbs.any { containsWord(norm, it) }) {
            val remembered = context.resolveAppReference()
            if (!remembered.isNullOrBlank() &&
                !norm.contains(ScreenElement.normalizeToken(remembered)) &&
                (norm.contains("essa aplicacao") || norm.contains("isso") || norm.trim().endsWith("play store"))
            ) {
                return ResolvedIntent.PlayStoreInstall(remembered, autoSelectFirst = false)
            }
        }

        // 7. Conversar com outra app de IA ("Abre o Gemini e conversa com ele")
        extractConverseWithAiApp(norm)?.let { appName ->
            return ResolvedIntent.ConverseWithAiApp(appName)
        }

        // 8. Facebook gostos automáticos
        if ((norm.contains("facebook") || norm.contains("feed") || norm.contains("publicac")) &&
            (norm.contains("gosto") || norm.contains("gostar") || norm.contains("like") || norm.contains("curtir"))
        ) {
            return ResolvedIntent.FacebookLikeVisible
        }

        // 9. Vídeos contínuos
        if (norm.contains("video") && (norm.contains("continua") || norm.contains("passa") || norm.contains("proximo") || norm.contains("seguinte"))) {
            return if (norm.contains("acabar") || norm.contains("terminar") || norm.contains("fim")) {
                ResolvedIntent.ContinuousVideo("wait_end", 4000L)
            } else {
                ResolvedIntent.ContinuousVideo("next", 4500L)
            }
        }

        // 9a. Descobrir aplicação por finalidade na Play Store ("Encontra uma aplicação para editar vídeos")
        extractFindAppCategory(norm)?.let { categoryQuery ->
            return ResolvedIntent.PlayStoreInstall(categoryQuery, autoSelectFirst = false)
        }

        // 9b. Pedidos naturais de música ("quero ouvir uma música" -> pergunta o cantor; "quero ouvir o Leviano" -> toca)
        if (isGenericMusicRequestWithoutArtist(norm)) {
            return ResolvedIntent.AskMusicArtist
        }
        extractNaturalMusicIntent(body, norm, context)?.let { musicIntent ->
            return musicIntent
        }

        // 10. Pesquisar dentro de uma aplicação ("Vai no YouTube e pesquisa Leviano")
        extractAppSearch(body, norm)?.let { (appName, query, openFirst, preferShort) ->
            if (appName.isNotBlank() && query.isNotBlank() && !isAssistantSelfName(appName)) {
                return ResolvedIntent.SearchInApp(appName, query, openFirstResult = openFirst, preferShort = preferShort)
            }
        }

        // 11. Abrir diretamente uma aplicação conhecida ("Entra no Gemini", "Abre a Play Store")
        extractSimpleOpenApp(norm)?.let { appDisplay ->
            if (!isAssistantSelfName(appDisplay)) {
                return ResolvedIntent.OpenApp(appDisplay)
            }
        }

        // 12. Detetar possível pronúncia ambígua de aplicação (ex.: ignorar "gg" / "ia gg")
        extractAmbiguousAppSuggestion(norm)?.let { (spoken, suggestion) ->
            return ResolvedIntent.AmbiguousApp(spoken, suggestion)
        }

        return ResolvedIntent.DelegateToAi
    }

    /**
     * Resolve uma escolha falada completa perante uma lista real de resultados numerados.
     * Suporta "o primeiro", "o segundo", "o último", "o clássico", "nenhum", "pesquisa outro", "cancela".
     */
    fun resolveChoiceAction(rawCommand: String, options: List<ChoiceOption>): ChoiceResolution {
        val body = stripWakeName(rawCommand).ifBlank { rawCommand }
        val norm = normalizeWithPhonetics(body)
        if (norm.isBlank()) return ChoiceResolution.Unmatched

        if (SmartWorkflows.isEmergencyStopPhrase(body) || cancelTaskTriggers.any { norm.contains(it) }) {
            return ChoiceResolution.Cancel
        }
        if (norm in setOf("nenhum", "nenhuma", "nao quero nenhum", "nao quero nenhuma")) {
            return ChoiceResolution.RejectNone
        }
        if (norm.contains("pesquisa outro") || norm.contains("procura outro") || norm.contains("outro resultado") || norm.contains("outra app")) {
            return ChoiceResolution.SearchAnother
        }
        if (norm.contains("ultimo") || norm.contains("ultima")) {
            options.maxByOrNull { it.index }?.let { return ChoiceResolution.Selected(it) }
        }
        if (norm.contains("aquele que disseste antes") || norm.contains("o anterior") || norm.contains("esse mesmo")) {
            options.firstOrNull()?.let { return ChoiceResolution.Selected(it) }
        }
        val selected = resolveChoiceSelection(body, options)
        return if (selected != null) ChoiceResolution.Selected(selected) else ChoiceResolution.Unmatched
    }

    /**
     * Resolve uma escolha falada pelo utilizador perante uma lista real de resultados numerados.
     * Ex.: "O clássico, número um", "primeiro", "número 2", "o segundo", "doodle".
     */
    fun resolveChoiceSelection(rawCommand: String, options: List<ChoiceOption>): ChoiceOption? {
        if (options.isEmpty()) return null
        val body = stripWakeName(rawCommand).ifBlank { rawCommand }
        val norm = normalizeWithPhonetics(body)
        if (norm.isBlank()) return null

        if (norm.contains("ultimo") || norm.contains("ultima")) {
            return options.maxByOrNull { it.index }
        }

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
            actions = listOf(
                PlannedAction(
                    action = ActionType.PLAYSTORE_INSTALL,
                    target = intent.appName,
                    direction = if (intent.autoSelectFirst) "auto_first" else ""
                )
            ),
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
        is ResolvedIntent.SettingsUninstallApp -> ActionPlan(
            reply = "Para desinstalar \"${intent.appName}\", vou abrir as Definições depois da tua confirmação.",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.SETTINGS_UNINSTALL_APP, target = intent.appName)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-uninstall"
        )
        ResolvedIntent.AskMusicArtist -> ActionPlan(
            reply = "Qual é o cantor que queres ouvir?",
            needsClarification = true,
            clarificationQuestion = "Qual é o cantor que queres ouvir?",
            goalCompleted = false,
            actions = emptyList(),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-music-ask"
        )
        is ResolvedIntent.PlayMusicSmart -> {
            val cleanQuery = intent.query.trim()
            val reply = when {
                intent.ackPhrase.isNotBlank() -> intent.ackPhrase
                intent.source == "local" && cleanQuery.isNotBlank() ->
                    "Vou procurar \"$cleanQuery\" nos teus ficheiros de música."
                intent.source == "local" ->
                    "Vou procurar músicas guardadas nos teus ficheiros."
                cleanQuery.isNotBlank() ->
                    "Ok, relaxa. Eu trato disso. Vou pôr \"$cleanQuery\" a tocar agora."
                else ->
                    "Qual é o cantor que queres ouvir?"
            }
            ActionPlan(
                reply = reply,
                needsClarification = false,
                clarificationQuestion = "",
                goalCompleted = true,
                actions = listOf(
                    PlannedAction(
                        action = ActionType.PLAY_MUSIC_LOCAL,
                        target = intent.source,
                        text = cleanQuery,
                        direction = intent.artistHint
                    )
                ),
                engineName = "Compreensão Natural",
                modelUsed = "workflow-music"
            )
        }
        is ResolvedIntent.SystemSettingToggle -> ActionPlan(
            reply = if (intent.enable) {
                "Vou abrir as definições de ${intent.setting} para o ligar."
            } else {
                "Vou abrir as definições de ${intent.setting} para o desligar."
            },
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(
                PlannedAction(
                    action = ActionType.SYSTEM_SETTING_TOGGLE,
                    target = intent.setting,
                    direction = if (intent.enable) "on" else "off"
                )
            ),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-settings-toggle"
        )
        is ResolvedIntent.SearchLocalFiles -> ActionPlan(
            reply = "Vou procurar os teus ficheiros \"${intent.queryOrExt.uppercase()}\".",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(
                PlannedAction(
                    action = ActionType.SEARCH_LOCAL_FILES,
                    target = intent.queryOrExt
                )
            ),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-local-files"
        )
        is ResolvedIntent.MediaControl -> ActionPlan(
            reply = when (intent.command) {
                "pause" -> "Vou pausar a música."
                "resume" -> "Vou continuar a música."
                "next" -> "A passar para a próxima música."
                "previous" -> "A voltar para a música anterior."
                "stop" -> "Vou parar a música."
                else -> "A controlar a reprodução."
            },
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.MEDIA_CONTROL, target = intent.command)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-media"
        )
        is ResolvedIntent.VolumeControl -> ActionPlan(
            reply = when (intent.direction) {
                "up" -> "A aumentar o volume."
                "down" -> "A diminuir o volume."
                else -> "A silenciar o volume."
            },
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.VOLUME_CONTROL, target = intent.direction)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-volume"
        )
        ResolvedIntent.RepeatLastAction -> ActionPlan(
            reply = "Vou repetir o último pedido.",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.REPEAT_LAST_ACTION)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-repeat"
        )
        ResolvedIntent.GoBackContext -> ActionPlan(
            reply = "A voltar atrás.",
            needsClarification = false,
            clarificationQuestion = "",
            goalCompleted = true,
            actions = listOf(PlannedAction(ActionType.GO_BACK_CONTEXT)),
            engineName = "Compreensão Natural",
            modelUsed = "workflow-back"
        )
        else -> null
    }

    private fun isAssistantSelfName(candidate: String): Boolean {
        val norm = ScreenElement.normalizeToken(candidate)
        return norm in setOf("gg", "ia gg", "gege", "gêgê", "assistente")
    }

    private fun detectInformationalOrSmallTalk(norm: String, body: String): String? {
        // Perguntas informativas sobre apps (ex.: "GG, como funciona o YouTube?") NUNCA abrem a app!
        if (informationalQuestionRegex.containsMatchIn(body) || norm.startsWith("como funciona ")) {
            return when {
                norm.contains("youtube") ->
                    "O YouTube é uma plataforma de vídeos onde podes pesquisar músicas, tutoriais, Shorts e canais. Se quiseres que eu abra e pesquise lá, diz por exemplo: GG, vai no YouTube e pesquisa Leviano."
                norm.contains("play store") ->
                    "A Play Store é a loja oficial do Android para descarregar e atualizar aplicações e jogos. Se quiseres instalar algo, diz por exemplo: GG, vai na Play Store e instala Mini Militia."
                norm.contains("explica me isso") || norm == "explica" || norm == "explica me" ->
                    "Claro! Diz-me exatamente o que queres que eu explique ou qual é a dúvida e eu respondo de forma simples."
                else -> return null // deixa perguntas abertas seguirem para o motor de IA sem abrir apps
            }
        }

        val actionKeywords = installVerbs + searchVerbs + openVerbs
        val hasActionVerb = actionKeywords.any { containsWord(norm, it) }

        // "Vamos conversar" / "Agora vamos conversar" mantém conversa sem abrir nada.
        if (norm.contains("vamos conversar") || norm == "quero conversar" || norm == "agora vamos conversar") {
            return "Claro, estamos a conversar! Podes perguntar o que quiseres ou pedir-me uma tarefa quando precisares."
        }

        if (norm == "estas ai" || norm == "estas a ouvir" || norm == "esta ai" || norm == "tás ai" || norm == "tas ai") {
            return "Sim, estou aqui a ouvir! Como posso ajudar?"
        }

        if (hasActionVerb) return null

        val mentionsApp = listOf("play store", "youtube", "whatsapp", "facebook", "gemini", "chatgpt", "definicoes")
            .any { norm.contains(it) }
        if (mentionsApp) return null

        return when {
            norm in setOf("ola", "oi", "bom dia", "boa tarde", "boa noite", "e ai", "hey", "hello") ||
                norm.startsWith("ola como") || norm.startsWith("oi tudo") || norm.contains("como estas") || norm.contains("tudo bem") ->
                "Olá! Sou a IA GG e estou pronta para conversar ou ajudar-te com o telemóvel. Como estás hoje?"
            norm.contains("quem es") || norm.contains("qual e o teu nome") || norm.contains("como te chamas") ->
                "Sou a IA GG, o teu assistente pessoal por voz no Android. Podemos conversar normalmente ou pedir-me tarefas nas tuas aplicações."
            norm in setOf("obrigado", "obrigada", "valeu", "muito obrigado", "muito obrigada") ->
                "De nada! Queres continuar a conversar ou precisas de mais alguma tarefa?"
            norm.contains("que horas") || norm.contains("que podes fazer") || norm.contains("o que sabes fazer") ->
                "Posso conversar contigo, responder a perguntas, abrir aplicações, pesquisar vídeos, ler resultados reais no ecrã e ajudar a instalar apps na Play Store."
            else -> null
        }
    }

    private fun extractSimpleOpenApp(norm: String): String? {
        val hasOpenVerb = openVerbs.any { containsWord(norm, it) }
        if (!hasOpenVerb) return null
        if (installVerbs.any { containsWord(norm, it) }) return null
        val matched = knownAppAliases.firstOrNull { (alias, _) -> norm.contains(alias) } ?: return null
        val informalOnly = setOf("mete", "coloca", "poe", "bota", "puxa", "larga")
        val hasStrictOpenVerb = listOf("abre", "abrir", "entra", "entrar", "vai", "ir", "lanca", "lancar", "inicia", "iniciar")
            .any { containsWord(norm, it) }
        // Para verbos informais ("mete o WhatsApp", "põe o YouTube"), evita confundir com "mete música no YouTube".
        if (!hasStrictOpenVerb && informalOnly.any { containsWord(norm, it) }) {
            val remainder = norm
                .replace(Regex("""\b(${informalOnly.joinToString("|")}|o|a|os|as|no|na|um|uma|por\s+favor|agora|ja|ai|aí)\b"""), "")
                .replace(matched.first, "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (remainder.isNotBlank()) return null
        } else if (listOf("pesquisa", "pesquisar", "procura", "procurar", "busca", "buscar", "encontra", "encontrar", "toca", "mostra")
                .any { containsWord(norm, it) }
        ) {
            return null
        }
        return matched.second
    }

    private fun extractAmbiguousAppSuggestion(norm: String): Pair<String, String>? {
        val hasOpenVerb = openVerbs.any { containsWord(norm, it) }
        if (!hasOpenVerb) return null
        val words = norm.split(' ').filter { it.length >= 4 }
        for (word in words) {
            if (word in openVerbs || word in listOf("para", "esta", "isso", "aqui", "onde", "aplicacao", "gege")) continue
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

    private fun extractUninstallTarget(original: String, norm: String): String? {
        val hasUninstallVerb = listOf("desinstala", "desinstalar", "uninstall", "apaga a app", "apagar a app", "remove a app", "remover a app")
            .any { containsWord(norm, it) || norm.contains(it) }
        val isRemoveFromSettings = (norm.contains("definicoes") || norm.contains("configuracoes") || norm.contains("settings")) &&
            (containsWord(norm, "remove") || containsWord(norm, "remover") || containsWord(norm, "apaga") || containsWord(norm, "apagar"))
        if (!hasUninstallVerb && !isRemoveFromSettings) return null

        val patterns = listOf(
            Regex("""(?:desinstala|desinstalar|uninstall|remove|remover|apaga|apagar)\s+(?:a\s+app|o\s+app|a\s+aplicacao|o\s+aplicativo|o\s+jogo|o|a)?\s*([^,.;!?]+?)(?:\s+(?:nas|das|em|pela|pelas)\s+(?:definicoes|configuracoes|settings)|\s*[,.;!?]|$)""", RegexOption.IGNORE_CASE)
        )
        for (regex in patterns) {
            val match = regex.find(norm) ?: continue
            val raw = match.groupValues[1]
                .replace(Regex("""\b(por favor|pra mim|para mim|agora|nas definicoes|das definicoes|nas configuracoes|no telemovel)\b"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (raw.isNotBlank() && raw !in setOf("app", "aplicacao", "jogo", "isso", "ele", "ela")) {
                return toDisplayCasing(original, raw)
            }
        }
        return null
    }

    private fun extractPlayStoreInstallTarget(original: String, norm: String): Pair<String, Boolean>? {
        val mentionsPlayStore = norm.contains("play store") || norm.contains("playstore") || norm.contains("google play")
        val hasInstallVerb = installVerbs.any { containsWord(norm, it) }
        if (!hasInstallVerb) return null
        if (!mentionsPlayStore && (norm.contains("foto") || norm.contains("video") || norm.contains("musica") || norm.contains("pdf"))) {
            return null
        }

        val autoSelectFirst = openFirstRegex.containsMatchIn(norm) ||
            norm.contains("escolhe o primeiro") ||
            norm.contains("seleciona o primeiro") ||
            norm.contains("primeiro resultado") ||
            norm.contains("1o resultado") ||
            norm.contains("1º resultado")

        val patterns = listOf(
            Regex("""(?:procura|procurar|pesquisa|pesquisar|busca|buscar)\s+(?:o|a|por|pelo|pela|app|aplicacao)?\s*([^,.;!?]+?)(?:\s*[,.;!?]|\s+(?:e\s+)?(?:baixa|baixar|instala|instalar|descarrega|descarregar|escolhe|escolher|seleciona|selecionar|abre|abrir|clica|clicar)\b|$)""", RegexOption.IGNORE_CASE),
            Regex("""(?:baixa|baixar|descarrega|descarregar|instala|instalar|download|obtem|obter)(?:\s+e\s+(?:baixa|baixar|descarrega|descarregar|instala|instalar))?\s+(?:o|a|app|aplicacao|jogo)?\s*([^,.;!?]+?)(?:\s+(?:na|no|da|do|pela)\s+(?:google\s+play(?:\s*store)?|play\s*store)|\s*[,.;!?]|$)""", RegexOption.IGNORE_CASE)
        )
        for (regex in patterns) {
            val match = regex.find(norm)
            if (match != null) {
                val candidate = cleanExtractedTarget(match.groupValues[1], removePlayStore = true)
                if (candidate.isNotBlank()) return toDisplayCasing(original, candidate) to autoSelectFirst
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
        s = s.replace(Regex("""\b(baixa|baixar|instala|instalar|descarrega|descarregar|escolhe|escolher|seleciona|selecionar|por favor|pra mim|para mim|agora)\b"""), "")
        s = s.replace(Regex("""^(o|a|os|as|um|uma|app|aplicacao|aplicativo|jogo)\s+"""), "")
        return s.replace(Regex("""\s+"""), " ").trim().trim(',', '.', ';', '!', '?')
    }

    private fun cleanExtractedQuery(raw: String, aliasNorm: String): String {
        var s = raw.trim()
        s = s.replace(aliasNorm, "")
        s = s.replace(openFirstRegex, "")
        s = s.replace(Regex("""\b(e\s+mostra\s+os\s+resultados|e\s+abre\s+o\s+primeiro.*|e\s+clica\s+no\s+primeiro.*|e\s+reproduz\s+o\s+primeiro.*|e\s+toca\s+o\s+primeiro.*|e\s+depois\s+espera.*|por favor|pra mim|para mim|no|na|em|pelo|pela|e mostra os resultados|e abre|e reproduz|e toca)\b"""), "")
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

    private fun detectVolumeCommand(norm: String): String? {
        return when {
            (norm.contains("aumenta") || norm.contains("sobe") || norm.contains("mais alto")) &&
                (norm.contains("volume") || norm.contains("som")) -> "up"
            norm == "mais alto" || norm == "aumentar volume" || norm == "aumenta volume" -> "up"
            (norm.contains("diminui") || norm.contains("baixa") || norm.contains("reduz") || norm.contains("mais baixo")) &&
                (norm.contains("volume") || norm.contains("som")) -> "down"
            norm == "mais baixo" || norm == "diminuir volume" || norm == "baixar volume" -> "down"
            norm in setOf("silencia o volume", "tira o som", "mute") -> "mute"
            else -> null
        }
    }

    private fun detectMediaControlCommand(norm: String): String? {
        return when {
            norm in setOf("pausa a musica", "pausar a musica", "pausa musica", "pausar musica") -> "pause"
            norm in setOf("continua a musica", "continuar a musica", "retoma a musica", "toca de novo", "play na musica") -> "resume"
            norm in setOf("proxima musica", "musica seguinte", "passa a musica", "salta a musica", "muda de musica", "avanca a musica") -> "next"
            norm in setOf("musica anterior", "volta a musica", "anterior musica", "regressa a musica") -> "previous"
            norm in setOf("para a musica", "parar a musica", "para musica", "parar musica", "desliga a musica") -> "stop"
            else -> null
        }
    }

    private fun extractLocalMusicIntent(
        original: String,
        norm: String,
        context: ConversationContext
    ): ResolvedIntent.PlayMusicSmart? {
        val mentionsLocalFiles = norm.contains("meus ficheiros") ||
            norm.contains("nos ficheiros") ||
            norm.contains("aos meus ficheiros") ||
            norm.contains("no telemovel") ||
            norm.contains("armazenamento") ||
            norm.contains("musica guardada") ||
            norm.contains("musicas guardadas") ||
            norm.contains("musica local") ||
            norm.contains("mp3")
        if (!mentionsLocalFiles) return null
        val refersMusic = norm.contains("musica") || norm.contains("som") || norm.contains("audio") || norm.contains("mp3") || norm.contains("cancao")
        if (!refersMusic) return null

        val usesContext = norm.contains("essa musica") || norm.contains("este som") || norm.contains("a mesma")
        val extracted = if (usesContext) {
            context.resolveMusicReference().orEmpty()
        } else {
            Regex("""(?:procura|procurar|pesquisa|pesquisar|toca|tocar|poe|põe|ouvir)\s+(?:a\s+musica|o\s+som|a|o)?\s*([^,.;!?]+?)(?:\s+(?:nos|aos|no|na)\s+(?:meus\s+)?ficheiros|$)""")
                .find(norm)?.groupValues?.get(1)
                ?.replace(Regex("""\b(essa|esta|musica|som|nos|aos|meus|ficheiros|no|telemovel)\b"""), "")
                ?.replace(Regex("""\s+"""), " ")
                ?.trim()
                .orEmpty()
        }
        val query = if (extracted.isNotBlank()) toDisplayCasing(original, extracted) else context.resolveMusicReference().orEmpty()
        return ResolvedIntent.PlayMusicSmart(query = query, source = "local", artistHint = query)
    }

    private fun extractNaturalMusicIntent(
        original: String,
        norm: String,
        context: ConversationContext
    ): ResolvedIntent.PlayMusicSmart? {
        if (norm.contains("youtube") || norm.contains("spotify") || norm.contains("play store")) return null

        if (norm in setOf("procura outra musica", "outra musica", "toca outra musica", "poe outra musica", "muda para outra musica")) {
            return ResolvedIntent.PlayMusicSmart(query = "", source = "auto")
        }
        if (norm in setOf("poe uma musica", "toca uma musica", "quero ouvir musica", "mete uma musica", "coloca uma musica", "abre uma musica")) {
            return ResolvedIntent.PlayMusicSmart(query = "", source = "auto")
        }

        val hearRegex = Regex("""\b(?:quero\s+ouvir|poe|mete|toca|coloca|reproduz)\s+(?:a\s+musica\s+|o\s+som\s+|o\s+|a\s+|um\s+|uma\s+)?([^,.;!?]{2,60})""")
        val m = hearRegex.find(norm) ?: return null
        val raw = m.groupValues[1]
            .replace(Regex("""\b(no|na|do|da|por favor|pra mim|para mim|agora|ai|aí|uma musica|musica)\b"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (raw.isBlank()) return null

        val isMusicContext = norm.contains("ouvir") || norm.contains("musica") || norm.contains("som") || norm.contains("cancao") || norm.startsWith("toca ")
        if (!isMusicContext) return null

        val resolved = if (raw.contains("essa") || raw.contains("mesma")) {
            context.resolveMusicReference().orEmpty()
        } else {
            toDisplayCasing(original, raw)
        }
        if (resolved.isBlank()) return null
        return ResolvedIntent.PlayMusicSmart(query = resolved, source = "auto", artistHint = resolved)
    }

    private fun isGenericMusicRequestWithoutArtist(norm: String): Boolean {
        return norm in setOf(
            "quero ouvir uma musica", "quero ouvir musica",
            "toca uma musica", "mete uma musica", "coloca uma musica",
            "abre uma musica", "ouvir uma musica", "ouvir musica",
            "quero escutar uma musica", "quero escutar musica"
        )
    }

    private fun extractSystemSettingToggle(norm: String): ResolvedIntent.SystemSettingToggle? {
        val setting = when {
            norm.contains("bluetooth") -> "bluetooth"
            norm.contains("wi fi") || norm.contains("wifi") -> "wifi"
            norm.contains("modo aviao") || norm.contains("airplane") -> "airplane"
            norm.contains("localizacao") || norm.contains("gps") -> "location"
            norm.contains("dados moveis") -> "mobile_data"
            norm.contains("hotspot") || norm.contains("ponto de acesso") -> "hotspot"
            else -> return null
        }
        val turnOff = containsWord(norm, "desliga") || containsWord(norm, "desligar") ||
            containsWord(norm, "desativa") || containsWord(norm, "desativar")
        val turnOn = containsWord(norm, "liga") || containsWord(norm, "ligar") ||
            containsWord(norm, "ativa") || containsWord(norm, "ativar") ||
            containsWord(norm, "abre") || containsWord(norm, "abrir")
        if (!turnOn && !turnOff) return null
        return ResolvedIntent.SystemSettingToggle(setting = setting, enable = !turnOff)
    }

    private fun extractLocalFileSearch(norm: String): ResolvedIntent.SearchLocalFiles? {
        val mentionsFiles = norm.contains("ficheiro") || norm.contains("ficheiros") ||
            norm.contains("arquivo") || norm.contains("arquivos") || norm.contains("documento")
        val hasSearch = searchVerbs.any { containsWord(norm, it) } || norm.contains("onde estao") || norm.contains("abre os")
        if (!mentionsFiles || !hasSearch) return null
        if (norm.contains("musica") || norm.contains("mp3") || norm.contains("audio")) return null
        return when {
            norm.contains("pdf") -> ResolvedIntent.SearchLocalFiles("pdf")
            norm.contains("doc") || norm.contains("word") -> ResolvedIntent.SearchLocalFiles("doc")
            norm.contains("imagem") || norm.contains("foto") -> ResolvedIntent.SearchLocalFiles("image")
            norm.contains("video") -> ResolvedIntent.SearchLocalFiles("video")
            else -> ResolvedIntent.SearchLocalFiles("document")
        }
    }

    private fun extractFindAppCategory(norm: String): String? {
        val hasFind = containsWord(norm, "encontra") || containsWord(norm, "procura") ||
            containsWord(norm, "busca") || containsWord(norm, "recomenda") ||
            containsWord(norm, "sugere") || containsWord(norm, "indica")
        val mentionsApp = norm.contains("aplicacao") || norm.contains("app") ||
            norm.contains("aplicativo") || norm.contains("jogo") || norm.contains("ferramenta")
        if (!hasFind || !mentionsApp) return null
        val regex = Regex("""(?:para|de|que)\s+([a-z0-9\s]{3,50})$""")
        val m = regex.find(norm.trim().trim('.', '!', '?', ',')) ?: return null
        val purpose = m.groupValues[1]
            .replace(Regex("""\b(por favor|no telemovel|no telefone|no android|aqui|agora)\b"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return if (purpose.isNotBlank() && !purpose.contains("play store")) purpose else null
    }

    private fun containsWord(text: String, word: String): Boolean {
        return Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(text)
    }
}
