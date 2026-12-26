package com.example.iaii.accessibility

import java.text.Normalizer

data class ScreenBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

data class ScreenElement(
    val id: Int,
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val role: String,
    val isClickable: Boolean,
    val isLongClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isCheckable: Boolean,
    val isChecked: Boolean,
    val isSelected: Boolean,
    val isEnabled: Boolean,
    val isPassword: Boolean,
    val isListItem: Boolean,
    val depth: Int,
    val bounds: ScreenBounds,
    val stateDescription: String = ""
) {
    val displayLabel: String
        get() = text.ifBlank { contentDescription }.ifBlank { viewId.substringAfterLast("/") }

    private val semanticBag: String
        get() = normalizeToken("$text $contentDescription $viewId $stateDescription")

    /**
     * Identifica botões/ícones de pesquisa mesmo quando são apenas lupa (sem texto visível).
     */
    val isSearchControl: Boolean
        get() {
            val bag = semanticBag
            return (isClickable || isEditable) && searchKeywords.any { bag.contains(it) }
        }

    /**
     * Identifica botões de gosto/like em redes sociais incluindo ícones de polegar/coração.
     */
    val isLikeButton: Boolean
        get() {
            if (!isClickable) return false
            val bag = semanticBag
            if (dislikeExcludeKeywords.any { bag.contains(it) }) return false
            return likeKeywords.any { bag.contains(it) }
        }

    /**
     * Verifica de forma conservadora se um botão de gosto já está ativo para evitar retirar o gosto.
     */
    val isAlreadyLiked: Boolean
        get() {
            if (isSelected || isChecked) return true
            val stateNorm = normalizeToken("$stateDescription $contentDescription $text")
            return alreadyLikedKeywords.any { stateNorm.contains(it) }
        }

    /**
     * Identifica botões de instalação/obtenção em lojas de aplicações.
     */
    val isInstallButton: Boolean
        get() {
            if (!isClickable || !isEnabled) return false
            val labelNorm = normalizeToken("$text $contentDescription")
            if (installExcludeKeywords.any { labelNorm.contains(it) }) return false
            return installKeywords.any { labelNorm == it || labelNorm.startsWith("$it ") }
        }

    /**
     * Deteta indícios estruturais de superfície ou progresso de vídeo.
     */
    val isVideoIndicator: Boolean
        get() {
            val bag = semanticBag
            val roleLower = role.lowercase()
            return roleLower.contains("video") ||
                roleLower.contains("player") ||
                roleLower.contains("seekbar") ||
                videoKeywords.any { bag.contains(it) } ||
                durationRegex.containsMatchIn(text) ||
                durationRegex.containsMatchIn(contentDescription)
        }

    companion object {
        private val searchKeywords = listOf(
            "search", "pesquis", "procur", "buscar", "lupa", "magnif", "ic_search",
            "action_search", "menu_search", "search_bar", "search_box", "search_edit",
            "search_button", "search_icon", "find_button", "query", "explore",
            "menu_item_1"
        )
        private val likeKeywords = listOf(
            "like", "gostar", "gosto", "curtir", "curtida", "thumb", "polegar",
            "coracao", "heart", "reacao", "reaction"
        )
        private val dislikeExcludeKeywords = listOf(
            "dislike", "nao gosto", "descurtir", "unlike", "remover gosto", "retirar gosto"
        )
        private val alreadyLikedKeywords = listOf(
            "liked", "gostou", "curtido", "curtiu", "ja gostou", "retirar gosto",
            "remover gosto", "unlike", "selecionado", "selected", "ativo", "active"
        )
        private val installKeywords = listOf(
            "instalar", "install", "obter", "get", "baixar", "transferir"
        )
        private val installExcludeKeywords = listOf(
            "desinstalar", "uninstall", "cancelar", "cancel", "abrir", "open", "atualizar", "update",
            "a instalar", "installing", "instalado", "installed", "pendente", "pending",
            "indisponivel", "unavailable", "incompativel", "incompatible"
        )
        private val videoKeywords = listOf(
            "exoplayer", "playerview", "videoview", "reels", "shorts", "tiktok",
            "reproduzir", "pausar", "play", "pause", "barra de progresso", "seekbar"
        )
        private val durationRegex = Regex("""\b\d{1,2}:\d{2}(:\d{2})?\b""")

        fun normalizeToken(raw: String): String {
            val decomposed = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
            return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()
        }
    }
}

data class TabInfo(
    val index: Int,
    val total: Int,
    val label: String,
    val isSelected: Boolean,
    val elementId: Int
)

/**
 * Representação puramente textual e estrutural do ecrã obtida via AccessibilityService.
 * Nunca armazena imagens, bitmaps ou capturas de ecrã.
 */
data class ScreenSnapshot(
    val packageName: String,
    val windowTitle: String,
    val isDialog: Boolean,
    val elements: List<ScreenElement>,
    val tabs: List<TabInfo>,
    val canScrollUp: Boolean,
    val canScrollDown: Boolean,
    val canScrollLeft: Boolean,
    val canScrollRight: Boolean,
    val fingerprint: String,
    val capturedAtMs: Long
) {
    val currentTab: TabInfo?
        get() = tabs.firstOrNull { it.isSelected }

    val hasVideoPlayer: Boolean
        get() = elements.any { it.isVideoIndicator }

    fun toCompactTextSummary(maxElements: Int = 60): String {
        val sb = StringBuilder()
        sb.appendLine("APP_ATUAL: $packageName")
        if (windowTitle.isNotBlank()) sb.appendLine("JANELA: $windowTitle")
        if (isDialog) sb.appendLine("DIALOGO_ATIVO: sim")
        if (hasVideoPlayer) sb.appendLine("VIDEO_DETETADO: sim")
        if (tabs.isNotEmpty()) {
            val currentIdx = currentTab?.let { "${it.index + 1}/${tabs.size}" } ?: "desconhecido"
            val tabLabels = tabs.joinToString(" | ") {
                if (it.isSelected) "[${it.label}*]" else it.label
            }
            sb.appendLine("SEPARADORES ($currentIdx): $tabLabels")
        }
        sb.appendLine("SCROLL: cima=$canScrollUp baixo=$canScrollDown esquerda=$canScrollLeft direita=$canScrollRight")
        sb.appendLine("ELEMENTOS:")
        elements.take(maxElements).forEach { el ->
            val label = el.displayLabel.take(90)
            if (label.isNotBlank() || el.isEditable || el.isScrollable || el.isSearchControl || el.isLikeButton) {
                val flags = buildList {
                    if (el.isClickable) add("clicavel")
                    if (el.isEditable) add("campo")
                    if (el.isScrollable) add("scroll")
                    if (el.isSelected) add("ativo")
                    if (el.isCheckable) add(if (el.isChecked) "marcado" else "desmarcado")
                    if (el.isSearchControl) add("pesquisa")
                    if (el.isLikeButton) add(if (el.isAlreadyLiked) "gosto_ativo" else "gosto")
                    if (el.isInstallButton) add("instalar")
                    if (el.isListItem) add("lista")
                    if (!el.isEnabled) add("inativo")
                    if (el.stateDescription.isNotBlank()) add("estado=${el.stateDescription.take(28)}")
                }.joinToString(",")
                sb.appendLine("#${el.id} [${el.role}] \"$label\" {$flags}")
            }
        }
        return sb.toString().trim()
    }
}
