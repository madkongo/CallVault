/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.media.AudioManager
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.services.call.SelfManagedHold.AppVoiceCapture
import com.baba.callvault.services.call.SelfManagedHold.Decision
import com.baba.callvault.services.call.SelfManagedHold.Mode
import com.baba.callvault.services.call.SelfManagedHold.Telecom
import com.baba.callvault.services.recording.CallCandidatesAnswer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G03 design §5.4 (N2-059): the table row by row, and the proof that it ships logging-only. */
class SelfManagedHoldTest {

    @Test
    fun `no managed call, in-communication, an app's call-voice capture live holds`() {
        assertEquals(Decision.HOLD, SelfManagedHold.decide(Telecom.NO_MANAGED_CALL, Mode.IN_COMMUNICATION, AppVoiceCapture.LIVE))
    }

    @Test
    fun `an unread Telecom starts, whatever the other two say`() {
        for (mode in Mode.entries) for (cap in AppVoiceCapture.entries) {
            assertEquals("$mode $cap", Decision.START, SelfManagedHold.decide(Telecom.UNREAD, mode, cap))
        }
    }

    @Test
    fun `a managed call up starts, whatever the other two say (Wi-Fi calling and every carrier call)`() {
        for (mode in Mode.entries) for (cap in AppVoiceCapture.entries) {
            assertEquals("$mode $cap", Decision.START, SelfManagedHold.decide(Telecom.MANAGED_CALL_UP, mode, cap))
        }
    }

    @Test
    fun `a carrier or normal mode starts, and so does an unread mode`() {
        for (mode in listOf(Mode.IN_CALL_OR_NORMAL, Mode.UNREAD)) for (cap in AppVoiceCapture.entries) {
            assertEquals("$mode $cap", Decision.START, SelfManagedHold.decide(Telecom.NO_MANAGED_CALL, mode, cap))
        }
    }

    @Test
    fun `an absent or unread capture starts`() {
        assertEquals(Decision.START, SelfManagedHold.decide(Telecom.NO_MANAGED_CALL, Mode.IN_COMMUNICATION, AppVoiceCapture.ABSENT))
        assertEquals(Decision.START, SelfManagedHold.decide(Telecom.NO_MANAGED_CALL, Mode.IN_COMMUNICATION, AppVoiceCapture.UNREAD))
    }

    @Test
    fun `only one cell of the whole table holds`() {
        val holds = Telecom.entries.flatMap { t -> Mode.entries.flatMap { m -> AppVoiceCapture.entries.map { c -> Triple(t, m, c) } } }
            .filter { (t, m, c) -> SelfManagedHold.decide(t, m, c) == Decision.HOLD }
        assertEquals(listOf(Triple(Telecom.NO_MANAGED_CALL, Mode.IN_COMMUNICATION, AppVoiceCapture.LIVE)), holds)
    }

    @Test
    fun `it ships logging-only - no verdict ever delays the carrier capture while the switch is off`() {
        assertFalse("flip only after D7 shows the need", SelfManagedHold.ENFORCED)
        for (d in Decision.entries) assertEquals(SelfManagedHold.Action.START_NOW, SelfManagedHold.action(d))
        // The switch itself works, so D7's result is one constant away.
        assertEquals(SelfManagedHold.Action.HOLD_FOR_RECHECK, SelfManagedHold.action(Decision.HOLD, enforced = true))
        assertEquals(SelfManagedHold.Action.START_NOW, SelfManagedHold.action(Decision.START, enforced = true))
    }

    // ---- the probe's reads ----

    @Test
    fun `Telecom and the mode read as the table's words`() {
        assertEquals(Telecom.UNREAD, SelfManagedHoldProbe.telecomOf(null))
        assertEquals(Telecom.MANAGED_CALL_UP, SelfManagedHoldProbe.telecomOf(true))
        assertEquals(Telecom.NO_MANAGED_CALL, SelfManagedHoldProbe.telecomOf(false))
        assertEquals(Mode.UNREAD, SelfManagedHoldProbe.modeOf(null))
        assertEquals(Mode.IN_COMMUNICATION, SelfManagedHoldProbe.modeOf(AudioManager.MODE_IN_COMMUNICATION))
        assertEquals(Mode.IN_CALL_OR_NORMAL, SelfManagedHoldProbe.modeOf(AudioManager.MODE_IN_CALL))
        assertEquals(Mode.IN_CALL_OR_NORMAL, SelfManagedHoldProbe.modeOf(AudioManager.MODE_NORMAL))
    }

    @Test
    fun `the capture is live only with a call-voice capture among the readable ones`() {
        fun cap(answer: String) = SelfManagedHoldProbe.captureOf(CallCandidatesAnswer.parse(answer))
        assertEquals(AppVoiceCapture.LIVE, cap("v1;cap=10412:VC:false;play=empty;mode=not-read;tel=not-read;filtered=0;ms=5"))
        assertEquals(AppVoiceCapture.LIVE, cap("v1;cap=10300:MIC:false,10412:VC:null;play=empty;mode=not-read;tel=not-read;filtered=0;ms=5"))
        assertEquals(AppVoiceCapture.ABSENT, cap("v1;cap=10300:MIC:false;play=empty;mode=not-read;tel=not-read;filtered=0;ms=5"))
        assertEquals(AppVoiceCapture.ABSENT, cap("v1;cap=empty;play=empty;mode=not-read;tel=not-read;filtered=0;ms=5"))
        assertEquals(AppVoiceCapture.UNREAD, cap("v1;cap=unread;play=empty;mode=not-read;tel=not-read;filtered=0;ms=5"))
        assertEquals(AppVoiceCapture.UNREAD, cap(""))
    }

    @Test
    fun `the recorder is asked only when Telecom and the mode leave a hold possible`() {
        var reads = 0
        val read = { reads++; AppVoiceCapture.LIVE }
        assertEquals(Decision.START, SelfManagedHoldProbe.verdict(true, AudioManager.MODE_IN_COMMUNICATION, read))
        assertEquals(Decision.START, SelfManagedHoldProbe.verdict(null, AudioManager.MODE_IN_COMMUNICATION, read))
        assertEquals(Decision.START, SelfManagedHoldProbe.verdict(false, AudioManager.MODE_IN_CALL, read))
        assertEquals(Decision.START, SelfManagedHoldProbe.verdict(false, null, read))
        assertEquals("no read for a carrier call", 0, reads)
        assertEquals(Decision.HOLD, SelfManagedHoldProbe.verdict(false, AudioManager.MODE_IN_COMMUNICATION, read))
        assertEquals(1, reads)
        assertTrue(SelfManagedHoldProbe.couldHold(false, AudioManager.MODE_IN_COMMUNICATION))
    }

    @Test
    fun `a missing recorder or one that answers nothing reads as unread, which starts`() {
        assertEquals(AppVoiceCapture.UNREAD, SelfManagedHoldProbe.readCapture(null))
        val silent = object : IRecorderService.Default() { override fun voipCallCandidates(excludedUids: IntArray?, readTelecom: Boolean): String? = null }
        assertEquals(AppVoiceCapture.UNREAD, SelfManagedHoldProbe.readCapture(silent))
        val asked = ArrayList<Pair<Int, Boolean>>()
        val live = object : IRecorderService.Default() {
            override fun voipCallCandidates(excludedUids: IntArray?, readTelecom: Boolean): String {
                asked += (excludedUids?.size ?: -1) to readTelecom
                return "v1;cap=10412:VC:false;play=empty;mode=not-read;tel=not-read;filtered=0;ms=5"
            }
        }
        assertEquals(AppVoiceCapture.LIVE, SelfManagedHoldProbe.readCapture(live))
        assertEquals("nothing to exclude, no Telecom dump", listOf(0 to false), asked)
    }

    @Test
    fun `the foreground service only calls the probe with app-call recording off, after the existing reads`() {
        val src = java.io.File("src/main/java/com/baba/callvault/services/recording/RecordingForegroundService.kt").readText()
        assertTrue(src.contains("if (!voipEnabled) com.baba.callvault.services.call.SelfManagedHoldProbe.noteAtOffhook("))
    }
}
