/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.metrolist.shared.audio.ActiveAudioRoute
import com.metrolist.shared.audio.AudioRouteCategory
import com.metrolist.shared.audio.AudiophileAutopilot
import com.metrolist.shared.audio.DeviceSubType
import com.metrolist.shared.audio.buildStableDeviceKey
import com.metrolist.shared.audio.classifyDeviceSubType
import timber.log.Timber

private const val TAG = "AudioRouteMonitor"
private const val ROUTE_DEBOUNCE_MS = 250L

/**
 * Universal Android audio output route monitor covering Cars / Android Auto, USB-C DACs,
 * Soundbars / HDMI ARC / Optical / Docks, Bluetooth (Classic + LE Audio), Wired Headsets,
 * and built-in phone/tablet speakers with zero extra runtime permissions.
 */
internal class AudioRouteMonitor(
    context: Context,
    private val isCarConnected: () -> Boolean = { false },
    private val onUsbDacDetached: () -> Unit = {},
    private val onRouteChanged: (ActiveAudioRoute) -> Unit,
) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val uiModeManager =
        runCatching { context.applicationContext.getSystemService(UiModeManager::class.java) }.getOrNull()
    private val handler = Handler(Looper.getMainLooper())
    private var registered = false
    private var lastRoute: ActiveAudioRoute? = null
    private var usbDetachNotified = false

    private val dispatchRunnable =
        Runnable {
            resolveAndNotify()
        }

    private val deviceCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                scheduleUpdate()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (lastRoute?.category == AudioRouteCategory.USB_DAC && !usbDetachNotified) {
                    val remainingOutputs =
                        runCatching { audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList() }
                            .getOrDefault(null)
                    if (remainingOutputs != null && remainingOutputs.none(::isUsbDevice)) {
                        usbDetachNotified = true
                        Timber.tag(TAG).i("USB DAC removed with no remaining USB output; invoking auto-pause")
                        handler.post(onUsbDacDetached)
                    }
                }
                scheduleUpdate()
            }
        }

    fun start() {
        if (registered) return
        val manager = audioManager ?: return
        runCatching {
            manager.registerAudioDeviceCallback(deviceCallback, handler)
            registered = true
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed to register AudioDeviceCallback")
        }
        resolveAndNotify(force = true)
    }

    fun refreshNow() {
        handler.removeCallbacks(dispatchRunnable)
        resolveAndNotify(force = false)
    }

    fun stop() {
        handler.removeCallbacks(dispatchRunnable)
        if (!registered) return
        registered = false
        runCatching {
            audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        }.onFailure { error ->
            Timber.tag(TAG).d(error, "Failed to unregister AudioDeviceCallback")
        }
    }

    private fun scheduleUpdate() {
        handler.removeCallbacks(dispatchRunnable)
        handler.postDelayed(dispatchRunnable, ROUTE_DEBOUNCE_MS)
    }

    private fun resolveAndNotify(force: Boolean = false) {
        val route = currentRoute()
        if (route.category == AudioRouteCategory.USB_DAC || route.category != lastRoute?.category) {
            usbDetachNotified = false
        }
        if (!force && route.deviceKey == lastRoute?.deviceKey && route.category == lastRoute?.category) {
            return
        }
        lastRoute = route
        Timber.tag(TAG).i("Active audio route: category=%s label=%s", route.category, route.label)
        AudiophileAutopilot.updateRoute(route)
        onRouteChanged(route)
    }

    private fun currentRoute(): ActiveAudioRoute {
        if (isCarConnected() || isUiModeCar()) {
            return ActiveAudioRoute(
                category = AudioRouteCategory.CAR_AUTO,
                subType = DeviceSubType.CAR_ANDROID_AUTO,
                label = AudioRouteCategory.CAR_AUTO.name,
                deviceKey = buildStableDeviceKey(AudioRouteCategory.CAR_AUTO, ""),
                usbBitPerfectActive = false,
            )
        }
        val manager = audioManager ?: return ActiveAudioRoute()
        val outputs =
            runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }
                .getOrDefault(emptyList())

        val chosen =
            outputs.firstOrNull(::isUsbDevice)
                ?: outputs.firstOrNull(::isHomeAudioDevice)
                ?: outputs.firstOrNull(::isBluetoothDevice)
                ?: outputs.firstOrNull(::isWiredDevice)
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

        val category =
            when {
                chosen == null -> AudioRouteCategory.SPEAKER
                isUsbDevice(chosen) -> AudioRouteCategory.USB_DAC
                isHomeAudioDevice(chosen) -> AudioRouteCategory.HOME_AUDIO
                isBluetoothDevice(chosen) -> AudioRouteCategory.BLUETOOTH
                isWiredDevice(chosen) -> AudioRouteCategory.WIRED
                else -> AudioRouteCategory.SPEAKER
            }

        val rawLabel = chosen?.productName?.toString()?.trim().orEmpty()
        val speakerIsMono = category == AudioRouteCategory.SPEAKER && isMonoSpeaker(chosen)
        val subType = classifyDeviceSubType(category, rawLabel, speakerIsMono)
        val key = buildStableDeviceKey(category, rawLabel)
        return ActiveAudioRoute(
            category = category,
            subType = subType,
            label = rawLabel.ifBlank { category.name },
            deviceKey = key,
            usbBitPerfectActive = false,
        )
    }

    private fun isMonoSpeaker(device: AudioDeviceInfo?): Boolean {
        if (device == null) return false
        return runCatching {
            val counts = device.channelCounts
            counts.isNotEmpty() && counts.maxOrNull() == 1
        }.getOrDefault(false)
    }

    private fun isUiModeCar(): Boolean =
        runCatching {
            uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        }.getOrDefault(false)

    private fun isUsbDevice(device: AudioDeviceInfo): Boolean =
        device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            device.type == AudioDeviceInfo.TYPE_USB_ACCESSORY

    private fun isHomeAudioDevice(device: AudioDeviceInfo): Boolean {
        if (device.type == AudioDeviceInfo.TYPE_HDMI ||
            device.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
            device.type == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
            device.type == AudioDeviceInfo.TYPE_DOCK
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && device.type == AudioDeviceInfo.TYPE_HDMI_EARC) {
            return true
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            device.type == AudioDeviceInfo.TYPE_DOCK_ANALOG
    }

    private fun isBluetoothDevice(device: AudioDeviceInfo): Boolean {
        if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        ) {
            return true
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && device.type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
            )
    }

    private fun isWiredDevice(device: AudioDeviceInfo): Boolean =
        device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            device.type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            device.type == AudioDeviceInfo.TYPE_AUX_LINE
}
