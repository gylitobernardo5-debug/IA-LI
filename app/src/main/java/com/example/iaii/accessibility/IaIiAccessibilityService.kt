package com.example.iaii.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Serviço nativo de acessibilidade da IA Ii.
 * Lê exclusivamente a árvore acessível de texto e estrutura.
 * PROIBIDO tirar capturas de ecrã ou fotografias (canTakeScreenshot=false).
 */
class IaIiAccessibilityService : AccessibilityService() {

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
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            captureCurrentSnapshot()
        }
    }

    override fun onInterrupt() {
        // Interrupção normal pelo sistema Android
    }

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
            _currentSnapshot.value = snapshot
        }
        return snapshot
    }

    fun findAndClick(target: String, longClick: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val normalizedTarget = target.trim().lowercase()
        if (normalizedTarget.isEmpty()) return false

        val node = findMatchingNode(root, normalizedTarget) ?: return false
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

    fun typeText(target: String, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val normalizedTarget = target.trim().lowercase()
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
            "down", "baixo" -> listOf(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f)
            "up", "cima" -> listOf(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.72f)
            "right", "direita", "next", "seguinte" -> listOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f)
            "left", "esquerda", "previous", "anterior" -> listOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.7f, w * 0.5f, h * 0.3f)
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 280L))
            .build()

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

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    private fun findMatchingNode(root: AccessibilityNodeInfo, targetLower: String): AccessibilityNodeInfo? {
        var partialMatch: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString().orEmpty().lowercase()
            val desc = node.contentDescription?.toString().orEmpty().lowercase()
            val viewId = node.viewIdResourceName.orEmpty().lowercase()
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
        @Volatile
        var instance: IaIiAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _currentSnapshot = MutableStateFlow<ScreenSnapshot?>(null)
        val currentSnapshot: StateFlow<ScreenSnapshot?> = _currentSnapshot.asStateFlow()
    }
}
