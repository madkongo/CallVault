/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.VoipLiveOwners.Why
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #579: the two always-on lines of the judge's pacing, written out in full so a template that drifts fails. Each carries
 * only closed words and counts (no package, no uid, no error text), and passes the real sink unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeLinesGoldenTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")

    @Before fun setUp() { AlwaysOnWriter.resetForTest(); shared.delete() }
    @After fun tearDown() { AlwaysOnWriter.resetForTest(); shared.delete() }

    @Test
    fun `the pulled line says why the judge ran early and how long it had waited`() {
        assertEquals("normal-mode app call check pulled forward (signal) after waiting 25000 ms", VoipOwnersReader.pulledLine(VoipNormalModePolicy.PullReason.SIGNAL, 25_000L).render())
        assertEquals("normal-mode app call check pulled forward (host_back) after waiting 300000 ms", VoipOwnersReader.pulledLine(VoipNormalModePolicy.PullReason.HOST_BACK, 300_000L).render())
    }

    @Test
    fun `the source line says which source answered, and why the dump was used`() {
        assertEquals("normal-mode app call check 6: owners read from live", VoipOwnersReader.sourceLine(6, VoipOwnersReader.Source.Live).render())
        val expected = mapOf(
            Why.UNKNOWN_ANSWER to "unknown_answer", Why.PLAYERS_UNREAD to "players_unread", Why.RECORDING_UNREAD to "recording_unread",
            Why.BOTH_UNREAD to "both_unread", Why.NOT_ANSWERED to "not_answered",
        )
        assertEquals(Why.entries.toSet(), expected.keys)
        for (why in Why.entries) {
            assertEquals(why.name, "normal-mode app call check 1: owners read from dump (${expected.getValue(why)})",
                VoipOwnersReader.sourceLine(1, VoipOwnersReader.Source.Dump(why)).render())
        }
    }

    @Test
    fun `both lines pass the real sink unchanged`() {
        CallEndLog.record(app, VoipOwnersReader.pulledLine(VoipNormalModePolicy.PullReason.HOST_BACK, 1_234_567L))
        CallEndLog.record(app, VoipOwnersReader.sourceLine(2, VoipOwnersReader.Source.Dump(Why.BOTH_UNREAD)))
        AlwaysOnWriter.drainForTest()
        val text = shared.readText()
        assertTrue(text, text.contains("pulled forward (host_back) after waiting 1234567 ms"))
        assertTrue(text, text.contains("normal-mode app call check 2: owners read from dump (both_unread)"))
    }

    @Test
    fun `the round 3 lines say what was deferred, dropped or left unremembered, and why`() {
        assertEquals("normal-mode app call check waits 30000 ms for the next pull token: the pull budget is spent", VoipOwnersReader.budgetSpentLine(30_000L).render())
        assertEquals("normal-mode app call check waits 45000 ms: the next dumpsys audio is not due before then", VoipOwnersReader.dumpFloorLine(45_000L).render())
        assertEquals("normal-mode app call check 7: the call audio changed while the owners were read, so this answer is not remembered", VoipOwnersReader.unstableLine(7).render())
        assertEquals("normal-mode app call was judged final, but new call audio appeared: checking again", VoipOwnersReader.reopenFinalLine().render())
        assertEquals("recorder host did not answer the audio dump in time, or is still busy with an earlier one: normal-mode app call checks wait for it", VoipOwnersReader.hostHungLine().render())
        assertEquals("normal-mode app call check 3 dropped: its candidate ended before it finished", VoipOwnersReader.staleDropLine(3).render())
        assertEquals("normal-mode app call audio: 2 call-voice players have no readable id, so only their count is watched", VoipOwnersReader.unparsedLine(2).render())
    }

    @Test
    fun `the round 4 lines say a word length, the spent early dumps, the unread Telecom gate and the lines not written`() {
        assertEquals("normal-mode app call audio: a call-voice player has an unknown state word (6 letters), so it is counted as playing", VoipOwnersReader.unknownStateLine(6).render())
        assertEquals("normal-mode app call check 2: whether Telecom has a call could not be read, so the full Telecom dump was read", VoipOwnersReader.telGateUnreadLine(2).render())
        assertEquals("normal-mode app call check 7: the call audio changed while the owners were read, so this answer is not remembered (12 earlier normal-mode check lines not written)",
            VoipOwnersReader.withUnsaid(VoipOwnersReader.unstableLine(7), 12).render())
        assertEquals(VoipOwnersReader.unstableLine(7).render(), VoipOwnersReader.withUnsaid(VoipOwnersReader.unstableLine(7), 0).render())
    }

    @Test
    fun `the slow line says which kind of judge it was and the wait that follows`() {
        val why = SafeLine.of(VoipLines.DET_WHY_NO_ANSWER)
        val expected = mapOf(
            VoipNormalModePolicy.LookupKind.LIVE to "live", VoipNormalModePolicy.LookupKind.DUMP to "dump", VoipNormalModePolicy.LookupKind.DUMP_NO_ANSWER to "dump_no_answer",
            VoipNormalModePolicy.LookupKind.BINDER_THREW to "binder_threw", VoipNormalModePolicy.LookupKind.NONE to "none", VoipNormalModePolicy.LookupKind.CONTEXT to "context",
        )
        assertEquals(VoipNormalModePolicy.LookupKind.entries.toSet(), expected.keys)
        for ((kind, word) in expected) {
            assertEquals(kind.name, "normal-mode app call not started yet: no usable answer after 6 checks (last: no_answer; read: $word); still checking every 20000 ms while its audio is live",
                VoipOwnersReader.slowLine(6, why, kind, 20_000L).render())
        }
    }

    @Test
    fun `the round 5 lines say the gate trust, the recorder check and the calibration read`() {
        assertEquals("normal-mode app call check: Telecom's in-call answer counted an app's own call on this system build, so it is trusted until the next system update",
            SafeLine.of(VoipJudgeLines.DET_TEL_GATE_TRUSTED).render())
        assertEquals("normal-mode app call check: Telecom's in-call answer said no call twice, at least 10 s apart, while an app's call was listed, so every check on this system build reads the full Telecom list",
            SafeLine.of(VoipJudgeLines.DET_TEL_GATE_DISTRUSTED).render())
        assertEquals("normal-mode app call check: the recorder host's microphone-use list missed a VOICE_COMMUNICATION recording its audio dump showed, so dumps are no longer skipped for this host",
            SafeLine.of(VoipJudgeLines.DET_REC_CHECK_OFF, Arg.code(VoipRecorderCheck.Source.VOICE_COMMUNICATION)).render())
        assertEquals("normal-mode app call check: the recorder host's watched microphone-use list disagreed with a fresh read, so the host reads it on every check from now on",
            SafeLine.of(VoipJudgeLines.DET_REC_CHECK_PUSH_DRIFT).render())
        assertEquals("Telecom gate calibration read after the app call started: INELIGIBLE_OLD_HOST",
            SafeLine.of(VoipJudgeLines.DET_TEL_GATE_CAL_READ, Arg.code(VoipTelGateCalibration.Word.INELIGIBLE_OLD_HOST)).render())
        assertEquals("Telecom gate calibration read after the app call started: IN",
            SafeLine.of(VoipJudgeLines.DET_TEL_GATE_CAL_READ, Arg.code(VoipTelGateCalibration.Word.IN)).render())
    }
    @Test fun currentTemplates() {
        assertEquals("normal-mode app call check: empty microphone holder list contradicts voice audio", SafeLine.of(VoipJudgeLines.DET_REC_CHECK_CONTRADICTED).render())
        assertEquals("normal-mode app call check: verification dump after 60 s", SafeLine.of(VoipJudgeLines.DET_REC_CHECK_VERIFY).render())
        assertEquals("normal-mode app call check: audioserver epoch changed", SafeLine.of(VoipJudgeLines.DET_JUDGE_EPOCH).render())
        assertEquals("judge hour: owners 1, audio dumps 2, skipped 3, Telecom dumps 4, polls 5, new 6, joined 7, marks 8, host 9, epoch 10",
            VoipJudgeHistory.Hour(1,2,3,4,5,6,7,8,9,10).line().render())
        assertEquals(0, VoipJudgeLines.entries.count { it.name in setOf("DET_SIG_FREE_DUMP_CAP", "DET_SIG_BUDGET_SPENT") })
    }
}
