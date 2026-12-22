package com.example.iaii.accessibility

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
    val bounds: ScreenBounds
) {
    val displayLabel: String
        get() = text.ifBlank { contentDescription }.ifBlank { viewId.substringAfterLast("/") }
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

    fun toCompactTextSummary(maxElements: Int = 55): String {
        val sb = StringBuilder()
        sb.appendLine("APP_ATUAL: $packageName")
        if (windowTitle.isNotBlank()) sb.appendLine("JANELA: $windowTitle")
        if (isDialog) sb.appendLine("DIALOGO_ATIVO: sim")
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
            if (label.isNotBlank() || el.isEditable || el.isScrollable) {
                val flags = buildList {
                    if (el.isClickable) add("clicavel")
                    if (el.isEditable) add("campo")
                    if (el.isScrollable) add("scroll")
                    if (el.isSelected) add("ativo")
                    if (el.isCheckable) add(if (el.isChecked) "marcado" else "desmarcado")
                    if (el.isListItem) add("lista")
                    if (!el.isEnabled) add("inativo")
                }.joinToString(",")
                sb.appendLine("#${el.id} [${el.role}] \"$label\" {$flags}")
            }
        }
        return sb.toString().trim()
    }
}
