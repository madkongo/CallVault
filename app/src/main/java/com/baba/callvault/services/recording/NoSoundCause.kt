/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.health.FailureReason

/**
 * The most specific cause the evidence names for a carrier call that recorded no sound at all (BabApps #416). A cause is
 * only named from something observed; with none, the verdict stays the plain [GENERIC] one. Never changes a recording:
 * this only words the verdict.
 */
enum class NoSoundCause(val reason: FailureReason, @param:StringRes val noticeRes: Int) {
    GENERIC(FailureReason.NO_SOUND, R.string.carrier_call_silent),

    /** The call's audio was on a Bluetooth / LE Audio device, which many phones cannot record. */
    BLUETOOTH(FailureReason.NO_SOUND_BLUETOOTH, R.string.carrier_call_silent_bluetooth),

    /** The quick-settings Microphone access toggle was off: the near side is zeros and the far side is silenced too. */
    MIC_OFF(FailureReason.NO_SOUND_MIC_OFF, R.string.carrier_call_silent_mic_off),

    /** Another app held a recording of the call stream (call screening, a call assistant, a voice assistant): a second capturer gets zeros. */
    OTHER_APP(FailureReason.NO_SOUND_OTHER_APP, R.string.carrier_call_silent_other_app);

    companion object {
        /** The most specific cause the evidence names: the privacy toggle first (it silences everything), then another app holding the stream, then the route. */
        fun of(route: CallAudioRoute, micBlocked: Boolean = false, otherRecorders: List<String> = emptyList()): NoSoundCause = when {
            micBlocked -> MIC_OFF
            otherRecorders.isNotEmpty() -> OTHER_APP
            route.isBluetooth -> BLUETOOTH
            else -> GENERIC
        }
    }
}
