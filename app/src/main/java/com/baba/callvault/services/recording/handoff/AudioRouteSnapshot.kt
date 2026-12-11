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
        val mode = runCatching { modeOf(am.mode) }.getOrDefault(Arg.code(RouteMode.UNREADABLE))
        val speaker = tri { am.isSpeakerphoneOn }
        val sco = tri { am.isBluetoothScoOn }
        @Suppress("DEPRECATION") val a2dp = tri { am.isBluetoothA2dpOn }
        val out = deviceList(am, AudioManager.GET_DEVICES_OUTPUTS)
        val input = deviceList(am, AudioManager.GET_DEVICES_INPUTS)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return SafeLine.of(MiscLines.HO_ROUTE, mode, speaker, sco, a2dp, out, input)
        val comm = runCatching { am.communicationDevice?.let { deviceOf(it.type) } ?: Arg.code(DeviceType.NONE) }.getOrDefault(Arg.code(DeviceType.UNREADABLE))
        return SafeLine.of(MiscLines.HO_ROUTE_COMM, mode, speaker, sco, a2dp, comm, out, input)
    }

    enum class Tri { TRUE, FALSE, UNREADABLE }

    enum class RouteMode { NORMAL, RINGTONE, IN_CALL, IN_COMMUNICATION, CALL_SCREENING, UNREADABLE }

    enum class DeviceType {
        EARPIECE, SPEAKER, MIC, TELEPHONY, WIRED_HEADSET, WIRED_HEADPHONES, USB, BT_SCO, BT_A2DP, HEARING_AID, REMOTE_SUBMIX, BT_LE,
        NONE, UNREADABLE,
    }

    private fun tri(read: () -> Boolean): Arg = Arg.code(runCatching { if (read()) Tri.TRUE else Tri.FALSE }.getOrDefault(Tri.UNREADABLE))

    private fun deviceList(am: AudioManager, flag: Int): Arg =
        runCatching { am.getDevices(flag).map { deviceOf(it.type) }.distinctBy { it.render() } }
            .map { Arg.list(it, ListSep.COMMA_TIGHT) }
            .getOrElse { Arg.code(DeviceType.UNREADABLE) }

    /** A mode or device type this build does not name prints as its number (`Arg.status`): an unknown value is logged, never dropped into a bucket. */
    private fun modeOf(mode: Int): Arg = when (mode) {
        AudioManager.MODE_NORMAL -> Arg.code(RouteMode.NORMAL)
        AudioManager.MODE_RINGTONE -> Arg.code(RouteMode.RINGTONE)
        AudioManager.MODE_IN_CALL -> Arg.code(RouteMode.IN_CALL)
        AudioManager.MODE_IN_COMMUNICATION -> Arg.code(RouteMode.IN_COMMUNICATION)
        AudioManager.MODE_CALL_SCREENING -> Arg.code(RouteMode.CALL_SCREENING)
        else -> return Arg.status(mode)
    }

    private fun deviceOf(type: Int): Arg = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Arg.code(DeviceType.EARPIECE)
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Arg.code(DeviceType.SPEAKER)
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> Arg.code(DeviceType.MIC)
        AudioDeviceInfo.TYPE_TELEPHONY -> Arg.code(DeviceType.TELEPHONY)
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> Arg.code(DeviceType.WIRED_HEADSET)
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> Arg.code(DeviceType.WIRED_HEADPHONES)
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> Arg.code(DeviceType.USB)
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> Arg.code(DeviceType.BT_SCO)
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> Arg.code(DeviceType.BT_A2DP)
        AudioDeviceInfo.TYPE_HEARING_AID -> Arg.code(DeviceType.HEARING_AID)
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> Arg.code(DeviceType.REMOTE_SUBMIX)
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER || type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
        ) Arg.code(DeviceType.BT_LE) else return Arg.status(type)
    }
}
