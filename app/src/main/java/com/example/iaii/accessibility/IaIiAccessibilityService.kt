package com.example.iaii.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

sealed interface CaptureScreenshotOutcome {
    data class Success(val jpegBase64: String, val width: Int, val height: Int) : CaptureScreenshotOutcome
    data class Error(val reason: String) : CaptureScreenshotOutcome
}

/**
 * Serviço nativo de acessibilidade da IA GG.
 * Lê prioritariamente a árvore acessível de texto e estrutura.
 * Captura pontual de ecrã em memória (sem gravar em disco) só é acionada se o utilizador
 * ativar explicitamente a leitura visual opcional (OCR/IA) nas Definições.
 */
class IaIiAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastContentParseMs: Long = 0L

    private var serviceScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val snapshotRefreshInFlight = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceScope.cancel()
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        snapshotRefreshInFlight.set(false)
        instance = this
        _isConnected.value = true
        scheduleSnapshotRefresh()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        val now = System.currentTimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastContentParseMs = now
                scheduleSnapshotRefresh()
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // Evita saturar a thread principal (20-60 eventos/s) no Itel A50 / ARMv7.
                if (now - lastContentParseMs >= CONTENT_EVENT_THROTTLE_MS) {
                    lastContentParseMs = now
                    scheduleSnapshotRefresh()
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        _isConnected.value = false
        serviceScope.cancel()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        _isConnected.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun scheduleSnapshotRefresh() {
        if (!snapshotRefreshInFlight.compareAndSet(false, true)) return
        serviceScope.launch {
            try {
                captureCurrentSnapshot()
            } finally {
                snapshotRefreshInFlight.set(false)
            }
        }
    }

    fun captureCurrentSnapshot(): ScreenSnapshot? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val snapshot = ScreenNodeParser.parse(root)
        if (snapshot != null) {
            val prev = _currentSnapshot.value
            if (prev == null || prev.fingerprint != snapshot.fingerprint || prev.packageName != snapshot.packageName) {
                _currentSnapshot.value = snapshot
            }
        }
        return snapshot
    }

    /**
     * Captura pontual e efémera do ecrã em memória (JPEG reduzido, sem gravar em ficheiro).
     * Deve ser chamada APENAS quando o utilizador ativou explicitamente a leitura visual opcional
     * e a árvore acessível não contém elementos suficientes.
     */
    suspend fun captureAuthorizedScreenshotJpegBase64(
        maxWidthPx: Int = 720,
        quality: Int = 72
    ): CaptureScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return CaptureScreenshotOutcome.Error("Captura visual por acessibilidade requer Android 11 ou superior.")
        }
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            serviceScope.launch {
                                val hwBuffer = result.hardwareBuffer
                                var rawBmp: Bitmap? = null
                                var softBmp: Bitmap? = null
                                var scaledBmp: Bitmap? = null
                                try {
                                    rawBmp = Bitmap.wrapHardwareBuffer(hwBuffer, result.colorSpace)
                                    softBmp = rawBmp?.copy(Bitmap.Config.ARGB_8888, false)
                                    if (softBmp == null) {
                                        if (cont.isActive) {
                                            cont.resume(CaptureScreenshotOutcome.Error("Não consegui converter a captura do ecrã em memória."))
                                        }
                                        return@launch
                                    }
                                    val targetBmp = if (softBmp.width > maxWidthPx && softBmp.width > 0) {
                                        val ratio = maxWidthPx.toFloat() / softBmp.width.toFloat()
                                        val targetH = (softBmp.height * ratio).toInt().coerceAtLeast(1)
                                        scaledBmp = Bitmap.createScaledBitmap(softBmp, maxWidthPx, targetH, true)
                                        scaledBmp
                                    } else {
                                        softBmp
                                    }
                                    val out = ByteArrayOutputStream()
                                    targetBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 90), out)
                                    val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                    if (cont.isActive) {
                                        cont.resume(CaptureScreenshotOutcome.Success(encoded, targetBmp.width, targetBmp.height))
                                    }
                                } catch (e: OutOfMemoryError) {
                                    if (cont.isActive) {
                                        cont.resume(CaptureScreenshotOutcome.Error("Memória insuficiente para ler a imagem do ecrã."))
                                    }
                                } catch (e: Exception) {
                                    if (cont.isActive) {
                                        cont.resume(CaptureScreenshotOutcome.Error("Falha ao processar a captura: ${e.localizedMessage ?: "erro interno"}"))
                                    }
                                } finally {
                                    scaledBmp?.takeIf { it !== softBmp }?.recycle()
                                    softBmp?.recycle()
                                    rawBmp?.recycle()
                                    runCatching { hwBuffer.close() }
                                }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            val msg = when (errorCode) {
                                ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                                    "O ecrã atual está protegido pelo sistema (FLAG_SECURE) e não permite leitura visual."
                                ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                                    "Aguarda um instante antes de tentar nova leitura visual do ecrã."
                                ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
                                    "Permissão de captura via acessibilidade indisponível neste dispositivo."
                                else ->
                                    "Não foi possível capturar o ecrã (código $errorCode)."
                            }
                            if (cont.isActive) {
                                cont.resume(CaptureScreenshotOutcome.Error(msg))
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                if (cont.isActive) {
                    cont.resume(CaptureScreenshotOutcome.Error("Erro ao iniciar leitura visual: ${e.localizedMessage ?: "indisponível"}"))
                }
            }
        }
    }

    fun findAndClick(target: String, longClick: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val normalizedTarget = ScreenElement.normalizeToken(target)
        if (normalizedTarget.isEmpty()) return false

        val node = findMatchingNode(root, normalizedTarget) ?: return false
        return clickNodeOrParent(node, longClick)
    }

    suspend fun clickElementBounds(bounds: ScreenBounds, longPress: Boolean = false): Boolean {
        if (bounds.width <= 0 || bounds.height <= 0) return false
        val cx = bounds.centerX.toFloat().coerceAtLeast(1f)
        val cy = bounds.centerY.toFloat().coerceAtLeast(1f)
        val path = Path().apply { moveTo(cx, cy) }
        val duration = if (longPress) 550L else 60L
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()
        return dispatchGestureSuspend(gesture)
    }

    suspend fun findAndClickWithFallback(target: String, longClick: Boolean = false): Boolean {
        if (findAndClick(target, longClick)) return true
        val snapshot = captureCurrentSnapshot() ?: return false
        val norm = ScreenElement.normalizeToken(target)
        val match = snapshot.elements.firstOrNull {
            ScreenElement.normalizeToken(it.displayLabel) == norm
        } ?: snapshot.elements.firstOrNull {
            ScreenElement.normalizeToken(it.displayLabel).contains(norm) ||
                ScreenElement.normalizeToken(it.viewId).contains(norm)
        } ?: return false
        return clickElementBounds(match.bounds, longClick)
    }

    /**
     * Procura ícones ou campos de pesquisa (incluindo lupa sem texto) e clica no primeiro válido.
     */
    suspend fun findAndClickSearch(): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root != null) {
            val liveSearch = findLiveSearchNode(root)
            if (liveSearch != null) {
                val (labelNode, clickableOwner) = liveSearch
                if (runCatching { clickableOwner.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
                val r = android.graphics.Rect()
                runCatching { clickableOwner.getBoundsInScreen(r) }
                if (r.width() > 0 && r.height() > 0) {
                    if (clickElementBounds(ScreenBounds(r.left, r.top, r.right, r.bottom))) return true
                }
                if (runCatching { labelNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
            }
        }
        val snapshot = captureCurrentSnapshot() ?: return false
        val editableSearch = snapshot.elements.firstOrNull { it.isEditable && it.isSearchControl }
        if (editableSearch != null) {
            if (clickElementByBoundsOrLabel(editableSearch)) return true
        }
        val searchIcon = snapshot.elements.firstOrNull { it.isSearchControl }
        if (searchIcon != null) {
            if (clickElementByBoundsOrLabel(searchIcon)) return true
        }
        return false
    }

    private fun findLiveSearchNode(root: AccessibilityNodeInfo): Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? {
        val searchTokens = listOf("pesquisar", "pesquisa", "search", "procurar", "buscar")
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var fallbackMatch: Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? = null
        while (queue.isNotEmpty() && visited < MAX_SEARCH_NODES) {
            val node = queue.removeFirst()
            visited++
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            val enabled = runCatching { node.isEnabled }.getOrDefault(false)
            if (visible && enabled) {
                val t = ScreenElement.normalizeToken(runCatching { node.text?.toString().orEmpty() }.getOrDefault(""))
                val d = ScreenElement.normalizeToken(runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault(""))
                val vid = ScreenElement.normalizeToken(runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault(""))
                val isSearchMatch = searchTokens.any { tok -> t.contains(tok) || d.contains(tok) || vid.contains(tok) }
                if (isSearchMatch) {
                    val owner = findClickableEnabledAncestor(node)
                    if (owner != null) {
                        val isEditable = runCatching { node.isEditable }.getOrDefault(false)
                        if (isEditable) return node to owner
                        if (fallbackMatch == null) fallbackMatch = node to owner
                    }
                }
            }
            val count = runCatching { node.childCount }.getOrDefault(0).coerceAtLeast(0)
            for (i in 0 until count) {
                runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it) }
            }
        }
        return fallbackMatch
    }

    /**
     * Devolve botões de gosto/like visíveis e indica se já estão ativos.
     */
    fun findLikeButtons(): List<ScreenElement> {
        val snapshot = captureCurrentSnapshot() ?: return emptyList()
        return snapshot.elements.filter { it.isLikeButton }
    }

    /**
     * Procura o botão "Instalar" / "Install" / "Obter" directamente na árvore viva de acessibilidade.
     * Suporta layouts modernos da Play Store onde o texto está num filho não-clicável dentro de um botão clicável.
     */
    fun findInstallButton(): ScreenElement? {
        val root = rootInActiveWindow
        if (root != null) {
            val found = findLiveInstallButtonNode(root)
            if (found != null) {
                val rect = android.graphics.Rect()
                found.second.getBoundsInScreen(rect)
                val label = found.first.text?.toString().orEmpty()
                    .ifBlank { found.first.contentDescription?.toString().orEmpty() }
                    .ifBlank { "Instalar" }
                if (rect.width() > 0 && rect.height() > 0) {
                    return ScreenElement(
                        id = 0,
                        text = label,
                        contentDescription = found.first.contentDescription?.toString().orEmpty(),
                        viewId = found.second.viewIdResourceName.orEmpty(),
                        role = "Botão",
                        isClickable = true,
                        isLongClickable = found.second.isLongClickable,
                        isEditable = false,
                        isScrollable = false,
                        isCheckable = found.second.isCheckable,
                        isChecked = found.second.isChecked,
                        isSelected = found.second.isSelected,
                        isEnabled = found.second.isEnabled,
                        isPassword = found.second.isPassword,
                        isListItem = false,
                        depth = 0,
                        bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom)
                    )
                }
            }
        }
        val snapshot = captureCurrentSnapshot() ?: return null
        return snapshot.elements.firstOrNull { it.isInstallButton && it.bounds.width > 0 && it.bounds.height > 0 }
    }

    private fun findLiveInstallButtonNode(root: AccessibilityNodeInfo): Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? {
        val exactTargets = setOf("instalar", "install", "obter", "get")
        val excluded = listOf(
            "desinstalar", "uninstall", "cancelar", "cancel", "abrir", "open",
            "atualizar", "update", "a instalar", "installing", "instalado", "installed",
            "pendente", "pending", "indisponivel", "incompativel", "como instalar"
        )
        var exactMatch: Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? = null
        var prefixMatch: Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_SEARCH_NODES) {
            val node = queue.removeFirst()
            visited++
            val isVisible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            val isEnabled = runCatching { node.isEnabled }.getOrDefault(false)
            if (isVisible && isEnabled) {
                val t = ScreenElement.normalizeToken(runCatching { node.text?.toString().orEmpty() }.getOrDefault(""))
                val d = ScreenElement.normalizeToken(runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault(""))
                val s = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ScreenElement.normalizeToken(runCatching { node.stateDescription?.toString().orEmpty() }.getOrDefault(""))
                } else {
                    ""
                }
                val raw = t.ifBlank { d }
                if (raw.isNotBlank() && excluded.none { raw.contains(it) || t.contains(it) || d.contains(it) || s.contains(it) }) {
                    val clickableOwner = findClickableEnabledAncestor(node)
                    if (clickableOwner != null) {
                        val isExact = t in exactTargets || d in exactTargets
                        val isPrefix = exactTargets.any { raw.startsWith("$it ") || t.startsWith("$it ") || d.startsWith("$it ") }
                        if (isExact) {
                            val r = android.graphics.Rect()
                            runCatching { clickableOwner.getBoundsInScreen(r) }
                            if (r.width() > 0 && r.height() > 0) {
                                exactMatch = node to clickableOwner
                                break
                            }
                        } else if (isPrefix && prefixMatch == null) {
                            val r = android.graphics.Rect()
                            runCatching { clickableOwner.getBoundsInScreen(r) }
                            if (r.width() > 0 && r.height() > 0) {
                                prefixMatch = node to clickableOwner
                            }
                        }
                    }
                }
            }
            val count = runCatching { node.childCount }.getOrDefault(0).coerceAtLeast(0)
            for (i in 0 until count) {
                runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it) }
            }
        }
        return exactMatch ?: prefixMatch
    }

    private fun findClickableEnabledAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cursor: AccessibilityNodeInfo? = node
        var depth = 0
        while (cursor != null && depth < 7) {
            val clickable = runCatching { cursor.isClickable }.getOrDefault(false)
            val enabled = runCatching { cursor.isEnabled }.getOrDefault(false)
            val visible = runCatching { cursor.isVisibleToUser }.getOrDefault(false)
            if (clickable && enabled && visible) {
                return cursor
            }
            cursor = runCatching { cursor.parent }.getOrNull()
            depth++
        }
        return null
    }

    /**
     * Submete pesquisa através da ação IME ENTER (API 30+) ou clicando num botão de pesquisa.
     */
    suspend fun performImeSearch(): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = findFocusedEditableNode(root) ?: findFirstEditableNode(root)
        if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return true
            }
        }
        // Fallback: procura botão "Pesquisar" / "Search" / "Ir"
        val searchLabels = listOf("pesquisar", "search", "procurar", "ir", "go")
        for (label in searchLabels) {
            if (findAndClick(label)) return true
        }
        return false
    }

    /**
     * Avança para o próximo vídeo (scroll vertical ou gesto swipe para cima).
     */
    suspend fun findNextVideo(): Boolean {
        return if (scroll("down")) {
            true
        } else {
            performSwipe("down")
        }
    }

    fun typeText(target: String, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val normalizedTarget = ScreenElement.normalizeToken(target)
        val editableNode = if (normalizedTarget.isBlank()) {
            findFocusedEditableNode(root) ?: findFirstEditableNode(root)
        } else {
            findMatchingNode(root, normalizedTarget)?.takeIf { it.isEditable }
                ?: findFocusedEditableNode(root)
                ?: findFirstEditableNode(root)
        } ?: return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return editableNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scroll(direction: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val scrollable = findScrollableNode(root) ?: return false
        val action = when (direction.lowercase()) {
            "up", "cima", "left", "esquerda", "previous", "anterior" ->
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else ->
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        return scrollable.performAction(action)
    }

    suspend fun performSwipe(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val (startX, startY, endX, endY) = when (direction.lowercase()) {
            "down", "baixo" -> listOf(w * 0.5f, h * 0.74f, w * 0.5f, h * 0.24f)
            "up", "cima" -> listOf(w * 0.5f, h * 0.26f, w * 0.5f, h * 0.76f)
            "right", "direita", "next", "seguinte" -> listOf(w * 0.84f, h * 0.5f, w * 0.16f, h * 0.5f)
            "left", "esquerda", "previous", "anterior" -> listOf(w * 0.16f, h * 0.5f, w * 0.84f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f)
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
            .build()

        return dispatchGestureSuspend(gesture)
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    private suspend fun clickElementByBoundsOrLabel(element: ScreenElement): Boolean {
        val label = element.text.ifBlank { element.contentDescription }
        if (label.isNotBlank() && findAndClick(label)) return true
        return clickElementBounds(element.bounds)
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo, longClick: Boolean): Boolean {
        var cursor: AccessibilityNodeInfo? = node
        val actionId = if (longClick) {
            AccessibilityNodeInfo.ACTION_LONG_CLICK
        } else {
            AccessibilityNodeInfo.ACTION_CLICK
        }
        while (cursor != null) {
            val isCapable = if (longClick) cursor.isLongClickable else cursor.isClickable
            if (isCapable && cursor.performAction(actionId)) {
                return true
            }
            cursor = cursor.parent
        }
        return node.performAction(actionId)
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        return suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }
    }

    private fun findMatchingNode(root: AccessibilityNodeInfo, targetLower: String): AccessibilityNodeInfo? {
        var exactNonClickable: AccessibilityNodeInfo? = null
        var partialClickable: AccessibilityNodeInfo? = null
        var partialAny: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_SEARCH_NODES) {
            val node = queue.removeFirst()
            visited++
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) continue
            val text = ScreenElement.normalizeToken(runCatching { node.text?.toString().orEmpty() }.getOrDefault(""))
            val desc = ScreenElement.normalizeToken(runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault(""))
            val viewId = ScreenElement.normalizeToken(runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault(""))
            val isExact = text == targetLower || desc == targetLower
            if (isExact) {
                if (runCatching { node.isEnabled }.getOrDefault(false) && findClickableEnabledAncestor(node) != null) {
                    return node
                }
                if (exactNonClickable == null) exactNonClickable = node
            } else if (text.contains(targetLower) || desc.contains(targetLower) || viewId.endsWith(targetLower)) {
                if (partialClickable == null && runCatching { node.isEnabled }.getOrDefault(false) && findClickableEnabledAncestor(node) != null) {
                    partialClickable = node
                } else if (partialAny == null) {
                    partialAny = node
                }
            }
            val count = runCatching { node.childCount }.getOrDefault(0).coerceAtLeast(0)
            for (i in 0 until count) {
                runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it) }
            }
        }
        return exactNonClickable ?: partialClickable ?: partialAny
    }

    private fun findFocusedEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (focused != null && runCatching { focused.isEditable }.getOrDefault(false)) return focused
        return null
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_SEARCH_NODES) {
            val node = queue.removeFirst()
            visited++
            if (runCatching { node.isEditable && node.isVisibleToUser }.getOrDefault(false)) return node
            val count = runCatching { node.childCount }.getOrDefault(0).coerceAtLeast(0)
            for (i in 0 until count) {
                runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_SEARCH_NODES) {
            val node = queue.removeFirst()
            visited++
            if (runCatching { node.isScrollable && node.isVisibleToUser }.getOrDefault(false)) return node
            val count = runCatching { node.childCount }.getOrDefault(0).coerceAtLeast(0)
            for (i in 0 until count) {
                runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it) }
            }
        }
        return null
    }

    companion object {
        private const val CONTENT_EVENT_THROTTLE_MS = 250L
        private const val MAX_SEARCH_NODES = 320

        @Volatile
        var instance: IaIiAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _currentSnapshot = MutableStateFlow<ScreenSnapshot?>(null)
        val currentSnapshot: StateFlow<ScreenSnapshot?> = _currentSnapshot.asStateFlow()
    }
}
