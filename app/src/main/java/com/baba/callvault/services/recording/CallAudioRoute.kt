/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Where a call's audio was going, by device TYPE only: a Bluetooth product name is the owner's own device name and
 * never enters a log or a message (BabApps #416). Used to say why a fully silent call was silent: some phones cannot
 * record a call whose audio is routed to a Bluetooth headset or an LE Audio device.
 *
 * Sampled during the call (start, route changes) and again when it ends, and the STRONGEST route seen is kept, so a
 * headset that disconnects with the call does not erase what it did to the capture.
 */
enum class CallAudioRoute(val isExternal: Boolean, private val strength: Int) {
    /** Nothing readable. */
    UNKNOWN(false, 0),

    /** The phone's own earpiece or speaker. */
    PHONE(false, 1),
    WIRED_HEADSET(true, 2),
    BLE_AUDIO(true, 3),
    BLUETOOTH(true, 4);

    val isBluetooth: Boolean get() = this == BLUETOOTH || this == BLE_AUDIO

    companion object {
        private const val TYPE_BLE_HEADSET = 26
        private const val TYPE_BLE_SPEAKER = 27
        private const val TYPE_BLE_BROADCAST = 30

        /** The route the device types in [types] amount to: the strongest one among them, [UNKNOWN] when none is recognised. */
        fun classify(types: Collection<Int>): CallAudioRoute = types.map(::of).fold(UNKNOWN, ::strongest)

        fun strongest(a: CallAudioRoute, b: CallAudioRoute): CallAudioRoute = if (b.strength > a.strength) b else a

        private fun of(type: Int): CallAudioRoute = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID -> BLUETOOTH
            TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_BLE_BROADCAST -> BLE_AUDIO
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> WIRED_HEADSET
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_TELEPHONY -> PHONE
            else -> UNKNOWN
        }

        /**
         * The route right now. Every read is guarded on its own (a refusing one hides nothing else). A2DP alone does not
         * count: it is the music profile and a call does not use it unless it is the communication device itself.
         */
        fun read(context: Context): CallAudioRoute {
            val am = context.getSystemService(AudioManager::class.java) ?: return UNKNOWN
            val types = ArrayList<Int>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.communicationDevice?.type }.getOrNull()?.let(types::add)
            }
            if (runCatching { am.isBluetoothScoOn }.getOrDefault(false)) types += AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type } }.getOrNull()
                ?.filter { it != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it != AudioDeviceInfo.TYPE_HEARING_AID }
                ?.let(types::addAll)
            return classify(types)
        }
    }
}
