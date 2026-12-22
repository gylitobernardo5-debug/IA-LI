package com.example.iaii.applications

import java.text.Normalizer
import kotlin.math.min

/**
 * Resolve nomes aproximados e descrições naturais em português
 * (ex: "aquela aplicação onde falo com as pessoas") sem enviar a lista
 * completa de aplicações para servidores externos.
 */
object AppFuzzyMatcher {

    private val intentCategoryKeywords: Map<String, List<String>> = mapOf(
        "messaging" to listOf("falar com as pessoas", "conversar", "conversa", "mensagens", "mensagem", "chat", "mandar recado", "falar com", "whats"),
        "browser" to listOf("navegador", "internet", "pesquisar na web", "site", "browser", "abrir google", "chrome"),
        "settings" to listOf("definicoes", "configuracoes", "ajustes", "wi-fi", "wifi", "bluetooth", "sistema", "settings"),
        "phone" to listOf("telefone", "ligar", "chamada", "chamar", "discador", "phone", "call"),
        "camera" to listOf("camara", "camera", "fotografia", "foto", "tirar foto", "gravar video"),
        "gallery" to listOf("galeria", "fotos", "imagens", "album", "gallery"),
        "email" to listOf("email", "e-mail", "correio", "gmail", "mail"),
        "maps" to listOf("mapa", "mapas", "direcoes", "gps", "localizacao", "maps"),
        "music" to listOf("musica", "som", "spotify", "tocar musica", "audio"),
        "video" to listOf("video", "videos", "youtube", "ver video"),
        "finance" to listOf("dinheiro", "banco", "m-pesa", "mpesa", "e-mola", "emola", "mkesh", "pagamento", "carteira", "saldo"),
        "social" to listOf("rede social", "redes sociais", "publicar", "instagram", "facebook", "tiktok"),
        "notes" to listOf("notas", "apontamentos", "bloco de notas", "notes"),
        "calculator" to listOf("calculadora", "conta", "calcular", "calculator")
    )

    private val packageCategoryPatterns: Map<String, List<String>> = mapOf(
        "messaging" to listOf("whatsapp", "telegram", "signal", "messenger", "viber", "messaging", "sms", "mms", "orca"),
        "browser" to listOf("chrome", "firefox", "opera", "brave", "edge", "browser", "safari", "vivaldi", "duckduckgo"),
        "settings" to listOf("com.android.settings", "settings"),
        "phone" to listOf("dialer", "telecom", "phone", "call"),
        "camera" to listOf("camera", "opencamera"),
        "gallery" to listOf("gallery", "photos", "album"),
        "email" to listOf("gmail", "outlook", "mail", "email", "spark"),
        "maps" to listOf("maps", "waze", "osmand", "navigation"),
        "music" to listOf("spotify", "music", "deezer", "tidal", "soundcloud", "vlc"),
        "video" to listOf("youtube", "netflix", "twitch", "video"),
        "finance" to listOf("mpesa", "emola", "mkesh", "bank", "banco", "bci", "millennium", "bim", "standardbank", "wallet", "pay"),
        "social" to listOf("instagram", "facebook", "twitter", "tiktok", "linkedin", "threads", "snapchat"),
        "notes" to listOf("keep", "notes", "notion", "obsidian", "evernote"),
        "calculator" to listOf("calculator", "calc")
    )

    fun inferCategoryHint(packageName: String, label: String): String {
        val combined = normalize("$packageName $label")
        for ((category, patterns) in packageCategoryPatterns) {
            if (patterns.any { combined.contains(it) }) {
                return category
            }
        }
        return "other"
    }

    fun normalize(input: String): String {
        val decomposed = Normalizer.normalize(input.lowercase(), Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun findRelevantCandidates(
        query: String,
        apps: List<InstalledApp>,
        limit: Int = 6
    ): List<AppMatchCandidate> {
        val normalizedQuery = normalize(query)
        if (normalizedQuery.isBlank()) return emptyList()

        val inferredCategories = intentCategoryKeywords.entries
            .filter { (_, keywords) -> keywords.any { normalizedQuery.contains(it) } }
            .map { it.key }
            .toSet()

        val queryTokens = normalizedQuery.split(" ").filter { it.length >= 2 }

        return apps.asSequence()
            .filter { it.isLaunchable }
            .mapNotNull { app ->
                val score = scoreApp(app, normalizedQuery, queryTokens, inferredCategories)
                if (score > 0) AppMatchCandidate(app, score) else null
            }
            .sortedWith(compareByDescending<AppMatchCandidate> { it.score }.thenBy { it.app.label.lowercase() })
            .take(limit)
            .toList()
    }

    fun resolve(query: String, apps: List<InstalledApp>): AppMatchResult {
        val candidates = findRelevantCandidates(query, apps, limit = 5)
        if (candidates.isEmpty()) return AppMatchResult.NotFound
        val top = candidates.first()
        if (top.score >= 95 && (candidates.size == 1 || top.score - candidates[1].score >= 20)) {
            return AppMatchResult.Exact(top.app)
        }
        val close = candidates.filter { top.score - it.score <= 18 }
        return if (close.size == 1 && top.score >= 55) {
            AppMatchResult.Exact(top.app)
        } else {
            AppMatchResult.Ambiguous(close.map { it.app })
        }
    }

    private fun scoreApp(
        app: InstalledApp,
        normalizedQuery: String,
        queryTokens: List<String>,
        inferredCategories: Set<String>
    ): Int {
        val label = app.normalizedLabel
        val pkg = normalize(app.packageName)

        if (label == normalizedQuery || pkg == normalizedQuery) return 100
        if (label.isNotBlank() && normalizedQuery.contains(label) && label.length >= 3) return 96
        if (normalizedQuery.length >= 3 && label.startsWith(normalizedQuery)) return 90
        if (normalizedQuery.length >= 3 && label.contains(normalizedQuery)) return 82

        var score = 0
        if (app.categoryHint != "other" && app.categoryHint in inferredCategories) {
            score = maxOf(score, 62)
        }

        val labelTokens = label.split(" ").filter { it.isNotBlank() }
        var matchedTokenScore = 0
        for (q in queryTokens) {
            if (q in setOf("abre", "abrir", "entra", "entrar", "vai", "aplicacao", "app", "aquela", "onde", "eu", "para", "com", "na", "no", "em", "de", "do", "da", "os", "as")) {
                continue
            }
            when {
                labelTokens.any { it == q } -> matchedTokenScore = maxOf(matchedTokenScore, 75)
                labelTokens.any { it.startsWith(q) && q.length >= 3 } -> matchedTokenScore = maxOf(matchedTokenScore, 65)
                pkg.contains(q) && q.length >= 4 -> matchedTokenScore = maxOf(matchedTokenScore, 60)
                else -> {
                    val bestDist = labelTokens.minOfOrNull { levenshtein(it, q) } ?: Int.MAX_VALUE
                    if (q.length >= 4 && bestDist <= 1) {
                        matchedTokenScore = maxOf(matchedTokenScore, 68)
                    } else if (q.length >= 6 && bestDist <= 2) {
                        matchedTokenScore = maxOf(matchedTokenScore, 55)
                    }
                }
            }
        }
        return maxOf(score, matchedTokenScore)
    }

    internal fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = min(min(curr[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }
}
