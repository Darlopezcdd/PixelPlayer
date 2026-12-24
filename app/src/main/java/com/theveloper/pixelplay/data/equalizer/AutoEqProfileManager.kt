package com.theveloper.pixelplay.data.equalizer

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

data class AudioOutputRoute(
    val profileKey: String,
    val displayLabel: String,
    val isUsbDac: Boolean = false,
    val isBluetooth: Boolean = false
)

/**
 * Tracks the active audio output route (Phone Speaker, Wired Headphones, USB DAC, or named Bluetooth
 * device such as car stereo vs earbuds) to drive automatic per-device Auto-EQ profiles and
 * USB DAC Bit-Perfect bypass.
 */
@Singleton
class AutoEqProfileManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "AutoEqProfileManager"
        val SPEAKER_ROUTE = AudioOutputRoute(profileKey = "speaker", displayLabel = "Altavoz del teléfono")
    }

    private val audioManager: AudioManager? by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    private val _activeRoute = MutableStateFlow(SPEAKER_ROUTE)
    val activeRoute: StateFlow<AudioOutputRoute> = _activeRoute.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshActiveRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshActiveRoute()
        }
    }

    init {
        runCatching {
            audioManager?.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            refreshActiveRoute()
        }.onFailure { err ->
            Timber.tag(TAG).w(err, "AudioDeviceCallback registration failed")
        }
    }

    fun refreshActiveRoute(): AudioOutputRoute {
        val manager = audioManager ?: return SPEAKER_ROUTE
        val outputs = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }.getOrDefault(emptyList())

        val usbDac = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
        val route = when {
            usbDac != null -> {
                val label = usbDac.productName?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: "USB DAC"
                AudioOutputRoute(
                    profileKey = "usb:${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                    displayLabel = "USB DAC · $label",
                    isUsbDac = true
                )
            }
            outputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            } -> {
                val bt = outputs.first {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                }
                val name = bt.productName?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: "Bluetooth"
                AudioOutputRoute(
                    profileKey = "bt:${name.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                    displayLabel = "Bluetooth · $name",
                    isBluetooth = true
                )
            }
            outputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            } -> {
                AudioOutputRoute(
                    profileKey = "wired",
                    displayLabel = "Audífonos con cable"
                )
            }
            else -> SPEAKER_ROUTE
        }
        _activeRoute.value = route
        return route
    }
}
