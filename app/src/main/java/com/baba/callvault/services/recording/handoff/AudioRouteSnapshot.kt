/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines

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

    /**
     * The route as a typed line: the mode and each device type are closed codes, a flag that could not be read prints as
     * [Tri.UNREADABLE]. A phone's own device names never appear (the type only).
     */
    fun describeLine(context: Context): SafeLine {
        val am = context.getSystemService(AudioManager::class.java) ?: return SafeLine.of(MiscLines.HO_ROUTE_NO_AM)
        val mode = Arg.code(runCatching { modeOf(am.mode) }.getOrDefault(RouteMode.UNREADABLE))
        val speaker = tri { am.isSpeakerphoneOn }
        val sco = tri { am.isBluetoothScoOn }
        @Suppress("DEPRECATION") val a2dp = tri { am.isBluetoothA2dpOn }
        val out = deviceList(am, AudioManager.GET_DEVICES_OUTPUTS)
        val input = deviceList(am, AudioManager.GET_DEVICES_INPUTS)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return SafeLine.of(MiscLines.HO_ROUTE, mode, speaker, sco, a2dp, out, input)
        val comm = Arg.code(runCatching { am.communicationDevice?.let { deviceOf(it.type) } ?: DeviceType.NONE }.getOrDefault(DeviceType.UNREADABLE))
        return SafeLine.of(MiscLines.HO_ROUTE_COMM, mode, speaker, sco, a2dp, comm, out, input)
    }

    enum class Tri { TRUE, FALSE, UNREADABLE }

    enum class RouteMode { NORMAL, RINGTONE, IN_CALL, IN_COMMUNICATION, CALL_SCREENING, OTHER, UNREADABLE }

    enum class DeviceType {
        EARPIECE, SPEAKER, MIC, TELEPHONY, WIRED_HEADSET, WIRED_HEADPHONES, USB, BT_SCO, BT_A2DP, HEARING_AID, REMOTE_SUBMIX, BT_LE, OTHER,
        NONE, UNREADABLE,
    }

    private fun tri(read: () -> Boolean): Arg = Arg.code(runCatching { if (read()) Tri.TRUE else Tri.FALSE }.getOrDefault(Tri.UNREADABLE))

    private fun deviceList(am: AudioManager, flag: Int): Arg =
        runCatching { am.getDevices(flag).map { deviceOf(it.type) }.distinct().map { Arg.code(it) } }
            .map { Arg.list(it, ListSep.COMMA_TIGHT) }
            .getOrElse { Arg.code(DeviceType.UNREADABLE) }

    private fun modeOf(mode: Int): RouteMode = when (mode) {
        AudioManager.MODE_NORMAL -> RouteMode.NORMAL
        AudioManager.MODE_RINGTONE -> RouteMode.RINGTONE
        AudioManager.MODE_IN_CALL -> RouteMode.IN_CALL
        AudioManager.MODE_IN_COMMUNICATION -> RouteMode.IN_COMMUNICATION
        AudioManager.MODE_CALL_SCREENING -> RouteMode.CALL_SCREENING
        else -> RouteMode.OTHER
    }

    private fun deviceOf(type: Int): DeviceType = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> DeviceType.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> DeviceType.SPEAKER
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> DeviceType.MIC
        AudioDeviceInfo.TYPE_TELEPHONY -> DeviceType.TELEPHONY
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> DeviceType.WIRED_HEADSET
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> DeviceType.WIRED_HEADPHONES
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> DeviceType.USB
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> DeviceType.BT_SCO
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> DeviceType.BT_A2DP
        AudioDeviceInfo.TYPE_HEARING_AID -> DeviceType.HEARING_AID
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> DeviceType.REMOTE_SUBMIX
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER || type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
        ) DeviceType.BT_LE else DeviceType.OTHER
    }
}
