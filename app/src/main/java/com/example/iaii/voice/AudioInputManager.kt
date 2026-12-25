package com.example.iaii.voice

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioInputKind(val label: String) {
    INTERNAL_MIC("Microfone interno"),
    BLUETOOTH("Auricular Bluetooth"),
    WIRED_HEADSET("Auscultador com fio"),
    USB("Microfone USB"),
    OTHER("Outro dispositivo")
}

data class AudioInputDeviceOption(
    val id: Int,
    val name: String,
    val kind: AudioInputKind,
    val typeCode: Int,
    val isBuiltIn: Boolean,
    val isBluetooth: Boolean,
    val isActiveRoute: Boolean = false
)

data class AudioInputSnapshot(
    val devices: List<AudioInputDeviceOption> = emptyList(),
    val activeDeviceId: Int = -1,
    val activeDeviceLabel: String = "Microfone interno (padrão)",
    val preferredDeviceId: Int = -1,
    val routingApplied: Boolean = false,
    val statusNote: String = "Pronto. A usar microfone interno."
)

/**
 * Descobre e gere dispositivos de entrada de áudio reais (interno, Bluetooth, com fio, USB).
 * Usa AudioManager.getDevices(GET_DEVICES_INPUTS) e setCommunicationDevice (API 31+).
 */
class AudioInputManager(
    context: Context
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _snapshot = MutableStateFlow(AudioInputSnapshot())
    val snapshot: StateFlow<AudioInputSnapshot> = _snapshot.asStateFlow()

    private var preferredDeviceId: Int = -1
    private var registered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices(preferredDeviceId)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val currentPreferredStillExists = listInputDeviceInfos().any { it.id == preferredDeviceId }
            if (preferredDeviceId != -1 && !currentPreferredStillExists) {
                clearPreferredRouteInternal()
                preferredDeviceId = -1
                refreshDevices(preferredDeviceId, "Dispositivo externo desligado. Retornou ao microfone interno.")
            } else {
                refreshDevices(preferredDeviceId)
            }
        }
    }

    fun startMonitoring() {
        val manager = audioManager ?: return
        if (registered) return
        runCatching {
            manager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            registered = true
        }
        refreshDevices(preferredDeviceId)
    }

    fun stopMonitoring() {
        val manager = audioManager ?: return
        if (!registered) return
        runCatching {
            manager.unregisterAudioDeviceCallback(deviceCallback)
        }
        clearPreferredRouteInternal()
        registered = false
    }

    fun setPreferredDevice(deviceId: Int): AudioInputSnapshot {
        preferredDeviceId = deviceId
        if (deviceId == -1) {
            clearPreferredRouteInternal()
            return refreshDevices(-1, "A usar microfone interno (padrão do sistema).")
        }
        val info = listInputDeviceInfos().firstOrNull { it.id == deviceId }
        if (info == null) {
            clearPreferredRouteInternal()
            preferredDeviceId = -1
            return refreshDevices(-1, "Dispositivo não encontrado. Retornou ao microfone interno.")
        }
        val applied = applyRouteIfSupported(info)
        val note = when {
            applied && info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                "Rota Bluetooth activada. Nota: o reconhecimento nativo Android pode alternar para o microfone interno em alguns aparelhos."
            applied ->
                "Rota definida para ${buildDeviceName(info)}. Em alguns aparelhos Android 14, o SpeechRecognizer pode usar a rota do sistema."
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ->
                "Preferência guardada. A selecção directa de rota requer Android 12+ (API 31)."
            else ->
                "Preferência guardada, mas o sistema não aceitou fixar este microfone como dispositivo de comunicação."
        }
        return refreshDevices(deviceId, note, routingApplied = applied)
    }

    fun refreshDevices(
        selectedId: Int = preferredDeviceId,
        explicitNote: String? = null,
        routingApplied: Boolean? = null
    ): AudioInputSnapshot {
        preferredDeviceId = selectedId
        val infos = listInputDeviceInfos()
        val commDeviceId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager?.communicationDevice?.id }.getOrNull()
        } else {
            null
        }

        val options = infos.map { info ->
            val kind = classifyDeviceType(info.type)
            val isActive = when {
                commDeviceId != null && commDeviceId == info.id -> true
                commDeviceId == null && selectedId == info.id -> true
                commDeviceId == null && selectedId == -1 && kind == AudioInputKind.INTERNAL_MIC -> true
                else -> false
            }
            AudioInputDeviceOption(
                id = info.id,
                name = buildDeviceName(info),
                kind = kind,
                typeCode = info.type,
                isBuiltIn = kind == AudioInputKind.INTERNAL_MIC,
                isBluetooth = kind == AudioInputKind.BLUETOOTH,
                isActiveRoute = isActive
            )
        }.sortedWith(
            compareByDescending<AudioInputDeviceOption> { it.isActiveRoute }
                .thenBy { if (it.isBuiltIn) 0 else 1 }
                .thenBy { it.name.lowercase() }
        )

        val active = options.firstOrNull { it.isActiveRoute }
            ?: options.firstOrNull { it.isBuiltIn }
            ?: options.firstOrNull()

        val appliedState = routingApplied ?: (commDeviceId != null && commDeviceId == selectedId)
        val defaultNote = when {
            options.isEmpty() -> "Nenhum microfone detectado pelo AudioManager."
            active?.isBluetooth == true -> "Microfone Bluetooth detectado (${active.name})."
            options.any { !it.isBuiltIn } -> "Microfone externo disponível. Podes seleccioná-lo abaixo."
            else -> "Apenas microfone interno detectado neste dispositivo."
        }

        val updated = AudioInputSnapshot(
            devices = options,
            activeDeviceId = active?.id ?: -1,
            activeDeviceLabel = active?.let { "${it.name} (${it.kind.label})" } ?: "Microfone interno (padrão)",
            preferredDeviceId = selectedId,
            routingApplied = appliedState,
            statusNote = explicitNote ?: defaultNote
        )
        _snapshot.value = updated
        return updated
    }

    fun getDeviceById(deviceId: Int): AudioDeviceInfo? {
        if (deviceId == -1) return null
        return listInputDeviceInfos().firstOrNull { it.id == deviceId }
    }

    private fun listInputDeviceInfos(): List<AudioDeviceInfo> {
        val manager = audioManager ?: return emptyList()
        return runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        }.getOrDefault(emptyList())
    }

    private fun applyRouteIfSupported(info: AudioDeviceInfo): Boolean {
        val manager = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commCandidates = runCatching { manager.availableCommunicationDevices }.getOrDefault(emptyList())
            val target = commCandidates.firstOrNull { it.id == info.id }
                ?: commCandidates.firstOrNull { it.type == info.type }
                ?: info
            val setOk = runCatching { manager.setCommunicationDevice(target) }.getOrDefault(false)
            if (!setOk && info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                @Suppress("DEPRECATION")
                runCatching {
                    manager.isBluetoothScoOn = true
                    manager.startBluetoothSco()
                }.isSuccess
            } else {
                setOk
            }
        } else {
            if (info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                @Suppress("DEPRECATION")
                runCatching {
                    manager.isBluetoothScoOn = true
                    manager.startBluetoothSco()
                }.isSuccess
            } else {
                false
            }
        }
    }

    private fun clearPreferredRouteInternal() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { manager.clearCommunicationDevice() }
        }
        @Suppress("DEPRECATION")
        runCatching {
            if (manager.isBluetoothScoOn) {
                manager.stopBluetoothSco()
                manager.isBluetoothScoOn = false
            }
        }
    }

    private fun buildDeviceName(info: AudioDeviceInfo): String {
        val product = info.productName?.toString()?.trim().orEmpty()
        val kindLabel = classifyDeviceType(info.type).label
        return if (product.isNotBlank() && !product.equals("null", ignoreCase = true)) {
            product
        } else {
            kindLabel
        }
    }

    companion object {
        fun classifyDeviceType(typeCode: Int): AudioInputKind {
            return when (typeCode) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> AudioInputKind.INTERNAL_MIC
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioInputKind.BLUETOOTH
                AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioInputKind.BLUETOOTH
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioInputKind.WIRED_HEADSET
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_HEADSET -> AudioInputKind.USB
                else -> AudioInputKind.OTHER
            }
        }

        fun formatSelectionNote(option: AudioInputDeviceOption?): String {
            return if (option == null) {
                "Microfone interno (padrão)"
            } else {
                "${option.name} (${option.kind.label})"
            }
        }
    }
}
