package com.example.iaii.settings

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.iaii.IaIiApplication
import com.example.iaii.execution.AssistantState
import com.example.iaii.notifications.ServiceNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Balão flutuante nativo da IA Ii com identidade Preto Profundo + Verde Neon:
 * - Arrastável livremente com o dedo em qualquer zona do ecrã.
 * - Guarda automaticamente a última posição (X, Y) e restaura ao reabrir.
 * - Sem alças, sem puxadores, sem animações, sem movimentos automáticos e sem reboot.
 * - Funciona integralmente em segundo plano sobre outras aplicações.
 * - Inclui finalizar fala manualmente, confirmação inline de ações de risco e paragem de emergência.
 */
class FloatingOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var containerView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var statusBadge: TextView? = null
    private var messageView: TextView? = null
    private var confirmPanel: LinearLayout? = null
    private var confirmLabel: TextView? = null
    private var actionButton: TextView? = null
    private var emergencyButton: TextView? = null
    private var quickMenuPanel: LinearLayout? = null
    private var pauseResumeItem: TextView? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = applicationContext as IaIiApplication
        when (intent?.action) {
            ACTION_EMERGENCY_STOP -> {
                app.container.voiceRecognizerManager.stop()
                app.container.executionCoordinator.emergencyStop()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_VOICE -> {
                app.container.voiceRecognizerManager.stop()
                app.container.executionCoordinator.setListeningState(false)
                updateNotificationText("Voz contínua desligada. Toque no balão para falar.")
                return START_STICKY
            }
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_POSITION -> {
                if (containerView != null) {
                    val settings = app.container.preferencesRepository.settings.value
                    applyPresetOrSavedPosition(settings.floatingPosition, settings.floatingX, settings.floatingY)
                }
                return START_STICKY
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundSafely("Pronta. Toque para falar ou arraste para posicionar.")

        if (containerView == null) {
            createDraggableOverlay(app)
            observeState(app)
        } else {
            val settings = app.container.preferencesRepository.settings.value
            applyPresetOrSavedPosition(settings.floatingPosition, settings.floatingX, settings.floatingY)
        }

        _isRunning.value = true
        return START_STICKY
    }

    private fun startForegroundSafely(statusText: String) {
        val notification = ServiceNotificationHelper.buildServiceNotification(this, statusText)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                val type = if (hasMic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(ServiceNotificationHelper.NOTIFICATION_ID, notification, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                val type = if (hasMic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
                startForeground(ServiceNotificationHelper.NOTIFICATION_ID, notification, type)
            } else {
                startForeground(ServiceNotificationHelper.NOTIFICATION_ID, notification)
            }
        } catch (_: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    ServiceNotificationHelper.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(ServiceNotificationHelper.NOTIFICATION_ID, notification)
            }
        }
    }

    private fun updateNotificationText(statusText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notification = ServiceNotificationHelper.buildServiceNotification(this, statusText.take(120))
        manager.notify(ServiceNotificationHelper.NOTIFICATION_ID, notification)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createDraggableOverlay(app: IaIiApplication) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startParamX = 0
        var startParamY = 0
        var dragging = false

        fun attachDragBehavior(view: View, onTap: (() -> Unit)? = null) {
            view.setOnTouchListener { _, event ->
                val params = layoutParams ?: return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startParamX = params.x
                        startParamY = params.y
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            val clamped = clampCoordinates(
                                x = (startParamX + dx).toInt(),
                                y = (startParamY + dy).toInt()
                            )
                            params.x = clamped.first
                            params.y = clamped.second
                            try {
                                windowManager?.updateViewLayout(containerView, params)
                            } catch (_: Exception) {
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (dragging) {
                            app.container.preferencesRepository.saveFloatingCoordinates(params.x, params.y)
                        } else {
                            onTap?.invoke()
                        }
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            app.container.preferencesRepository.saveFloatingCoordinates(params.x, params.y)
                        }
                        dragging = false
                        true
                    }
                    else -> false
                }
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedRect("#0A110D", "#1F3829", 14)
        }

        val stateText = TextView(this).apply {
            text = "IA GG · Pronto"
            setTextColor(Color.parseColor("#00E676"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }

        val msgText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#F1F7F3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(138)
            setPadding(dp(4), dp(0), dp(4), dp(4))
            visibility = View.GONE
        }

        val confirmBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedRect("#261D06", "#F2B63D", 8)
            visibility = View.GONE
        }

        val confirmTitle = TextView(this).apply {
            text = "Confirmar ação?"
            setTextColor(Color.parseColor("#FFDF9B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = Gravity.CENTER
            maxLines = 2
            maxWidth = dp(132)
            setPadding(dp(2), dp(2), dp(2), dp(4))
        }

        val confirmBtn = TextView(this).apply {
            text = "Confirmar"
            setTextColor(Color.parseColor("#2E1E00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(86)
            minHeight = dp(48)
            background = roundedRect("#F2B63D", "#F2B63D", 8)
            contentDescription = "Confirmar ação de alto risco"
            setOnClickListener { app.container.executionCoordinator.confirmPendingAction() }
        }

        val denyBtn = TextView(this).apply {
            text = "Cancelar"
            setTextColor(Color.parseColor("#F1F7F3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            minWidth = dp(86)
            minHeight = dp(48)
            background = roundedRect("#15241B", "#2B593D", 8)
            contentDescription = "Cancelar ação"
            setOnClickListener { app.container.executionCoordinator.denyPendingAction() }
        }

        confirmBox.addView(confirmTitle)
        confirmBox.addView(confirmBtn)
        confirmBox.addView(
            denyBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        val mainBtn = TextView(this).apply {
            text = "Falar"
            setTextColor(Color.parseColor("#031A0D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(86)
            minHeight = dp(48)
            background = roundedRect("#00E676", "#00E676", 8)
            contentDescription = "Iniciar ou terminar comando de voz"
        }

        val stopBtn = TextView(this).apply {
            text = "Parar"
            setTextColor(Color.parseColor("#FFC7C9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            minWidth = dp(86)
            minHeight = dp(48)
            background = roundedRect("#381214", "#FF5A5F", 8)
            contentDescription = "Paragem de emergência"
        }

        val menuToggleBtn = TextView(this).apply {
            text = "⋮"
            setTextColor(Color.parseColor("#00E676"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = roundedRect("#101F16", "#2B593D", 8)
            contentDescription = "Abrir menu rápido da IA GG"
        }

        val menuPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedRect("#0E1A13", "#2B593D", 8)
            visibility = View.GONE
        }

        fun makeMenuItem(label: String, textColor: String = "#F1F7F3"): TextView {
            return TextView(this).apply {
                text = label
                setTextColor(Color.parseColor(textColor))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                minWidth = dp(112)
                minHeight = dp(48)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = roundedRect("#15241B", "#2B593D", 6)
            }
        }

        val openAppItem = makeMenuItem("Abrir IA GG", "#00E676")
        val voiceMotorItem = makeMenuItem("Motor de Voz", "#00E676")
        val pauseOrResumeItem = makeMenuItem("Pausar")
        val readScreenItem = makeMenuItem("Ler ecrã")
        val closeBubbleItem = makeMenuItem("Fechar balão", "#FFC7C9")

        val itemLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) }

        menuPanel.addView(openAppItem)
        menuPanel.addView(voiceMotorItem, itemLp)
        menuPanel.addView(pauseOrResumeItem, itemLp)
        menuPanel.addView(readScreenItem, itemLp)
        menuPanel.addView(closeBubbleItem, itemLp)

        attachDragBehavior(root)
        attachDragBehavior(stateText)
        attachDragBehavior(msgText)
        attachDragBehavior(menuToggleBtn) {
            menuPanel.visibility = if (menuPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        attachDragBehavior(openAppItem) {
            menuPanel.visibility = View.GONE
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (launch != null) {
                try {
                    startActivity(launch)
                } catch (_: Exception) {
                }
            }
        }
        attachDragBehavior(voiceMotorItem) {
            menuPanel.visibility = View.GONE
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            launch?.putExtra(com.example.MainActivity.EXTRA_OPEN_VOICE_MOTOR, true)
            if (launch != null) {
                try {
                    startActivity(launch)
                } catch (_: Exception) {
                }
            }
        }
        attachDragBehavior(pauseOrResumeItem) {
            menuPanel.visibility = View.GONE
            if (app.container.commandQueue.state.value == AssistantState.PAUSED) {
                app.container.executionCoordinator.resumeCurrentTask()
            } else {
                app.container.executionCoordinator.pauseCurrentTask()
            }
        }
        attachDragBehavior(readScreenItem) {
            menuPanel.visibility = View.GONE
            app.container.executionCoordinator.submitCommand("lê o ecrã atual")
        }
        attachDragBehavior(closeBubbleItem) {
            menuPanel.visibility = View.GONE
            app.container.preferencesRepository.update { it.copy(floatingEnabled = false) }
            stopSelf()
        }
        attachDragBehavior(mainBtn) {
            val hasMic = ContextCompat.checkSelfPermission(
                this@FloatingOverlayService,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                app.container.executionCoordinator.setVoiceError("Autorize o microfone na app IA GG.")
                return@attachDragBehavior
            }
            val current = app.container.commandQueue.state.value
            val cfg = app.container.preferencesRepository.settings.value
            if (app.container.voiceRecognizerManager.isContinuousSessionActive()) {
                app.container.voiceRecognizerManager.stop()
                app.container.executionCoordinator.setListeningState(false)
            } else if (app.container.voiceRecognizerManager.isSessionActive()) {
                app.container.voiceRecognizerManager.finishManually()
            } else if (current == AssistantState.PAUSED) {
                app.container.executionCoordinator.resumeCurrentTask()
            } else if (current == AssistantState.PLANNING ||
                current == AssistantState.EXECUTING ||
                current == AssistantState.VERIFYING ||
                current == AssistantState.RECOVERING ||
                current == AssistantState.UNDERSTANDING
            ) {
                app.container.voiceRecognizerManager.stop()
                app.container.executionCoordinator.cancelCurrent()
            } else {
                app.container.executionCoordinator.setListeningState(true)
                app.container.voiceRecognizerManager.startListening(
                    languageTag = cfg.languageTag,
                    silenceTimeoutMs = cfg.voiceSilenceTimeoutMs,
                    continuous = cfg.continuousVoiceMode
                )
            }
        }
        attachDragBehavior(stopBtn) {
            menuPanel.visibility = View.GONE
            app.container.voiceRecognizerManager.stop()
            app.container.executionCoordinator.emergencyStop()
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                stateText,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(menuToggleBtn)
        }

        val spacer = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }

        root.addView(
            headerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(msgText)
        root.addView(
            menuPanel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        )
        root.addView(
            confirmBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        )
        root.addView(mainBtn)
        root.addView(stopBtn, spacer)

        containerView = root
        statusBadge = stateText
        messageView = msgText
        confirmPanel = confirmBox
        confirmLabel = confirmTitle
        actionButton = mainBtn
        emergencyButton = stopBtn
        quickMenuPanel = menuPanel
        pauseResumeItem = pauseOrResumeItem

        val settings = app.container.preferencesRepository.settings.value
        val params = buildLayoutParams(settings.floatingPosition, settings.floatingX, settings.floatingY)
        layoutParams = params
        windowManager?.addView(root, params)
    }

    private fun observeState(app: IaIiApplication) {
        serviceScope.launch {
            app.container.executionCoordinator.uiState.collectLatest { ui ->
                val (label, colorHex, actionLabel) = when (ui.state) {
                    AssistantState.OFF -> Triple("Desativado", "#9FB0A5", "Ativar")
                    AssistantState.CHECKING -> Triple("A verificar", "#39D9A9", "Cancelar")
                    AssistantState.READY -> Triple("Pronto", "#00E676", "Falar")
                    AssistantState.LISTENING -> Triple("A escutar", "#00E676", "Concluir")
                    AssistantState.UNDERSTANDING -> Triple("A compreender", "#39D9A9", "Cancelar")
                    AssistantState.RESPONDING -> Triple("A responder", "#00E676", "Parar fala")
                    AssistantState.PLANNING -> Triple("A planear", "#F2B63D", "Cancelar")
                    AssistantState.EXECUTING -> Triple("A executar", "#F2B63D", "Cancelar")
                    AssistantState.AWAITING_CHOICE -> Triple("Escolher", "#F2B63D", "Falar")
                    AssistantState.AWAITING_AUTHORIZATION -> Triple("Autorizar", "#F2B63D", "Falar")
                    AssistantState.VERIFYING -> Triple("A verificar", "#39D9A9", "Cancelar")
                    AssistantState.RECOVERING -> Triple("A recuperar", "#F2B63D", "Cancelar")
                    AssistantState.PAUSED -> Triple("Em pausa", "#F2B63D", "Continuar")
                    AssistantState.CANCELLED -> Triple("Cancelada", "#9FB0A5", "Falar")
                    AssistantState.COMPLETED -> Triple("Concluída", "#00E676", "Falar")
                    AssistantState.ERROR -> Triple("Falhou", "#FF5A5F", "Falar")
                }
                statusBadge?.text = "IA GG · $label"
                statusBadge?.setTextColor(Color.parseColor(colorHex))
                actionButton?.text = actionLabel
                pauseResumeItem?.text = if (ui.state == AssistantState.PAUSED) "Retomar" else "Pausar"

                val shortMsg = ui.statusMessage.trim()
                val shouldShowMsg = ui.state != AssistantState.READY && shortMsg.isNotBlank()
                messageView?.text = shortMsg
                messageView?.visibility = if (shouldShowMsg) View.VISIBLE else View.GONE

                val pending = ui.pendingConfirmation
                if (pending != null) {
                    confirmLabel?.text = "${pending.riskLabel}: ${pending.action.target.ifBlank { pending.action.action.wireName }}"
                    confirmPanel?.visibility = View.VISIBLE
                } else {
                    confirmPanel?.visibility = View.GONE
                }

                updateNotificationText("$label · ${shortMsg.ifBlank { "Balão arrastável ativo." }}")
            }
        }
    }

    private fun applyPresetOrSavedPosition(position: FloatingButtonPosition, savedX: Int, savedY: Int) {
        val view = containerView ?: return
        val params = buildLayoutParams(position, savedX, savedY)
        layoutParams = params
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun buildLayoutParams(
        position: FloatingButtonPosition,
        savedX: Int,
        savedY: Int
    ): WindowManager.LayoutParams {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val initialCoords = if (savedX >= 0 && savedY >= 0) {
            clampCoordinates(savedX, savedY)
        } else {
            presetToCoordinates(position)
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialCoords.first
            y = initialCoords.second
        }
    }

    private fun presetToCoordinates(position: FloatingButtonPosition): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val approxW = dp(112)
        val approxH = dp(150)
        val margin = dp(12)
        val x = when (position) {
            FloatingButtonPosition.TOP_LEFT,
            FloatingButtonPosition.MIDDLE_LEFT,
            FloatingButtonPosition.BOTTOM_LEFT -> margin
            FloatingButtonPosition.TOP_RIGHT,
            FloatingButtonPosition.MIDDLE_RIGHT,
            FloatingButtonPosition.BOTTOM_RIGHT -> (w - approxW - margin).coerceAtLeast(margin)
        }
        val y = when (position) {
            FloatingButtonPosition.TOP_LEFT, FloatingButtonPosition.TOP_RIGHT -> dp(96)
            FloatingButtonPosition.MIDDLE_LEFT, FloatingButtonPosition.MIDDLE_RIGHT -> ((h - approxH) / 2).coerceAtLeast(dp(64))
            FloatingButtonPosition.BOTTOM_LEFT, FloatingButtonPosition.BOTTOM_RIGHT -> (h - approxH - dp(120)).coerceAtLeast(dp(96))
        }
        return x to y
    }

    private fun clampCoordinates(x: Int, y: Int): Pair<Int, Int> {
        val (screenW, screenH, topInset, bottomInset) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = windowManager
            if (wm != null) {
                val bounds = wm.currentWindowMetrics.bounds
                val insets = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
                )
                intArrayOf(bounds.width(), bounds.height(), insets.top, insets.bottom)
            } else {
                val m = resources.displayMetrics
                intArrayOf(m.widthPixels, m.heightPixels, dp(24), dp(24))
            }
        } else {
            val m = resources.displayMetrics
            intArrayOf(m.widthPixels, m.heightPixels, dp(24), dp(24))
        }
        val viewW = containerView?.width?.takeIf { it > 0 } ?: dp(112)
        val viewH = containerView?.height?.takeIf { it > 0 } ?: dp(148)
        val maxX = (screenW - viewW).coerceAtLeast(0)
        val maxY = (screenH - viewH - bottomInset).coerceAtLeast(topInset)
        return x.coerceIn(0, maxX) to y.coerceIn(topInset, maxY)
    }

    private fun roundedRect(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        containerView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        containerView = null
        _isRunning.value = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.example.iaii.OVERLAY_START"
        const val ACTION_STOP_SERVICE = "com.example.iaii.OVERLAY_STOP"
        const val ACTION_STOP_VOICE = "com.example.iaii.OVERLAY_STOP_VOICE"
        const val ACTION_EMERGENCY_STOP = "com.example.iaii.OVERLAY_EMERGENCY_STOP"
        const val ACTION_UPDATE_POSITION = "com.example.iaii.OVERLAY_UPDATE_POSITION"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            context.startService(intent)
        }
    }
}
