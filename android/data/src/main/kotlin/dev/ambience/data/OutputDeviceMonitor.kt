package dev.ambience.data

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class OutputDevice(val key: String, val name: String, val kind: String)

/**
 * Tracks the output that is most likely in use (Bluetooth > USB/wired > built-in
 * speaker), so each device (e.g. "TD-17 via Bluetooth") keeps its own setup.
 */
class OutputDeviceMonitor(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val _current = MutableStateFlow(pick())
    val current: StateFlow<OutputDevice> = _current.asStateFlow()

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) { _current.value = pick() }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) { _current.value = pick() }
    }

    init {
        audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun close() = audio.unregisterAudioDeviceCallback(callback)

    private fun pick(): OutputDevice {
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val best = outputs.maxByOrNull { rank(it.type) }?.takeIf { rank(it.type) > 0 }
            ?: return OutputDevice("builtin_speaker", "Phone speaker", "speaker")
        val kind = kindOf(best.type)
        val name = best.productName?.toString()?.takeIf { it.isNotBlank() && it != android.os.Build.MODEL } ?: label(kind)
        val id = best.address.takeIf { it.isNotBlank() } ?: name
        return OutputDevice("$kind:$id", name, kind)
    }

    companion object {
        private fun rank(type: Int) = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> 5
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 4
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> 3
            AudioDeviceInfo.TYPE_HDMI -> 2
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 1
            else -> 0
        }

        private fun kindOf(type: Int) = when (rank(type)) {
            5 -> "bluetooth"; 4 -> "usb"; 3 -> "wired"; 2 -> "hdmi"; else -> "speaker"
        }

        private fun label(kind: String) = when (kind) {
            "bluetooth" -> "Bluetooth device"; "usb" -> "USB audio"; "wired" -> "Wired output"
            "hdmi" -> "HDMI"; else -> "Phone speaker"
        }
    }
}
