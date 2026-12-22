package com.example.iaii.accessibility

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

/**
 * Converte a árvore nativa AccessibilityNodeInfo num ScreenSnapshot estruturado,
 * sem utilizar capturas de ecrã ou fotografias.
 */
object ScreenNodeParser {

    private const val MAX_NODES = 220
    private const val MAX_DEPTH = 20

    fun parse(root: AccessibilityNodeInfo?, windowTitle: String = ""): ScreenSnapshot? {
        if (root == null) return null

        val packageName = root.packageName?.toString().orEmpty()
        val elements = mutableListOf<ScreenElement>()
        var isDialog = false
        var canScrollUp = false
        var canScrollDown = false
        var canScrollLeft = false
        var canScrollRight = false

        fun traverse(node: AccessibilityNodeInfo?, depth: Int, inList: Boolean) {
            if (node == null || elements.size >= MAX_NODES || depth > MAX_DEPTH) return

            val className = node.className?.toString().orEmpty()
            val shortRole = simplifyRole(className)
            if (shortRole == "Dialog" || className.contains("AlertDialog", ignoreCase = true)) {
                isDialog = true
            }

            if (node.isScrollable) {
                val actions = node.actionList
                if (actions.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }) {
                    if (isHorizontalContainer(className)) canScrollRight = true else canScrollDown = true
                }
                if (actions.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }) {
                    if (isHorizontalContainer(className)) canScrollLeft = true else canScrollUp = true
                }
                if (!canScrollDown && !canScrollRight) {
                    if (isHorizontalContainer(className)) canScrollRight = true else canScrollDown = true
                }
            }

            val rect = Rect()
            node.getBoundsInScreen(rect)

            val rawText = node.text?.toString().orEmpty().trim()
            val rawDesc = node.contentDescription?.toString().orEmpty().trim()
            val rawStateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                node.stateDescription?.toString().orEmpty().trim()
            } else {
                ""
            }
            val viewId = node.viewIdResourceName.orEmpty()
            val isVideoClass = className.contains("VideoView", ignoreCase = true) ||
                className.contains("PlayerView", ignoreCase = true) ||
                className.contains("ExoPlayer", ignoreCase = true) ||
                className.contains("SeekBar", ignoreCase = true)

            val isRelevant = rawText.isNotEmpty() ||
                rawDesc.isNotEmpty() ||
                rawStateDesc.isNotEmpty() ||
                node.isClickable ||
                node.isEditable ||
                node.isScrollable ||
                node.isCheckable ||
                node.isSelected ||
                shortRole == "Tab" ||
                isVideoClass

            val childIsList = inList ||
                className.contains("RecyclerView", ignoreCase = true) ||
                className.contains("ListView", ignoreCase = true) ||
                className.contains("ScrollView", ignoreCase = true)

            if (isRelevant && node.isVisibleToUser) {
                val nextId = elements.size + 1
                elements.add(
                    ScreenElement(
                        id = nextId,
                        text = if (node.isPassword) "" else rawText,
                        contentDescription = if (node.isPassword) "" else rawDesc,
                        viewId = viewId,
                        role = shortRole,
                        isClickable = node.isClickable,
                        isLongClickable = node.isLongClickable,
                        isEditable = node.isEditable,
                        isScrollable = node.isScrollable,
                        isCheckable = node.isCheckable,
                        isChecked = node.isChecked,
                        isSelected = node.isSelected,
                        isEnabled = node.isEnabled,
                        isPassword = node.isPassword,
                        isListItem = inList && node.isClickable,
                        depth = depth,
                        bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom),
                        stateDescription = if (node.isPassword) "" else rawStateDesc
                    )
                )
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i)
                traverse(child, depth + 1, childIsList)
            }
        }

        traverse(root, 0, false)

        val tabElements = elements.filter { el ->
            el.role == "Tab" ||
                el.viewId.contains("tab", ignoreCase = true) && el.isClickable && el.displayLabel.isNotBlank()
        }
        val tabs = tabElements.mapIndexed { idx, el ->
            TabInfo(
                index = idx,
                total = tabElements.size,
                label = el.displayLabel.ifBlank { "Separador ${idx + 1}" },
                isSelected = el.isSelected,
                elementId = el.id
            )
        }

        val fingerprint = computeFingerprint(packageName, elements)
        return ScreenSnapshot(
            packageName = packageName,
            windowTitle = windowTitle,
            isDialog = isDialog,
            elements = elements,
            tabs = tabs,
            canScrollUp = canScrollUp,
            canScrollDown = canScrollDown,
            canScrollLeft = canScrollLeft,
            canScrollRight = canScrollRight,
            fingerprint = fingerprint,
            capturedAtMs = System.currentTimeMillis()
        )
    }

    fun computeFingerprint(packageName: String, elements: List<ScreenElement>): String {
        val signature = buildString {
            append(packageName).append("|")
            elements.take(45).forEach { el ->
                append(el.role).append(":")
                append(el.displayLabel.take(24)).append(":")
                append(if (el.isSelected) "1" else "0").append(":")
                append(el.stateDescription.take(12)).append(";")
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun simplifyRole(className: String): String {
        return when {
            className.contains("Tab") -> "Tab"
            className.contains("EditText") -> "CampoTexto"
            className.contains("Button") -> "Botao"
            className.contains("Switch") || className.contains("Toggle") -> "Interruptor"
            className.contains("CheckBox") -> "CaixaSelecao"
            className.contains("RadioButton") -> "Opcao"
            className.contains("SeekBar") -> "SeekBar"
            className.contains("VideoView") || className.contains("PlayerView") || className.contains("ExoPlayer") -> "VideoPlayer"
            className.contains("Dialog") -> "Dialog"
            className.contains("RecyclerView") || className.contains("ListView") -> "Lista"
            className.contains("ViewPager") -> "Paginas"
            className.contains("ScrollView") -> "Scroll"
            className.contains("ImageView") -> "Icone"
            className.contains("TextView") -> "Texto"
            else -> className.substringAfterLast(".").ifBlank { "Elemento" }
        }
    }

    private fun isHorizontalContainer(className: String): Boolean {
        return className.contains("ViewPager", ignoreCase = true) ||
            className.contains("HorizontalScrollView", ignoreCase = true) ||
            className.contains("TabLayout", ignoreCase = true)
    }
}
