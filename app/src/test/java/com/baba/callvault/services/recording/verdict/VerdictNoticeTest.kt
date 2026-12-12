/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailedCallWording
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #432: every outcome the verdict can produce has its notice, its Home line and its report wording, or says nothing on purpose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VerdictNoticeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `a lost side says whose side it is, in short plain words`() {
        assertEquals(
            "Your side of this call is silent for the whole call. Only the other person was recorded.",
            context.getString(VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.SIDE_LOST))!!),
        )
        assertEquals(
            "The other person's side is silent for the whole call. Only your side was recorded.",
            context.getString(VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.OTHER_SIDE_LOST))!!),
        )
    }

    @Test
    fun `your side off for the whole call under Microphone access says so, not part of the call`() {
        assertEquals(
            "Your side is silent because Microphone access was off in quick settings.",
            context.getString(VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.OWN_SIDE_MIC_OFF))!!),
        )
    }

    @Test
    fun `a part silent call with Microphone access off names the toggle`() {
        assertEquals(
            "Part of this call is silent because Microphone access was off in quick settings.",
            context.getString(VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.PART_SILENT_MIC_OFF))!!),
        )
    }

    @Test
    fun `the existing silent causes keep their notices`() {
        assertEquals(R.string.carrier_call_silent, VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.NO_SOUND)))
        assertEquals(R.string.carrier_call_silent_bluetooth, VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.NO_SOUND_BLUETOOTH)))
        assertEquals(R.string.carrier_call_silent_mic_off, VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.NO_SOUND_MIC_OFF)))
        assertEquals(R.string.carrier_call_silent_other_app, VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.NO_SOUND_OTHER_APP)))
        assertEquals(R.string.carrier_call_part_silent, VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.PART_SILENT)))
    }

    @Test
    fun `a call that is verified, not connected or unverified raises no notice`() {
        assertNull(VerdictNotice.noticeRes(CallOutcome.Verified))
        assertNull(VerdictNotice.noticeRes(CallOutcome.NotConnected))
        for (reason in UnverifiedReason.entries) assertNull("$reason", VerdictNotice.noticeRes(CallOutcome.Unverified(reason)))
    }

    @Test
    fun `failures that have their own notices elsewhere are not doubled here`() {
        for (reason in listOf(FailureReason.DAEMON_DIED, FailureReason.EMPTY_FILE, FailureReason.NO_AUDIO, FailureReason.ONE_SIDED)) {
            assertNull("$reason", VerdictNotice.noticeRes(CallOutcome.Failed(reason)))
        }
    }

    @Test
    fun `both new reasons have a Home line with and without the call time, and a line of their own`() {
        for (reason in listOf(FailureReason.SIDE_LOST, FailureReason.OTHER_SIDE_LOST, FailureReason.OWN_SIDE_MIC_OFF, FailureReason.PART_SILENT_MIC_OFF)) {
            val plain = FailedCallWording.stringRes(reason, callTimeKnown = false)
            val timed = FailedCallWording.stringRes(reason, callTimeKnown = true)
            assertNotEquals("$reason", plain, timed)
            assertNotEquals("$reason", FailedCallWording.stringRes(FailureReason.PART_SILENT, false), plain)
            assertEquals(1, context.getString(timed, "14:11").split("14:11").size - 1)
        }
    }

    @Test
    fun `a lost side of unknown ownership says only that one side is gone`() {
        assertEquals(
            "One of the two sides of this call is silent for the whole call. Only one voice was recorded.",
            context.getString(VerdictNotice.noticeRes(CallOutcome.Failed(FailureReason.ONE_SIDE_LOST))!!),
        )
        val timed = FailedCallWording.stringRes(FailureReason.ONE_SIDE_LOST, callTimeKnown = true)
        assertNotEquals(FailedCallWording.stringRes(FailureReason.SIDE_LOST, true), timed)
    }
}
