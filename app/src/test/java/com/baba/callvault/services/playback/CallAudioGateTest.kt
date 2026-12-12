/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.playback

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §6 layer 2: only MODE_NORMAL lets a recording play; every other mode, known or not, is a call. */
class CallAudioGateTest {

    @Test
    fun only_normal_is_allowed() {
        assertTrue(CallAudioGate.allows(AudioManager.MODE_NORMAL))
        listOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_CALL_SCREENING,
            AudioManager.MODE_CALL_REDIRECT,
            AudioManager.MODE_COMMUNICATION_REDIRECT,
        ).forEach { assertFalse("mode $it", CallAudioGate.allows(it)) }
    }

    @Test
    fun unknown_and_invalid_modes_are_refused() {
        listOf(-2, -1, 99, Int.MAX_VALUE).forEach { assertFalse("mode $it", CallAudioGate.allows(it)) }
    }

    @Test
    fun a_failed_read_is_refused_not_allowed() {
        val gate = CallAudioGate.reading { throw IllegalStateException("no audio service") }
        assertFalse(gate.isAllowed())
        assertEquals(CallAudioGate.UNREADABLE, gate.mode())
    }
}
