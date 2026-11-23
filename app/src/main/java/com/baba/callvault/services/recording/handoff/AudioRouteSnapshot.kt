/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * One line describing where the call audio is routed right now, logged each time the platform
 * invalidates the handoff capture (BabApps item 104: four invalidations in one second on a OnePlus that
 * had a Bluetooth watch connected; the log held no route at all).
 *
 * Needs no extra permission: Bluetooth devices are read from AudioManager's device list (type
 * BLUETOOTH_SCO / A2DP / BLE_*), not from the Bluetooth stack, which would need BLUETOOTH_CONNECT.
 * Every field is read on its own so one refusing does not hide the rest.
 */
object AudioRouteSnapshot {

    fun describe(context: Context): String {
        val am = context.getSystemService(AudioManager::class.java) ?: return "route: no AudioManager"
        val parts = mutableListOf<String>()
        parts += "mode=${field { modeName(am.mode) }}"
        parts += "speaker=${field { am.isSpeakerphoneOn }}"
        parts += "scoOn=${field { am.isBluetoothScoOn }} a2dpOn=${field { @Suppress("DEPRECATION") am.isBluetoothA2dpOn }}"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            parts += "commDevice=${field { am.communicationDevice?.let(::deviceLabel) ?: "none" }}"
        }
        parts += "out=[${field { devices(am, AudioManager.GET_DEVICES_OUTPUTS) }}]"
        parts += "in=[${field { devices(am, AudioManager.GET_DEVICES_INPUTS) }}]"
        return "audio route: " + parts.joinToString(" ")
    }

    private fun devices(am: AudioManager, flag: Int): String =
        am.getDevices(flag).map(::deviceLabel).distinct().joinToString(",")

    /** The device TYPE only: a Bluetooth product name is the owner's own device name (a person's name, often) and stays out of reports. */
    private fun deviceLabel(d: AudioDeviceInfo): String = typeName(d.type)

    private fun field(read: () -> Any?): String = try {
        read().toString()
    } catch (t: Throwable) {
        "?(${t.javaClass.simpleName})"
    }

    fun modeName(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        AudioManager.MODE_CALL_SCREENING -> "CALL_SCREENING"
        else -> "mode$mode"
    }

    fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mic"
        AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired-headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired-headphones"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT-SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT-A2DP"
        AudioDeviceInfo.TYPE_HEARING_AID -> "hearing-aid"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "remote-submix"
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
        ) "BT-LE" else "type$type"
    }
}
