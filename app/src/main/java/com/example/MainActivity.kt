package com.example

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import com.example.iaii.IaIiApplication
import com.example.iaii.MainViewModel
import com.example.iaii.settings.FloatingOverlayService
import com.example.iaii.ui.IaIiApp
import com.example.ui.theme.IaIiTheme

class MainActivity : ComponentActivity() {

    private lateinit var viewModel: MainViewModel

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshDiagnostics()
        if (granted) {
            viewModel.startOrCancelVoice()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshDiagnostics()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshDiagnostics()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val app = application as IaIiApplication
        viewModel = ViewModelProvider(
            this,
            MainViewModel.Factory(app.container)
        )[MainViewModel::class.java]

        handleLaunchIntent(intent)

        setContent {
            IaIiTheme {
                IaIiApp(
                    viewModel = viewModel,
                    onOpenAccessibilitySettings = { openAccessibilitySettings() },
                    onOpenOverlaySettings = { openOverlaySettings() },
                    onRequestMicPermission = {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onRequestNotificationPermission = { requestNotificationsIfNeeded() },
                    onRequestAudioPermission = {
                        audioPermissionLauncher.launch(viewModel.requiredAudioReadPermission())
                    },
                    onOpenBatterySettings = { openBatterySettings() },
                    onToggleOverlayService = { enable -> toggleOverlay(enable) }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_VOICE_MOTOR, false) == true && ::viewModel.isInitialized) {
            viewModel.openVoiceMotor()
            intent.removeExtra(EXTRA_OPEN_VOICE_MOTOR)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::viewModel.isInitialized) {
            viewModel.refreshDiagnostics()
        }
    }

    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.refreshDiagnostics()
        }
    }

    private fun openBatterySettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun toggleOverlay(enable: Boolean) {
        if (enable) {
            if (!Settings.canDrawOverlays(this)) {
                openOverlaySettings()
                return
            }
            viewModel.setFloatingEnabled(true)
            FloatingOverlayService.start(this)
        } else {
            viewModel.setFloatingEnabled(false)
            FloatingOverlayService.stop(this)
        }
        viewModel.refreshDiagnostics()
    }

    companion object {
        const val EXTRA_OPEN_VOICE_MOTOR = "com.example.iaii.EXTRA_OPEN_VOICE_MOTOR"
    }
}
