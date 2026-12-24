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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        captureCurrentSnapshot()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        val now = System.currentTimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastContentParseMs = now
                captureCurrentSnapshot()
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // Evita saturar a thread principal (20-60 eventos/s) no Itel A50 / ARMv7.
                if (now - lastContentParseMs >= CONTENT_EVENT_THROTTLE_MS) {
                    lastContentParseMs = now
                    captureCurrentSnapshot()
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        _isConnected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        _isConnected.value = false
        super.onDestroy()
    }

    fun captureCurrentSnapshot(): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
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
                                    return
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
                                hwBuffer.close()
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

    /**
     * Devolve botões de gosto/like visíveis e indica se já estão ativos.
     */
    fun findLikeButtons(): List<ScreenElement> {
        val snapshot = captureCurrentSnapshot() ?: return emptyList()
        return snapshot.elements.filter { it.isLikeButton }
    }

    /**
     * Procura o botão "Instalar" / "Install" / "Obter" na página da aplicação.
     */
    fun findInstallButton(): ScreenElement? {
        val snapshot = captureCurrentSnapshot() ?: return null
        return snapshot.elements.firstOrNull { it.isInstallButton }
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
        var partialMatch: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = ScreenElement.normalizeToken(node.text?.toString().orEmpty())
            val desc = ScreenElement.normalizeToken(node.contentDescription?.toString().orEmpty())
            val viewId = ScreenElement.normalizeToken(node.viewIdResourceName.orEmpty())
            if (text == targetLower || desc == targetLower) {
                return node
            }
            if (partialMatch == null &&
                (text.contains(targetLower) || desc.contains(targetLower) || viewId.endsWith(targetLower))
            ) {
                partialMatch = node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return partialMatch
    }

    private fun findFocusedEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        return null
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isScrollable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    companion object {
        private const val CONTENT_EVENT_THROTTLE_MS = 250L

        @Volatile
        var instance: IaIiAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _currentSnapshot = MutableStateFlow<ScreenSnapshot?>(null)
        val currentSnapshot: StateFlow<ScreenSnapshot?> = _currentSnapshot.asStateFlow()
    }
}
