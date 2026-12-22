package com.example.iaii.settings

import android.Manifest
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
import android.view.View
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

/**
 * Serviço nativo de botão flutuante estático sobre outras aplicações.
 * Funciona integralmente em segundo plano mesmo após fechar a aplicação principal:
 * - Declara tipo de foreground service compatível com microfone (Android 11–15+).
 * - NÃO é arrastável (sem OnTouchListener de movimento).
 * - NÃO apresenta alças, puxadores ou indicadores de arrastamento.
 * - NÃO possui botão de reiniciar ou reboot.
 * - NÃO possui animações nem movimentos.
 * - Exibe estado, resumo curto, iniciar/cancelar, confirmação de segurança inline e paragem de emergência.
 */
class FloatingOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var containerView: LinearLayout? = null
    private var statusBadge: TextView? = null
    private var messageView: TextView? = null
    private var confirmPanel: LinearLayout? = null
    private var confirmLabel: TextView? = null
    private var actionButton: TextView? = null
    private var emergencyButton: TextView? = null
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
                app.container.executionCoordinator.emergencyStop()
                app.container.voiceRecognizerManager.stop()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_POSITION -> {
                if (containerView != null) {
                    applyPosition(app.container.preferencesRepository.settings.value.floatingPosition)
                }
                return START_STICKY
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundSafely("Pronta. Toque em Falar em qualquer app.")

        if (containerView == null) {
            createStaticOverlay(app)
            observeState(app)
        } else {
            applyPosition(app.container.preferencesRepository.settings.value.floatingPosition)
        }

        _isRunning.value = true
        return START_STICKY
    }

    private fun startForegroundSafely(statusText: String) {
        val notification = ServiceNotificationHelper.buildServiceNotification(this, statusText)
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
    }

    private fun updateNotificationText(statusText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notification = ServiceNotificationHelper.buildServiceNotification(this, statusText.take(120))
        manager.notify(ServiceNotificationHelper.NOTIFICATION_ID, notification)
    }

    private fun createStaticOverlay(app: IaIiApplication) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedRect("#121316", "#2A2C31", 16)
        }

        val stateText = TextView(this).apply {
            text = "IA Ii · Pronto"
            setTextColor(Color.parseColor("#56B79F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }

        val msgText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#D9DCE2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(132)
            setPadding(dp(4), dp(0), dp(4), dp(4))
            visibility = View.GONE
        }

        // Painel inline para confirmar ações sensíveis sem precisar voltar para o app
        val confirmBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedRect("#2A1A14", "#8C5A00", 10)
            visibility = View.GONE
        }

        val confirmTitle = TextView(this).apply {
            text = "Confirmar ação?"
            setTextColor(Color.parseColor("#F9E5C1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = Gravity.CENTER
            maxLines = 2
            maxWidth = dp(132)
            setPadding(dp(2), dp(2), dp(2), dp(4))
        }

        val confirmBtn = TextView(this).apply {
            text = "Confirmar"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(84)
            minHeight = dp(48)
            background = roundedRect("#8C5A00", "#E0A646", 8)
            contentDescription = "Confirmar ação sensível"
            setOnClickListener { app.container.executionCoordinator.confirmPendingAction() }
        }

        val denyBtn = TextView(this).apply {
            text = "Cancelar"
            setTextColor(Color.parseColor("#F1F1ED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            minWidth = dp(84)
            minHeight = dp(48)
            background = roundedRect("#212328", "#32353C", 8)
            contentDescription = "Cancelar ação sensível"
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
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(84)
            minHeight = dp(48)
            background = roundedRect("#0F5C4D", "#0F5C4D", 10)
            contentDescription = "Iniciar ou cancelar comando de voz"
            setOnClickListener {
                val hasMic = ContextCompat.checkSelfPermission(
                    this@FloatingOverlayService,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasMic) {
                    app.container.executionCoordinator.setVoiceError("Autorize o microfone na app IA Ii.")
                    return@setOnClickListener
                }
                val current = app.container.commandQueue.state.value
                if (current == AssistantState.LISTENING ||
                    current == AssistantState.PLANNING ||
                    current == AssistantState.EXECUTING
                ) {
                    app.container.voiceRecognizerManager.stop()
                    app.container.executionCoordinator.cancelCurrent()
                } else {
                    app.container.executionCoordinator.setListeningState(true)
                    app.container.voiceRecognizerManager.startListening(
                        app.container.preferencesRepository.settings.value.languageTag
                    )
                }
            }
        }

        val stopBtn = TextView(this).apply {
            text = "Parar"
            setTextColor(Color.parseColor("#FCD9D6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            minWidth = dp(84)
            minHeight = dp(48)
            background = roundedRect("#5C1B18", "#B42318", 10)
            contentDescription = "Paragem de emergência"
            setOnClickListener {
                app.container.voiceRecognizerManager.stop()
                app.container.executionCoordinator.emergencyStop()
            }
        }

        val spacer = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }

        root.addView(stateText)
        root.addView(msgText)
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

        val params = buildLayoutParams(app.container.preferencesRepository.settings.value.floatingPosition)
        windowManager?.addView(root, params)
    }

    private fun observeState(app: IaIiApplication) {
        serviceScope.launch {
            app.container.executionCoordinator.uiState.collectLatest { ui ->
                val (label, colorHex, actionLabel) = when (ui.state) {
                    AssistantState.OFF -> Triple("Desativado", "#A0A4AC", "Ativar")
                    AssistantState.CHECKING -> Triple("A verificar", "#7EB4E2", "Cancelar")
                    AssistantState.READY -> Triple("Pronto", "#56B79F", "Falar")
                    AssistantState.LISTENING -> Triple("A ouvir", "#7EB4E2", "Cancelar")
                    AssistantState.PLANNING -> Triple("A planear", "#E0A646", "Cancelar")
                    AssistantState.EXECUTING -> Triple("A executar", "#E0A646", "Cancelar")
                    AssistantState.VERIFYING -> Triple("A verificar", "#7EB4E2", "Cancelar")
                    AssistantState.RECOVERING -> Triple("A recuperar", "#E0A646", "Cancelar")
                    AssistantState.ERROR -> Triple("Erro", "#EB7B75", "Falar")
                }
                statusBadge?.text = "IA Ii · $label"
                statusBadge?.setTextColor(Color.parseColor(colorHex))
                actionButton?.text = actionLabel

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

                updateNotificationText("$label · ${shortMsg.ifBlank { "Botão flutuante fixo." }}")
            }
        }
        serviceScope.launch {
            app.container.preferencesRepository.settings.collectLatest { settings ->
                if (containerView != null) {
                    applyPosition(settings.floatingPosition)
                }
            }
        }
    }

    private fun applyPosition(position: FloatingButtonPosition) {
        val view = containerView ?: return
        val params = buildLayoutParams(position)
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun buildLayoutParams(position: FloatingButtonPosition): WindowManager.LayoutParams {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val gravity = when (position) {
            FloatingButtonPosition.TOP_RIGHT -> Gravity.TOP or Gravity.END
            FloatingButtonPosition.MIDDLE_RIGHT -> Gravity.CENTER_VERTICAL or Gravity.END
            FloatingButtonPosition.BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.END
            FloatingButtonPosition.TOP_LEFT -> Gravity.TOP or Gravity.START
            FloatingButtonPosition.MIDDLE_LEFT -> Gravity.CENTER_VERTICAL or Gravity.START
            FloatingButtonPosition.BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.START
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            this.x = dp(12)
            this.y = when (position) {
                FloatingButtonPosition.TOP_RIGHT, FloatingButtonPosition.TOP_LEFT -> dp(96)
                FloatingButtonPosition.BOTTOM_RIGHT, FloatingButtonPosition.BOTTOM_LEFT -> dp(120)
                else -> 0
            }
        }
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
